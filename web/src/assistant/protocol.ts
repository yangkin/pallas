/**
 * Generative UI 流式块协议解析器：
 * 解析 Markdown 正文与受控语义块（:::kpi / :::chart / :::table / :::callout / :::report / :::next）。
 * - 流式输出未闭合块时产出 kind='pending' 骨架占位，绝不向用户闪出原始 ::: 或半截 JSON；
 * - 闭合块若偶发畸形 JSON，平滑降级为干净文本，绝不崩溃或白屏。
 */

export interface KpiItem {
  label: string;
  value: string;
  unit?: string;
  delta?: string;
  trend?: 'up' | 'down' | 'flat';
  note?: string;
}

export interface ChartSpec {
  type: 'bar' | 'line' | 'area' | 'donut' | 'hbar';
  title?: string;
  subtitle?: string;
  xKey?: string;
  yKey?: string;
  unit?: string;
  data: Record<string, unknown>[];
}

export interface TableColumn {
  key: string;
  label: string;
  align?: 'left' | 'right' | 'center';
  badge?: boolean;
}

export interface TableSpec {
  title?: string;
  columns: TableColumn[];
  rows: Record<string, unknown>[];
}

export interface CalloutSpec {
  level?: 'info' | 'success' | 'warn' | 'danger';
  title?: string;
  body: string;
}

export interface ReportSpec {
  title: string;
  subtitle?: string;
  summary?: string;
  kpis?: KpiItem[];
  markdown: string;
  charts?: ChartSpec[];
}

export type BlockType = 'kpi' | 'chart' | 'table' | 'callout' | 'report' | 'next';

export type AssistantPart =
  | { kind: 'markdown'; text: string }
  | { kind: 'kpi'; items: KpiItem[] }
  | { kind: 'chart'; spec: ChartSpec }
  | { kind: 'table'; spec: TableSpec }
  | { kind: 'callout'; spec: CalloutSpec }
  | { kind: 'report'; spec: ReportSpec }
  | { kind: 'next'; items: string[] }
  | { kind: 'pending'; blockType: BlockType; hint?: string }
  | {
      kind: 'incomplete_block';
      blockType: BlockType;
      reason: 'unclosed' | 'malformed';
      title?: string;
      subtitle?: string;
      summary?: string;
      partialMarkdown?: string;
      rawChars: number;
    };

const OPEN_RE = /^:::(kpi|chart|table|callout|report|next)\s*$/m;
const CLOSE_RE = /^:::\s*$/m;

export function parseAssistantContent(raw: string, streaming = false): AssistantPart[] {
  if (!raw) return [];
  const parts: AssistantPart[] = [];
  let rest = raw.replace(/\r\n/g, '\n');

  // 流式末尾如果正在吐半截 ":::ch" 先隐藏避免闪出原始标记
  if (streaming) {
    rest = rest.replace(/\n?:{1,3}(?:k(?:pi?)?|c(?:h(?:a(?:rt?)?)?|a(?:l(?:l(?:o(?:ut?)?)?)?)?)?|t(?:a(?:b(?:le?)?)?)?|r(?:e(?:p(?:o(?:rt?)?)?)?)?|n(?:e(?:xt?)?)?)?$/, '');
  }

  while (rest.length > 0) {
    const m = OPEN_RE.exec(rest);
    if (!m) {
      if (rest.trim()) parts.push({ kind: 'markdown', text: rest });
      break;
    }
    const before = rest.slice(0, m.index);
    if (before.trim()) parts.push({ kind: 'markdown', text: before });

    const blockType = m[1] as BlockType;
    const afterOpen = rest.slice(m.index + m[0].length).replace(/^\n/, '');
    const closeMatch = CLOSE_RE.exec(afterOpen);
    if (!closeMatch) {
      // 未闭合块：流式阶段渲染骨架，并实时抽取已流出的标题与进度字数，显著降低等待焦虑
      if (streaming) {
        const tm = /"title"\s*:\s*"([^"\\]{2,40})/.exec(afterOpen);
        const chars = afterOpen.trim().length;
        const hint = tm
          ? `《${tm[1]}》${chars > 60 ? ` · 已生成 ${chars} 字` : ''}`
          : chars > 80
            ? `已生成 ${chars} 字…`
            : undefined;
        parts.push({ kind: 'pending', blockType, hint });
      } else if (blockType !== 'next') {
        const trimmed = afterOpen.trim();
        const parsed = tryBuildBlock(blockType, trimmed);
        if (parsed) {
          parts.push(parsed);
        } else {
          parts.push(buildIncompleteBlock(blockType, trimmed, 'unclosed'));
        }
      }
      break;
    }

    const bodyStr = afterOpen.slice(0, closeMatch.index).trim();
    const parsed = tryBuildBlock(blockType, bodyStr);
    if (parsed) {
      parts.push(parsed);
    } else if (blockType !== 'next') {
      // 容错降级：非 JSON 的可读 Markdown 保留原文；畸形 JSON 块尽量抢救可读字段并标为未完成，绝不静默丢成空白
      const fallback = bodyStr ? extractReadableFallback(bodyStr) : '';
      if (fallback) {
        parts.push({ kind: 'markdown', text: fallback });
      } else {
        parts.push(buildIncompleteBlock(blockType, bodyStr, 'malformed'));
      }
    }
    rest = afterOpen.slice(closeMatch.index + closeMatch[0].length).replace(/^\n/, '');
  }
  return parts;
}

