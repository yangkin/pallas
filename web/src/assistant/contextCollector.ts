/**
 * 实时页面上下文采集器：
 * 1) 优先调用应用通过 window.zhiye.assistant.registerContext(fn) 主动注册的结构化数据（裁剪时优先级最高）；
 * 2) 自动无侵入扫描宿主页面可见内容（标题、路由、原生与自定义筛选器/胶囊、图表标题与图例/坐标轴、KPI 指标卡、主表格前 40 行），
 *    严格排除 <pallas-app-assistant> 自身，并把序列化总大小控制在 16 KB 以内。
 */

export interface PageChartSnapshot {
  title?: string;
  legend?: string[];
  xLabels?: string[];
  summary?: string;
}

export interface PageContextSnapshot {
  title: string;
  path: string;
  activeTabs?: string[];
  filters?: Record<string, string>;
  metrics?: { label: string; value: string }[];
  charts?: PageChartSnapshot[];
  tables?: { caption?: string; headers: string[]; rows: string[][] }[];
  custom?: unknown[];
  summaryLabel: string;
}

declare global {
  interface Window {
    __ZHIYE_ASSISTANT_HOOKS__?: {
      providers: Array<() => unknown>;
      controller: { open: (prompt?: string) => void; close: () => void } | null;
    };
  }
}

function isInsideAssistant(el: Element | null): boolean {
  let cur: Node | null = el;
  while (cur) {
    if (cur instanceof Element && cur.tagName.toLowerCase() === 'pallas-app-assistant') return true;
    cur = cur.parentNode;
  }
  return false;
}

function isVisible(el: Element): boolean {
  const style = window.getComputedStyle(el);
  if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') return false;
  const rect = el.getBoundingClientRect();
  return rect.width > 0 && rect.height > 0;
}

function cleanText(raw: string | null | undefined, max: number): string {
  return (raw || '').replace(/\s+/g, ' ').trim().slice(0, max);
}

function inferControlLabel(el: Element): string {
  const direct =
    el.getAttribute('data-filter-label') ||
    el.getAttribute('aria-label') ||
    el.getAttribute('placeholder') ||
    el.getAttribute('title') ||
    el.getAttribute('name') ||
    el.id ||
    '';
  if (direct.trim()) return cleanText(direct, 30);

  const labelledBy = el.getAttribute('aria-labelledby');
  if (labelledBy) {
    const ref = document.getElementById(labelledBy.split(/\s+/)[0]);
    const txt = cleanText(ref?.textContent, 30);
    if (txt) return txt;
  }

  const labelAncestor = el.closest('label');
  if (labelAncestor) {
    const clone = labelAncestor.cloneNode(true) as Element;
    clone.querySelectorAll('select, input, button, [role="combobox"]').forEach((c) => c.remove());
    const txt = cleanText(clone.textContent, 30);
    if (txt) return txt;
  }

  const prev = el.previousElementSibling;
  if (prev && prev.children.length === 0) {
    const txt = cleanText(prev.textContent, 24).replace(/[:：]$/, '');
    if (txt && txt.length <= 20) return txt;
  }
  return '';
}

function trimCustomStructurally(custom: unknown[], maxChars: number): unknown[] {
  const shrink = (val: unknown, rowLimit: number, depth: number): unknown => {
    if (depth > 3 || val === null || val === undefined || typeof val !== 'object') return val;
    if (Array.isArray(val)) {
      return val.slice(0, rowLimit).map((item) => shrink(item, rowLimit, depth + 1));
    }
    const out: Record<string, unknown> = {};
    for (const [k, v] of Object.entries(val as Record<string, unknown>)) {
      out[k] = shrink(v, rowLimit, depth + 1);
    }
    return out;
  };
  for (const rowLimit of [60, 30, 15, 8]) {
    const candidate = custom.map((c) => shrink(c, rowLimit, 0));
    if (JSON.stringify(candidate).length <= maxChars) return candidate;
  }
  return [JSON.stringify(custom).slice(0, Math.max(500, maxChars - 16)) + '…'];
}

