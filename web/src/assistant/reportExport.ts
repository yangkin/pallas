import { markdownToDocx } from '../lib/docx';
import { marked } from 'marked';
import DOMPurify from 'dompurify';
import { renderChartSvg, resolveKeys } from './charts';
import type { ReportSpec, TableColumn } from './protocol';

function triggerDownload(filename: string, blob: Blob): void {
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename.replace(/[\\/:*?"<>|]+/g, '-');
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1500);
}

/** 组装完整 Markdown 研报（含标题、摘要、核心 KPI 表、正文、图表数据表），供 Word 与 Markdown 导出共用。 */
export function reportToMarkdown(report: ReportSpec): string {
  const lines: string[] = [];
  lines.push(`# ${report.title}`);
  if (report.subtitle) lines.push(`\n> ${report.subtitle}`);
  if (report.summary) lines.push(`\n**执行摘要**：${report.summary}`);
  if (report.kpis?.length) {
    lines.push('\n## 核心指标概览\n');
    lines.push('| 指标 | 数值 | 变动 | 说明 |');
    lines.push('| --- | --- | --- | --- |');
    for (const k of report.kpis) {
      const val = `${k.value}${k.unit ? ' ' + k.unit : ''}`;
      lines.push(`| ${k.label} | ${val} | ${k.delta ?? '-'} | ${k.note ?? '-'} |`);
    }
  }
  lines.push('\n' + report.markdown.trim());
  if (report.charts?.length) {
    lines.push('\n## 附录：图表数据明细');
    for (const c of report.charts) {
      const { xKey, yKey } = resolveKeys(c);
      lines.push(`\n### ${c.title || '数据明细'}${c.unit ? `（${c.unit}）` : ''}\n`);
      lines.push(`| ${xKey} | ${yKey} |`);
      lines.push('| --- | --- |');
      for (const row of c.data) {
        lines.push(`| ${String(row[xKey] ?? '')} | ${String(row[yKey] ?? '')} |`);
      }
    }
  }
  return lines.join('\n') + '\n';
}

export function exportReportDocx(report: ReportSpec): void {
  const md = reportToMarkdown(report);
  const blob = markdownToDocx(md);
  triggerDownload(`${report.title || '分析报告'}.docx`, blob);
}

export function exportReportMarkdown(report: ReportSpec): void {
  const md = reportToMarkdown(report);
  triggerDownload(`${report.title || '分析报告'}.md`, new Blob([md], { type: 'text/markdown;charset=utf-8' }));
}

export function exportReportPrintPdf(report: ReportSpec): void {
  const w = window.open('', '_blank', 'width=920,height=860');
  if (!w) return;
  const kpiHtml = report.kpis?.length
    ? `<div class="kpis">${report.kpis
        .map(
          (k) =>
            `<div class="kpi"><div class="kl">${esc(k.label)}</div><div class="kv">${esc(k.value)}<span>${esc(k.unit ?? '')}</span></div>${k.delta ? `<div class="kd ${k.trend ?? ''}">${esc(k.delta)}</div>` : ''}</div>`,
        )
        .join('')}</div>`
    : '';
  const chartsHtml = report.charts?.length
    ? report.charts
        .map(
          (c) =>
            `<div class="chart-box"><h4>${esc(c.title || '统计图表')}</h4>${renderChartSvg(c)}</div>`,
        )
        .join('')
    : '';
  const bodyHtml = DOMPurify.sanitize(marked.parse(report.markdown, { gfm: true, breaks: true }) as string);

  w.document.write(`<!doctype html><html lang="zh-CN"><head><meta charset="utf-8"><title>${esc(report.title)}</title>
  <style>
    @page{size:A4;margin:16mm 14mm}
    body{font-family:-apple-system,BlinkMacSystemFont,"PingFang SC","Microsoft YaHei",sans-serif;color:#0f172a;line-height:1.7;max-width:780px;margin:0 auto;padding:24px;font-size:13.5px}
    h1{font-size:22px;margin:0 0 6px;color:#0f172a}
    .sub{color:#64748b;font-size:12.5px;margin-bottom:14px}
    .sum{background:#eef4ff;border-left:4px solid #165dff;padding:10px 14px;border-radius:8px;margin:12px 0 18px;font-size:13px}
    .kpis{display:grid;grid-template-columns:repeat(auto-fit,minmax(140px,1fr));gap:10px;margin:14px 0 20px}
    .kpi{border:1px solid #e2e8f0;border-radius:10px;padding:10px 12px;background:#f8fafc}
    .kl{font-size:11.5px;color:#64748b}.kv{font-size:20px;font-weight:700;color:#0f172a;font-variant-numeric:tabular-nums}.kv span{font-size:12px;font-weight:500;color:#64748b;margin-left:3px}
    .kd{font-size:11.5px;font-weight:600;margin-top:2px}.kd.up{color:#059669}.kd.down{color:#dc2626}
    .chart-box{border:1px solid #e2e8f0;border-radius:10px;padding:12px 14px;margin:14px 0;break-inside:avoid}
    .chart-box h4{margin:0 0 8px;font-size:13.5px}
    .chart-box svg{width:100%;height:auto;display:block}
    table{width:100%;border-collapse:collapse;margin:12px 0;font-size:12.5px}
    th,td{border:1px solid #e2e8f0;padding:6px 10px;text-align:left}
    th{background:#f8fafc;font-weight:600}
    h2{font-size:16px;margin:20px 0 8px;padding-bottom:4px;border-bottom:1px solid #e2e8f0}
    h3{font-size:14px;margin:14px 0 6px}
    @media print{.no-print{display:none}}
  </style></head><body>
    <div class="no-print" style="text-align:right;margin-bottom:12px">
      <button onclick="window.print()" style="background:#165dff;color:#fff;border:0;border-radius:8px;padding:7px 14px;font-size:13px;cursor:pointer">打印 / 另存为 PDF</button>
    </div>
    <h1>${esc(report.title)}</h1>
    ${report.subtitle ? `<div class="sub">${esc(report.subtitle)}</div>` : ''}
    ${report.summary ? `<div class="sum"><b>执行摘要：</b>${esc(report.summary)}</div>` : ''}
    ${kpiHtml}${chartsHtml}<div class="md">${bodyHtml}</div>
  </body></html>`);
  w.document.close();
  setTimeout(() => { try { w.print(); } catch { /* ignore */ } }, 350);
}

/** 导出 UTF-8 带 BOM 的 CSV，双击即可在 Excel 正确打开中文。 */
export function exportTableCsv(title: string, columns: TableColumn[], rows: Record<string, unknown>[]): void {
  const cell = (v: unknown) => {
    const s = String(v ?? '').replace(/\r?\n/g, ' ');
    return /[",]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const header = columns.map((c) => cell(c.label)).join(',');
  const body = rows.map((r) => columns.map((c) => cell(r[c.key])).join(',')).join('\r\n');
  const bom = '\uFEFF';
  triggerDownload(`${title || '数据明细'}.csv`, new Blob([bom + header + '\r\n' + body], { type: 'text/csv;charset=utf-8' }));
}

function esc(s: string): string {
  return s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}
