import type { AppDetail, Message, Task, TaskStatus } from '../api/types';

function isTerminalStatus(s: TaskStatus | null | undefined): boolean {
  return s === 'SUCCEEDED' || s === 'FAILED' || s === 'CANCELLED';
}

export type OrderingTask = Pick<Task, 'id' | 'type' | 'status' | 'createdAt' | 'finishedAt' | 'discarded'>;

export interface ChatCardPlacementInput {
  phase: AppDetail['phase'];
  list: Message[];
  convMessageCount: number;
  streamTaskId: string | null;
  streamStatus: TaskStatus | null;
  task: OrderingTask | null;
  hasTimeline: boolean;
}

export interface ChatCardPlacement {
  mergedTaskId: string | null;
  activeTaskCardId: string | null;
  hasVisibleListMessages: boolean;
  /** 顶部开场区域（位于 list 之前）是否展示阶段卡片：仅当工作台尚无可见消息时 */
  topPhaseCard: boolean;
  /** 计划卡位于 list 之后、流式 asking 之前（有工作台消息时按时间线落到最新讨论之后，避免停后再开时跑回顶部原始位置） */
  bottomPlanCard: boolean;
  /** planning / generating / stopped / failed 阶段的任务卡位于 list 与 asking 之后 */
  bottomPhaseTaskCard: boolean;
  topGenerateTimeline: boolean;
  bottomGenerateTimeline: boolean;
  showTopAssistantIntro: boolean;
  inlineWriteTaskIdx: number;
  showBottomWriteTask: boolean;
  hasNewerChatAfterTask: boolean;
}

const DUP_SYSTEM_PREFIXES = [
  'Pallas 的回复被用户取消',
  '织页的回复被用户取消',
  '修改失败：',
  '生成失败：',
  '模板复刻已停止',
  '模板复刻失败：',
] as const;

/** 当某任务的交互式 TaskCard 正在渲染时，隐藏同 taskId 的重复系统停止/失败条，避免双卡片重叠；历史更早任务的记录照常保留。 */
export function isDupSystemMessage(m: Pick<Message, 'role' | 'taskId' | 'content'>, activeTaskCardId: string | null): boolean {
  if (!activeTaskCardId) return false;
  if (m.role !== 'system' || m.taskId !== activeTaskCardId) return false;
  return DUP_SYSTEM_PREFIXES.some((prefix) => m.content.startsWith(prefix));
}

function parseMs(iso?: string | null): number {
  if (!iso) return Number.NaN;
  const ts = Date.parse(iso);
  return Number.isFinite(ts) ? ts : Number.NaN;
}

/**
 * 计算已结束（停止/失败）的 modify 任务在消息时间线中的锚点索引。
 * 关键防护：
 * 1. 若任务是 resume 续跑的，后端会 retarget 旧用户消息的 taskId 为新任务 id，导致 directIdx 指向很久以前的旧消息；
 *    只要 directIdx 之后存在创建时间不晚于本次任务创建时间（+1.5s 容差）的消息，说明中间发生过新对话，绝不能把卡片瞬移回旧位置，
 *    而是顺延到不晚于本次任务结束时间的最后一条消息之后。
 * 2. 若本次任务由自主对话（handoff）触发，消息上未挂 taskId 且之后又有新对话，则按任务结束时间锚定在正确的时间线位置。
 */
export function resolveWriteTaskAnchorIdx(
  list: Message[],
  taskId: string,
  taskCreatedAt?: string | null,
  taskFinishedAt?: string | null,
): number {
  let directIdx = -1;
  for (let i = 0; i < list.length; i++) {
    if (list[i].taskId === taskId) directIdx = i;
  }
  const createdMs = parseMs(taskCreatedAt);
  const endMs = parseMs(taskFinishedAt || taskCreatedAt);
  const skewMs = 1500;

  if (directIdx >= 0) {
    if (Number.isFinite(createdMs)) {
      let hasIntermediateBeforeTask = false;
      for (let i = directIdx + 1; i < list.length; i++) {
        const msgMs = parseMs(list[i].createdAt);
        if (Number.isFinite(msgMs) && msgMs <= createdMs + skewMs) {
          hasIntermediateBeforeTask = true;
          break;
        }
      }
      if (hasIntermediateBeforeTask) {
        const cutoff = Number.isFinite(endMs) ? endMs + skewMs : createdMs + skewMs;
        let chronologicalIdx = directIdx;
        for (let i = directIdx + 1; i < list.length; i++) {
          const msgMs = parseMs(list[i].createdAt);
          if (Number.isFinite(msgMs) && msgMs <= cutoff) chronologicalIdx = i;
        }
        return chronologicalIdx;
      }
    }
    return directIdx;
  }

  // 无 taskId 直接命中时（例如 handoff modify 且系统消息尚未到达或已清理）：若之后已有新对话，按时间线落位到任务结束前的最后一条消息
  if (Number.isFinite(endMs)) {
    let chronologicalIdx = -1;
    let hasAfter = false;
    for (let i = 0; i < list.length; i++) {
      const msgMs = parseMs(list[i].createdAt);
      if (!Number.isFinite(msgMs)) continue;
      if (msgMs <= endMs + skewMs) chronologicalIdx = i;
      else if (list[i].role === 'user' || list[i].role === 'assistant') hasAfter = true;
    }
    if (hasAfter && chronologicalIdx >= 0) return chronologicalIdx;
  }
  return -1;
}

