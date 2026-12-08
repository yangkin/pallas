/**
 * 应用内 AI 助手纯状态辅助函数（无 DOM 依赖，便于单元测试与 UI 复用）：
 * - 历史上下文隔离：过滤掉报错或未完成的半截回复（及紧邻其前的失败提问），防止污染后续轮次；
 * - 原地重试：保留原始提问，原地重置对应 assistant 气泡，绝不产生重复提问或重复回答；
 * - 终态判定：统一处理手动停止、流式报错、服务端 incomplete 标记、未闭合/畸形块与空正文兜底。
 */
import type { AssistantPart } from './protocol';
import type { DoneMeta, ProvenancePayload } from './sseClient';

export interface StoredStep {
  label: string;
  detail: string;
  ok?: boolean;
}

export interface VerifiedMetricGroup {
  key: string;
  value: number;
}

export interface VerifiedMetric {
  label: string;
  value: number | null;
  unit?: string;
  aggregationOp?: string;
  weighted?: boolean;
  totalOmitted?: boolean;
  aggregationNote?: string;
  matchedRows: number;
  grandTotal?: number;
  totalRows?: number;
  sourceTotalRows?: number;
  returnedRows?: number;
  groupCount?: number;
  returnedGroupCount?: number;
  truncated?: boolean;
  groupTruncated?: boolean;
  partial?: boolean;
  coverageNote?: string;
  countMode?: 'row_count' | 'non_blank_field_count' | string;
  nonBlankField?: string;
  nonBlankCount?: number;
  groupBy?: string[];
  groups?: VerifiedMetricGroup[];
  groupSum?: number;
  groupSumMatchesTotal?: boolean;
  filterSummary?: string;
  dateScope?: string;
  sourceTool?: string;
  table?: string;
}

export interface StoredMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  steps?: StoredStep[];
  verifiedMetrics?: VerifiedMetric[];
  provenance?: ProvenancePayload;
  error?: string;
  incomplete?: boolean;
  incompleteReason?: string;
  completedSteps?: string[];
  failedSteps?: string[];
  uncompletedStep?: string;
  retryPrompt?: string;
}

function parseVerifiedMetric(raw: unknown): VerifiedMetric | null {
  if (!raw || typeof raw !== 'object') return null;
  const o = raw as Record<string, unknown>;
  const hasRawVal = o.value !== null && o.value !== undefined && o.value !== '';
  const val = hasRawVal ? (typeof o.value === 'number' ? o.value : Number(o.value)) : null;
  const matchedRows = typeof o.matchedRows === 'number' ? o.matchedRows : Number(o.matchedRows);
  if (!Number.isFinite(matchedRows)) return null;
  if (val !== null && !Number.isFinite(val)) return null;
  if (val === null && o.totalOmitted !== true && typeof o.aggregationOp !== 'string') return null;
  const groups: VerifiedMetricGroup[] | undefined = Array.isArray(o.groups)
    ? o.groups
        .filter((g): g is Record<string, unknown> => Boolean(g && typeof g === 'object'))
        .map((g) => ({
          key: String(g.key ?? ''),
          value: typeof g.value === 'number' ? g.value : Number(g.value ?? 0),
        }))
        .filter((g) => Number.isFinite(g.value))
    : undefined;
  const groupBy = Array.isArray(o.groupBy) ? o.groupBy.map((x) => String(x ?? '').trim()).filter(Boolean) : undefined;
  return {
    label: String(o.label ?? '匹配记录数').trim() || '匹配记录数',
    value: val,
    ...(typeof o.unit === 'string' ? { unit: o.unit } : {}),
    ...(typeof o.aggregationOp === 'string' && o.aggregationOp ? { aggregationOp: o.aggregationOp } : {}),
    ...(typeof o.weighted === 'boolean' ? { weighted: o.weighted } : {}),
    ...(typeof o.totalOmitted === 'boolean' ? { totalOmitted: o.totalOmitted } : {}),
    ...(typeof o.aggregationNote === 'string' && o.aggregationNote ? { aggregationNote: o.aggregationNote } : {}),
    matchedRows,
    ...(typeof o.grandTotal === 'number' ? { grandTotal: o.grandTotal } : {}),
    ...(typeof o.totalRows === 'number' ? { totalRows: o.totalRows } : {}),
    ...(typeof o.sourceTotalRows === 'number' ? { sourceTotalRows: o.sourceTotalRows } : {}),
    ...(typeof o.returnedRows === 'number' ? { returnedRows: o.returnedRows } : {}),
    ...(typeof o.groupCount === 'number' ? { groupCount: o.groupCount } : {}),
    ...(typeof o.returnedGroupCount === 'number' ? { returnedGroupCount: o.returnedGroupCount } : {}),
    ...(typeof o.truncated === 'boolean' ? { truncated: o.truncated } : {}),
    ...(typeof o.groupTruncated === 'boolean' ? { groupTruncated: o.groupTruncated } : {}),
    ...(typeof o.partial === 'boolean' ? { partial: o.partial } : {}),
    ...(typeof o.coverageNote === 'string' && o.coverageNote ? { coverageNote: o.coverageNote } : {}),
    ...(typeof o.countMode === 'string' && o.countMode ? { countMode: o.countMode } : {}),
    ...(typeof o.nonBlankField === 'string' && o.nonBlankField ? { nonBlankField: o.nonBlankField } : {}),
    ...(typeof o.nonBlankCount === 'number' ? { nonBlankCount: o.nonBlankCount } : {}),
    ...(groupBy && groupBy.length ? { groupBy } : {}),
    ...(groups && groups.length ? { groups } : {}),
    ...(typeof o.groupSum === 'number' ? { groupSum: o.groupSum } : {}),
    ...(typeof o.groupSumMatchesTotal === 'boolean' ? { groupSumMatchesTotal: o.groupSumMatchesTotal } : {}),
    ...(typeof o.filterSummary === 'string' && o.filterSummary ? { filterSummary: o.filterSummary } : {}),
    ...(typeof o.dateScope === 'string' && o.dateScope ? { dateScope: o.dateScope } : {}),
    ...(typeof o.sourceTool === 'string' && o.sourceTool ? { sourceTool: o.sourceTool } : {}),
    ...(typeof o.table === 'string' && o.table ? { table: o.table } : {}),
  };
}

