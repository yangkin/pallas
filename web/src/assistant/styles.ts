/**
 * Pallas 应用内悬浮 AI 助手 Shadow DOM 样式表（Plan 2A 纯白科技蓝 #165DFF）：
 * 完全隔离在 ShadowRoot 内，不受宿主应用任何样式或 CSS Reset 影响。
 */
export const ASSISTANT_CSS = `
:host {
  all: initial;
  font-family: -apple-system, BlinkMacSystemFont, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Inter", system-ui, sans-serif;
  color: #0f172a;
  font-size: 13.5px;
  line-height: 1.6;
  -webkit-font-smoothing: antialiased;
}
*, *::before, *::after { box-sizing: border-box; }
button { font-family: inherit; cursor: pointer; border: 0; background: transparent; color: inherit; }
button:disabled { opacity: .5; cursor: not-allowed; }

/* 贴边可拖拽悬浮球 */
.p-fab {
  position: fixed;
  right: 22px;
  bottom: 24px;
  z-index: 2147483000;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  height: 48px;
  padding: 0 18px 0 13px;
  border-radius: 999px;
  background: linear-gradient(135deg, #165dff 0%, #0e42d2 100%);
  color: #fff;
  font-size: 13.5px;
  font-weight: 600;
  box-shadow: 0 10px 28px rgba(22, 93, 255, .32), 0 2px 6px rgba(15, 23, 42, .12);
  transition: transform .18s cubic-bezier(.22,1,.36,1), box-shadow .18s ease, opacity .18s ease;
  user-select: none;
  touch-action: none;
}
.p-fab:hover {
  transform: translateY(-2px);
  box-shadow: 0 14px 34px rgba(22, 93, 255, .4), 0 3px 10px rgba(15, 23, 42, .14);
}
.p-fab.hidden { opacity: 0; pointer-events: none; transform: scale(.86); }
.p-fab-orb {
  width: 26px; height: 26px; border-radius: 999px;
  background: rgba(255,255,255,.18);
  display: grid; place-items: center;
  box-shadow: inset 0 0 0 1px rgba(255,255,255,.28);
}
.p-fab-dot {
  position: absolute; top: -2px; right: -2px; width: 10px; height: 10px;
  border-radius: 999px; background: #22c55e; border: 2px solid #fff;
  box-shadow: 0 0 0 3px rgba(34,197,94,.22);
}

/* 抽屉主壳（支持 430px 常规 / 780px 宽屏研报态） */
.p-drawer {
  position: fixed;
  top: 14px;
  right: 14px;
  bottom: 14px;
  width: min(440px, calc(100vw - 24px));
  z-index: 2147483001;
  display: flex;
  flex-direction: column;
  background: #ffffff;
  border: 1px solid #e2e8f0;
  border-radius: 18px;
  box-shadow: 0 24px 64px rgba(15, 23, 42, .18), 0 4px 16px rgba(22, 93, 255, .08);
  overflow: hidden;
  transform: translateX(calc(100% + 28px));
  opacity: 0;
  pointer-events: none;
  transition: transform .24s cubic-bezier(.22,1,.36,1), opacity .2s ease, width .24s cubic-bezier(.22,1,.36,1);
}
.p-drawer.open { transform: translateX(0); opacity: 1; pointer-events: auto; }
.p-drawer.wide { width: min(820px, calc(100vw - 28px)); }

/* 顶栏 */
.p-head {
  flex: none;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 13px 15px;
  background: linear-gradient(180deg, #f8fbff 0%, #ffffff 100%);
  border-bottom: 1px solid #edf2f7;
}
.p-head-l { display: flex; align-items: center; gap: 10px; min-width: 0; }
.p-logo {
  width: 32px; height: 32px; border-radius: 10px; flex: none;
  background: linear-gradient(135deg, #165dff 0%, #3491fa 100%);
  color: #fff; display: grid; place-items: center;
  box-shadow: 0 4px 12px rgba(22, 93, 255, .24);
}
.p-head-meta { min-width: 0; }
.p-title { font-size: 14.5px; font-weight: 700; color: #0f172a; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.p-sub { font-size: 11.5px; color: #64748b; display: flex; align-items: center; gap: 6px; }
.p-live-dot { width: 6px; height: 6px; border-radius: 999px; background: #10b981; display: inline-block; }
.p-head-r { display: flex; align-items: center; gap: 4px; flex: none; }
.p-icon-btn {
  width: 30px; height: 30px; border-radius: 8px;
  display: grid; place-items: center; color: #475569;
  transition: background .15s, color .15s;
}
.p-icon-btn:hover { background: #eef4ff; color: #165dff; }

/* 对话滚动区 */
.p-body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 16px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: #fbfcfe;
}
.p-body::-webkit-scrollbar { width: 6px; }
.p-body::-webkit-scrollbar-thumb { background: #cbd5e1; border-radius: 999px; }

/* 欢迎卡片 */
.p-welcome {
  background: linear-gradient(135deg, #f3f7ff 0%, #ffffff 70%);
  border: 1px solid #dbeafe;
  border-radius: 14px;
  padding: 15px 16px;
}
.p-welcome-title { font-size: 14px; font-weight: 700; color: #0f172a; margin-bottom: 5px; display: flex; align-items: center; gap: 6px; }
.p-welcome-text { font-size: 13px; color: #475569; margin: 0 0 12px; }
.p-quick-list { display: flex; flex-direction: column; gap: 6px; }
.p-quick-btn {
  text-align: left;
  padding: 8px 11px;
  border-radius: 10px;
  background: #ffffff;
  border: 1px solid #dbeafe;
  color: #1e40af;
  font-size: 12.5px;
  font-weight: 500;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  transition: border-color .15s, background .15s, transform .15s;
}
.p-quick-btn:hover { border-color: #165dff; background: #eef4ff; transform: translateX(2px); }

/* 消息气泡 */
.p-msg { display: flex; flex-direction: column; gap: 6px; max-width: 100%; }
.p-msg.user { align-items: flex-end; }
.p-msg-user-bubble {
  max-width: 86%;
  padding: 9px 13px;
  border-radius: 14px 14px 4px 14px;
  background: linear-gradient(135deg, #165dff 0%, #0e42d2 100%);
  color: #ffffff;
  font-size: 13.5px;
  white-space: pre-wrap;
  word-break: break-word;
  box-shadow: 0 4px 12px rgba(22, 93, 255, .18);
}
.p-msg.assistant {
  background: #ffffff;
  border: 1px solid #e8edf5;
  border-radius: 14px;
  padding: 13px 14px;
  box-shadow: 0 2px 10px rgba(15, 23, 42, .03);
}

/* 实时步骤透明条 */
.p-steps-box {
  margin-bottom: 6px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  overflow: hidden;
}
.p-steps-head {
  width: 100%;
  padding: 6px 10px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: #475569;
  font-weight: 500;
}
.p-steps-head:hover { background: #f1f5f9; }
.p-steps-list { padding: 4px 10px 8px; display: flex; flex-direction: column; gap: 4px; border-top: 1px solid #eef2f6; }
.p-step-item { font-size: 11.5px; color: #334155; display: flex; align-items: center; gap: 6px; }
.p-step-check { color: #10b981; font-weight: 700; }
.p-step-detail { color: #64748b; margin-left: auto; font-variant-numeric: tabular-nums; }
.p-live-status {
  display: inline-flex; align-items: center; gap: 8px;
  padding: 6px 10px; border-radius: 9px;
  background: #eef4ff; color: #0e42d2;
  font-size: 12.5px; font-weight: 500;
}
.p-spinner {
  width: 13px; height: 13px; border-radius: 999px;
  border: 2px solid rgba(22,93,255,.22); border-top-color: #165dff;
  animation: p-spin .75s linear infinite; flex: none;
}
@keyframes p-spin { to { transform: rotate(360deg); } }

/* Markdown 排版 */
.p-md { font-size: 13.5px; color: #1e293b; word-break: break-word; }
.p-md p { margin: 0 0 8px; }
.p-md p:last-child { margin-bottom: 0; }
.p-md h1, .p-md h2, .p-md h3 { margin: 12px 0 6px; color: #0f172a; line-height: 1.4; }
.p-md h2 { font-size: 15px; border-bottom: 1px solid #eef2f6; padding-bottom: 4px; }
.p-md h3 { font-size: 14px; }
.p-md ul, .p-md ol { margin: 4px 0 8px; padding-left: 18px; }
.p-md li { margin: 3px 0; }
.p-md strong { color: #0f172a; font-weight: 600; }
.p-md code { background: #f1f5f9; color: #0e42d2; padding: 1px 5px; border-radius: 5px; font-size: 12px; }
.p-md pre { background: #0f172a; color: #e2e8f0; padding: 10px 12px; border-radius: 10px; overflow-x: auto; font-size: 12px; margin: 8px 0; }
.p-md pre code { background: none; color: inherit; padding: 0; }
.p-md table { width: 100%; border-collapse: collapse; margin: 8px 0; font-size: 12.5px; }
.p-md th, .p-md td { border: 1px solid #e2e8f0; padding: 6px 9px; text-align: left; }
.p-md th { background: #f8fafc; font-weight: 600; }
.p-md blockquote { margin: 8px 0; padding: 6px 11px; border-left: 3px solid #165dff; background: #f8fbff; color: #334155; border-radius: 0 8px 8px 0; }

/* 1. KPI 指标卡组 */
.p-kpi-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(145px, 1fr));
  gap: 8px;
  margin: 6px 0;
}
.p-kpi-card {
  background: linear-gradient(180deg, #ffffff 0%, #f8fbff 100%);
  border: 1px solid #dbeafe;
  border-radius: 12px;
  padding: 10px 12px;
  position: relative;
}
.p-kpi-label { font-size: 11.5px; color: #64748b; margin-bottom: 3px; }
.p-kpi-val-row { display: flex; align-items: baseline; gap: 4px; flex-wrap: wrap; }
.p-kpi-val { font-size: 20px; font-weight: 700; color: #0f172a; font-variant-numeric: tabular-nums; letter-spacing: -.02em; }
.p-kpi-unit { font-size: 11.5px; color: #64748b; font-weight: 500; }
.p-kpi-foot { display: flex; align-items: center; gap: 6px; margin-top: 4px; flex-wrap: wrap; }
.p-kpi-delta { font-size: 11px; font-weight: 600; padding: 1px 6px; border-radius: 999px; font-variant-numeric: tabular-nums; }
.p-kpi-delta.up { background: #ecfdf5; color: #059669; }
.p-kpi-delta.down { background: #fef2f2; color: #dc2626; }
.p-kpi-delta.flat { background: #f1f5f9; color: #475569; }
.p-kpi-note { font-size: 11px; color: #94a3b8; }

/* 2. 交互式图表卡 */
.p-chart-card {
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  background: #ffffff;
  padding: 11px 12px;
  margin: 6px 0;
  position: relative;
}
.p-card-head { display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; margin-bottom: 8px; }
.p-card-title { font-size: 13px; font-weight: 700; color: #0f172a; }
.p-card-sub { font-size: 11px; color: #64748b; }
.p-card-tools { display: flex; align-items: center; gap: 4px; flex: none; }
.p-mini-btn {
  padding: 3px 8px; border-radius: 6px; font-size: 11.5px; font-weight: 500;
  color: #475569; background: #f8fafc; border: 1px solid #e2e8f0;
  transition: all .15s;
}
.p-mini-btn:hover { border-color: #165dff; color: #165dff; background: #eef4ff; }
.p-mini-btn.primary { background: #165dff; border-color: #165dff; color: #fff; }
.p-mini-btn.primary:hover { background: #0e42d2; }
.p-chart-svg { width: 100%; height: auto; display: block; }
.p-svg-hit { cursor: pointer; transition: opacity .15s; }
.p-svg-hit:hover { opacity: .82; }
.p-tooltip {
  position: fixed;
  z-index: 2147483010;
  pointer-events: none;
  padding: 5px 9px;
  border-radius: 7px;
  background: rgba(15, 23, 42, .92);
  color: #fff;
  font-size: 11.5px;
  font-weight: 500;
  white-space: nowrap;
  box-shadow: 0 6px 18px rgba(15, 23, 42, .22);
  display: none;
}

/* 3. 增强数据表卡 */
.p-table-card {
  border: 1px solid #e2e8f0;
  border-radius: 12px;
  background: #ffffff;
  overflow: hidden;
  margin: 6px 0;
}
.p-table-top { padding: 9px 12px; display: flex; align-items: center; justify-content: space-between; gap: 8px; background: #f8fafc; border-bottom: 1px solid #e2e8f0; flex-wrap: wrap; }
.p-table-search { height: 26px; padding: 0 8px; border: 1px solid #cbd5e1; border-radius: 6px; font-size: 11.5px; outline: none; width: 130px; background: #fff; }
.p-table-search:focus { border-color: #165dff; }
.p-table-wrap { overflow-x: auto; max-height: 260px; overflow-y: auto; }
.p-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.p-table th {
  position: sticky; top: 0; background: #f8fafc; color: #475569; font-weight: 600;
  padding: 7px 10px; border-bottom: 1px solid #e2e8f0; white-space: nowrap; cursor: pointer; user-select: none;
}
.p-table th:hover { color: #165dff; }
.p-table td { padding: 7px 10px; border-bottom: 1px solid #f1f5f9; color: #1e293b; font-variant-numeric: tabular-nums; }
.p-table tr:last-child td { border-bottom: 0; }
.p-table tr:hover td { background: #f8fbff; }
.p-align-right { text-align: right; }
.p-align-center { text-align: center; }
.p-badge { display: inline-block; padding: 1px 7px; border-radius: 999px; font-size: 11px; font-weight: 600; background: #eef4ff; color: #0e42d2; }
.p-badge.ok { background: #ecfdf5; color: #059669; }
.p-badge.warn { background: #fffbeb; color: #d97706; }
.p-badge.bad { background: #fef2f2; color: #dc2626; }

/* 4. 分级洞察告警卡 */
.p-callout {
  border-radius: 11px;
  padding: 10px 12px;
  margin: 6px 0;
  border: 1px solid #dbeafe;
  border-left-width: 4px;
  background: #f5f9ff;
}
.p-callout.success { border-color: #a7f3d0; border-left-color: #10b981; background: #f0fdf4; }
.p-callout.warn { border-color: #fde68a; border-left-color: #f59e0b; background: #fffbeb; }
.p-callout.danger { border-color: #fecaca; border-left-color: #ef4444; background: #fef2f2; }
.p-callout-title { font-size: 12.5px; font-weight: 700; color: #0f172a; margin-bottom: 3px; }
.p-callout-body { font-size: 12.5px; color: #334155; }

/* 5. 研报 Artifact 封面卡 & 全屏研报阅读器 */
.p-report-card {
  border: 1px solid #bfdbfe;
  border-radius: 14px;
  background: linear-gradient(135deg, #f0f6ff 0%, #ffffff 55%);
  padding: 14px;
  margin: 8px 0;
  box-shadow: 0 6px 20px rgba(22, 93, 255, .08);
}
.p-report-tag {
  display: inline-flex; align-items: center; gap: 5px;
  font-size: 11px; font-weight: 700; color: #0e42d2;
  background: #dbeafe; padding: 2px 8px; border-radius: 999px; margin-bottom: 6px;
}
.p-report-title { font-size: 15px; font-weight: 700; color: #0f172a; margin-bottom: 4px; }
.p-report-sub { font-size: 11.5px; color: #64748b; margin-bottom: 8px; }
.p-report-sum { font-size: 12.5px; color: #334155; margin-bottom: 10px; line-height: 1.55; }
.p-report-actions { display: flex; flex-wrap: wrap; gap: 6px; }
.p-report-overlay {
  position: absolute; inset: 0; z-index: 20;
  background: #ffffff;
  display: flex; flex-direction: column;
}
.p-report-overlay-head {
  flex: none; padding: 12px 16px; border-bottom: 1px solid #e2e8f0;
  display: flex; align-items: center; justify-content: space-between; gap: 10px;
  background: #f8fbff;
}
.p-report-overlay-body {
  flex: 1; min-height: 0; overflow-y: auto; padding: 20px 24px 32px;
}

/* 6. 骨架占位 & 数据溯源条 & 智能追问芯片 */
.p-pending-block {
  display: flex; align-items: center; gap: 8px;
  padding: 10px 12px; border-radius: 10px; margin: 6px 0;
  background: linear-gradient(90deg, #f1f5f9 0%, #eef4ff 50%, #f1f5f9 100%);
  background-size: 200% 100%;
  animation: p-shimmer 1.6s infinite;
  color: #1e40af; font-size: 12px; font-weight: 500;
}
@keyframes p-shimmer { 0% { background-position: 200% 0; } 100% { background-position: -200% 0; } }

.p-provenance {
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed #e2e8f0;
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 5px;
  font-size: 11px;
  color: #64748b;
}
.p-prov-chip {
  display: inline-flex; align-items: center; gap: 4px;
  padding: 2px 7px; border-radius: 999px;
  background: #f8fafc; border: 1px solid #e2e8f0; color: #475569;
}
.p-msg-export-bar {
  display: flex; align-items: center; gap: 6px;
  margin-top: 8px;
}
.p-next-chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 8px; }
.p-next-chip {
  padding: 5px 10px; border-radius: 999px;
  background: #f8fbff; border: 1px solid #c7daff; color: #0e42d2;
  font-size: 12px; font-weight: 500; transition: all .15s;
}
.p-next-chip:hover { background: #165dff; border-color: #165dff; color: #fff; }

.p-err {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 9px 11px; border-radius: 10px;
  background: #fef2f2; border: 1px solid #fecaca; color: #b91c1c; font-size: 12.5px;
}
.p-err-actions { display: flex; gap: 6px; flex-shrink: 0; }
.p-msg.assistant.incomplete {
  border-color: #fcd34d;
  background: linear-gradient(180deg, #fffdf5 0%, #ffffff 42px);
}
.p-incomplete-banner {
  display: flex; align-items: center; gap: 7px; flex-wrap: wrap;
  padding: 6px 10px; border-radius: 9px; margin-bottom: 4px;
  background: #fffbeb; border: 1px solid #fde68a; color: #92400e;
  font-size: 12px; line-height: 1.45;
}
.p-incomplete-badge {
  display: inline-flex; align-items: center; flex: none;
  padding: 1px 7px; border-radius: 999px;
  background: #f59e0b; color: #ffffff;
  font-size: 11px; font-weight: 700; letter-spacing: .02em;
}
.p-incomplete-card {
  border: 1.5px dashed #f59e0b;
  border-radius: 12px;
  background: #fffdf7;
  padding: 12px 13px;
  margin: 6px 0;
}
.p-incomplete-card-head {
  display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap;
  margin-bottom: 6px;
}
.p-incomplete-tag {
  display: inline-flex; align-items: center; gap: 4px;
  font-size: 11px; font-weight: 700; color: #92400e;
  background: #fef3c7; border: 1px solid #fde68a;
  padding: 2px 8px; border-radius: 999px;
}
.p-incomplete-meta { font-size: 11px; color: #b45309; }
.p-incomplete-md {
  max-height: 300px; overflow-y: auto;
  padding: 8px 10px; border-radius: 8px;
  background: #ffffff; border: 1px solid #fef3c7;
  margin-top: 6px;
}
.p-incomplete-fade {
  margin-top: 6px; font-size: 11.5px; color: #b45309; font-style: italic;
}
.p-incomplete-steps {
  display: flex; flex-direction: column; gap: 4px;
  padding: 8px 10px; border-radius: 9px;
  background: #fffbeb; border: 1px solid #fde68a;
  font-size: 12px; color: #78350f;
}
.p-incomplete-step-title { font-weight: 700; color: #92400e; margin-top: 2px; }
.p-incomplete-step-row { display: flex; align-items: flex-start; gap: 6px; }
.p-incomplete-foot {
  display: flex; align-items: center; justify-content: space-between; gap: 10px; flex-wrap: wrap;
  padding: 8px 10px; border-radius: 10px; margin-top: 4px;
  background: #fffbeb; border: 1px solid #fde68a; color: #92400e; font-size: 12px;
}
.p-incomplete-prompt {
  color: #78350f; font-size: 11.5px;
  overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 260px;
}
.p-live-status.inline-foot { margin-top: 6px; align-self: flex-start; }

/* 底部输入区 */
.p-foot {
  flex: none;
  padding: 10px 14px 12px;
  background: #ffffff;
  border-top: 1px solid #edf2f7;
}
.p-ctx-row {
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  margin-bottom: 7px; font-size: 11.5px; color: #475569;
}
.p-ctx-toggle {
  display: inline-flex; align-items: center; gap: 6px;
  padding: 3px 9px; border-radius: 999px;
  background: #f1f5f9; border: 1px solid #e2e8f0; color: #334155;
  max-width: 100%; overflow: hidden; text-overflow: ellipsis; white-space: nowrap;
}
.p-ctx-toggle.on { background: #eef4ff; border-color: #c7daff; color: #0e42d2; }
.p-composer {
  display: flex; align-items: flex-end; gap: 8px;
  border: 1.5px solid #cbd5e1; border-radius: 13px; padding: 7px 8px 7px 12px;
  background: #ffffff; transition: border-color .15s, box-shadow .15s;
}
.p-composer:focus-within { border-color: #165dff; box-shadow: 0 0 0 3px rgba(22, 93, 255, .12); }
.p-input {
  flex: 1; border: 0; outline: 0; resize: none; background: transparent;
  font-family: inherit; font-size: 13.5px; line-height: 1.5; color: #0f172a;
  min-height: 24px; max-height: 110px; padding: 2px 0;
}
.p-send {
  width: 34px; height: 34px; border-radius: 10px; flex: none;
  background: #165dff; color: #fff; display: grid; place-items: center;
  transition: background .15s, transform .15s;
}
.p-send:hover:not(:disabled) { background: #0e42d2; }
.p-send.stop { background: #ef4444; }
.p-send.stop:hover { background: #dc2626; }
.p-disclaimer {
  margin-top: 6px;
  text-align: center;
  font-size: 11px;
  line-height: 1.4;
  color: #94a3b8;
  user-select: none;
}

/* Toast 提示 */
.p-toast {
  position: absolute; left: 50%; bottom: 96px; transform: translateX(-50%);
  z-index: 30; padding: 7px 14px; border-radius: 999px;
  background: rgba(15, 23, 42, .9); color: #fff; font-size: 12px; font-weight: 500;
  pointer-events: none; opacity: 0; transition: opacity .2s;
}
.p-toast.show { opacity: 1; }
`;
