import test from 'node:test';
import assert from 'node:assert/strict';
import type { Message } from '../src/api/types';
import {
  computeChatCardPlacement,
  isDupSystemMessage,
  resolveWriteTaskAnchorIdx,
  type OrderingTask,
} from '../src/workbench/chatOrdering.ts';

function msg(overrides: Partial<Message> & Pick<Message, 'id' | 'role' | 'content' | 'createdAt'>): Message {
  return {
    status: 'ok',
    ...overrides,
  };
}

function task(overrides: Partial<OrderingTask> & Pick<OrderingTask, 'id' | 'type' | 'status' | 'createdAt'>): OrderingTask {
  return {
    finishedAt: null,
    discarded: false,
    ...overrides,
  };
}

test('1. 全新计划阶段（无工作台消息）：计划卡片展示在顶部开场处', () => {
  const p = computeChatCardPlacement({
    phase: 'plan',
    list: [],
    convMessageCount: 0,
    streamTaskId: null,
    streamStatus: null,
    task: null,
    hasTimeline: false,
  });
  assert.equal(p.topPhaseCard, true);
  assert.equal(p.bottomPlanCard, false);
  assert.equal(p.bottomPhaseTaskCard, false);
  assert.equal(p.showTopAssistantIntro, true);
});

test('2. 计划阶段经过对话讨论后：计划卡片落到最新对话下方，不再钉死顶部', () => {
  const list = [
    msg({ id: 'm1', role: 'user', content: '加个导出 Excel 按钮', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'm2', role: 'assistant', content: '好的，已补充到计划中。', createdAt: '2026-12-03T10:00:05Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'plan',
    list,
    convMessageCount: 2,
    streamTaskId: null,
    streamStatus: null,
    task: null,
    hasTimeline: false,
  });
  assert.equal(p.topPhaseCard, false);
  assert.equal(p.bottomPlanCard, true);
  // 有来源会话 convMessages 且卡片已下移时，顶部不再夹带多余空助手气泡
  assert.equal(p.showTopAssistantIntro, false);
});

test('3. 计划对话后再启动开发：生成进度卡出现在对话最下方，不会跳回顶部原始位置', () => {
  const list = [
    msg({ id: 'm1', role: 'user', content: '按我传的 HTML 改一下计划', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'm2', role: 'assistant', content: '已更新计划。', createdAt: '2026-12-03T10:00:05Z' }),
    msg({ id: 'm3', role: 'user', content: '开始做', taskId: 't_gen1', createdAt: '2026-12-03T10:01:00Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'generating',
    list,
    convMessageCount: 0,
    streamTaskId: 't_gen1',
    streamStatus: 'RUNNING',
    task: task({ id: 't_gen1', type: 'generate', status: 'RUNNING', createdAt: '2026-12-03T10:01:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.topPhaseCard, false);
  assert.equal(p.bottomPhaseTaskCard, true);
  assert.equal(p.bottomPlanCard, false);
});

test('4. 开发中途停止：停止任务卡留在对话底部，且自动隐藏同 taskId 的重复系统取消提示条', () => {
  const sysCancel = msg({
    id: 'm4',
    role: 'system',
    content: 'Pallas 的回复被用户取消。进度已保存，可以点「继续」接着做。',
    taskId: 't_gen1',
    createdAt: '2026-12-03T10:02:00Z',
  });
  const list = [
    msg({ id: 'm1', role: 'user', content: '先看下计划', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'm2', role: 'assistant', content: '好的', createdAt: '2026-12-03T10:00:05Z' }),
    sysCancel,
  ];
  const p = computeChatCardPlacement({
    phase: 'stopped',
    list,
    convMessageCount: 0,
    streamTaskId: 't_gen1',
    streamStatus: 'CANCELLED',
    task: task({ id: 't_gen1', type: 'generate', status: 'CANCELLED', createdAt: '2026-12-03T10:01:00Z', finishedAt: '2026-12-03T10:02:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.topPhaseCard, false);
  assert.equal(p.bottomPhaseTaskCard, true);
  assert.equal(p.activeTaskCardId, 't_gen1');
  assert.equal(isDupSystemMessage(sysCancel, p.activeTaskCardId), true);
});

test('5. 首次启动立即停止（仅有单条被隐藏的系统取消提示）：不拆出多余双头像，单气泡收口', () => {
  const sysCancel = msg({
    id: 'm1',
    role: 'system',
    content: 'Pallas 的回复被用户取消。进度已保存，可以点「继续」接着做。',
    taskId: 't_gen1',
    createdAt: '2026-12-03T10:02:00Z',
  });
  const p = computeChatCardPlacement({
    phase: 'stopped',
    list: [sysCancel],
    convMessageCount: 0,
    streamTaskId: 't_gen1',
    streamStatus: 'CANCELLED',
    task: task({ id: 't_gen1', type: 'generate', status: 'CANCELLED', createdAt: '2026-12-03T10:01:00Z', finishedAt: '2026-12-03T10:02:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.hasVisibleListMessages, false);
  assert.equal(p.topPhaseCard, true);
  assert.equal(p.bottomPhaseTaskCard, false);
  assert.equal(isDupSystemMessage(sysCancel, p.activeTaskCardId), true);
});

test('6. 开始开发 → 停止 → 返回修改计划：执行计划卡片必须紧跟在对话下方，绝不回到顶部原始位置', () => {
  const list = [
    msg({ id: 'm1', role: 'user', content: '补充一个审批列表页', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'm2', role: 'assistant', content: '已补充到计划中。', createdAt: '2026-12-03T10:00:05Z' }),
    msg({ id: 'm3', role: 'user', content: '开始做', taskId: 't_gen1', createdAt: '2026-12-03T10:01:00Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'plan',
    list,
    convMessageCount: 2,
    streamTaskId: null,
    streamStatus: null,
    task: null,
    hasTimeline: false,
  });
  assert.equal(p.topPhaseCard, false);
  assert.equal(p.bottomPlanCard, true);
  assert.equal(p.showTopAssistantIntro, false);
});

test('7. 开始开发 → 停止 → 对话继续/重启生成：历史停止记录保留在上方，新用户消息与新进度卡严格落在最下方', () => {
  const oldStop = msg({
    id: 'm1',
    role: 'system',
    content: '已停止上一轮生成。',
    taskId: 't_gen1',
    createdAt: '2026-12-03T10:02:00Z',
  });
  const followUp = msg({
    id: 'm2',
    role: 'user',
    content: '按我刚上传的 html 压缩包继续做',
    taskId: 't_gen2',
    createdAt: '2026-12-03T10:03:00Z',
  });
  const p = computeChatCardPlacement({
    phase: 'generating',
    list: [oldStop, followUp],
    convMessageCount: 2,
    streamTaskId: 't_gen2',
    streamStatus: 'RUNNING',
    task: task({ id: 't_gen2', type: 'generate', status: 'RUNNING', createdAt: '2026-12-03T10:03:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.topPhaseCard, false);
  assert.equal(p.bottomPhaseTaskCard, true);
  assert.equal(isDupSystemMessage(oldStop, p.activeTaskCardId), false);
});

test('8. 首次生成成功且助手回复已合并 Timeline：顶部与底部均不重复渲染第二份 Timeline', () => {
  const list = [
    msg({ id: 'm1', role: 'user', content: '开始做', taskId: 't_gen2', createdAt: '2026-12-03T10:03:00Z' }),
    msg({ id: 'm2', role: 'assistant', content: '已完成 V1 生成。', taskId: 't_gen2', versionId: 'v1', createdAt: '2026-12-03T10:05:00Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'ready',
    list,
    convMessageCount: 0,
    streamTaskId: 't_gen2',
    streamStatus: 'SUCCEEDED',
    task: task({ id: 't_gen2', type: 'generate', status: 'SUCCEEDED', createdAt: '2026-12-03T10:03:00Z', finishedAt: '2026-12-03T10:05:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.mergedTaskId, 't_gen2');
  assert.equal(p.topGenerateTimeline, false);
  assert.equal(p.bottomGenerateTimeline, false);
});

test('9. ready 阶段修改任务停止后继续聊天：停止卡片锚定在原任务位置，不跟随新聊天跳到最底部', () => {
  const list = [
    msg({ id: 'u1', role: 'user', content: '把导航栏改成深蓝', taskId: 't_mod1', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 's1', role: 'system', content: 'Pallas 的回复被用户取消。没有生成新版本。', taskId: 't_mod1', createdAt: '2026-12-03T10:01:00Z' }),
    msg({ id: 'u2', role: 'user', content: '先解释一下现在导航栏结构', createdAt: '2026-12-03T10:02:00Z' }),
    msg({ id: 'a2', role: 'assistant', content: '导航栏在 Header.tsx 中。', createdAt: '2026-12-03T10:02:05Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'ready',
    list,
    convMessageCount: 0,
    streamTaskId: 't_mod1',
    streamStatus: 'CANCELLED',
    task: task({ id: 't_mod1', type: 'modify', status: 'CANCELLED', createdAt: '2026-12-03T10:00:00Z', finishedAt: '2026-12-03T10:01:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.inlineWriteTaskIdx, 1);
  assert.equal(p.showBottomWriteTask, false);
  assert.equal(isDupSystemMessage(list[1], p.activeTaskCardId), true);
});

test('10. ready 阶段修改任务停止 → 聊天 → 恢复续跑后再次停止（retarget 场景）：卡片锚定在最新对话后，绝不瞬移回首条旧消息', () => {
  const list = [
    msg({ id: 'u1', role: 'user', content: '把导航栏改成深蓝', taskId: 't_mod2', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 's1', role: 'system', content: '已停止上一轮修改。', taskId: 't_mod1', createdAt: '2026-12-03T10:01:00Z' }),
    msg({ id: 'u2', role: 'user', content: '先聊聊配色方案', createdAt: '2026-12-03T10:02:00Z' }),
    msg({ id: 'a2', role: 'assistant', content: '建议主色用深海蓝。', createdAt: '2026-12-03T10:02:05Z' }),
    msg({ id: 'u3', role: 'user', content: '好，就按刚才那个继续改吧', createdAt: '2026-12-03T10:03:00Z' }),
    msg({ id: 'a3', role: 'assistant', content: '好的，我继续完成修改。', createdAt: '2026-12-03T10:03:02Z' }),
  ];
  const anchor = resolveWriteTaskAnchorIdx(list, 't_mod2', '2026-12-03T10:03:05Z', '2026-12-03T10:04:00Z');
  assert.equal(anchor, 5);

  const p = computeChatCardPlacement({
    phase: 'ready',
    list,
    convMessageCount: 0,
    streamTaskId: 't_mod2',
    streamStatus: 'CANCELLED',
    task: task({ id: 't_mod2', type: 'modify', status: 'CANCELLED', createdAt: '2026-12-03T10:03:05Z', finishedAt: '2026-12-03T10:04:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.inlineWriteTaskIdx, 5);
  assert.equal(p.showBottomWriteTask, false);
  assert.equal(isDupSystemMessage(list[1], p.activeTaskCardId), false);
});

test('11. ready 阶段自主修改任务（无 taskId 挂载）停止后又产生新对话：按结束时间锚定在正确历史位置', () => {
  const list = [
    msg({ id: 'u1', role: 'user', content: '帮我加个筛选栏', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'a1', role: 'assistant', content: '好的，开始加筛选栏。', createdAt: '2026-12-03T10:00:02Z' }),
    msg({ id: 'u2', role: 'user', content: '先别做了，回答个问题', createdAt: '2026-12-03T10:05:00Z' }),
    msg({ id: 'a2', role: 'assistant', content: '好的，请问什么问题？', createdAt: '2026-12-03T10:05:04Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'ready',
    list,
    convMessageCount: 0,
    streamTaskId: 't_auto1',
    streamStatus: 'CANCELLED',
    task: task({ id: 't_auto1', type: 'modify', status: 'CANCELLED', createdAt: '2026-12-03T10:00:03Z', finishedAt: '2026-12-03T10:01:00Z' }),
    hasTimeline: true,
  });
  assert.equal(p.inlineWriteTaskIdx, 1);
  assert.equal(p.showBottomWriteTask, false);
});

test('12. ready 阶段修改任务正在运行时：永远位于对话最下方', () => {
  const list = [
    msg({ id: 'u1', role: 'user', content: '把导航栏改成深蓝', taskId: 't_mod2', createdAt: '2026-12-03T10:00:00Z' }),
    msg({ id: 'u2', role: 'user', content: '继续刚才的修改', createdAt: '2026-12-03T10:03:00Z' }),
  ];
  const p = computeChatCardPlacement({
    phase: 'ready',
    list,
    convMessageCount: 0,
    streamTaskId: 't_mod2',
    streamStatus: 'RUNNING',
    task: task({ id: 't_mod2', type: 'modify', status: 'RUNNING', createdAt: '2026-12-03T10:03:05Z' }),
    hasTimeline: true,
  });
  assert.equal(p.inlineWriteTaskIdx, -1);
  assert.equal(p.showBottomWriteTask, true);
});