function parseVerifiedMetricsList(raw: unknown): VerifiedMetric[] {
  if (!Array.isArray(raw)) return [];
  const out: VerifiedMetric[] = [];
  for (const item of raw) {
    const parsed = parseVerifiedMetric(item);
    if (parsed) out.push(parsed);
  }
  return out;
}

/** 记录单条系统核验指标（去重保留顺序，支持本地历史持久化）。 */
export function recordVerifiedMetric(m: StoredMessage, rawMetric: unknown): void {
  const metric = parseVerifiedMetric(rawMetric);
  if (!metric) return;
  const cur = m.verifiedMetrics ?? [];
  const makeSig = (x: VerifiedMetric) =>
    JSON.stringify([
      x.sourceTool,
      x.table,
      x.aggregationOp,
      x.label,
      x.value,
      x.matchedRows,
      x.sourceTotalRows,
      x.returnedRows,
      x.partial,
      x.filterSummary,
      x.groups,
    ]);
  const sig = makeSig(metric);
  const exists = cur.some((x) => makeSig(x) === sig);
  if (!exists) {
    m.verifiedMetrics = [...cur, metric];
  }
}

/** 应用 provenance 事件，同时同步服务端附带的 verifiedMetrics 与 step ok 状态（兼容未透传 step.ok 的 SSE 客户端）。 */
export function applyProvenanceExtras(m: StoredMessage, prov: ProvenancePayload): void {
  m.provenance = prov;
  const raw = prov as unknown as Record<string, unknown>;
  const vms = parseVerifiedMetricsList(raw?.verifiedMetrics);
  if (vms.length > 0) {
    for (const vm of vms) recordVerifiedMetric(m, vm);
  }
  if (Array.isArray(raw?.steps) && raw.steps.length > 0) {
    const serverSteps: StoredStep[] = raw.steps
      .filter((s): s is Record<string, unknown> => Boolean(s && typeof s === 'object'))
      .map((s) => ({
        label: String(s.label ?? ''),
        detail: String(s.detail ?? ''),
        ...(typeof s.ok === 'boolean' ? { ok: s.ok } : {}),
      }));
    if (serverSteps.length > 0) {
      if (!m.steps || m.steps.length !== serverSteps.length) {
        m.steps = serverSteps;
      } else {
        m.steps = m.steps.map((cur, i) => ({
          ...cur,
          ...(typeof serverSteps[i]?.ok === 'boolean' ? { ok: serverSteps[i].ok } : {}),
        }));
      }
    }
  }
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
  delete target.verifiedMetrics;
  delete target.provenance;
  delete target.error;
  delete target.incomplete;
  delete target.incompleteReason;
  delete target.completedSteps;
  delete target.failedSteps;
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
  // 若 verified_metric / provenance SSE 帧丢失，仅收到 done 帧时从 done.verifiedMetrics 回填并持久化
  const doneMetrics = parseVerifiedMetricsList(input.doneMeta?.verifiedMetrics);
  for (const vm of doneMetrics) recordVerifiedMetric(m, vm);

  // 若服务端下发了单一权威纠偏正文 canonicalContent，直接覆盖气泡正文（确保展示、持久化与下轮 history 均无矛盾旧数字）
  let canonicalReplaced = false;
  if (
    !input.aborted &&
    !input.errMessage &&
    typeof input.doneMeta?.canonicalContent === 'string' &&
    input.doneMeta.canonicalContent.trim().length > 0
  ) {
    if (m.content !== input.doneMeta.canonicalContent) {
      m.content = input.doneMeta.canonicalContent;
      canonicalReplaced = true;
    }
  }

  const fmtStep = (s: StoredStep) => (s.detail ? `${s.label}（${s.detail}）` : s.label);
  const steps = m.steps ?? [];
  const okStepDisplays = steps.filter((s) => s.ok !== false).map(fmtStep);
  const failedStepDisplays = steps.filter((s) => s.ok === false).map(fmtStep);
  const hasSteps = steps.length > 0;
  const hasOkSteps = okStepDisplays.length > 0;
  if (failedStepDisplays.length > 0) {
    m.failedSteps = failedStepDisplays;
  }
  const hasIncompleteBlock =
    canonicalReplaced && !m.content.includes(':::') ? false : input.parts.some((p) => p.kind === 'incomplete_block');
  const hasBody =
    canonicalReplaced && !m.content.includes(':::') ? m.content.trim().length > 0 : hasRenderableBody(input.parts);

  if (input.aborted) {
    m.incomplete = true;
    m.incompleteReason = m.content.trim()
      ? '已手动停止，当前内容仅生成了一部分（未完成）。'
      : '已手动停止，尚未生成最终正文。';
    if (hasOkSteps) m.completedSteps = okStepDisplays;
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
    const cs = input.errMeta?.completedSteps?.length ? input.errMeta.completedSteps : (hasOkSteps ? okStepDisplays : undefined);
    if (cs && cs.length) m.completedSteps = cs;
    if (input.errMeta?.uncompletedStep) m.uncompletedStep = input.errMeta.uncompletedStep;
    return;
  }

  if (input.doneMeta?.incomplete) {
    m.incomplete = true;
    m.incompleteReason = input.doneMeta.message || '响应未完整结束，当前内容未完成，请重试。';
    const cs = input.doneMeta.completedSteps?.length ? input.doneMeta.completedSteps : (hasOkSteps ? okStepDisplays : undefined);
    if (cs && cs.length) m.completedSteps = cs;
    if (input.doneMeta.uncompletedStep) m.uncompletedStep = input.doneMeta.uncompletedStep;
    return;
  }

  if (hasIncompleteBlock) {
    m.incomplete = true;
    m.incompleteReason = '部分报告或组件结构未闭合或格式异常，当前内容未完成，请点击「重试」。';
    if (hasOkSteps) m.completedSteps = okStepDisplays;
    m.uncompletedStep = '生成完整可解析的报告/组件';
    return;
  }

  if (!hasBody) {
    m.incomplete = true;
    m.incompleteReason = hasSteps
      ? '已完成数据查询，但未收到可显示的最终正文，请点击「重试」。'
      : '本次未收到可显示的正文内容，请点击「重试」。';
    if (hasOkSteps) m.completedSteps = okStepDisplays;
    m.uncompletedStep = hasSteps ? '基于已获取的数据生成最终结论' : '生成回复正文';
    return;
  }

  if (input.doneMeta?.expectedVerifiedMetric === true && (!m.verifiedMetrics || m.verifiedMetrics.length === 0)) {
    m.incomplete = true;
    m.incompleteReason = 'VERIFIED_METRIC_MISSING';
    if (hasOkSteps) m.completedSteps = okStepDisplays;
    m.uncompletedStep = '接收系统核验指标';
  }
}
