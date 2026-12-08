/**
 * 应用内 AI 助手纯状态辅助函数（无 DOM 依赖，便于单元测试与 UI 复用）：
 * - 历史上下文隔离：过滤掉报错或未完成的半截回复（及紧邻其前的失败提问），防止污染后续轮次；
 * - 原地重试：保留原始提问，原地重置对应 assistant 气泡，绝不产生重复提问或重复回答；
 * - 终态判定：统一处理手动停止、流式报错、服务端 incomplete 标记、未闭合/畸形块与空正文兜底。
 */
import type { AssistantPart, ChartSpec, KpiItem, ReportSpec } from './protocol';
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
  rawRowCount?: number;
  totalRows?: number;
  sourceTotalRows?: number;
  returnedRows?: number;
  hasMore?: boolean;
  sourceTotalUnknown?: boolean;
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
    ...(typeof o.rawRowCount === 'number' ? { rawRowCount: o.rawRowCount } : {}),
    ...(typeof o.totalRows === 'number' ? { totalRows: o.totalRows } : {}),
    ...(typeof o.sourceTotalRows === 'number' ? { sourceTotalRows: o.sourceTotalRows } : {}),
    ...(typeof o.returnedRows === 'number' ? { returnedRows: o.returnedRows } : {}),
    ...(typeof o.hasMore === 'boolean' ? { hasMore: o.hasMore } : {}),
    ...(typeof o.sourceTotalUnknown === 'boolean' ? { sourceTotalUnknown: o.sourceTotalUnknown } : {}),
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
      x.rawRowCount,
      x.sourceTotalRows,
      x.returnedRows,
      x.hasMore,
      x.sourceTotalUnknown,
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

export function isVerifiedMetricPartial(vm: VerifiedMetric): boolean {
  const srcTotal = typeof vm.sourceTotalRows === 'number' ? vm.sourceTotalRows : vm.totalRows;
  const returned = typeof vm.returnedRows === 'number' ? vm.returnedRows : undefined;
  const groupCount =
    typeof vm.groupCount === 'number' && vm.groupCount > 0 ? vm.groupCount : vm.groups?.length ?? 0;
  const isRowTrunc =
    vm.truncated === true || (typeof srcTotal === 'number' && typeof returned === 'number' && returned < srcTotal);
  const isGroupTrunc =
    vm.groupTruncated === true ||
    (groupCount > 0 && typeof vm.returnedGroupCount === 'number' && vm.returnedGroupCount < groupCount);
  return Boolean(vm.partial === true || isRowTrunc || isGroupTrunc || vm.hasMore === true || vm.sourceTotalUnknown === true);
}

export function formatVerifiedMetricCoverageNote(vm: VerifiedMetric): string | undefined {
  if (!isVerifiedMetricPartial(vm)) return undefined;
  if (vm.coverageNote?.trim()) return vm.coverageNote.trim();
  const srcTotal = typeof vm.sourceTotalRows === 'number' ? vm.sourceTotalRows : vm.totalRows;
  const returned = typeof vm.returnedRows === 'number' ? vm.returnedRows : vm.rawRowCount;
  const groupCount =
    typeof vm.groupCount === 'number' && vm.groupCount > 0 ? vm.groupCount : vm.groups?.length ?? 0;
  const isGroupTrunc =
    vm.groupTruncated === true ||
    (groupCount > 0 && typeof vm.returnedGroupCount === 'number' && vm.returnedGroupCount < groupCount);
  if (vm.sourceTotalUnknown === true || (vm.hasMore === true && typeof srcTotal !== 'number')) {
    const base =
      typeof returned === 'number'
        ? `仅获取当前分页 ${returned} 行（上游返回 has_more=true 且未提供总条数）`
        : '仅获取当前分页数据（上游返回 has_more=true 且未提供总条数）';
    return isGroupTrunc && typeof vm.returnedGroupCount === 'number' && groupCount > 0
      ? `${base}，且分组仅返回前 ${vm.returnedGroupCount} / 共 ${groupCount} 组，以下统计仅为部分数据，不可当成全量结论`
      : `${base}，以下统计仅为部分数据，不可当成全量结论`;
  }
  if (typeof returned === 'number' && typeof srcTotal === 'number' && returned < srcTotal) {
    const base = `仅获取 ${returned} / 共 ${srcTotal} 行`;
    return isGroupTrunc && typeof vm.returnedGroupCount === 'number' && groupCount > 0
      ? `${base}，且分组仅返回前 ${vm.returnedGroupCount} / 共 ${groupCount} 组，以下统计仅覆盖已返回的部分数据，不可当成全量结论`
      : `${base}，以下统计仅覆盖已返回的部分数据，不可当成全量结论`;
  }
  if (isGroupTrunc && typeof vm.returnedGroupCount === 'number' && groupCount > 0) {
    return `分组仅返回前 ${vm.returnedGroupCount} / 共 ${groupCount} 组，以下统计仅为部分分组数据`;
  }
  return '以下统计仅覆盖部分数据，不可当成全量结论';
}

