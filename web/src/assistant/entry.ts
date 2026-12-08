import { marked } from 'marked';
import DOMPurify from 'dompurify';
import { ASSISTANT_CSS } from './styles';
import { collectPageContext } from './contextCollector';
import { downloadSvgAsPng, renderChartSvg, resolveKeys } from './charts';
import {
  BLOCK_TYPE_LABELS,
  PENDING_LABELS,
  parseAssistantContent,
  type AssistantPart,
  type ChartSpec,
  type ReportSpec,
  type TableSpec,
} from './protocol';
import { exportReportDocx, exportReportMarkdown, exportReportPdf, exportTableCsv, messageToReportSpec } from './reportExport';
import {
  AssistantStreamError,
  pushReportFeishu,
  stopAssistantRun,
  streamAssistantChat,
  type AssistantRuntimeCfg,
  type DoneMeta,
  type ProvenanceSource,
} from './sseClient';
import {
  applyProvenanceExtras,
  buildChatHistory,
  buildVerifiedCoverageLines,
  canExportMessage,
  extractMessageCoverageNote,
  finalizeAssistantMessage,
  formatVerifiedMetricCoverageNote,
  isVerifiedMetricPartial,
  prepareRetryInPlace,
  recordVerifiedMetric,
  type StoredMessage,
  type VerifiedMetric,
} from './state';

declare global {
  interface Window {
    __ZHIYE_CLOUD__?: AssistantRuntimeCfg;
  }
}