function asTrend(v: unknown): KpiItem['trend'] {
  return v === 'up' || v === 'down' || v === 'flat' ? v : undefined;
}

function asAlign(v: unknown): TableColumn['align'] {
  return v === 'right' || v === 'center' ? v : 'left';
}

function tryBuildBlock(type: BlockType, body: string): AssistantPart | null {
  const json = tryParseJson(body);
  if (!json || typeof json !== 'object') return null;
  const obj = json as Record<string, unknown>;

  if (type === 'kpi') {
    const rawItems = Array.isArray(obj.items) ? obj.items : Array.isArray(json) ? json : [];
    const items: KpiItem[] = rawItems
      .filter((x): x is Record<string, unknown> => !!x && typeof x === 'object')
      .map((x): KpiItem => ({
        label: String(x.label ?? x.name ?? '').trim(),
        value: String(x.value ?? '').trim(),
        unit: x.unit ? String(x.unit).trim() : undefined,
        delta: x.delta ? String(x.delta).trim() : undefined,
        trend: asTrend(x.trend),
        note: x.note ? String(x.note).trim() : undefined,
      }))
      .filter((x) => x.label && x.value);
    return items.length ? { kind: 'kpi', items: items.slice(0, 6) } : null;
  }

  if (type === 'chart') {
    const data = Array.isArray(obj.data) ? (obj.data as Record<string, unknown>[]) : [];
    if (!data.length) return null;
    const rawType = String(obj.type ?? 'bar').toLowerCase();
    const chartType: ChartSpec['type'] =
      rawType === 'line' || rawType === 'area' || rawType === 'donut' || rawType === 'pie' || rawType === 'hbar'
        ? (rawType === 'pie' ? 'donut' : rawType)
        : 'bar';
    return {
      kind: 'chart',
      spec: {
        type: chartType,
        title: obj.title ? String(obj.title) : undefined,
        subtitle: obj.subtitle ? String(obj.subtitle) : undefined,
        xKey: obj.xKey ? String(obj.xKey) : undefined,
        yKey: obj.yKey ? String(obj.yKey) : undefined,
        unit: obj.unit ? String(obj.unit) : undefined,
        data: data.slice(0, 60),
      },
    };
  }

  if (type === 'table') {
    const rows = Array.isArray(obj.rows) ? (obj.rows as Record<string, unknown>[]) : [];
    if (!rows.length) return null;
    let columns: TableColumn[] = [];
    if (Array.isArray(obj.columns) && obj.columns.length) {
      columns = (obj.columns as unknown[])
        .map((c): TableColumn => {
          if (typeof c === 'string') return { key: c, label: c };
          const co = c as Record<string, unknown>;
          return {
            key: String(co.key ?? co.field ?? ''),
            label: String(co.label ?? co.title ?? co.key ?? ''),
            align: asAlign(co.align),
            badge: Boolean(co.badge),
          };
        })
        .filter((c) => c.key);
    }
    if (!columns.length && rows[0] && typeof rows[0] === 'object') {
      columns = Object.keys(rows[0]).slice(0, 10).map((k) => ({ key: k, label: k }));
    }
    return columns.length ? { kind: 'table', spec: { title: obj.title ? String(obj.title) : undefined, columns, rows: rows.slice(0, 200) } } : null;
  }

  if (type === 'callout') {
    const bodyText = String(obj.body ?? obj.content ?? obj.text ?? '').trim();
    if (!bodyText) return null;
    const rawLevel = String(obj.level ?? 'info').toLowerCase();
    const level: CalloutSpec['level'] =
      rawLevel === 'success' || rawLevel === 'warn' || rawLevel === 'warning' || rawLevel === 'danger' || rawLevel === 'error'
        ? (rawLevel === 'warning' ? 'warn' : rawLevel === 'error' ? 'danger' : rawLevel)
        : 'info';
    return { kind: 'callout', spec: { level, title: obj.title ? String(obj.title) : undefined, body: bodyText } };
  }

  if (type === 'report') {
    const title = String(obj.title ?? '数据分析报告').trim();
    const markdown = String(obj.markdown ?? obj.content ?? '').trim();
    if (!markdown) return null;
    const kpis: KpiItem[] = Array.isArray(obj.kpis)
      ? (obj.kpis as Record<string, unknown>[])
          .map((x): KpiItem => ({
            label: String(x.label ?? '').trim(),
            value: String(x.value ?? '').trim(),
            unit: x.unit ? String(x.unit) : undefined,
            delta: x.delta ? String(x.delta) : undefined,
            trend: asTrend(x.trend),
          }))
          .filter((x) => x.label && x.value)
      : [];
    const charts: ChartSpec[] = Array.isArray(obj.charts)
      ? (obj.charts as Record<string, unknown>[])
          .filter((c) => Array.isArray(c.data) && c.data.length > 0)
          .map((c) => ({
            type: (['bar', 'line', 'area', 'donut', 'hbar'].includes(String(c.type)) ? String(c.type) : 'bar') as ChartSpec['type'],
            title: c.title ? String(c.title) : undefined,
            subtitle: c.subtitle ? String(c.subtitle) : undefined,
            xKey: c.xKey ? String(c.xKey) : undefined,
            yKey: c.yKey ? String(c.yKey) : undefined,
            unit: c.unit ? String(c.unit) : undefined,
            data: c.data as Record<string, unknown>[],
          }))
      : [];
    return {
      kind: 'report',
      spec: {
        title,
        subtitle: obj.subtitle ? String(obj.subtitle) : undefined,
        summary: obj.summary ? String(obj.summary) : undefined,
        kpis,
        markdown,
        charts,
      },
    };
  }

  if (type === 'next') {
    const rawItems = Array.isArray(obj.items) ? obj.items : Array.isArray(json) ? json : [];
    const items = rawItems.map((x) => String(x ?? '').trim()).filter((x) => x.length > 0 && x.length <= 40).slice(0, 4);
    return items.length ? { kind: 'next', items } : null;
  }

  return null;
}

