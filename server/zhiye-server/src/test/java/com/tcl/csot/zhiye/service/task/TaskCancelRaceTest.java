package com.tcl.csot.zhiye.service.task;

import com.tcl.csot.zhiye.config.ZhiyeProperties;
import com.tcl.csot.zhiye.entity.TaskRow;
import com.tcl.csot.zhiye.repository.TaskRepository;
import com.tcl.csot.zhiye.service.llm.TaskTokenService;
import com.tcl.csot.zhiye.util.Json;
import com.tcl.csot.zhiye.util.ServerPort;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回归测试：用户点击停止将任务置为 CANCELLING 时，即使 runner 正在请求模型网关并瞬间收到
 * HTTP 401「网关令牌无效或任务已结束」抛出 MODEL_ERROR，执行器也必须将任务干净收口为 CANCELLED，
 * 绝不能误报为 FAILED /「模型服务暂不可用」。
 */
class TaskCancelRaceTest {

    @Test
    void gateway401DuringCancellingTransitionsToCancelledNotFailed() throws Exception {
        TaskRepository tasks = mock(TaskRepository.class);
        TaskEvents events = mock(TaskEvents.class);
        TaskSignals signals = mock(TaskSignals.class);
        TaskService taskService = mock(TaskService.class);
        TaskTokenService tokens = mock(TaskTokenService.class);
        ZhiyeProperties props = mock(ZhiyeProperties.class, Mockito.RETURNS_DEEP_STUBS);
        when(props.task().maxDurationMinutes()).thenReturn(20);

        String taskId = "task_cancel_race_401";
        TaskRow row = new TaskRow(
                taskId, "ws_1", "app_1", "modify", "RUNNING", "ver_4",
                Json.obj().put("content", "改版成看板"), null, null, null, null,
                1, null, "正在修改", 23, null,
                null, null, 0L, 0L,
                Instant.now(), Instant.now(), null, null
        );

        // 模拟竞态：内存 cancelRequested 尚未置位，但数据库状态已经被 TaskService.cancel 置为 CANCELLING
        when(tasks.status(taskId)).thenReturn("CANCELLING");
        when(tasks.findById(taskId)).thenReturn(Optional.of(row));
        when(tasks.finish(eq(taskId), eq("CANCELLED"), eq("已停止"), anyInt(), isNull(), isNull(), isNull(), isNull()))
                .thenReturn(true);
        when(taskService.finishedPayload(eq("CANCELLED"), isNull(), isNull(), isNull()))
                .thenReturn(java.util.Map.of("status", "CANCELLED"));

        TaskExecutor executor = new TaskExecutor(
                tasks, events, signals, taskService,
                null, null, null, null,
                null, null, null, tokens,
                null, null, null, null, props,
                mock(ServerPort.class), null
        );

        TaskContext ctx = new TaskContext(row, Instant.now().plusSeconds(600));
        assertThat(ctx.cancelRequested).isFalse();
        assertThat(executor.isCancelPending(ctx)).isTrue();
        assertThat(ctx.cancelRequested).isTrue();

        // 再验证即便上游抛出 MODEL_ERROR(401) 落到 onFailed，也会被强制转入 onCancelled
        var onFailed = TaskExecutor.class.getDeclaredMethod("onFailed", TaskContext.class, String.class, String.class);
        onFailed.setAccessible(true);
        TaskContext ctx2 = new TaskContext(row, Instant.now().plusSeconds(600));
        onFailed.invoke(executor, ctx2, "MODEL_ERROR",
                "模型服务暂不可用，请稍后重试（模型调用失败：401: {\"message\":\"网关令牌无效或任务已结束\",\"code\":\"UNAUTHORIZED\"}）");

        verify(tasks).finish(eq(taskId), eq("CANCELLED"), eq("已停止"), anyInt(), isNull(), isNull(), isNull(), isNull());
        verify(tasks, never()).finish(eq(taskId), eq("FAILED"), any(), anyInt(), any(), any(), any(), any());
        verify(taskService).afterTerminal(eq(row), eq("CANCELLED"), isNull(), isNull());
    }
}
