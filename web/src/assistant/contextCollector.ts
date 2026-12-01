/**
 * 实时页面上下文采集器：
 * 1) 优先调用应用通过 window.zhiye.assistant.registerContext(fn) 主动注册的结构化数据；
 * 2) 自动无侵入扫描宿主页面可见内容（标题、路由、筛选器、指标卡、主表格前 40 行），
 *    严格排除 <pallas-app-assistant> 自身，并把序列化总大小控制在 16 KB 以内。
 */

export interface PageContextSnapshot {
  title: string;
  path: string;
  activeTabs?: string[];
  filters?: Record<string, string>;
  metrics?: { label: string; value: string }[];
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

export function collectPageContext(): PageContextSnapshot {
  const title = (document.title || document.querySelector('h1')?.textContent || '当前页面').trim().slice(0, 80);
  const path = `${location.pathname}${location.search}${location.hash}`.slice(0, 160);

  // 1) 自定义注册上下文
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
    const t = (el.textContent || '').replace(/\s+/g, ' ').trim();
    if (t && t.length <= 24 && !activeTabs.includes(t)) activeTabs.push(t);
  });

  // 3) 可见筛选控件值
  const filters: Record<string, string> = {};
  document.querySelectorAll('select, input[type="text"], input[type="search"], input[type="date"], input[type="month"]').forEach((el) => {
    if (Object.keys(filters).length >= 8 || isInsideAssistant(el) || !isVisible(el)) return;
    const inp = el as HTMLInputElement | HTMLSelectElement;
    const val = (inp.value || '').trim();
    if (!val || val.length > 80) return;
    const label = (
      inp.getAttribute('aria-label') ||
      inp.getAttribute('placeholder') ||
      inp.getAttribute('name') ||
      inp.id ||
      ''
    ).trim();
    if (label) filters[label.slice(0, 30)] = val;
  });

  // 4) 可见主表格（最多 2 张表，每表最多 40 行）
  const tables: { caption?: string; headers: string[]; rows: string[][] }[] = [];
  document.querySelectorAll('table').forEach((tbl) => {
    if (tables.length >= 2 || isInsideAssistant(tbl) || !isVisible(tbl)) return;
    const headers: string[] = [];
    tbl.querySelectorAll('thead th, tr:first-child th').forEach((th) => {
      const txt = (th.textContent || '').replace(/\s+/g, ' ').trim();
      if (txt) headers.push(txt.slice(0, 32));
    });
    const rows: string[][] = [];
    const bodyRows = tbl.querySelectorAll('tbody tr').length ? tbl.querySelectorAll('tbody tr') : tbl.querySelectorAll('tr');
    bodyRows.forEach((tr, idx) => {
      if (rows.length >= 40) return;
      if (idx === 0 && tr.querySelectorAll('th').length > 0 && tr.querySelectorAll('td').length === 0) return;
      const cells: string[] = [];
      tr.querySelectorAll('td, th').forEach((td) => {
        cells.push((td.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 60));
      });
      if (cells.some(Boolean)) rows.push(cells);
    });
    if (headers.length || rows.length) {
      const caption = (tbl.querySelector('caption')?.textContent || '').trim().slice(0, 40) || undefined;
      tables.push({ caption, headers, rows });
    }
  });

  // 5) 启发式可见指标摘要（短文本 + 数字对，最多 12 个）
  const metrics: { label: string; value: string }[] = [];
  const seenMetric = new Set<string>();
  const numRe = /^[-+]?(?:￥|¥|\$)?\d[\d,.]*\s*(?:%|万元|亿元|元|个|条|次|台|人|件|小时|天|ms|s)?$/;
  document.querySelectorAll('div, section, article, li').forEach((el) => {
    if (metrics.length >= 12 || el.children.length < 2 || el.children.length > 4 || isInsideAssistant(el) || !isVisible(el)) return;
    const parts = Array.from(el.children)
      .map((c) => (c.textContent || '').replace(/\s+/g, ' ').trim())
      .filter((t) => t.length > 0 && t.length <= 36);
    if (parts.length < 2) return;
    const numIdx = parts.findIndex((p) => numRe.test(p));
    if (numIdx < 0) return;
    const lblIdx = parts.findIndex((p, i) => i !== numIdx && !numRe.test(p) && p.length <= 20);
    if (lblIdx < 0) return;
    const key = `${parts[lblIdx]}=${parts[numIdx]}`;
    if (!seenMetric.has(key)) {
      seenMetric.add(key);
      metrics.push({ label: parts[lblIdx], value: parts[numIdx] });
    }
  });

  const partsSummary: string[] = [title];
  if (tables.length) partsSummary.push(`${tables.reduce((a, t) => a + t.rows.length, 0)} 行表格`);
  else if (metrics.length) partsSummary.push(`${metrics.length} 项指标`);
  if (custom.length) partsSummary.push('自定义数据');

  const snap: PageContextSnapshot = {
    title,
    path,
    ...(activeTabs.length ? { activeTabs } : {}),
    ...(Object.keys(filters).length ? { filters } : {}),
    ...(metrics.length ? { metrics } : {}),
    ...(tables.length ? { tables } : {}),
    ...(custom.length ? { custom } : {}),
    summaryLabel: partsSummary.join(' · '),
  };

  // 硬裁剪至 16 KB 以内
  if (JSON.stringify(snap).length > 16000) {
    if (snap.tables) snap.tables = snap.tables.map((t) => ({ ...t, rows: t.rows.slice(0, 15) }));
    if (snap.custom && JSON.stringify(snap).length > 16000) {
      snap.custom = [JSON.stringify(snap.custom).slice(0, 6000) + '…'];
    }
  }
  return snap;
}