function tryParseJson(raw: string): unknown {
  const cleaned = raw.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '').trim();
  if (!cleaned) return null;
  try {
    return JSON.parse(cleaned);
  } catch {
    // 尝试提取最外层 {...} 或 [...]
    const start = cleaned.indexOf('{');
    const end = cleaned.lastIndexOf('}');
    if (start >= 0 && end > start) {
      try {
        return JSON.parse(cleaned.slice(start, end + 1));
      } catch {
        return null;
      }
    }
    return null;
  }
}

function extractReadableFallback(raw: string): string {
  // 如果像畸形 JSON，绝不原文甩给用户
  const cleaned = raw.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '').trim();
  if (cleaned.startsWith('{') || cleaned.startsWith('[')) return '';
  return raw;
}

// 匹配任意合法 JSON 兄弟键（含已知键与未知键）、对象闭合符 `}` 或截断结尾，避免未知键将后续 JSON 泄漏进 partialMarkdown
const NEXT_JSON_FIELD_OR_END_RE =
  /^\s*(?:,\s*"(?:[A-Za-z_$][A-Za-z0-9_$.-]{0,63}|[\u4e00-\u9fa5A-Za-z0-9_$-]{1,32})"\s*:\s*(?:["{\[\d\-]|true\b|false\b|null\b|$)|\}|\s*$)/;

/** 从截断或畸形 JSON 中尽最大努力提取并反转义指定字符串字段，避免半份报告直接变成空白气泡。 */
export function extractPartialJsonStringField(raw: string, field: string): string | undefined {
  if (!raw) return undefined;
  const keyRe = new RegExp(`"${field}"\\s*:\\s*"`, 'g');
  const m = keyRe.exec(raw);
  if (!m) return undefined;
  let i = m.index + m[0].length;
  let out = '';
  while (i < raw.length) {
    const ch = raw[i];
    if (ch === '\\') {
      if (i + 1 >= raw.length) break; // 末尾悬空转义符，截断处丢弃
      const next = raw[i + 1];
      if (next === 'n') { out += '\n'; i += 2; continue; }
      if (next === 'r') { out += '\r'; i += 2; continue; }
      if (next === 't') { out += '\t'; i += 2; continue; }
      if (next === '"' || next === '\\' || next === '/') { out += next; i += 2; continue; }
      if (next === 'u' && i + 5 < raw.length) {
        const hex = raw.slice(i + 2, i + 6);
        if (/^[0-9a-fA-F]{4}$/.test(hex)) {
          out += String.fromCharCode(parseInt(hex, 16));
          i += 6;
          continue;
        }
      }
      out += next;
      i += 2;
      continue;
    }
    if (ch === '"') {
      const rest = raw.slice(i + 1);
      // 仅当引号后紧跟下一个合法 JSON 兄弟键分隔、对象闭合符或流末尾时结束；容忍模型偶发未转义内嵌引号
      if (NEXT_JSON_FIELD_OR_END_RE.test(rest)) break;
      out += '"';
      i += 1;
      continue;
    }
    out += ch;
    i += 1;
  }
  const trimmed = out.trim();
  return trimmed || undefined;
}

function buildIncompleteBlock(
  blockType: BlockType,
  body: string,
  reason: 'unclosed' | 'malformed',
): Extract<AssistantPart, { kind: 'incomplete_block' }> {
  const cleaned = body.replace(/^```(?:json)?\s*/i, '').replace(/```\s*$/, '').trim();
  const title = extractPartialJsonStringField(cleaned, 'title');
  const subtitle = extractPartialJsonStringField(cleaned, 'subtitle');
  const summary = extractPartialJsonStringField(cleaned, 'summary');
  const partialMarkdown =
    extractPartialJsonStringField(cleaned, 'markdown') ??
    extractPartialJsonStringField(cleaned, 'content') ??
    extractPartialJsonStringField(cleaned, 'body') ??
    extractPartialJsonStringField(cleaned, 'text');
  return {
    kind: 'incomplete_block',
    blockType,
    reason,
    ...(title ? { title } : {}),
    ...(subtitle ? { subtitle } : {}),
    ...(summary ? { summary } : {}),
    ...(partialMarkdown ? { partialMarkdown } : {}),
    rawChars: cleaned.length,
  };
}

const PLAIN_CSV_NUMBER_RE = /^-?\d+(?:\.\d+)?$/;

/** 格式化单个 CSV 单元格并中和 Excel 公式注入（以 = / + / - / @ 开头且非纯数字时前加单引号 '）。 */
export function formatCsvCell(v: unknown): string {
  let s = String(v ?? '').replace(/\r?\n/g, ' ');
  if (s.length > 0 && '=+-@'.includes(s[0]) && !PLAIN_CSV_NUMBER_RE.test(s)) {
    s = `'${s}`;
  }
  return /[",]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
}

/** 构造 UTF-8 带 BOM 的安全 CSV 文本（供 reportExport.exportTableCsv 与纯 Node 单测复用）。 */
export function buildTableCsv(columns: TableColumn[], rows: Record<string, unknown>[]): string {
  const header = columns.map((c) => formatCsvCell(c.label)).join(',');
  const body = rows.map((r) => columns.map((c) => formatCsvCell(r[c.key])).join(',')).join('\r\n');
  return '\uFEFF' + header + '\r\n' + body;
}

export const BLOCK_TYPE_LABELS: Record<BlockType, string> = {
  kpi: '指标卡',
  chart: '图表',
  table: '数据表',
  callout: '提示卡',
  report: '分析报告',
  next: '追问建议',
};

export const PENDING_LABELS: Record<BlockType, string> = {
  kpi: '正在汇总核心指标卡…',
  chart: '正在绘制交互式可视化图表…',
  table: '正在编排数据明细表…',
  callout: '正在提炼关键洞察…',
  report: '正在编排完整分析报告（含图表与导出能力）…',
  next: '正在生成下一步建议…',
};