export function collectPageContext(): PageContextSnapshot {
  const title = cleanText(document.title || document.querySelector('h1')?.textContent || '当前页面', 80) || '当前页面';
  const path = `${location.pathname}${location.search}${location.hash}`.slice(0, 160);

  // 1) 自定义注册上下文（最高优先级）
  const custom: unknown[] = [];
  const providers = window.__ZHIYE_ASSISTANT_HOOKS__?.providers ?? [];
  for (const fn of providers) {
    try {
      const val = fn();
      if (val !== undefined && val !== null) custom.push(val);
    } catch {
      // 忽略宿主自定义函数异常
    }
  }

  // 2) 当前激活 Tab / 导航
  const activeTabs: string[] = [];
  document.querySelectorAll('[aria-selected="true"], [aria-current="page"], .active').forEach((el) => {
    if (activeTabs.length >= 6 || isInsideAssistant(el) || !isVisible(el)) return;
    if (el.getAttribute('role') === 'option') return;
    const t = cleanText(el.textContent, 24);
    if (t && t.length <= 24 && !activeTabs.includes(t)) activeTabs.push(t);
  });

  // 3) 可见筛选控件值（原生 select/input + 自定义 combobox/listbox/data-filter-label + 激活筛选胶囊）
  const filters: Record<string, string> = {};
  const addFilter = (label: string, val: string) => {
    if (Object.keys(filters).length >= 14) return;
    const k = cleanText(label, 30);
    const v = cleanText(val, 80);
    if (!k || !v || filters[k]) return;
    filters[k] = v;
  };

  document.querySelectorAll('select, input[type="text"], input[type="search"], input[type="date"], input[type="month"]').forEach((el) => {
    if (Object.keys(filters).length >= 14 || isInsideAssistant(el) || !isVisible(el)) return;
    const inp = el as HTMLInputElement | HTMLSelectElement;
    let val = (inp.value || '').trim();
    if (inp.tagName === 'SELECT') {
      const sel = inp as HTMLSelectElement;
      const optTxt = sel.selectedOptions?.[0]?.textContent?.trim();
      if (optTxt && optTxt.length <= 60) val = optTxt;
    }
    if (!val || val.length > 80) return;
    const label = inferControlLabel(inp);
    if (label) addFilter(label, val);
  });

  document.querySelectorAll('[role="combobox"], [aria-haspopup="listbox"], [data-filter-label]').forEach((el) => {
    if (Object.keys(filters).length >= 14 || isInsideAssistant(el) || !isVisible(el)) return;
    if (el.tagName === 'SELECT' || el.tagName === 'INPUT') return;
    const val = cleanText(el.getAttribute('data-filter-value') || el.textContent, 80);
    if (!val) return;
    const label = inferControlLabel(el);
    if (label && label !== val) {
      addFilter(label, val);
    } else if (el.hasAttribute('data-filter-label')) {
      addFilter(el.getAttribute('data-filter-label') || '筛选', val);
    }
  });

  const activeChips: string[] = [];
  document.querySelectorAll('[data-filter-chip], button[aria-pressed="true"], [role="option"][aria-selected="true"]').forEach((el) => {
    if (activeChips.length >= 8 || isInsideAssistant(el) || !isVisible(el)) return;
    const txt = cleanText(el.getAttribute('data-filter-value') || el.textContent, 32).replace(/[×✕x]$/, '').trim();
    if (!txt || activeTabs.includes(txt) || activeChips.includes(txt)) return;
    const lbl = cleanText(el.getAttribute('data-filter-label') || '', 24);
    if (lbl) addFilter(lbl, txt);
    else activeChips.push(txt);
  });
  if (activeChips.length) {
    addFilter('已选筛选条件', activeChips.join(' / '));
  }

  // 4) 可见主表格（最多 2 张表，每表最多 40 行）
  const tables: { caption?: string; headers: string[]; rows: string[][] }[] = [];
  document.querySelectorAll('table').forEach((tbl) => {
    if (tables.length >= 2 || isInsideAssistant(tbl) || !isVisible(tbl)) return;
    const headers: string[] = [];
    tbl.querySelectorAll('thead th, tr:first-child th').forEach((th) => {
      const txt = cleanText(th.textContent, 32);
      if (txt) headers.push(txt);
    });
    const rows: string[][] = [];
    const bodyRows = tbl.querySelectorAll('tbody tr').length ? tbl.querySelectorAll('tbody tr') : tbl.querySelectorAll('tr');
    bodyRows.forEach((tr, idx) => {
      if (rows.length >= 40) return;
      if (idx === 0 && tr.querySelectorAll('th').length > 0 && tr.querySelectorAll('td').length === 0) return;
      const cells: string[] = [];
      tr.querySelectorAll('td, th').forEach((td) => {
        cells.push(cleanText(td.textContent, 60));
      });
      if (cells.some(Boolean)) rows.push(cells);
    });
    if (headers.length || rows.length) {
      const caption = cleanText(tbl.querySelector('caption')?.textContent, 40) || undefined;
      tables.push({ caption, headers, rows });
    }
  });

  // 5) 图表标题、图例、横轴刻度与摘要（最多 6 张图）
  const charts: PageChartSnapshot[] = [];
  const seenChartNodes = new Set<Element>();
  document.querySelectorAll('[data-chart-title], .recharts-wrapper').forEach((node) => {
    if (charts.length >= 6 || isInsideAssistant(node) || !isVisible(node)) return;
    const container =
      (node.matches('.recharts-wrapper') ? node.closest('[data-chart-title], section, article, .card, .recharts-responsive-container')?.parentElement || node : node) as Element;
    const dedupTarget = node.matches('.recharts-wrapper') ? node : container;
    if (seenChartNodes.has(dedupTarget)) return;
    seenChartNodes.add(dedupTarget);

    let chartTitle = cleanText(node.getAttribute('data-chart-title'), 48);
    if (!chartTitle) {
      const card = node.closest('[data-chart-title], section, article, div');
      const heading = card?.querySelector('[data-chart-title], h2, h3, h4');
      chartTitle = cleanText(heading?.getAttribute('data-chart-title') || heading?.textContent, 48);
    }

    const scope = node.matches('.recharts-wrapper') ? node : node.querySelector('.recharts-wrapper') || node;
    const legend: string[] = [];
    scope.querySelectorAll('.recharts-legend-item-text').forEach((it) => {
      if (legend.length >= 8) return;
      const t = cleanText(it.textContent, 24);
      if (t && !legend.includes(t)) legend.push(t);
    });

    const xLabels: string[] = [];
    scope.querySelectorAll('.recharts-xAxis .recharts-cartesian-axis-tick-value, .xAxis .recharts-cartesian-axis-tick-value').forEach((it) => {
      if (xLabels.length >= 16) return;
      const t = cleanText(it.textContent, 20);
      if (t && !xLabels.includes(t)) xLabels.push(t);
    });

    const summaryEl = (node.closest('section, article, div') || node).querySelector('[data-chart-summary]');
    const summary = cleanText(node.getAttribute('data-chart-summary') || summaryEl?.textContent, 120) || undefined;

    if (chartTitle || legend.length || xLabels.length || summary) {
      charts.push({
        ...(chartTitle ? { title: chartTitle } : {}),
        ...(legend.length ? { legend } : {}),
        ...(xLabels.length ? { xLabels } : {}),
        ...(summary ? { summary } : {}),
      });
    }
  });

  // 6) 启发式可见指标摘要（支持 2~6 子元素，覆盖 万/亿/台/件/kWh/%/¥/$ 等单位，最多 16 个）
  const metrics: { label: string; value: string }[] = [];
  const seenMetric = new Set<string>();
  const numRe = /^[-+]?(?:￥|¥|\$|€)?\s*\d[\d,.]*\s*(?:%|‰|万|亿|万元|亿元|千元|元|个|条|次|台|人|件|片|张|单|笔|吨|kg|t|kWh|MWh|GWh|小时|天|ms|s|K|M|B|pp)?$/i;
  document.querySelectorAll('div, section, article, li').forEach((el) => {
    if (metrics.length >= 16 || el.children.length < 2 || el.children.length > 6 || isInsideAssistant(el) || !isVisible(el)) return;
    const parts = Array.from(el.children)
      .map((c) => cleanText(c.textContent, 40))
      .filter((t) => t.length > 0 && t.length <= 40);
    if (parts.length < 2) return;
    const numIdx = parts.findIndex((p) => numRe.test(p));
    if (numIdx < 0) return;
    const lblIdx = parts.findIndex((p, i) => i !== numIdx && !numRe.test(p) && p.length <= 24);
    if (lblIdx < 0) return;
    const key = `${parts[lblIdx]}=${parts[numIdx]}`;
    if (!seenMetric.has(key)) {
      seenMetric.add(key);
      metrics.push({ label: parts[lblIdx], value: parts[numIdx] });
    }
  });

  const partsSummary: string[] = [title];
  if (tables.length) partsSummary.push(`${tables.reduce((a, t) => a + t.rows.length, 0)} 行表格`);
  else if (charts.length) partsSummary.push(`${charts.length} 张图表`);
  else if (metrics.length) partsSummary.push(`${metrics.length} 项指标`);
  if (custom.length) partsSummary.push('自定义数据');

  const snap: PageContextSnapshot = {
    title,
    path,
    ...(activeTabs.length ? { activeTabs } : {}),
    ...(Object.keys(filters).length ? { filters } : {}),
    ...(metrics.length ? { metrics } : {}),
    ...(charts.length ? { charts } : {}),
    ...(tables.length ? { tables } : {}),
    ...(custom.length ? { custom } : {}),
    summaryLabel: partsSummary.join(' · '),
  };

  // 硬裁剪至 16 KB 以内：优先保留 custom 结构化注册数据，先裁原始 DOM 表格与图表，最后才结构化缩减 custom
  const LIMIT = 16000;
  if (JSON.stringify(snap).length > LIMIT) {
    if (snap.tables) {
      snap.tables = snap.tables.map((t) => ({ ...t, rows: t.rows.slice(0, 15) }));
    }
    if (JSON.stringify(snap).length > LIMIT && snap.tables) {
      if (snap.custom && snap.custom.length) delete snap.tables;
      else snap.tables = snap.tables.map((t) => ({ ...t, rows: t.rows.slice(0, 6) }));
    }
    if (JSON.stringify(snap).length > LIMIT && snap.charts) {
      snap.charts = snap.charts.slice(0, 3).map((c) => ({
        ...(c.title ? { title: c.title } : {}),
        ...(c.legend ? { legend: c.legend.slice(0, 5) } : {}),
        ...(c.summary ? { summary: c.summary } : {}),
      }));
    }
    if (JSON.stringify(snap).length > LIMIT && snap.metrics && snap.metrics.length > 8) {
      snap.metrics = snap.metrics.slice(0, 8);
    }
    if (JSON.stringify(snap).length > LIMIT && snap.custom) {
      const overhead = JSON.stringify({ ...snap, custom: [] }).length;
      const customBudget = Math.max(2000, LIMIT - overhead - 128);
      snap.custom = trimCustomStructurally(snap.custom, customBudget);
    }
  }
  return snap;
}