export function extractMessageCoverageNote(
  m: Pick<StoredMessage, 'verifiedMetrics' | 'provenance'>,
): string | undefined {
  const notes: string[] = [];
  for (const vm of m.verifiedMetrics ?? []) {
    const n = formatVerifiedMetricCoverageNote(vm);
    if (n && !notes.includes(n)) notes.push(n);
  }
  if (notes.length > 0) return notes.join('；');
  for (const s of m.provenance?.sources ?? []) {
    const isPartial =
      s.partial === true ||
      (typeof s.returnedRows === 'number' && typeof s.totalRows === 'number' && s.returnedRows < s.totalRows);
    if (isPartial) {
      if (typeof s.returnedRows === 'number' && typeof s.totalRows === 'number') {
        notes.push(`${s.name} 仅获取 ${s.returnedRows} / 共 ${s.totalRows} 行（部分数据）`);
      } else {
        notes.push(`${s.name} 仅覆盖部分数据`);
      }
    }
  }
  return notes.length > 0 ? notes.join('；') : undefined;
}

export function buildVerifiedKpiItems(verifiedMetrics?: VerifiedMetric[]): KpiItem[] {
  if (!verifiedMetrics?.length) return [];
  const items: KpiItem[] = [];
  for (const vm of verifiedMetrics) {
    if (vm.value === null || vm.value === undefined) continue;
    const valStr = Number.isInteger(vm.value) ? vm.value.toLocaleString('en-US') : String(vm.value);
    const partial = isVerifiedMetricPartial(vm);
    const noteParts = [
      vm.dateScope ? `时间：${vm.dateScope}` : '',
      vm.table ? `来源：${vm.table}` : '',
      partial ? '⚠ 部分数据' : '系统核验',
    ].filter(Boolean);
    items.push({
      label: vm.label,
      value: valStr,
      ...(vm.unit ? { unit: vm.unit } : {}),
      note: noteParts.join(' · '),
    });
  }
  return items;
}

export function buildVerifiedCoverageLines(verifiedMetrics?: VerifiedMetric[]): string[] {
  if (!verifiedMetrics?.length) return [];
  const lines: string[] = [];
  for (const vm of verifiedMetrics) {
    const rawRows =
      typeof vm.rawRowCount === 'number'
        ? vm.rawRowCount
        : typeof vm.returnedRows === 'number'
          ? vm.returnedRows
          : vm.matchedRows;
    const srcTotal = typeof vm.sourceTotalRows === 'number' ? vm.sourceTotalRows : vm.totalRows;
    const groupCount =
      typeof vm.groupCount === 'number' && vm.groupCount > 0 ? vm.groupCount : vm.groups?.length ?? 0;
    const isGroupTrunc =
      vm.groupTruncated === true ||
      (groupCount > 0 && typeof vm.returnedGroupCount === 'number' && vm.returnedGroupCount < groupCount);
    const partial = isVerifiedMetricPartial(vm);
    const totalPart =
      vm.sourceTotalUnknown === true
        ? '源表总条数未知（has_more=true）'
        : typeof srcTotal === 'number'
          ? `源表共 ${srcTotal} 行`
          : '';
    const bits: string[] = [];
    if (vm.table) bits.push(`数据来源：${vm.table}`);
    if (vm.dateScope) bits.push(`时间范围：${vm.dateScope}`);
    if (vm.filterSummary) bits.push(`筛选口径：${vm.filterSummary}`);
    bits.push(`原始记录行数：${rawRows} 行（命中 ${vm.matchedRows} 行${totalPart ? ` / ${totalPart}` : ''}）`);
    if (groupCount > 0) {
      bits.push(
        isGroupTrunc && typeof vm.returnedGroupCount === 'number'
          ? `分组数：返回前 ${vm.returnedGroupCount} / 共 ${groupCount} 组`
          : `分组数：${groupCount} 组`,
      );
    }
    lines.push(`- **${vm.label}**：${bits.join('；')}`);
    if (partial) {
      const warn = formatVerifiedMetricCoverageNote(vm) ?? '以下统计仅覆盖部分数据，不可当成全量结论';
      lines.push(`> **⚠ 部分数据 / 截断提示**：${warn}`);
    }
  }
  return lines;
}

