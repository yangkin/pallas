package com.tcl.csot.zhiye.service.task;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 进程内信号：唤醒工作进程、通知正在执行的任务停止、转交确认和补充。跨实例的经 task_signal 表由 TaskWorker 心跳转交。 */
@Component
public class TaskSignals {
    public static final String STEER_RECEIVED = "received";
    public static final String STEER_APPLIED_CURRENT_TURN = "applied_current_turn";
    public static final String STEER_PENDING = "pending_steer";
    public static final String STEER_QUEUED_NEXT_ROUND = "queued_next_round";
    public static final String STEER_NOT_APPLIED = "not_applied";
    public static final String STEER_RECEIVED_DETAIL = "已收到，等待执行端模型回合实际消费";

    public static String steerDeliveryLabel(String deliveryStatus) {
        if (deliveryStatus == null) return "已收到";
        return switch (deliveryStatus) {
            case STEER_RECEIVED -> "已收到";
            case STEER_APPLIED_CURRENT_TURN -> "本轮已采用";
            case STEER_QUEUED_NEXT_ROUND -> "已加入下一轮";
            case STEER_NOT_APPLIED -> "本轮未采用";
            case STEER_PENDING -> "等待本轮处理";
            default -> "已收到";
        };
    }

    /** 运行中补充要求处理函数：接收文本与唯一 steerId，返回是否已提交给执行通道（尚未代表 runner 已采用） */
    @FunctionalInterface
    public interface SteerHandler {
        boolean steer(String text, String steerId);
    }

    private final Map<String, Runnable> cancelHandlers = new ConcurrentHashMap<>();
    private final Object wake = new Object();
    private final Map<String, SteerHandler> steerHandlers = new ConcurrentHashMap<>();
    private final Map<String, java.nio.file.Path> workspaces = new ConcurrentHashMap<>();

    public record DraftPreview(String token, String projectKind, java.nio.file.Path workspace) {}
    private final Map<String, DraftPreview> draftPreviews = new ConcurrentHashMap<>();

    public void onSteer(String taskId, java.util.function.Function<String, Boolean> handler) {
        steerHandlers.put(taskId, (text, steerId) -> Boolean.TRUE.equals(handler.apply(text)));
    }

    public void onSteer(String taskId, SteerHandler handler) { steerHandlers.put(taskId, handler); }

    /** 交给正在执行该任务的 agent；不在 agent 阶段时返回 false */
    public boolean steer(String taskId, String text) {
        return steer(taskId, text, null);
    }

    /** 交给正在执行该任务的 agent（附带唯一 steerId 以便 runner 真实采纳后回报 steer_applied） */
    public boolean steer(String taskId, String text, String steerId) {
        var h = steerHandlers.get(taskId);
        return h != null && h.steer(text, steerId);
    }

    /** 确认卡的处理：confirmId、是否接受、用户随确认输入的话（「继续」时可以顺便补充要求，可为空） */
    public interface ConfirmHandler { boolean answer(String confirmId, boolean accept, String text); }

    private final Map<String, ConfirmHandler> confirmHandlers = new ConcurrentHashMap<>();

    public void onConfirm(String taskId, ConfirmHandler handler) { confirmHandlers.put(taskId, handler); }

    /** 用户在确认卡上的选择；没有对应的等待中确认时返回 false */
    public boolean confirm(String taskId, String confirmId, boolean accept) { return confirm(taskId, confirmId, accept, null); }

    public boolean confirm(String taskId, String confirmId, boolean accept, String text) {
        var h = confirmHandlers.get(taskId);
        return h != null && h.answer(confirmId, accept, text);
    }

    /** 任务是不是在本实例里执行（不是的话确认、补充要走数据库转给执行它的实例） */
    public boolean isLocal(String taskId) { return confirmHandlers.containsKey(taskId); }

    public void setWorkspace(String taskId, java.nio.file.Path dir) { if (dir != null) workspaces.put(taskId, dir); }

    public java.nio.file.Path workspace(String taskId) { return workspaces.get(taskId); }

    public void registerDraftPreview(String taskId, String token, String projectKind, java.nio.file.Path workspace) {
        if (taskId != null && token != null && workspace != null) {
            draftPreviews.put(taskId, new DraftPreview(token, projectKind == null ? "template" : projectKind, workspace));
        }
    }

    public DraftPreview draftPreview(String taskId, String token) {
        if (taskId == null || token == null || token.isBlank()) return null;
        DraftPreview dp = draftPreviews.get(taskId);
        if (dp == null || !java.security.MessageDigest.isEqual(
                dp.token().getBytes(java.nio.charset.StandardCharsets.UTF_8),
                token.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            return null;
        }
        return dp;
    }

    public void onCancel(String taskId, Runnable handler) { cancelHandlers.put(taskId, handler); }

    public void remove(String taskId) { cancelHandlers.remove(taskId); steerHandlers.remove(taskId); confirmHandlers.remove(taskId); workspaces.remove(taskId); draftPreviews.remove(taskId); }

    public boolean signalCancel(String taskId) {
        Runnable r = cancelHandlers.get(taskId);
        if (r != null) { r.run(); return true; }
        return false;
    }

    public void wakeWorker() { synchronized (wake) { wake.notifyAll(); } }

    public void awaitWork(long ms) throws InterruptedException { synchronized (wake) { wake.wait(ms); } }
}
