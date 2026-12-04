import { marked } from 'marked';
import DOMPurify from 'dompurify';
import { ASSISTANT_CSS } from './styles';
import { collectPageContext } from './contextCollector';
import { downloadSvgAsPng, renderChartSvg, resolveKeys } from './charts';
import { PENDING_LABELS, parseAssistantContent, type ChartSpec, type ReportSpec, type TableSpec } from './protocol';
import { exportReportDocx, exportReportMarkdown, exportReportPdf, exportTableCsv, messageToReportSpec } from './reportExport';
import {
  pushReportFeishu,
  stopAssistantRun,
  streamAssistantChat,
  type AssistantRuntimeCfg,
  type ProvenancePayload,
} from './sseClient';

interface StoredMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  steps?: { label: string; detail: string }[];
  provenance?: ProvenancePayload;
  error?: string;
}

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

  // 运行期渲染索引（供点击图表导出/表排序/研报打开使用）
  private chartRegistry = new Map<string, { spec: ChartSpec; mode: 'chart' | 'table' }>();
  private tableRegistry = new Map<string, { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string }>();
  private reportRegistry = new Map<string, ReportSpec>();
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
        if (Array.isArray(arr)) this.messages = arr.slice(-30);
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
    style.textContent = ASSISTANT_CSS;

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
    return `${u.name || u.loginName} · 按本人权限查数`;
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
        if (entry) {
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
        if (entry) {
          exportTableCsv(entry.spec.title || '数据明细', entry.spec.columns, this.filteredSortedRows(entry));
          this.showToast('已导出 Excel/CSV 表格');
        }
      } else if (act === 'report-open') {
        const rid = target.dataset.rid || '';
        const rep = this.reportRegistry.get(rid);
        if (rep) {
          this.activeReport = rep;
          this.wideState = true;
          this.drawerEl.classList.add('wide');
          this.renderReportOverlay();
        }
      } else if (act === 'report-close') {
        this.activeReport = null;
        this.renderReportOverlay();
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
        const idx = this.messages.findIndex((m) => m.id === mid);
        if (idx >= 0 && !this.streaming) {
          const prevUser = idx > 0 && this.messages[idx - 1].role === 'user' ? this.messages[idx - 1].content.trim() : '';
          if (prevUser) {
            this.messages.splice(idx - 1, 2);
            this.saveHistory();
            void this.send(prevUser);
          }
        }
      } else if (act === 'continue-msg') {
        const mid = target.dataset.mid || '';
        const m = this.messages.find((x) => x.id === mid);
        if (m && !this.streaming) {
          delete m.error;
          this.saveHistory();
          void this.send('请紧接上文继续完成分析并补全剩余结论');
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
    if (rid && this.reportRegistry.has(rid)) return this.reportRegistry.get(rid)!;
    return this.activeReport;
  }

  private resolveMessageReport(mid?: string): ReportSpec | null {
    if (!mid) return null;
    const idx = this.messages.findIndex((m) => m.id === mid);
    if (idx < 0) return null;
    const m = this.messages[idx];
    const parts = parseAssistantContent(m.content, false);
    const prevUser = idx > 0 && this.messages[idx - 1].role === 'user' ? this.messages[idx - 1].content.trim() : '';
    const title = prevUser
      ? prevUser.replace(/\s+/g, ' ').slice(0, 32)
      : `${this.cfg.assistant?.name || 'Pallas 应用助手'} · 分析结论`;
    return messageToReportSpec(parts, title);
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

  private stop(): void {
    const rid = this.currentRunId;
    this.abortCtrl?.abort();
    this.abortCtrl = null;
    this.streaming = false;
    this.currentStatus = '';
    this.updateSendButton();
    if (rid) void stopAssistantRun(this.cfg, rid);
    this.renderMessages();
    this.showToast('已停止当前分析');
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

    const history = this.messages
      .filter((m) => !m.error && m.content.trim())
      .slice(-16)
      .map((m) => ({ role: m.role, content: m.content }));

    const userMsg: StoredMessage = { id: 'u_' + Date.now(), role: 'user', content: text };
    const assistantMsg: StoredMessage = { id: 'a_' + Date.now(), role: 'assistant', content: '', steps: [] };
    this.messages.push(userMsg, assistantMsg);

    const runId = 'r_' + Date.now() + '_' + Math.random().toString(36).slice(2, 7);
    this.currentRunId = runId;
    this.streaming = true;
    this.currentStatus = '正在理解你的问题…';
    const ctrl = new AbortController();
    this.abortCtrl = ctrl;
    this.updateSendButton();
    this.renderMessages(true);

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
        if (!this.streaming) return;
        this.updateLiveBubble(assistantMsg);
      });
    };

    try {
      await streamAssistantChat(
        this.cfg,
        { runId, message: text, history, ...(pageContext ? { pageContext } : {}) },
        {
          onStatus: (label) => {
            this.currentStatus = label;
            scheduleRender();
          },
          onStepDone: (step) => {
            assistantMsg.steps = [...(assistantMsg.steps ?? []), step];
            scheduleRender();
          },
          onResetDelta: () => {
            assistantMsg.content = '';
            scheduleRender();
          },
          onDelta: (chunk) => {
            assistantMsg.content += chunk;
            scheduleRender();
          },
          onProvenance: (prov) => {
            assistantMsg.provenance = prov;
            scheduleRender();
          },
        },
        ctrl.signal,
      );
    } catch (err) {
      if ((err as { name?: string })?.name !== 'AbortError') {
        assistantMsg.error = err instanceof Error ? err.message : '分析失败，请稍后重试。';
      }
    } finally {
      if (rafId) {
        cancelAnimationFrame(rafId);
        rafId = 0;
        rafPending = false;
      }
      if (this.abortCtrl === ctrl) {
        this.abortCtrl = null;
        this.streaming = false;
        this.currentStatus = '';
        this.currentRunId = '';
        this.updateSendButton();
      }
      if (!assistantMsg.content && !assistantMsg.error) {
        this.messages = this.messages.filter((m) => m.id !== assistantMsg.id);
      }
      this.saveHistory();
      this.renderMessages(true);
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

    const lastIdx = this.messages.length - 1;
    this.messages.forEach((m, idx) => {
      if (m.role === 'user') {
        chunks.push(`<div class="p-msg user"><div class="p-msg-user-bubble">${esc(m.content)}</div></div>`);
        return;
      }
      const isLive = this.streaming && idx === lastIdx;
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
    return `<article class="p-msg assistant" data-msg-id="${esc(m.id)}">${this.renderAssistantBubbleInner(m, isLive)}</article>`;
  }

  private renderAssistantBubbleInner(m: StoredMessage, isLive: boolean): string {
    const html: string[] = [];

    // 透明执行步骤轨迹
    const steps = m.steps ?? [];
    if (steps.length > 0) {
      const open = this.expandedSteps.has(m.id) || isLive;
      html.push(`
        <div class="p-steps-box">
          <button type="button" class="p-steps-head" data-act="toggle-steps" data-mid="${esc(m.id)}">
            <span>已完成 ${steps.length} 步查数与计算</span>
            <span>${open ? '收起 ▲' : '展开 ▼'}</span>
          </button>
          ${
            open
              ? `<div class="p-steps-list">${steps
                  .map(
                    (s) =>
                      `<div class="p-step-item"><span class="p-step-check">✓</span><span>${esc(s.label)}</span><span class="p-step-detail">${esc(s.detail)}</span></div>`,
                  )
                  .join('')}</div>`
              : ''
          }
        </div>
      `);
    }

    if (isLive && (!m.content || this.currentStatus)) {
      if (!m.content) {
        html.push(`<div class="p-live-status"><span class="p-spinner"></span><span>${esc(this.currentStatus || '正在分析…')}</span></div>`);
      }
    }

    const parts = parseAssistantContent(m.content, isLive);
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
        const entry = existing ? { ...existing, spec: part.spec } : { spec: part.spec, mode: 'chart' as const };
        this.chartRegistry.set(key, entry);
        html.push(this.renderChartCard(key, entry));
      } else if (part.kind === 'table') {
        hasRichVisual = true;
        const existing = this.tableRegistry.get(key);
        const entry = existing ? { ...existing, spec: part.spec } : { spec: part.spec, sortKey: '', sortAsc: false, filter: '' };
        this.tableRegistry.set(key, entry);
        html.push(this.renderTableCard(key, entry));
      } else if (part.kind === 'callout') {
        html.push(`
          <div class="p-callout ${safeCalloutLevel(part.spec.level)}">
            ${part.spec.title ? `<div class="p-callout-title">${esc(part.spec.title)}</div>` : ''}
            <div class="p-callout-body">${renderMd(part.spec.body)}</div>
          </div>
        `);
      } else if (part.kind === 'report') {
        hasReportCard = true;
        this.reportRegistry.set(key, part.spec);
        html.push(this.renderReportCard(key, part.spec));
      } else if (part.kind === 'next') {
        nextChips = part.items;
      }
    });

    if (m.error) {
      const hasPartial = m.content.trim().length > 0;
      html.push(`
        <div class="p-err">
          <span>${esc(m.error)}</span>
          ${
            !isLive
              ? `<div class="p-err-actions">
                  <button type="button" class="p-mini-btn" data-act="retry-msg" data-mid="${esc(m.id)}">重试</button>
                  ${hasPartial ? `<button type="button" class="p-mini-btn primary" data-act="continue-msg" data-mid="${esc(m.id)}">继续生成</button>` : ''}
                </div>`
              : ''
          }
        </div>
      `);
    }

    // 对非研报卡片但含图表/指标/长分析的回答，也支持一键导出 Word / PDF
    const ast = this.cfg.assistant;
    if (!isLive && !m.error && !hasReportCard && ast?.reportExport && (hasRichVisual || m.content.trim().length >= 140)) {
      html.push(`
        <div class="p-msg-export-bar">
          <button type="button" class="p-mini-btn" data-act="msg-docx" data-mid="${esc(m.id)}">导出 Word</button>
          <button type="button" class="p-mini-btn" data-act="msg-pdf" data-mid="${esc(m.id)}">导出 PDF</button>
        </div>
      `);
    }

    // 数据溯源条
    if (!isLive && m.provenance && (m.provenance.sources?.length || m.provenance.visitorScope)) {
      const chips = (m.provenance.sources ?? [])
        .map(
          (s) =>
            `<span class="p-prov-chip" title="${esc(s.scope ?? '')}">${esc(s.name)}${typeof s.rows === 'number' ? ` · ${s.rows}行` : ''}</span>`,
        )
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

  private renderChartCard(cid: string, entry: { spec: ChartSpec; mode: 'chart' | 'table' }): string {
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
            <button type="button" class="p-mini-btn" data-act="chart-png" data-cid="${esc(cid)}">存 PNG</button>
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

  private renderTableCard(tid: string, entry: { spec: TableSpec; sortKey: string; sortAsc: boolean; filter: string }): string {
    return `
      <div class="p-table-card">
        <div class="p-table-top">
          <div class="p-card-title">${esc(entry.spec.title || `数据明细（${entry.spec.rows.length} 行）`)}</div>
          <div class="p-card-tools">
            ${entry.spec.rows.length > 5 ? `<input class="p-table-search" data-tid="${esc(tid)}" placeholder="筛选…" value="${esc(entry.filter)}" />` : ''}
            <button type="button" class="p-mini-btn" data-act="table-csv" data-tid="${esc(tid)}">导出 Excel</button>
          </div>
        </div>
        <div class="p-table-wrap">${this.renderTableInner(tid, entry)}</div>
      </div>
    `;
  }

  private renderReportCard(rid: string, rep: ReportSpec): string {
    const ast = this.cfg.assistant!;
    return `
      <div class="p-report-card">
        <div class="p-report-tag">📊 AI 结构化分析报告</div>
        <div class="p-report-title">${esc(rep.title)}</div>
        ${rep.subtitle ? `<div class="p-report-sub">${esc(rep.subtitle)}</div>` : ''}
        ${rep.summary ? `<div class="p-report-sum">${esc(rep.summary)}</div>` : ''}
        <div class="p-report-actions">
          <button type="button" class="p-mini-btn primary" data-act="report-open" data-rid="${esc(rid)}">展开沉浸阅读</button>
          ${ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-docx" data-rid="${esc(rid)}">导出 Word</button>` : ''}
          ${ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-pdf" data-rid="${esc(rid)}">导出 PDF</button>` : ''}
          ${ast.reportExport ? `<button type="button" class="p-mini-btn" data-act="report-md" data-rid="${esc(rid)}">Markdown</button>` : ''}
          ${ast.feishuPush ? `<button type="button" class="p-mini-btn" data-act="report-feishu" data-rid="${esc(rid)}">推送飞书群</button>` : ''}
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
          ${ast.reportExport ? `<button type="button" class="p-mini-btn primary" data-act="report-docx">导出 Word</button>` : ''}
          ${ast.reportExport ? `<button type="button" class="p-mini-btn primary" data-act="report-pdf">导出 PDF</button>` : ''}
          ${ast.feishuPush ? `<button type="button" class="p-mini-btn" data-act="report-feishu">推飞书群</button>` : ''}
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