/** 纯函数：将单条消息与系统核验指标组装成统一 ReportSpec（供 reportExport.ts 与 Node 单测共享）。 */
export function composeMessageReportSpec(
  parts: AssistantPart[],
  fallbackTitle: string,
  verifiedMetrics?: VerifiedMetric[],
): ReportSpec {
  const verifiedKpis = buildVerifiedKpiItems(verifiedMetrics);
  const kpis: KpiItem[] = [...verifiedKpis];
  const seenKpiKey = new Set(verifiedKpis.map((k) => `${k.label}:${k.value}`));
  const charts: ChartSpec[] = [];
  const mdChunks: string[] = [];
  for (const p of parts) {
    if (p.kind === 'markdown' && p.text.trim()) {
      mdChunks.push(p.text.trim());
    } else if (p.kind === 'kpi') {
      for (const item of p.items) {
        const sig = `${item.label}:${item.value}`;
        if (!seenKpiKey.has(sig)) {
          seenKpiKey.add(sig);
          kpis.push(item);
        }
      }
    } else if (p.kind === 'chart') {
      charts.push(p.spec);
    } else if (p.kind === 'callout') {
      const heading = p.spec.title ? `**${p.spec.title}**：` : '';
      mdChunks.push(`> ${heading}${p.spec.body}`);
    } else if (p.kind === 'table') {
      const head = p.spec.columns.map((c) => c.label).join(' | ');
      const sep = p.spec.columns.map(() => '---').join(' | ');
      const body = p.spec.rows
        .map((r) => p.spec.columns.map((c) => String(r[c.key] ?? '').replace(/\|/g, '\\|')).join(' | '))
        .join('\n');
      mdChunks.push(
        `${p.spec.title ? `### ${p.spec.title}\n\n` : ''}| ${head} |\n| ${sep} |\n${body ? body.split('\n').map((l) => `| ${l} |`).join('\n') : ''}`,
      );
    }
  }
  const coverageLines = buildVerifiedCoverageLines(verifiedMetrics);
  if (coverageLines.length > 0) {
    mdChunks.push(`## 数据覆盖范围说明\n\n${coverageLines.join('\n')}`);
  }
  const now = new Date();
  const dateStr = `${now.getFullYear()}-${String(now.getMonth() + 1).padStart(2, '0')}-${String(now.getDate()).padStart(2, '0')}`;
  return {
    title: fallbackTitle || 'Pallas AI 分析摘要',
    subtitle: `由 Pallas 应用 AI 助手生成 · ${dateStr}`,
    kpis,
    charts,
    markdown: mdChunks.join('\n\n'),
  };
}

/** 纯函数：在带 BOM 的安全 CSV 顶部附加数据覆盖范围/部分数据说明行（中和公式注入）。 */
export function appendCsvCoverageHeader(baseCsv: string, coverageNote?: string): string {
  const note = coverageNote?.trim();
  if (!note) return baseCsv;
  let cell = `数据覆盖说明（部分数据提示）：${note}`.replace(/\r?\n/g, ' ');
  if ('=+-@'.includes(cell[0])) cell = `'${cell}`;
  const escaped = /[",]/.test(cell) ? `"${cell.replace(/"/g, '""')}"` : cell;
  const body = baseCsv.startsWith('\uFEFF') ? baseCsv.slice(1) : baseCsv;
  return '\uFEFF' + escaped + '\r\n' + body;
}
