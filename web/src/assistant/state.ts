/**
 * 应用内 AI 助手纯状态辅助函数（无 DOM 依赖，便于单元测试与 UI 复用）：
 * - 历史上下文隔离：过滤掉报错或未完成的半截回复（及紧邻其前的失败提问），防止污染后续轮次；
 * - 原地重试：保留原始提问，原地重置对应 assistant 气泡，绝不产生重复提问或重复回答；
 * - 终态判定：统一处理手动停止、流式报错、服务端 incomplete 标记、未闭合/畸形块与空正文兜底。
 */
import type { AssistantPart } from './protocol';
import type { DoneMeta, ProvenancePayload } from './sseClient';

export interface StoredMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  steps?: { label: string; detail: string }[];
  provenance?: ProvenancePayload;
  error?: string;
  incomplete?: boolean;
  incompleteReason?: string;
  completedSteps?: string[];
  uncompletedStep?: string;
  retryPrompt?: string;
}

export interface RetryPlan {
  prompt: string;
  assistantMsg: StoredMessage;
  history: { role: 'user' | 'assistant'; content: string }[];
}

export function isIncompleteOrError(m: StoredMessage): boolean {
  return Boolean(m.error || m.incomplete);
}

export function canExportMessage(m: StoredMessage, isLive: boolean): boolean {
  return !isLive && !m.error && !m.incomplete;
}

export function hasRenderableBody(parts: AssistantPart[]): boolean {
  return parts.some((p) => p.kind !== 'next');
}

/** 构造发往后端的多轮 history：排除报错/未完成回复及其紧邻的失败提问，避免半份报告污染上下文。 */
export function buildChatHistory(
  messages: StoredMessage[],
  limit = 16,
): { role: 'user' | 'assistant'; content: string }[] {
  const clean: { role: 'user' | 'assistant'; content: string }[] = [];
  for (let i = 0; i < messages.length; i++) {
    const m = messages[i];
    if (m.role === 'user') {
      const next = messages[i + 1];
      if (next && next.role === 'assistant' && isIncompleteOrError(next)) {
        continue;
      }
      if (m.content.trim()) {
        clean.push({ role: 'user', content: m.content });
      }
    } else if (!isIncompleteOrError(m) && m.content.trim()) {
      clean.push({ role: 'assistant', content: m.content });
    }
  }
  return clean.slice(-Math.max(0, limit));
}

/**
 * 为指定 assistant 气泡准备原地重试：
 * - 优先读取持久化的 retryPrompt，其次回退到紧邻的上一条 user 气泡；
 * - 保留唯一的 user 气泡与当前 assistant 气泡（原地清空内容与错误/未完成状态），绝不新增重复消息；
 * - history 仅包含本次提问之前的已完成轮次。
 */
export function prepareRetryInPlace(messages: StoredMessage[], assistantMsgId: string, historyLimit = 16): RetryPlan | null {
  const idx = messages.findIndex((m) => m.id === assistantMsgId && m.role === 'assistant');
  if (idx < 0) return null;
  const target = messages[idx];
  const hasPrevUser = idx > 0 && messages[idx - 1].role === 'user';
  const prompt = (target.retryPrompt || (hasPrevUser ? messages[idx - 1].content : '') || '').trim();
  if (!prompt) return null;

  const historyEnd = hasPrevUser ? idx - 1 : idx;
  const history = buildChatHistory(messages.slice(0, historyEnd), historyLimit);

  target.content = '';
  target.steps = [];
  delete target.provenance;
  delete target.error;
  delete target.incomplete;
  delete target.incompleteReason;
  delete target.completedSteps;
  delete target.uncompletedStep;
  target.retryPrompt = prompt;

  return { prompt, assistantMsg: target, history };
}

export interface FinalizeInput {
  aborted: boolean;
  errMessage?: string;
  errMeta?: { incomplete?: boolean; completedSteps?: string[]; uncompletedStep?: string };
  doneMeta?: DoneMeta;
  parts: AssistantPart[];
}

/** 统一收敛单次流式请求的终态，保证绝不把半截内容当成功，也绝不留下静默空白气泡。 */
export function finalizeAssistantMessage(m: StoredMessage, input: FinalizeInput): void {
  const stepDisplays = (m.steps ?? []).map((s) => (s.detail ? `${s.label}（${s.detail}）` : s.label));
  const hasSteps = stepDisplays.length > 0;
  const hasIncompleteBlock = input.parts.some((p) => p.kind === 'incomplete_block');
  const hasBody = hasRenderableBody(input.parts);

  if (input.aborted) {
    m.incomplete = true;
    m.incompleteReason = m.content.trim()
      ? '已手动停止，当前内容仅生成了一部分（未完成）。'
      : '已手动停止，尚未生成最终正文。';
    if (hasSteps) m.completedSteps = stepDisplays;
    m.uncompletedStep = m.content.trim() ? '生成剩余回复正文' : '生成最终回复正文';
    return;
  }

  if (input.errMessage) {
    m.error = input.errMessage;
    const isPartialOrSteps = m.content.trim().length > 0 || hasSteps || Boolean(input.errMeta?.incomplete);
    if (isPartialOrSteps) {
      m.incomplete = true;
      m.incompleteReason = input.errMessage;
    }
    const cs = input.errMeta?.completedSteps?.length ? input.errMeta.completedSteps : (hasSteps ? stepDisplays : undefined);
    if (cs && cs.length) m.completedSteps = cs;
    if (input.errMeta?.uncompletedStep) m.uncompletedStep = input.errMeta.uncompletedStep;
    return;
  }

  if (input.doneMeta?.incomplete) {
    m.incomplete = true;
    m.incompleteReason = input.doneMeta.message || '响应未完整结束，当前内容未完成，请重试。';
    const cs = input.doneMeta.completedSteps?.length ? input.doneMeta.completedSteps : (hasSteps ? stepDisplays : undefined);
    if (cs && cs.length) m.completedSteps = cs;
    if (input.doneMeta.uncompletedStep) m.uncompletedStep = input.doneMeta.uncompletedStep;
    return;
  }

  if (hasIncompleteBlock) {
    m.incomplete = true;
    m.incompleteReason = '部分报告或组件结构未闭合或格式异常，当前内容未完成，请点击「重试」。';
    if (hasSteps) m.completedSteps = stepDisplays;
    m.uncompletedStep = '生成完整可解析的报告/组件';
    return;
  }

  if (!hasBody) {
    m.incomplete = true;
    m.incompleteReason = hasSteps
      ? '已完成数据查询，但未收到可显示的最终正文，请点击「重试」。'
      : '本次未收到可显示的正文内容，请点击「重试」。';
    if (hasSteps) m.completedSteps = stepDisplays;
    m.uncompletedStep = hasSteps ? '基于已获取的数据生成最终结论' : '生成回复正文';
  }
}