export function computeChatCardPlacement(input: ChatCardPlacementInput): ChatCardPlacement {
  const { phase, list, convMessageCount, streamTaskId, streamStatus, task, hasTimeline } = input;
  const effectiveStatus = streamStatus ?? task?.status ?? null;
  const streamTerminal = isTerminalStatus(effectiveStatus);
  const streamSucceeded = effectiveStatus === 'SUCCEEDED';
  const streamDiscarded = Boolean(task?.discarded);

  const mergedTaskId =
    streamSucceeded && streamTaskId && list.some((m) => m.role === 'assistant' && m.taskId === streamTaskId)
      ? streamTaskId
      : null;

  const isPhaseTask = phase === 'planning' || phase === 'generating' || phase === 'stopped' || phase === 'failed';

  const rawShowWriteTask =
    phase === 'ready' &&
    Boolean(streamTaskId) &&
    Boolean(task || streamStatus) &&
    (task?.type ?? 'modify') !== 'plan' &&
    task?.type !== 'generate' &&
    !mergedTaskId &&
    !streamDiscarded;

  const taskTime = task?.finishedAt || task?.createdAt || '';
  const hasNewerChatAfterTask =
    streamTerminal &&
    Boolean(taskTime) &&
    list.some((m) => (m.role === 'user' || m.role === 'assistant') && m.taskId !== streamTaskId && m.createdAt > taskTime);

  const inlineWriteTaskIdx =
    rawShowWriteTask && streamTerminal && streamTaskId
      ? resolveWriteTaskAnchorIdx(list, streamTaskId, task?.createdAt, task?.finishedAt)
      : -1;

  const showBottomWriteTask = rawShowWriteTask && inlineWriteTaskIdx < 0 && !(streamTerminal && hasNewerChatAfterTask);

  const activeTaskCardId =
    inlineWriteTaskIdx >= 0
      ? streamTaskId
      : showBottomWriteTask && streamTerminal
        ? streamTaskId
        : (phase === 'stopped' || phase === 'failed') && streamTaskId
          ? streamTaskId
          : null;

  const hasVisibleListMessages = list.some((m) => !isDupSystemMessage(m, activeTaskCardId));

  const topPhaseCard = phase !== 'ready' && !hasVisibleListMessages;
  const bottomPlanCard = phase === 'plan' && hasVisibleListMessages;
  const bottomPhaseTaskCard = isPhaseTask && hasVisibleListMessages;

  // 首次生成成功时若回复里已合并 Timeline（mergedTaskId），绝不再在顶部或底部重复渲染第二份 Timeline
  const hasUnmergedGenerateTimeline =
    phase === 'ready' && (!task || task.type === 'generate') && hasTimeline && !mergedTaskId;
  const topGenerateTimeline = hasUnmergedGenerateTimeline && !hasVisibleListMessages;
  const bottomGenerateTimeline = hasUnmergedGenerateTimeline && hasVisibleListMessages;

  const showTopAssistantIntro = convMessageCount === 0 || topPhaseCard || topGenerateTimeline;

  return {
    mergedTaskId,
    activeTaskCardId,
    hasVisibleListMessages,
    topPhaseCard,
    bottomPlanCard,
    bottomPhaseTaskCard,
    topGenerateTimeline,
    bottomGenerateTimeline,
    showTopAssistantIntro,
    inlineWriteTaskIdx,
    showBottomWriteTask,
    hasNewerChatAfterTask,
  };
}
