package com.tcl.csot.zhiye.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.AppRow;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.AppRepository;
import com.tcl.csot.zhiye.repository.MessageRepository;
import com.tcl.csot.zhiye.repository.TaskEventRepository;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.service.app.Views;
import com.tcl.csot.zhiye.service.chat.AskAttachments;
import com.tcl.csot.zhiye.service.chat.AskService;
import com.tcl.csot.zhiye.service.task.TaskEvents;
import com.tcl.csot.zhiye.service.task.TaskService;
import com.tcl.csot.zhiye.service.task.TaskSignals;
import com.tcl.csot.zhiye.storage.ObjectStore;
import com.tcl.csot.zhiye.util.CurrentPrincipal;
import com.tcl.csot.zhiye.util.Json;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 控制器与消息仓对抗修复回归测试：
 * - P1 #5：TaskController.retry 透传 extraContent（content/text/note）与 assetIds；
 * - P2 #13：draftPreview SDK 注入位置（无 </head> 时紧跟 <body> 或首个 <script> 之前，绝不放 </body> 前）与扩展 token 识别；
 * - P2 #14：/ask/stop 立即将未绑定任务的孤儿用户消息标为 cancelled；MessageRepository 条件更新 SQL 不覆写已绑定任务消息。
 */
class AdversarialControllerFixesTest {

    @Test
    void taskControllerRetryForwardsExtraContentAndAssetIds() {
        TaskService taskService = mock(TaskService.class);
        Views views = mock(Views.class);
        CurrentPrincipal principal = mock(CurrentPrincipal.class);
        when(principal.workspaceId()).thenReturn("ws_1");
        AppRepository apps = mock(AppRepository.class);

        TaskRow retried = new TaskRow("tsk_2", "ws_1", "app_1", "modify", "QUEUED", "v1",
                Json.obj(), null, null, null, null, 2, "tsk_1", "排队中", 0, null, null, null,
                0, 100000, Instant.now(), Instant.now(), null, null);
        when(taskService.retry("ws_1", "tsk_1", "idem-1", "请继续完成筛选功能", List.of("as_1", "as_2")))
                .thenReturn(retried);
        when(views.task(retried)).thenReturn(Map.of("id", "tsk_2"));

        TaskController ctrl = new TaskController(taskService, mock(TaskEventRepository.class), mock(TaskEvents.class),
                views, principal, apps, mock(TaskSignals.class), mock(MessageRepository.class),
                mock(ZhiyeProperties.class), mock(TaskRepository.class), mock(ObjectStore.class));

        JsonNode body = Json.read("{\"note\":\"请继续完成筛选功能\",\"assetIds\":[\"as_1\", 123, \"as_2\"]}");
        Map<String, Object> out = ctrl.retry("tsk_1", "idem-1", body);

        assertThat(out).containsEntry("id", "tsk_2");
        verify(taskService).retry("ws_1", "tsk_1", "idem-1", "请继续完成筛选功能", List.of("as_1", "as_2"));
    }

    @Test
    void draftPreviewSdkInjectionAlwaysPrecedesInlineScriptsAndDetectsAllTokens() {
        String sdk = "<script>window.__ZHIYE_CLOUD__={};</script>";

        // 1. 有 </head>：注入到 </head> 前
        String withHead = "<html><head><title>T</title></head><body><script>zhiye.db.list()</script></body></html>";
        String r1 = TaskController.injectScriptIntoHtml(withHead, sdk);
        assertThat(r1.indexOf(sdk)).isLessThan(r1.indexOf("</head>"));

        // 2. 无 </head> 但有 <body class="...">：紧跟 <body> 之后、Inline <script> 之前（绝不放在 </body> 前！）
        String bodyOnly = "<html><body class=\"dark\"><h1>App</h1><script>zhiye.cloud.get()</script></body></html>";
        String r2 = TaskController.injectScriptIntoHtml(bodyOnly, sdk);
        assertThat(r2).startsWith("<html><body class=\"dark\">" + sdk + "<h1>App</h1>");
        assertThat(r2.indexOf(sdk)).isLessThan(r2.indexOf("<script>zhiye.cloud.get()</script>"));

        // 3. 无 </head> 且无 <body>，有 <script>：注入在首个 <script> 之前
        String scriptFragment = "<div>hi</div><script>zhiye.auth.me()</script>";
        String r3 = TaskController.injectScriptIntoHtml(scriptFragment, sdk);
        assertThat(r3).isEqualTo("<div>hi</div>" + sdk + "<script>zhiye.auth.me()</script>");

        // 4. <script> 出现在 <body> 之前且无 </head>：注入在首个 <script> 之前
        String earlyScript = "<html><script>zhiye.assistant.open()</script><body>ok</body></html>";
        String r4 = TaskController.injectScriptIntoHtml(earlyScript, sdk);
        assertThat(r4.indexOf(sdk)).isLessThan(r4.indexOf("<script>zhiye.assistant.open()"));

        // 5. Token 识别覆盖 zhiye.cloud / zhiye.auth / zhiye.assistant
        assertThat(TaskController.containsZhiyeSdkToken("window.zhiye.cloud.call()")).isTrue();
        assertThat(TaskController.containsZhiyeSdkToken("window.zhiye.auth.login()")).isTrue();
        assertThat(TaskController.containsZhiyeSdkToken("window.zhiye.assistant.ask()")).isTrue();
        assertThat(TaskController.containsZhiyeSdkToken("console.log('plain')")).isFalse();
    }