function esc(s: unknown): string {
  return String(s ?? '')
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function safeTrend(v: unknown): 'up' | 'down' | 'flat' {
  return v === 'up' || v === 'down' ? v : 'flat';
}

function safeCalloutLevel(v: unknown): string {
  const s = String(v ?? '').trim().toLowerCase();
  return ['info', 'warn', 'warning', 'success', 'danger', 'error'].includes(s) ? s : 'info';
}

function renderMd(md: string): string {
  return DOMPurify.sanitize(marked.parse(md, { gfm: true, breaks: true }) as string);
}

function badgeClass(val: string): string {
  if (/(异常|超标|偏低|失败|告警|风险|超时|逾期|驳回|高危|红)/.test(val)) return 'bad';
  if (/(关注|待|预警|中危|偏高|黄|延迟)/.test(val)) return 'warn';
  if (/(正常|通过|完成|达标|优秀|健康|绿|成功)/.test(val)) return 'ok';
  return '';
}

const ICONS = {
  spark: `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3l2.2 6.2L20.5 11l-6.3 1.8L12 19l-2.2-6.2L3.5 11l6.3-1.8L12 3z"/></svg>`,
  send: `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="M22 2L11 13"/><path d="M22 2l-7 20-4-9-9-4 20-7z"/></svg>`,
  stop: `<svg width="14" height="14" viewBox="0 0 24 24" fill="currentColor"><rect x="5" y="5" width="14" height="14" rx="2.5"/></svg>`,
  expand: `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M15 3h6v6M9 21H3v-6M21 3l-7 7M3 21l7-7"/></svg>`,
  trash: `<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M3 6h18"/><path d="M8 6V4h8v2"/><path d="M19 6l-1 14H6L5 6"/></svg>`,
  close: `<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"><path d="M18 6L6 18M6 6l12 12"/></svg>`,
};

const EXTRA_ASSISTANT_CSS = `
.p-step-fail { color: #dc2626; font-weight: 700; }
.p-step-item.fail { color: #991b1b; }
.p-step-item.fail .p-step-detail { color: #dc2626; }
.p-verified-stack { display: flex; flex-direction: column; gap: 6px; margin: 4px 0 8px; }
.p-verified-card {
  border: 1px solid #a7f3d0;
  border-left: 4px solid #059669;
  border-radius: 11px;
  background: linear-gradient(135deg, #ecfdf5 0%, #ffffff 70%);
  padding: 9px 12px;
}
.p-verified-head {
  display: flex; align-items: center; justify-content: space-between; gap: 6px; flex-wrap: wrap;
  margin-bottom: 4px;
}
.p-verified-badge {
  display: inline-flex; align-items: center; gap: 4px;
  font-size: 10.5px; font-weight: 700; color: #047857;
  background: #d1fae5; padding: 1px 7px; border-radius: 999px;
}
.p-verified-scope { font-size: 11px; color: #065f46; }
.p-verified-main { display: flex; align-items: baseline; gap: 6px; flex-wrap: wrap; }
.p-verified-val { font-size: 22px; font-weight: 800; color: #064e3b; font-variant-numeric: tabular-nums; letter-spacing: -.02em; }
.p-verified-unit { font-size: 12px; font-weight: 600; color: #047857; }
.p-verified-label { font-size: 12px; color: #334155; font-weight: 500; }
.p-verified-meta { margin-top: 3px; font-size: 11px; color: #475569; line-height: 1.45; }
.p-verified-card.partial { border-color: #fcd34d; border-left-color: #d97706; background: linear-gradient(135deg, #fffbeb 0%, #ffffff 70%); }
.p-verified-stats { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 5px; }
.p-verified-stat {
  font-size: 10.5px; color: #334155; background: #f1f5f9;
  border: 1px solid #cbd5e1; border-radius: 999px; padding: 1px 7px;
  font-variant-numeric: tabular-nums;
}
.p-verified-partial {
  display: inline-flex; align-items: center; gap: 4px;
  margin-top: 5px; font-size: 11px; font-weight: 700;
  color: #92400e; background: #fef3c7; border: 1px solid #f59e0b;
  padding: 2px 8px; border-radius: 999px;
}
.p-verified-warn { margin-top: 3px; font-size: 11px; color: #92400e; background: #fef3c7; padding: 2px 6px; border-radius: 5px; display: inline-block; }
.p-prov-chip.auth-visitor { border-color: #a7f3d0; background: #ecfdf5; color: #065f46; }
.p-prov-chip.auth-workspace_owner { border-color: #c7d2fe; background: #eef2ff; color: #3730a3; }
.p-prov-chip.auth-connector { border-color: #bfdbfe; background: #eff6ff; color: #1e40af; }
.p-prov-chip.auth-app_credential { border-color: #fde68a; background: #fffbeb; color: #92400e; }
.p-prov-chip.auth-repo_snapshot { border-color: #e2e8f0; background: #f8fafc; color: #334155; }
.p-prov-chip.partial { border-color: #f59e0b; background: #fef3c7; color: #92400e; }
.p-vm-details {
  margin-top: 6px;
  border-top: 1px dashed rgba(5, 150, 105, .22);
  padding-top: 5px;
}
.p-verified-card.partial .p-vm-details { border-top-color: rgba(217, 119, 6, .25); }
.p-vm-details > summary {
  cursor: pointer;
  list-style: none;
  font-size: 11px;
  font-weight: 600;
  color: #047857;
  display: inline-flex;
  align-items: center;
  gap: 4px;
  user-select: none;
}
.p-verified-card.partial .p-vm-details > summary { color: #b45309; }
.p-vm-details > summary::-webkit-details-marker { display: none; }
.p-vm-details > summary::before { content: '▸'; font-size: 10px; transition: transform .15s; }
.p-vm-details[open] > summary::before { transform: rotate(90deg); }
.p-verified-groups { display: flex; flex-wrap: wrap; gap: 4px; margin-top: 6px; }
.p-verified-chip {
  font-size: 11px; color: #065f46; background: #ffffff;
  border: 1px solid #a7f3d0; border-radius: 999px; padding: 1px 7px;
  font-variant-numeric: tabular-nums;
}
.p-verified-chip.sum { background: #d1fae5; font-weight: 600; }
.p-recovery-card {
  display: flex; flex-direction: column; gap: 8px;
  margin-top: 6px; padding: 10px 12px; border-radius: 11px;
  background: #fffbeb; border: 1px solid #fde68a; color: #78350f;
  font-size: 12px; line-height: 1.5;
}
.p-recovery-card.err { background: #fef2f2; border-color: #fecaca; color: #7f1d1d; }
.p-recovery-section { display: flex; flex-direction: column; gap: 3px; }
.p-recovery-title { font-size: 11.5px; font-weight: 700; color: #92400e; }
.p-recovery-card.err .p-recovery-title { color: #991b1b; }
.p-recovery-row { display: flex; align-items: flex-start; gap: 6px; }
.p-recovery-retry {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding-top: 6px; border-top: 1px dashed rgba(180, 83, 9, .25);
}
.p-recovery-card.err .p-recovery-retry { border-top-color: rgba(185, 28, 28, .22); }
`;

class PallasAppAssistant extends HTMLElement {
  private shadow: ShadowRoot;
  private cfg: AssistantRuntimeCfg;
  private messages: StoredMessage[] = [];
  private openState = false;
  private wideState = false;
  private includePageCtx = true;
  private streaming = false;
  private currentStatus = '';
  private currentRunId = '';
  private abortCtrl: AbortController | null = null;
  private activeReport: ReportSpec | null = null;
  private activeReportAllowExport = true;
  private liveMsgId = '';

  // 运行期渲染索引（供点击图表导出/表排序/研报打开使用）
  private chartRegistry = new Map<string, { spec: ChartSpec; mode: 'chart' | 'table'; allowExport: boolean }>();
  private tableRegistry = new Map<string, { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string; allowExport: boolean; coverageNote?: string }>();
  private reportRegistry = new Map<string, { spec: ReportSpec; allowExport: boolean }>();
  private expandedSteps = new Set<string>();

  private fabEl!: HTMLButtonElement;
  private drawerEl!: HTMLDivElement;
  private bodyEl!: HTMLDivElement;
  private inputEl!: HTMLTextAreaElement;
  private sendEl!: HTMLButtonElement;
  private ctxToggleEl!: HTMLButtonElement;
  private toastEl!: HTMLDivElement;
  private tooltipEl!: HTMLDivElement;
  private toastTimer: number | null = null;

  constructor(cfg: AssistantRuntimeCfg) {
    super();
    this.cfg = cfg;
    this.includePageCtx = cfg.assistant?.pageContext !== false;
    this.shadow = this.attachShadow({ mode: 'open' });
    this.loadHistory();
  }

  private storageKey(): string {
    const u = this.cfg.user?.loginName || this.cfg.user?.id || 'anon';
    return `pallas_app_assistant_v1:${this.cfg.appId}:${u}`;
  }

  private loadHistory(): void {
    try {
      const raw = localStorage.getItem(this.storageKey());
      if (raw) {
        const arr = JSON.parse(raw);
        if (Array.isArray(arr)) {
          this.messages = (arr.slice(-30) as StoredMessage[]).map((m, idx, list) => {
            if (m && m.role === 'assistant') {
              const prev = idx > 0 ? list[idx - 1] : undefined;
              if (!m.retryPrompt && prev?.role === 'user' && prev.content?.trim()) {
                m.retryPrompt = prev.content.trim();
              }
              if (!m.incomplete && !m.error) {
                const parts = parseAssistantContent(m.content || '', false);
                if (parts.some((p) => p.kind === 'incomplete_block')) {
                  m.incomplete = true;
                  m.incompleteReason = '部分报告或组件结构未闭合或格式异常，当前内容未完成，请点击「重试」。';
                } else if (!parts.some((p) => p.kind !== 'next')) {
                  m.incomplete = true;
                  m.incompleteReason = '该条历史回复缺少可显示正文，请点击「重试」。';
                }
              }
            }
            return m;
          });
        }
      }
    } catch {
      // sandbox opaque origin 可能禁用 localStorage，静默降级为内存态
    }
  }

  private saveHistory(): void {
    try {
      localStorage.setItem(this.storageKey(), JSON.stringify(this.messages.slice(-30)));
    } catch {
      // ignore
    }
  }

  connectedCallback(): void {
    const ast = this.cfg.assistant!;
    const style = document.createElement('style');
    style.textContent = ASSISTANT_CSS + EXTRA_ASSISTANT_CSS;

    const root = document.createElement('div');
    root.innerHTML = `
      <button type="button" class="p-fab" aria-label="打开 ${esc(ast.name)}" title="${esc(ast.name)}（可拖动）">
        <span class="p-fab-orb">${ICONS.spark}</span>
        <span>${esc(ast.name)}</span>
        <span class="p-fab-dot" aria-hidden="true"></span>
      </button>

      <aside class="p-drawer" role="dialog" aria-label="${esc(ast.name)}">
        <header class="p-head">
          <div class="p-head-l">
            <span class="p-logo">${ICONS.spark}</span>
            <div class="p-head-meta">
              <div class="p-title">${esc(ast.name)}</div>
              <div class="p-sub"><span class="p-live-dot"></span><span>${esc(this.visitorScopeLabel())}</span></div>
            </div>
          </div>
          <div class="p-head-r">
            <button type="button" class="p-icon-btn" data-act="toggle-wide" title="切换宽屏 / 研报视图">${ICONS.expand}</button>
            <button type="button" class="p-icon-btn" data-act="clear" title="清空当前对话">${ICONS.trash}</button>
            <button type="button" class="p-icon-btn" data-act="close" title="收起助手">${ICONS.close}</button>
          </div>
        </header>

        <div class="p-body" aria-live="polite"></div>

        <footer class="p-foot">
          ${ast.pageContext ? `
            <div class="p-ctx-row">
              <button type="button" class="p-ctx-toggle on" data-act="toggle-ctx" title="开启后每次提问自动附带当前页面可见指标与表格摘要">
                <span class="p-live-dot"></span>
                <span data-ctx-label>已感知当前页面数据</span>
              </button>
            </div>
          ` : ''}
          <div class="p-composer">
            <textarea class="p-input" rows="1" placeholder="问数据统计、趋势分析、业务口径，或说「帮我做一份报告」…" aria-label="输入问题"></textarea>
            <button type="button" class="p-send" aria-label="发送" title="发送">${ICONS.send}</button>
          </div>
          <div class="p-disclaimer">AI 回答仅供参考，关键业务数据请核对来源后再使用</div>
        </footer>

        <div class="p-toast" role="status"></div>
      </aside>
      <div class="p-tooltip"></div>
    `;

    this.shadow.append(style, root);
    this.fabEl = root.querySelector('.p-fab')!;
    this.drawerEl = root.querySelector('.p-drawer')!;
    this.bodyEl = root.querySelector('.p-body')!;
    this.inputEl = root.querySelector('.p-input')!;
    this.sendEl = root.querySelector('.p-send')!;
    this.ctxToggleEl = root.querySelector('[data-act="toggle-ctx"]') as HTMLButtonElement;
    this.toastEl = root.querySelector('.p-toast')!;
    this.tooltipEl = root.querySelector('.p-tooltip')!;

    this.bindEvents();
    this.bindFabDrag();
    this.renderMessages();

    if (window.__ZHIYE_ASSISTANT_HOOKS__) {
      window.__ZHIYE_ASSISTANT_HOOKS__.controller = {
        open: (prompt?: string) => {
          this.setOpen(true);
          if (prompt && prompt.trim()) void this.send(prompt.trim());
        },
        close: () => this.setOpen(false),
      };
    }
  }

  private visitorScopeLabel(): string {
    const u = this.cfg.user;
    if (!u || !u.loginName) return '智能分析 · 只读安全模式';
    return `${u.name || u.loginName} · 云表按本人权限（外部源见溯源）`;
  }

  private shortAuthTag(s: ProvenanceSource): string {
    if (s.authIdentity === 'visitor') {
      if (s.authLabel?.includes('未登录')) return '需本人登录';
      if (s.authLabel?.includes('预览')) return '预览权限';
      if (s.authLabel?.includes('管理员')) return '管理员权限';
      return '本人权限';
    }
    if (s.authIdentity === 'workspace_owner') return '作者工作空间凭据';
    if (s.authIdentity === 'connector') return '连接器身份';
    if (s.authIdentity === 'app_credential') return '应用凭据';
    if (s.authIdentity === 'repo_snapshot') return '应用文档快照';
    if (s.authIdentity === 'page_dom') return '页面摘要';
    return s.authLabel || '';
  }

  private formatIncompleteReason(reason?: string): string {
    if (reason === 'VERIFIED_METRIC_MISSING') {
      return '未收到系统核验指标（VERIFIED_METRIC_MISSING），暂不允许导出，请点击「重试」重新核验。';
    }
    return reason || '当前内容未完成，请点击下方「重试」。';
  }

  private showToast(msg: string): void {
    this.toastEl.textContent = msg;
    this.toastEl.classList.add('show');
    if (this.toastTimer) window.clearTimeout(this.toastTimer);
    this.toastTimer = window.setTimeout(() => this.toastEl.classList.remove('show'), 2600);
  }

  private setOpen(next: boolean): void {
    this.openState = next;
    this.drawerEl.classList.toggle('open', next);
    this.fabEl.classList.toggle('hidden', next);
    if (next) {
      this.refreshContextLabel();
      requestAnimationFrame(() => this.inputEl.focus());
    }
  }

  private refreshContextLabel(): void {
    if (!this.ctxToggleEl) return;
    const lbl = this.ctxToggleEl.querySelector('[data-ctx-label]');
    if (!lbl) return;
    if (!this.includePageCtx) {
      lbl.textContent = '已关闭页面感知（点击开启）';
      this.ctxToggleEl.classList.remove('on');
      return;
    }
    this.ctxToggleEl.classList.add('on');
    const snap = collectPageContext();
    lbl.textContent = `已感知：${snap.summaryLabel}`;
  }

  private bindFabDrag(): void {
    let dragging = false, moved = false;
    let startY = 0, startBottom = 24;
    this.fabEl.addEventListener('pointerdown', (e) => {
      dragging = true;
      moved = false;
      startY = e.clientY;
      startBottom = parseFloat(window.getComputedStyle(this.fabEl).bottom) || 24;
      this.fabEl.setPointerCapture(e.pointerId);
    });
    this.fabEl.addEventListener('pointermove', (e) => {
      if (!dragging) return;
      const dy = startY - e.clientY;
      if (Math.abs(dy) > 5) moved = true;
      if (!moved) return;
      const next = Math.max(16, Math.min(window.innerHeight - 68, startBottom + dy));
      this.fabEl.style.bottom = `${next}px`;
    });
    this.fabEl.addEventListener('pointerup', (e) => {
      if (!dragging) return;
      dragging = false;
      try { this.fabEl.releasePointerCapture(e.pointerId); } catch { /* ignore */ }
      if (!moved) this.setOpen(true);
    });
  }

  private bindEvents(): void {
    this.drawerEl.addEventListener('click', (e) => {
      const target = (e.target as HTMLElement).closest<HTMLElement>('[data-act]');
      if (!target) return;
      const act = target.dataset.act!;
      if (act === 'close') this.setOpen(false);
      else if (act === 'toggle-wide') {
        this.wideState = !this.wideState;
        this.drawerEl.classList.toggle('wide', this.wideState);
      } else if (act === 'clear') {
        if (this.streaming) this.stop();
        this.messages = [];
        this.activeReport = null;
        this.saveHistory();
        this.renderMessages();
        this.showToast('已清空对话');
      } else if (act === 'toggle-ctx') {
        this.includePageCtx = !this.includePageCtx;
        this.refreshContextLabel();
      } else if (act === 'quick') {
        const prompt = target.dataset.prompt || '';
        if (prompt) void this.send(prompt);
      } else if (act === 'toggle-steps') {
        const mid = target.dataset.mid || '';
        if (this.expandedSteps.has(mid)) this.expandedSteps.delete(mid);
        else this.expandedSteps.add(mid);
        this.renderMessages();
      } else if (act === 'chart-mode') {
        const cid = target.dataset.cid || '';
        const entry = this.chartRegistry.get(cid);
        if (entry) {
          entry.mode = entry.mode === 'chart' ? 'table' : 'chart';
          this.renderMessages();
        }
      } else if (act === 'chart-png') {
        const cid = target.dataset.cid || '';
        const entry = this.chartRegistry.get(cid);
        if (entry && entry.allowExport) {
          downloadSvgAsPng(renderChartSvg(entry.spec), entry.spec.title || '统计图表');
          this.showToast('正在导出高清 PNG 图表…');
        }
      } else if (act === 'table-sort') {
        const tid = target.dataset.tid || '';
        const col = target.dataset.col || '';
        const entry = this.tableRegistry.get(tid);
        if (entry && col) {
          if (entry.sortKey === col) entry.sortAsc = !entry.sortAsc;
          else { entry.sortKey = col; entry.sortAsc = false; }
          this.renderMessages();
        }
      } else if (act === 'table-csv') {
        const tid = target.dataset.tid || '';
        const entry = this.tableRegistry.get(tid);
        if (entry && entry.allowExport) {
          exportTableCsv(entry.spec.title || '数据明细', entry.spec.columns, this.filteredSortedRows(entry), entry.coverageNote);
          this.showToast('已导出 Excel/CSV 表格');
        }
      } else if (act === 'report-open') {
        const rid = target.dataset.rid || '';
        const entry = this.reportRegistry.get(rid);
        if (entry) {
          this.activeReport = entry.spec;
          this.activeReportAllowExport = entry.allowExport;
          this.wideState = true;
          this.drawerEl.classList.add('wide');
          this.renderReportOverlay();
        }
      } else if (act === 'report-close') {
        this.activeReport = null;
        this.activeReportAllowExport = true;
        this.renderReportOverlay();
      } else if (act === 'report-copy') {
        const rep = this.resolveReport(target.dataset.rid);
        if (rep) void this.copyForwardableReport(rep);
      } else if (act === 'report-docx') {
        const rep = this.resolveReport(target.dataset.rid);
        if (rep) { exportReportDocx(rep); this.showToast('已导出 Word (.docx) 报告'); }
      } else if (act === 'report-pdf') {
        const rep = this.resolveReport(target.dataset.rid);
        if (rep) void this.handleExportPdf(rep, target as HTMLButtonElement);
      } else if (act === 'msg-docx') {
        const rep = this.resolveMessageReport(target.dataset.mid);
        if (rep) { exportReportDocx(rep); this.showToast('已导出 Word (.docx)'); }
      } else if (act === 'msg-pdf') {
        const rep = this.resolveMessageReport(target.dataset.mid);
        if (rep) void this.handleExportPdf(rep, target as HTMLButtonElement);
      } else if (act === 'report-md') {
        const rep = this.resolveReport(target.dataset.rid);
        if (rep) { exportReportMarkdown(rep); this.showToast('已导出 Markdown 报告'); }
      } else if (act === 'report-feishu') {
        const rep = this.resolveReport(target.dataset.rid);
        if (rep) void this.handlePushFeishu(rep, target as HTMLButtonElement);
      } else if (act === 'retry-msg') {
        const mid = target.dataset.mid || '';
        if (mid && !this.streaming) {
          void this.retryMessage(mid);
        }
      }
    });

    this.drawerEl.addEventListener('input', (e) => {
      const el = e.target as HTMLElement;
      if (el.matches('.p-table-search')) {
        const tid = el.dataset.tid || '';
        const entry = this.tableRegistry.get(tid);
        if (entry) {
          entry.filter = (el as HTMLInputElement).value;
          const wrap = el.closest('.p-table-card')?.querySelector('.p-table-wrap');
          if (wrap) wrap.innerHTML = this.renderTableInner(tid, entry);
        }
      }
    });

    // SVG 图表悬停 Tooltip
    this.drawerEl.addEventListener('mousemove', (e) => {
      const hit = (e.target as Element).closest?.('.p-svg-hit') as HTMLElement | null;
      if (!hit || !hit.dataset.tip) {
        this.tooltipEl.style.display = 'none';
        return;
      }
      this.tooltipEl.textContent = hit.dataset.tip;
      this.tooltipEl.style.display = 'block';
      this.tooltipEl.style.left = `${Math.min(window.innerWidth - 180, e.clientX + 12)}px`;
      this.tooltipEl.style.top = `${Math.max(10, e.clientY - 32)}px`;
    });
    this.drawerEl.addEventListener('mouseleave', () => {
      this.tooltipEl.style.display = 'none';
    });

    this.inputEl.addEventListener('input', () => {
      this.inputEl.style.height = 'auto';
      this.inputEl.style.height = `${Math.min(110, Math.max(24, this.inputEl.scrollHeight))}px`;
    });
    this.inputEl.addEventListener('keydown', (e) => {
      if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
        e.preventDefault();
        if (!this.streaming) void this.send();
      }
    });
    this.sendEl.addEventListener('click', () => {
      if (this.streaming) this.stop();
      else void this.send();
    });
    window.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && this.openState) {
        if (this.activeReport) {
          this.activeReport = null;
          this.renderReportOverlay();
        } else {
          this.setOpen(false);
        }
      }
    });
  }

  private resolveReport(rid?: string): ReportSpec | null {
    if (rid && this.reportRegistry.has(rid)) {
      const entry = this.reportRegistry.get(rid)!;
      return entry.allowExport ? entry.spec : null;
    }
    return this.activeReportAllowExport ? this.activeReport : null;
  }

  private resolveMessageReport(mid?: string): ReportSpec | null {
    if (!mid) return null;
    const idx = this.messages.findIndex((m) => m.id === mid);
    if (idx < 0) return null;
    const m = this.messages[idx];
    if (!canExportMessage(m, this.streaming && m.id === this.liveMsgId)) return null;
    const parts = parseAssistantContent(m.content, false);
    const prevUser = m.retryPrompt?.trim() || (idx > 0 && this.messages[idx - 1].role === 'user' ? this.messages[idx - 1].content.trim() : '');
    const title = prevUser
      ? prevUser.replace(/\s+/g, ' ').slice(0, 32)
      : `${this.cfg.assistant?.name || 'Pallas 应用助手'} · 分析结论`;
    return messageToReportSpec(parts, title, m.verifiedMetrics);
  }

  private async handleExportPdf(rep: ReportSpec, btn: HTMLButtonElement): Promise<void> {
    if (btn.disabled) return;
    btn.disabled = true;
    const oldText = btn.textContent;
    btn.textContent = '生成 PDF…';
    try {
      await exportReportPdf(rep);
      this.showToast('已导出 PDF 报告');
    } catch (err) {
      this.showToast(err instanceof Error ? err.message : 'PDF 导出失败，请稍后重试');
    } finally {
      btn.disabled = false;
      btn.textContent = oldText;
    }
  }

  private async handlePushFeishu(rep: ReportSpec, btn: HTMLButtonElement): Promise<void> {
    btn.disabled = true;
    const oldText = btn.textContent;
    btn.textContent = '推送中…';
    try {
      await pushReportFeishu(this.cfg, {
        title: rep.title,
        summary: rep.summary || rep.markdown.slice(0, 320),
        kpis: rep.kpis?.slice(0, 4).map((k) => ({ label: k.label, value: k.value, unit: k.unit })),
      });
      this.showToast('已推送报告摘要到飞书群');
    } catch (err) {
      this.showToast(err instanceof Error ? err.message : '推送飞书失败');
    } finally {
      btn.disabled = false;
      btn.textContent = oldText;
    }
  }

  private async copyForwardableReport(rep: ReportSpec): Promise<void> {
    const lines = [rep.title];
    if (rep.subtitle) lines.push(rep.subtitle);
    if (rep.summary) lines.push('', `摘要：${rep.summary}`);
    lines.push('', rep.markdown);
    const text = lines.join('\n').trim();
    try {
      await navigator.clipboard.writeText(text);
      this.showToast('已复制完整报告正文，可直接转发');
    } catch {
      try {
        const ta = document.createElement('textarea');
        ta.value = text;
        ta.style.position = 'fixed';
        ta.style.opacity = '0';
        document.body.appendChild(ta);
        ta.select();
        document.execCommand('copy');
        ta.remove();
        this.showToast('已复制完整报告正文，可直接转发');
      } catch {
        this.showToast('复制失败，请展开报告手动复制');
      }
    }
  }

  private stop(): void {
    const rid = this.currentRunId;
    const liveMsg = this.liveMsgId ? this.messages.find((m) => m.id === this.liveMsgId) : undefined;
    this.abortCtrl?.abort();
    this.abortCtrl = null;
    this.streaming = false;
    this.currentStatus = '';
    this.currentRunId = '';
    this.liveMsgId = '';
    if (liveMsg) {
      finalizeAssistantMessage(liveMsg, {
        aborted: true,
        parts: parseAssistantContent(liveMsg.content, false),
      });
      this.saveHistory();
    }
    this.updateSendButton();
    if (rid) void stopAssistantRun(this.cfg, rid);
    this.renderMessages();
    this.showToast('已停止生成，当前内容已标为未完成');
  }

  private async retryMessage(assistantMsgId: string): Promise<void> {
    if (this.streaming) return;
    const plan = prepareRetryInPlace(this.messages, assistantMsgId, 16);
    if (!plan) {
      this.showToast('未找到可重试的原问题');
      return;
    }
    this.saveHistory();
    await this.executeStreamTurn(plan.prompt, plan.assistantMsg, plan.history, false);
  }

  private updateSendButton(): void {
    if (this.streaming) {
      this.sendEl.classList.add('stop');
      this.sendEl.setAttribute('aria-label', '停止');
      this.sendEl.title = '停止当前分析';
      this.sendEl.innerHTML = ICONS.stop;
    } else {
      this.sendEl.classList.remove('stop');
      this.sendEl.setAttribute('aria-label', '发送');
      this.sendEl.title = '发送';
      this.sendEl.innerHTML = ICONS.send;
    }
  }

  private async send(overrideText?: string): Promise<void> {
    const text = (overrideText ?? this.inputEl.value).trim();
    if (!text || this.streaming) return;
    if (!overrideText) {
      this.inputEl.value = '';
      this.inputEl.style.height = '24px';
    }

    const history = buildChatHistory(this.messages, 16);
    const now = Date.now();
    const userMsg: StoredMessage = { id: 'u_' + now, role: 'user', content: text };
    const assistantMsg: StoredMessage = {
      id: 'a_' + now,
      role: 'assistant',
      content: '',
      steps: [],
      retryPrompt: text,
    };
    this.messages.push(userMsg, assistantMsg);
    await this.executeStreamTurn(text, assistantMsg, history, true);
  }

  private async executeStreamTurn(
    text: string,
    assistantMsg: StoredMessage,
    history: { role: 'user' | 'assistant'; content: string }[],
    scrollBottom: boolean,
  ): Promise<void> {
    const runId = 'r_' + Date.now() + '_' + Math.random().toString(36).slice(2, 7);
    this.currentRunId = runId;
    this.liveMsgId = assistantMsg.id;
    this.streaming = true;
    this.currentStatus = '正在理解你的问题…';
    const ctrl = new AbortController();
    this.abortCtrl = ctrl;
    this.updateSendButton();
    this.renderMessages(scrollBottom);

    const pageContext = this.includePageCtx && this.cfg.assistant?.pageContext !== false ? collectPageContext() : undefined;
    if (pageContext) this.refreshContextLabel();

    let rafPending = false;
    let rafId = 0;
    const scheduleRender = () => {
      if (rafPending) return;
      rafPending = true;
      rafId = requestAnimationFrame(() => {
        rafPending = false;
        rafId = 0;
        if (!this.streaming || this.liveMsgId !== assistantMsg.id) return;
        this.updateLiveBubble(assistantMsg);
      });
    };

    let doneMeta: DoneMeta | undefined;
    let errMessage: string | undefined;
    let errMeta: { incomplete?: boolean; completedSteps?: string[]; uncompletedStep?: string } | undefined;
    let aborted = false;

    try {
      await streamAssistantChat(
        this.cfg,
        { runId, message: text, history, ...(pageContext ? { pageContext } : {}) },
        {
          onStatus: (label) => {
            if (this.abortCtrl !== ctrl) return;
            this.currentStatus = label;
            scheduleRender();
          },
          onStepDone: (step) => {
            if (this.abortCtrl !== ctrl) return;
            const s = step as { label: string; detail: string; ok?: boolean };
            assistantMsg.steps = [...(assistantMsg.steps ?? []), s];
            scheduleRender();
          },
          onVerifiedMetric: (metric) => {
            if (this.abortCtrl !== ctrl) return;
            recordVerifiedMetric(assistantMsg, metric);
            scheduleRender();
          },
          onResetDelta: () => {
            if (this.abortCtrl !== ctrl) return;
            assistantMsg.content = '';
            scheduleRender();
          },
          onDelta: (chunk) => {
            if (this.abortCtrl !== ctrl) return;
            assistantMsg.content += chunk;
            scheduleRender();
          },
          onProvenance: (prov) => {
            if (this.abortCtrl !== ctrl) return;
            applyProvenanceExtras(assistantMsg, prov);
            scheduleRender();
          },
          onDone: (meta) => {
            if (this.abortCtrl !== ctrl) return;
            doneMeta = meta;
          },
        },
        ctrl.signal,
      );
    } catch (err) {
      if (ctrl.signal.aborted || (err as { name?: string })?.name === 'AbortError') {
        aborted = true;
      } else if (err instanceof AssistantStreamError) {
        errMessage = err.message;
        errMeta = {
          incomplete: err.incomplete,
          completedSteps: err.completedSteps,
          uncompletedStep: err.uncompletedStep,
        };
      } else {
        errMessage = err instanceof Error ? err.message : '分析失败，请稍后重试。';
      }
    } finally {
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
        rafPending = false;
      }
      if (ctrl.signal.aborted) aborted = true;
      if (this.abortCtrl === ctrl) {
        this.abortCtrl = null;
        this.streaming = false;
        this.currentStatus = '';
        this.currentRunId = '';
        this.liveMsgId = '';
        this.updateSendButton();
        if (!aborted && !errMessage && typeof doneMeta?.canonicalContent === 'string' && doneMeta.canonicalContent.trim()) {
          assistantMsg.content = doneMeta.canonicalContent;
        }
        finalizeAssistantMessage(assistantMsg, {
          aborted,
          errMessage,
          errMeta,
          doneMeta,
          parts: parseAssistantContent(assistantMsg.content, false),
        });
        this.saveHistory();
        this.renderMessages(scrollBottom);
      }
    }
  }

  private renderMessages(scrollBottom = false): void {
    const ast = this.cfg.assistant!;
    const chunks: string[] = [];

    // 欢迎卡 + 快捷问法
    if (!this.messages.length) {
      const quickBtns = (ast.quickPrompts || [])
        .map(
          (q) =>
            `<button type="button" class="p-quick-btn" data-act="quick" data-prompt="${esc(q)}"><span>${esc(q)}</span><span>→</span></button>`,
        )
        .join('');
      chunks.push(`
        <div class="p-welcome">
          <div class="p-welcome-title">${ICONS.spark} ${esc(ast.name)}</div>
          <p class="p-welcome-text">${esc(ast.welcome)}</p>
          ${quickBtns ? `<div class="p-quick-list">${quickBtns}</div>` : ''}
        </div>
      `);
    }

    this.messages.forEach((m) => {
      if (m.role === 'user') {
        chunks.push(`<div class="p-msg user"><div class="p-msg-user-bubble">${esc(m.content)}</div></div>`);
        return;
      }
      const isLive = this.streaming && m.id === this.liveMsgId;
      chunks.push(this.renderAssistantBubble(m, isLive));
    });

    this.bodyEl.innerHTML = chunks.join('');
    this.renderReportOverlay();
    if (scrollBottom) {
      this.bodyEl.scrollTop = this.bodyEl.scrollHeight;
    }
  }

  /** 流式增量更新：仅重绘当前正在生成的单条消息节点，避免反复全量重绘历史对话与 SVG 图表。 */
  private updateLiveBubble(m: StoredMessage): void {
    if (!this.streaming) return;
    const el = this.bodyEl.querySelector<HTMLElement>(`article[data-msg-id="${m.id}"]`);
    if (!el) {
      this.renderMessages(true);
      return;
    }
    el.innerHTML = this.renderAssistantBubbleInner(m, this.streaming);
    this.bodyEl.scrollTop = this.bodyEl.scrollHeight;
  }

  private renderAssistantBubble(m: StoredMessage, isLive: boolean): string {
    const cls = !isLive && m.incomplete ? 'p-msg assistant incomplete' : 'p-msg assistant';
    const stateAttr = !isLive && m.incomplete ? ' data-incomplete="true"' : '';
    return `<article class="${cls}" data-msg-id="${esc(m.id)}"${stateAttr}>${this.renderAssistantBubbleInner(m, isLive)}</article>`;
  }

  private renderAssistantBubbleInner(m: StoredMessage, isLive: boolean): string {
    const html: string[] = [];
    const allowExport = canExportMessage(m, isLive);

    if (!isLive && m.incomplete) {
      const bannerText = this.formatIncompleteReason(m.incompleteReason);
      html.push(`
        <div class="p-incomplete-banner" role="status">
          <span class="p-incomplete-badge">未完成</span>
          <span>${esc(bannerText)}</span>
        </div>
      `);
    }

    // 透明执行步骤轨迹
    const steps = m.steps ?? [];
    if (steps.length > 0) {
      const failCount = steps.filter((s) => s.ok === false).length;
      const open = this.expandedSteps.has(m.id) || isLive || failCount > 0;
      const headLabel = failCount > 0
        ? `已执行 ${steps.length} 步查数与计算（${failCount} 步异常）`
        : `已完成 ${steps.length} 步查数与计算`;
      html.push(`
        <div class="p-steps-box">
          <button type="button" class="p-steps-head" data-act="toggle-steps" data-mid="${esc(m.id)}">
            <span>${esc(headLabel)}</span>
            <span>${open ? '收起 ▲' : '展开 ▼'}</span>
          </button>
          ${
            open
              ? `<div class="p-steps-list">${steps
                  .map((s) => {
                    const failed = s.ok === false;
                    return `<div class="p-step-item${failed ? ' fail' : ''}"><span class="${failed ? 'p-step-fail' : 'p-step-check'}">${failed ? '✗' : '✓'}</span><span>${esc(s.label)}</span><span class="p-step-detail">${esc(s.detail)}</span></div>`;
                  })
                  .join('')}</div>`
              : ''
          }
        </div>
      `);
    }

    // 系统核验主数值卡（直接来自服务端确定性聚合引擎，避免模型口述错数）
    if (m.verifiedMetrics && m.verifiedMetrics.length > 0) {
      html.push(this.renderVerifiedMetrics(m.verifiedMetrics));
    }

    if (isLive && (!m.content || this.currentStatus)) {
      if (!m.content) {
        html.push(`<div class="p-live-status"><span class="p-spinner"></span><span>${esc(this.currentStatus || '正在分析…')}</span></div>`);
      }
    }

    const parts = parseAssistantContent(m.content, isLive);
    const msgCoverageNote = extractMessageCoverageNote(m);
    let nextChips: string[] = [];
    let hasReportCard = false;
    let hasRichVisual = false;

    parts.forEach((part, pi) => {
      const key = `${m.id}_${pi}`;
      if (part.kind === 'markdown') {
        html.push(`<div class="p-md">${renderMd(part.text)}</div>`);
      } else if (part.kind === 'pending') {
        const hintHtml = part.hint ? `<span style="opacity:.75;margin-left:4px">${esc(part.hint)}</span>` : '';
        html.push(`<div class="p-pending-block"><span class="p-spinner"></span><span>${esc(PENDING_LABELS[part.blockType])}${hintHtml}</span></div>`);
      } else if (part.kind === 'kpi') {
        hasRichVisual = true;
        html.push(`
          <div class="p-kpi-grid">
            ${part.items
              .map(
                (k) => `
              <div class="p-kpi-card">
                <div class="p-kpi-label">${esc(k.label)}</div>
                <div class="p-kpi-val-row">
                  <span class="p-kpi-val">${esc(k.value)}</span>
                  ${k.unit ? `<span class="p-kpi-unit">${esc(k.unit)}</span>` : ''}
                </div>
                ${
                  k.delta || k.note
                    ? `<div class="p-kpi-foot">
                        ${k.delta ? `<span class="p-kpi-delta ${safeTrend(k.trend)}">${k.trend === 'up' ? '↑ ' : k.trend === 'down' ? '↓ ' : ''}${esc(k.delta)}</span>` : ''}
                        ${k.note ? `<span class="p-kpi-note">${esc(k.note)}</span>` : ''}
                      </div>`
                    : ''
                }
              </div>`,
              )
              .join('')}
          </div>
        `);
      } else if (part.kind === 'chart') {
        hasRichVisual = true;
        const existing = this.chartRegistry.get(key);
        const entry = existing ? { ...existing, spec: part.spec, allowExport } : { spec: part.spec, mode: 'chart' as const, allowExport };
        this.chartRegistry.set(key, entry);
        html.push(this.renderChartCard(key, entry, allowExport));
      } else if (part.kind === 'table') {
        hasRichVisual = true;
        const existing = this.tableRegistry.get(key);
        const entry = existing
          ? { ...existing, spec: part.spec, allowExport, coverageNote: msgCoverageNote }
          : { spec: part.spec, sortKey: '', sortAsc: false, filter: '', allowExport, coverageNote: msgCoverageNote };
        this.tableRegistry.set(key, entry);
        html.push(this.renderTableCard(key, entry, allowExport));
      } else if (part.kind === 'callout') {
        html.push(`
          <div class="p-callout ${safeCalloutLevel(part.spec.level)}">
            ${part.spec.title ? `<div class="p-callout-title">${esc(part.spec.title)}</div>` : ''}
            <div class="p-callout-body">${renderMd(part.spec.body)}</div>
          </div>
        `);
      } else if (part.kind === 'report') {
        hasReportCard = true;
        let reportSpec = part.spec;
        if (msgCoverageNote && !/数据覆盖范围说明|部分数据/.test(reportSpec.markdown)) {
          const covLines = buildVerifiedCoverageLines(m.verifiedMetrics);
          const covSection = covLines.length
            ? `\n\n## 数据覆盖范围说明\n\n${covLines.join('\n')}`
            : `\n\n## 数据覆盖范围说明\n\n> **⚠ 部分数据 / 截断提示**：${msgCoverageNote}`;
          reportSpec = { ...reportSpec, markdown: `${reportSpec.markdown.trim()}${covSection}` };
        }
        this.reportRegistry.set(key, { spec: reportSpec, allowExport });
        html.push(this.renderReportCard(key, reportSpec, allowExport));
      } else if (part.kind === 'incomplete_block') {
        html.push(this.renderIncompleteBlock(part));
      } else if (part.kind === 'next') {
        nextChips = part.items;
      }
    });

    if (isLive && m.content && this.currentStatus && /(续写|重试|收尾|整理)/.test(this.currentStatus)) {
      html.push(`<div class="p-live-status inline-foot"><span class="p-spinner"></span><span>${esc(this.currentStatus)}</span></div>`);
    }

    if (!isLive && (m.incomplete || m.error)) {
      html.push(this.renderRecoveryCard(m));
    }

    // 对非研报卡片但含图表/指标/系统核验数值/长分析的完整回答，支持一键导出 Word / PDF（未完成/报错绝不提供导出）
    const ast = this.cfg.assistant;
    if (
      allowExport &&
      !hasReportCard &&
      ast?.reportExport &&
      (hasRichVisual || (m.verifiedMetrics && m.verifiedMetrics.length > 0) || m.content.trim().length >= 140)
    ) {
      html.push(`
        <div class="p-msg-export-bar">
          <button type="button" class="p-mini-btn" data-act="msg-docx" data-mid="${esc(m.id)}">导出 Word</button>
          <button type="button" class="p-mini-btn" data-act="msg-pdf" data-mid="${esc(m.id)}">导出 PDF</button>
        </div>
      `);
    }

    // 数据溯源条（逐源明确展示实际凭据身份与覆盖范围）
    if (!isLive && m.provenance && (m.provenance.sources?.length || m.provenance.visitorScope)) {
      const chips = (m.provenance.sources ?? [])
        .map((s) => {
          const authTag = this.shortAuthTag(s);
          const isPartial =
            s.partial === true ||
            (typeof s.returnedRows === 'number' && typeof s.totalRows === 'number' && s.returnedRows < s.totalRows);
          let rowText = '';
          if (typeof s.returnedRows === 'number' && typeof s.totalRows === 'number' && isPartial) {
            rowText = `${s.returnedRows}/${s.totalRows}行（部分）`;
          } else if (typeof s.returnedRows === 'number') {
            rowText = `${s.returnedRows}行${isPartial ? '（部分）' : ''}`;
          } else if (typeof s.rows === 'number') {
            rowText = `${s.rows}行${isPartial ? '（部分）' : ''}`;
          }
          const parts = [s.name, authTag, rowText].filter(Boolean);
          const cls = [
            'p-prov-chip',
            s.authIdentity ? `auth-${s.authIdentity.replace(/[^a-z0-9_-]/gi, '')}` : '',
            isPartial ? 'partial' : '',
          ]
            .filter(Boolean)
            .join(' ');
          const tip = [s.authLabel, s.scope].filter(Boolean).join(' ｜ ');
          const authAttr = s.authIdentity ? ` data-auth-identity="${esc(s.authIdentity)}"` : '';
          return `<span class="${cls}"${authAttr} title="${esc(tip)}">${esc(parts.join(' · '))}</span>`;
        })
        .join('');
      html.push(`
        <div class="p-provenance">
          <span>溯源：</span>${chips}
          ${m.provenance.visitorScope ? `<span class="p-prov-chip">${esc(m.provenance.visitorScope)}</span>` : ''}
        </div>
      `);
    }

    // 智能追问芯片
    if (!isLive && nextChips.length) {
      html.push(`
        <div class="p-next-chips">
          ${nextChips
            .map((q) => `<button type="button" class="p-next-chip" data-act="quick" data-prompt="${esc(q)}">${esc(q)}</button>`)
            .join('')}
        </div>
      `);
    }

    return html.join('');
  }

  private renderVerifiedMetrics(metrics: VerifiedMetric[]): string {
    const shown = metrics.slice(-3);
    const cards = shown
      .map((vm) => {
        const valText =
          vm.value === null
            ? '—'
            : Number.isInteger(vm.value)
              ? vm.value.toLocaleString('en-US')
              : String(vm.value);
        const opTag =
          vm.aggregationOp === 'avg'
            ? vm.weighted === false
              ? '分组均值'
              : '加权均值'
            : vm.aggregationOp === 'min'
              ? '全局最小'
              : vm.aggregationOp === 'max'
                ? '全局最大'
                : vm.aggregationOp === 'sum'
                  ? '全局求和'
                  : vm.aggregationOp === 'distinct_count'
                    ? '全局去重'
                    : '';
        const scopeParts: string[] = [];
        if (vm.dateScope) scopeParts.push(`时间范围：${vm.dateScope}`);
        if (vm.table) scopeParts.push(`来源：${vm.table}`);
        const srcTotal = typeof vm.sourceTotalRows === 'number' ? vm.sourceTotalRows : vm.totalRows;
        const returned = typeof vm.returnedRows === 'number' ? vm.returnedRows : undefined;
        const rawRows =
          typeof vm.rawRowCount === 'number'
            ? vm.rawRowCount
            : typeof returned === 'number'
              ? returned
              : vm.matchedRows;
        const groupCount =
          typeof vm.groupCount === 'number' && vm.groupCount > 0
            ? vm.groupCount
            : vm.groups && vm.groups.length > 0
              ? vm.groups.length
              : 0;
        const isRowTrunc =
          vm.truncated === true || (typeof srcTotal === 'number' && typeof returned === 'number' && returned < srcTotal);
        const isGroupTrunc =
          vm.groupTruncated === true ||
          (groupCount > 0 && typeof vm.returnedGroupCount === 'number' && vm.returnedGroupCount < groupCount);
        const isPartial = isVerifiedMetricPartial(vm);

        const statPills: string[] = [];
        statPills.push(`原始记录 ${rawRows} 行`);
        if (vm.sourceTotalUnknown === true) {
          statPills.push('源表总行数 未知（has_more=true）');
        } else if (typeof srcTotal === 'number' && srcTotal >= 0) {
          statPills.push(`总行数 ${srcTotal}`);
        }
        statPills.push(`命中 ${vm.matchedRows} 行`);
        if (typeof returned === 'number' && returned >= 0 && returned !== rawRows) {
          statPills.push(`实际返回 ${returned} 行`);
        }
        if (groupCount > 0) {
          statPills.push(
            isGroupTrunc && typeof vm.returnedGroupCount === 'number'
              ? `分组 ${vm.returnedGroupCount}/${groupCount} 组`
              : `分组 ${groupCount} 组`,
          );
        }
        const statsHtml = statPills.length
          ? `<div class="p-verified-stats">${statPills.map((t) => `<span class="p-verified-stat">${esc(t)}</span>`).join('')}</div>`
          : '';

        let partialWarnText = '';
        if (isPartial) {
          if (vm.sourceTotalUnknown === true || (vm.hasMore === true && typeof srcTotal !== 'number')) {
            partialWarnText = formatVerifiedMetricCoverageNote(vm) || '仅统计部分数据（仍有后续分页且未提供总条数）';
          } else if (isRowTrunc && typeof returned === 'number' && typeof srcTotal === 'number') {
            partialWarnText = `仅统计部分数据（已取 ${returned} / 共 ${srcTotal} 行）`;
            if (isGroupTrunc && typeof vm.returnedGroupCount === 'number' && groupCount > 0) {
              partialWarnText += `；分组仅返回 ${vm.returnedGroupCount}/${groupCount} 组`;
            }
          } else if (isGroupTrunc) {
            partialWarnText =
              typeof vm.returnedGroupCount === 'number' && groupCount > 0
                ? `仅统计部分数据（分组仅返回 ${vm.returnedGroupCount} / 共 ${groupCount} 组）`
                : '仅统计部分数据（分组已达上限）';
          } else {
            partialWarnText = formatVerifiedMetricCoverageNote(vm) || '仅统计部分数据';
          }
        }
        const partialHtml = partialWarnText
          ? `<div class="p-verified-partial" data-partial-warning="true">⚠ ${esc(partialWarnText)}</div>`
          : '';

        const metaParts: string[] = [];
        if (vm.filterSummary) metaParts.push(`口径：${vm.filterSummary}`);
        if (vm.aggregationNote) metaParts.push(vm.aggregationNote);
        const nonBlankWarn =
          vm.countMode === 'non_blank_field_count' &&
          typeof vm.nonBlankCount === 'number' &&
          vm.nonBlankCount !== vm.matchedRows
            ? `<div class="p-verified-warn">注：匹配总行数 ${vm.matchedRows} 条；字段 ${esc(vm.nonBlankField || '')} 非空计数 ${vm.nonBlankCount} 条</div>`
            : '';
        const isAdditive = !vm.aggregationOp || vm.aggregationOp === 'count' || vm.aggregationOp === 'sum';
        const groupsHtml =
          vm.groups && vm.groups.length > 0
            ? `<div class="p-verified-groups">${vm.groups
                .map((g) => `<span class="p-verified-chip">${esc(g.key)}：${esc(g.value)}</span>`)
                .join('')}${
                isAdditive && typeof vm.groupSum === 'number'
                  ? `<span class="p-verified-chip sum">合计 = ${esc(vm.groupSum)}${vm.groupSumMatchesTotal !== false ? ' ✓' : ''}</span>`
                  : ''
              }</div>`
            : '';
        const detailsSummary =
          groupCount > 0
            ? `查看口径与明细（原始 ${rawRows} 行 · 分 ${groupCount} 组）`
            : `查看口径与明细（原始 ${rawRows} 行 · 命中 ${vm.matchedRows} 行）`;
        const detailsHtml = `
          <details class="p-vm-details">
            <summary>${esc(detailsSummary)}</summary>
            ${statsHtml}
            ${metaParts.length ? `<div class="p-verified-meta">${esc(metaParts.join(' ｜ '))}</div>` : ''}
            ${nonBlankWarn}
            ${groupsHtml}
          </details>
        `;
        return `
          <div class="p-verified-card${isPartial ? ' partial' : ''}" data-verified-metric="true"${isPartial ? ' data-partial="true"' : ''}>
            <div class="p-verified-head">
              <span class="p-verified-badge">${isPartial ? '⚠ 系统核验数值（部分数据）' : '✓ 系统核验数值'}${opTag ? ` · ${esc(opTag)}` : ''}</span>
              ${scopeParts.length ? `<span class="p-verified-scope">${esc(scopeParts.join(' · '))}</span>` : ''}
            </div>
            <div class="p-verified-main">
              <span class="p-verified-val">${esc(valText)}</span>
              ${vm.value !== null && vm.unit ? `<span class="p-verified-unit">${esc(vm.unit)}</span>` : ''}
              <span class="p-verified-label">${esc(vm.label)}</span>
            </div>
            ${partialHtml}
            ${detailsHtml}
          </div>
        `;
      })
      .join('');
    return `<div class="p-verified-stack">${cards}</div>`;
  }

  private renderRecoveryCard(m: StoredMessage): string {
    const isHardErr = Boolean(m.error && !m.incomplete);
    const doneSteps = m.completedSteps ?? (m.steps ?? []).filter((s) => s.ok !== false).map((s) => (s.detail ? `${s.label}（${s.detail}）` : s.label));
    const failedSteps = m.failedSteps ?? (m.steps ?? []).filter((s) => s.ok === false).map((s) => (s.detail ? `${s.label}（${s.detail}）` : s.label));
    const bodyLen = m.content.trim().length;
    const latestVm = m.verifiedMetrics?.length ? m.verifiedMetrics[m.verifiedMetrics.length - 1] : undefined;

    const obtainedRows: string[] = [];
    for (const s of doneSteps) {
      obtainedRows.push(`<div class="p-recovery-row"><span class="p-step-check">✓</span><span>${esc(s)}</span></div>`);
    }
    if (latestVm && latestVm.value !== null) {
      obtainedRows.push(
        `<div class="p-recovery-row"><span class="p-step-check">✓</span><span>已核验数值：${esc(latestVm.label)} = ${esc(latestVm.value)}${latestVm.unit ? ' ' + esc(latestVm.unit) : ''}</span></div>`,
      );
    }
    if (bodyLen > 0) {
      obtainedRows.push(`<div class="p-recovery-row"><span class="p-step-check">✓</span><span>已生成部分正文（${bodyLen} 字，仅作参考，未完成）</span></div>`);
    }
    if (obtainedRows.length === 0) {
      obtainedRows.push(`<div class="p-recovery-row"><span>—</span><span>尚未取得有效查询结果或正文</span></div>`);
    }

    const missingRows: string[] = [];
    for (const fs of failedSteps) {
      missingRows.push(`<div class="p-recovery-row"><span class="p-step-fail">✗</span><span>${esc(fs)}</span></div>`);
    }
    const uncompleted = m.uncompletedStep || '生成完整回复正文';
    const reason = m.incompleteReason ? this.formatIncompleteReason(m.incompleteReason) : (m.error || '响应在完成前中断');
    missingRows.push(`<div class="p-recovery-row"><span class="p-step-fail">○</span><span>${esc(uncompleted)}（${esc(reason)}）</span></div>`);

    const promptHint = m.retryPrompt ? `原问题：${m.retryPrompt}` : '将使用原问题原地重新生成（不新增重复提问）';
    return `
      <div class="p-recovery-card${isHardErr ? ' err' : ''}" data-recovery-card="true" role="status">
        <div class="p-recovery-section">
          <div class="p-recovery-title">① 已取得什么</div>
          ${obtainedRows.join('')}
        </div>
        <div class="p-recovery-section">
          <div class="p-recovery-title">② 哪里没完成</div>
          ${missingRows.join('')}
        </div>
        <div class="p-recovery-section">
          <div class="p-recovery-title">③ 怎么重试</div>
          <div class="p-recovery-retry">
            <span class="p-incomplete-prompt" title="${esc(m.retryPrompt ?? '')}">${esc(promptHint)}</span>
            <div class="p-err-actions">
              <button type="button" class="p-mini-btn primary" data-act="retry-msg" data-mid="${esc(m.id)}" title="${esc(promptHint)}">原题重试</button>
            </div>
          </div>
        </div>
      </div>
    `;
  }

  private renderChartCard(cid: string, entry: { spec: ChartSpec; mode: 'chart' | 'table' }, allowExport = true): string {
    const { spec, mode } = entry;
    const { xKey, yKey } = resolveKeys(spec);
    const body =
      mode === 'chart'
        ? renderChartSvg(spec)
        : `<div class="p-table-wrap"><table class="p-table"><thead><tr><th>${esc(xKey)}</th><th class="p-align-right">${esc(yKey)}${spec.unit ? ` (${esc(spec.unit)})` : ''}</th></tr></thead><tbody>${spec.data
            .map((r) => `<tr><td>${esc(r[xKey])}</td><td class="p-align-right">${esc(r[yKey])}</td></tr>`)
            .join('')}</tbody></table></div>`;
    return `
      <div class="p-chart-card">
        <div class="p-card-head">
          <div>
            ${spec.title ? `<div class="p-card-title">${esc(spec.title)}</div>` : ''}
            ${spec.subtitle ? `<div class="p-card-sub">${esc(spec.subtitle)}</div>` : ''}
          </div>
          <div class="p-card-tools">
            <button type="button" class="p-mini-btn" data-act="chart-mode" data-cid="${esc(cid)}">${mode === 'chart' ? '切表格' : '切图表'}</button>
            ${allowExport ? `<button type="button" class="p-mini-btn" data-act="chart-png" data-cid="${esc(cid)}">存 PNG</button>` : ''}
          </div>
        </div>
        ${body}
      </div>
    `;
  }

  private filteredSortedRows(entry: { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string }): Record<string, unknown>[] {
    let rows = [...entry.spec.rows];
    const kw = entry.filter.trim().toLowerCase();
    if (kw) {
      rows = rows.filter((r) => entry.spec.columns.some((c) => String(r[c.key] ?? '').toLowerCase().includes(kw)));
    }
    if (entry.sortKey) {
      const k = entry.sortKey;
      rows.sort((a, b) => {
        const va = a[k], vb = b[k];
        const na = Number(String(va ?? '').replace(/[,￥¥$%\s]/g, ''));
        const nb = Number(String(vb ?? '').replace(/[,￥¥$%\s]/g, ''));
        const cmp = !Number.isNaN(na) && !Number.isNaN(nb) && va !== '' && vb !== ''
          ? na - nb
          : String(va ?? '').localeCompare(String(vb ?? ''), 'zh-CN');
        return entry.sortAsc ? cmp : -cmp;
      });
    }
    return rows;
  }

  private renderTableInner(tid: string, entry: { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string }): string {
    const rows = this.filteredSortedRows(entry);
    return `
      <table class="p-table">
        <thead>
          <tr>
            ${entry.spec.columns
              .map((c) => {
                const arrow = entry.sortKey === c.key ? (entry.sortAsc ? ' ↑' : ' ↓') : '';
                const cls = c.align === 'right' ? 'p-align-right' : c.align === 'center' ? 'p-align-center' : '';
                return `<th class="${cls}" data-act="table-sort" data-tid="${esc(tid)}" data-col="${esc(c.key)}">${esc(c.label)}${arrow}</th>`;
              })
              .join('')}
          </tr>
        </thead>
        <tbody>
          ${rows
            .map(
              (r) =>
                `<tr>${entry.spec.columns
                  .map((c) => {
                    const cls = c.align === 'right' ? 'p-align-right' : c.align === 'center' ? 'p-align-center' : '';
                    const val = String(r[c.key] ?? '');
                    const cell = c.badge ? `<span class="p-badge ${badgeClass(val)}">${esc(val)}</span>` : esc(val);
                    return `<td class="${cls}">${cell}</td>`;
                  })
                  .join('')}</tr>`,
            )
            .join('')}
        </tbody>
      </table>
    `;
  }

  private renderTableCard(tid: string, entry: { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string }, allowExport = true): string {
    return `
      <div class="p-table-card">
        <div class="p-table-top">
          <div class="p-card-title">${esc(entry.spec.title || `数据明细（${entry.spec.rows.length} 行）`)}</div>
          <div class="p-card-tools">
            ${entry.spec.rows.length > 5 ? `<input class="p-table-search" data-tid="${esc(tid)}" placeholder="筛选…" value="${esc(entry.filter)}" />` : ''}
            ${allowExport ? `<button type="button" class="p-mini-btn" data-act="table-csv" data-tid="${esc(tid)}">导出 Excel</button>` : ''}
          </div>
        </div>
        <div class="p-table-wrap">${this.renderTableInner(tid, entry)}</div>
      </div>
    `;
  }

  private renderIncompleteBlock(part: Extract<AssistantPart, { kind: 'incomplete_block' }>): string {
    const typeLabel = BLOCK_TYPE_LABELS[part.blockType] || '内容';
    const stateLabel = part.reason === 'unclosed' ? '未生成完（已截断）' : '格式异常（未完成）';
    const hasExtracted = Boolean(part.title || part.summary || part.partialMarkdown);
    return `
      <div class="p-incomplete-card" data-incomplete-block="${esc(part.blockType)}">
        <div class="p-incomplete-card-head">
          <span class="p-incomplete-tag">⚠ ${esc(typeLabel)} · ${esc(stateLabel)}</span>
          ${part.rawChars > 0 ? `<span class="p-incomplete-meta">已接收 ${part.rawChars} 字符</span>` : ''}
        </div>
        ${part.title ? `<div class="p-report-title">${esc(part.title)}</div>` : ''}
        ${part.subtitle ? `<div class="p-report-sub">${esc(part.subtitle)}</div>` : ''}
        ${part.summary ? `<div class="p-report-sum">${esc(part.summary)}</div>` : ''}
        ${part.partialMarkdown ? `<div class="p-incomplete-md p-md">${renderMd(part.partialMarkdown)}</div>` : ''}
        <div class="p-incomplete-fade">${
          hasExtracted
            ? '… 仅展示中断前已收到的部分内容，不视为完整报告，请点击下方「重试」重新生成。'
            : `已接收部分 ${esc(typeLabel)} 数据，但在完成前中断，无法解析完整内容，请点击下方「重试」。`
        }</div>
      </div>
    `;
  }

  private renderReportCard(rid: string, rep: ReportSpec, allowExport = true): string {
    const ast = this.cfg.assistant!;
    return `
      <div class="p-report-card">
        <div class="p-report-tag">${allowExport ? '📊 AI 结构化分析报告' : '⚠ 报告预览（当前回复未完成）'}</div>
        <div class="p-report-title">${esc(rep.title)}</div>
        ${rep.subtitle ? `<div class="p-report-sub">${esc(rep.subtitle)}</div>` : ''}
        ${rep.summary ? `<div class="p-report-sum">${esc(rep.summary)}</div>` : ''}
        <div class="p-report-actions">
          <button type="button" class="p-mini-btn primary" data-act="report-open" data-rid="${esc(rid)}">${allowExport ? '展开沉浸阅读' : '查看已生成预览'}</button>
          ${allowExport ? `<button type="button" class="p-mini-btn" data-act="report-copy" data-rid="${esc(rid)}">复制正文</button>` : ''}
          ${allowExport && ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-docx" data-rid="${esc(rid)}">导出 Word</button>` : ''}
          ${allowExport && ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-pdf" data-rid="${esc(rid)}">导出 PDF</button>` : ''}
          ${allowExport && ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-md" data-rid="${esc(rid)}">Markdown</button>` : ''}
          ${allowExport && ast.feishuPush ? `<button type="button" class="p-mini-btn" data-act="report-feishu" data-rid="${esc(rid)}">推送飞书群</button>` : ''}
        </div>
      </div>
    `;
  }

  private renderReportOverlay(): void {
    const existing = this.drawerEl.querySelector('.p-report-overlay');
    if (!this.activeReport) {
      existing?.remove();
      return;
    }
    const rep = this.activeReport;
    const ast = this.cfg.assistant!;
    const el = existing || document.createElement('div');
    el.className = 'p-report-overlay';
    const kpiHtml = rep.kpis?.length
      ? `<div class="p-kpi-grid">${rep.kpis
          .map(
            (k) =>
              `<div class="p-kpi-card"><div class="p-kpi-label">${esc(k.label)}</div><div class="p-kpi-val-row"><span class="p-kpi-val">${esc(k.value)}</span>${k.unit ? `<span class="p-kpi-unit">${esc(k.unit)}</span>` : ''}</div>${k.delta ? `<div class="p-kpi-foot"><span class="p-kpi-delta ${safeTrend(k.trend)}">${esc(k.delta)}</span></div>` : ''}</div>`,
          )
          .join('')}</div>`
      : '';
    const chartsHtml = rep.charts?.length
      ? rep.charts
          .map(
            (c) =>
              `<div class="p-chart-card"><div class="p-card-head"><div class="p-card-title">${esc(c.title || '统计图表')}</div></div>${renderChartSvg(c)}</div>`,
          )
          .join('')
      : '';

    el.innerHTML = `
      <div class="p-report-overlay-head">
        <div style="min-width:0">
          <div class="p-title">${esc(rep.title)}</div>
          ${rep.subtitle ? `<div class="p-sub">${esc(rep.subtitle)}</div>` : ''}
        </div>
        <div class="p-card-tools">
          ${this.activeReportAllowExport ? `<button type="button" class="p-mini-btn" data-act="report-copy">复制正文</button>` : ''}
          ${this.activeReportAllowExport && ast.reportExport ? `<button type="button" class="p-mini-btn primary" data-act="report-docx">导出 Word</button>` : ''}
          ${this.activeReportAllowExport && ast.reportExport ? `<button type="button" class="p-mini-btn primary" data-act="report-pdf">导出 PDF</button>` : ''}
          ${this.activeReportAllowExport && ast.feishuPush ? `<button type="button" class="p-mini-btn" data-act="report-feishu">推飞书群</button>` : ''}
          <button type="button" class="p-mini-btn" data-act="report-close">返回对话</button>
        </div>
      </div>
      <div class="p-report-overlay-body">
        ${rep.summary ? `<div class="p-callout info"><div class="p-callout-title">执行摘要</div><div class="p-callout-body">${esc(rep.summary)}</div></div>` : ''}
        ${kpiHtml}
        ${chartsHtml}
        <div class="p-md">${renderMd(rep.markdown)}</div>
      </div>
    `;
    if (!existing) this.drawerEl.appendChild(el);
  }
}

function mount(): void {
  const cfg = window.__ZHIYE_CLOUD__;
  if (!cfg || !cfg.assistant || !cfg.assistant.enabled) return;
  if (document.querySelector('pallas-app-assistant')) return;
  if (!customElements.get('pallas-app-assistant')) {
    customElements.define('pallas-app-assistant', PallasAppAssistant);
  }
  const el = new PallasAppAssistant(cfg);
  document.body.appendChild(el);
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', mount, { once: true });
} else {
  mount();
}