    @Test
    void askStopImmediatelyMarksUnlinkedUserMessageCancelledWhileUpstreamBlocked() throws Exception {
        AskService askService = mock(AskService.class);
        AskAttachments attachments = mock(AskAttachments.class);
        CurrentPrincipal principal = mock(CurrentPrincipal.class);
        AppRepository apps = mock(AppRepository.class);
        MessageRepository messages = mock(MessageRepository.class);

        when(principal.workspaceId()).thenReturn("ws_1");
        AppRow app = new AppRow("app_1", "ws_1", "Demo", false, "web", "", "p", "", null, false,
                "fast", "auto", false, "ready", "create", "React", "template", true, "demo",
                List.of(), "v1", null, Instant.now(), Instant.now(), null);
        when(apps.findById("app_1")).thenReturn(Optional.of(app));
        when(askService.validate("请帮我分析")).thenReturn("请帮我分析");
        when(attachments.load("ws_1", List.of())).thenReturn(List.of());
        when(messages.insert("app_1", "user", "请帮我分析", null, null, "ok", null, null))
                .thenReturn(new MessageRepository.MessageRow("msg_orphan", "app_1", "user", "请帮我分析",
                        null, null, "ok", Instant.now(), null, null, false));

        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return null;
        }).when(askService).answer(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        AskController ctrl = new AskController(askService, attachments, principal, apps, messages);
        ctrl.ask(Json.read("{\"appId\":\"app_1\",\"content\":\"请帮我分析\"}"));
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();

        // 上游仍在阻塞等待首字时调用 /ask/stop：应立刻将 msg_orphan 标记为 cancelled（无需等后台线程退出）
        Map<String, Object> stopRes = ctrl.stopAsk(Json.read("{\"appId\":\"app_1\"}"));
        assertThat(stopRes).containsEntry("stopped", true);
        verify(messages, atLeastOnce()).markCancelledIfUnlinked("msg_orphan");
        verify(messages, never()).setStatus(anyString(), anyString());

        release.countDown();
    }

    @Test
    void messageRepositoryConditionalMarkSqlProtectsTaskLinkedMessages() {
        JdbcClient jdbc = mock(JdbcClient.class);
        JdbcClient.StatementSpec spec = mock(JdbcClient.StatementSpec.class);
        ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
        when(jdbc.sql(sqlCaptor.capture())).thenReturn(spec);
        when(spec.param("msg_1")).thenReturn(spec);
        when(spec.update()).thenReturn(1);

        MessageRepository repo = new MessageRepository(jdbc);
        assertThat(repo.markCancelledIfUnlinked("msg_1")).isEqualTo(1);
        assertThat(repo.markFailedIfUnlinked("msg_1")).isEqualTo(1);

        assertThat(sqlCaptor.getAllValues().get(0))
                .isEqualTo("update message set status = 'cancelled' where id = ? and task_id is null and status = 'ok'");
        assertThat(sqlCaptor.getAllValues().get(1))
                .isEqualTo("update message set status = 'failed' where id = ? and task_id is null and status = 'ok'");
    }
}
