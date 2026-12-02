import { markdownToDocx } from '../lib/docx';
import { marked, type Token, type Tokens } from 'marked';
import { renderChartSvg, resolveKeys } from './charts';
import type { AssistantPart, ChartSpec, KpiItem, ReportSpec, TableColumn } from './protocol';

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
  if (report.markdown.trim()) {
    lines.push('\n' + report.markdown.trim());
  }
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

/** 把任意包含正文/指标/图表/表格的助手回复整理成 ReportSpec，方便直接导出 Word 或 PDF。 */
export function messageToReportSpec(parts: AssistantPart[], fallbackTitle: string): ReportSpec {
  const kpis: KpiItem[] = [];
  const charts: ChartSpec[] = [];
  const mdChunks: string[] = [];
  for (const p of parts) {
    if (p.kind === 'markdown' && p.text.trim()) {
      mdChunks.push(p.text.trim());
    } else if (p.kind === 'kpi') {
      kpis.push(...p.items);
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
      mdChunks.push(`${p.spec.title ? `### ${p.spec.title}\n\n` : ''}| ${head} |\n| ${sep} |\n${body ? body.split('\n').map((l) => `| ${l} |`).join('\n') : ''}`);
    }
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

export function exportReportDocx(report: ReportSpec): void {
  const md = reportToMarkdown(report);
  const blob = markdownToDocx(md);
  triggerDownload(`${report.title || '分析报告'}.docx`, blob);
}

export function exportReportMarkdown(report: ReportSpec): void {
  const md = reportToMarkdown(report);
  triggerDownload(`${report.title || '分析报告'}.md`, new Blob([md], { type: 'text/markdown;charset=utf-8' }));
}

// ==================== 零依赖纯前端 A4 多页 PDF 1.4 导出引擎（原生中文清晰渲染，绝不弹打印框） ====================

const PDF_PAGE_W = 1190; // A4 @ 144 DPI (595.28pt * 2)
const PDF_PAGE_H = 1684; // A4 @ 144 DPI (841.89pt * 2)
const PDF_PT_W = 595.28;
const PDF_PT_H = 841.89;
const PDF_MARGIN_X = 76;
const PDF_MARGIN_TOP = 84;
const PDF_MARGIN_BOTTOM = 92;
const PDF_CONTENT_W = PDF_PAGE_W - PDF_MARGIN_X * 2;
const PDF_FONT = '-apple-system, BlinkMacSystemFont, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", "Noto Sans CJK SC", "Noto Sans SC", sans-serif';
const PDF_MONO = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace';

function roundRect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number): void {
  const rr = Math.min(r, w / 2, h / 2);
  ctx.beginPath();
  ctx.moveTo(x + rr, y);
  ctx.arcTo(x + w, y, x + w, y + h, rr);
  ctx.arcTo(x + w, y + h, x, y + h, rr);
  ctx.arcTo(x, y + h, x, y, rr);
  ctx.arcTo(x, y, x + w, y, rr);
  ctx.closePath();
}

function wrapTextLines(ctx: CanvasRenderingContext2D, text: string, maxWidth: number): string[] {
  const out: string[] = [];
  const paragraphs = text.replace(/\r\n/g, '\n').split('\n');
  for (const para of paragraphs) {
    if (!para) {
      out.push('');
      continue;
    }
    let line = '';
    for (const ch of para) {
      const test = line + ch;
      if (ctx.measureText(test).width > maxWidth && line.length > 0) {
        out.push(line);
        line = ch;
      } else {
        line = test;
      }
    }
    if (line) out.push(line);
  }
  return out;
}

function stripInlineMd(raw: string): string {
  return raw
    .replace(/!\[([^\]]*)\]\([^)]+\)/g, '$1')
    .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    .replace(/`([^`]+)`/g, '$1')
    .replace(/\*\*([^*]+)\*\*/g, '$1')
    .replace(/__([^_]+)__/g, '$1')
    .replace(/\*([^*]+)\*/g, '$1')
    .replace(/~~([^~]+)~~/g, '$1')
    .replace(/<[^>]+>/g, '')
    .trim();
}

function rasterizeSvg(svgHtml: string): Promise<HTMLImageElement | null> {
  return new Promise((resolve) => {
    try {
      const normalized = svgHtml.includes('xmlns=')
        ? svgHtml
        : svgHtml.replace('<svg', '<svg xmlns="http://www.w3.org/2000/svg"');
      const blob = new Blob([normalized], { type: 'image/svg+xml;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const img = new Image();
      const timer = setTimeout(() => {
        URL.revokeObjectURL(url);
        resolve(null);
      }, 2500);
      img.onload = () => {
        clearTimeout(timer);
        URL.revokeObjectURL(url);
        resolve(img);
      };
      img.onerror = () => {
        clearTimeout(timer);
        URL.revokeObjectURL(url);
        resolve(null);
      };
      img.src = url;
    } catch {
      resolve(null);
    }
  });
}

class A4PdfLayout {
  readonly pages: HTMLCanvasElement[] = [];
  private ctx!: CanvasRenderingContext2D;
  y = PDF_MARGIN_TOP;
  readonly maxY = PDF_PAGE_H - PDF_MARGIN_BOTTOM;

  constructor(private readonly reportTitle: string) {
    this.newPage(true);
  }

  private newPage(isFirst = false): void {
    const canvas = document.createElement('canvas');
    canvas.width = PDF_PAGE_W;
    canvas.height = PDF_PAGE_H;
    const ctx = canvas.getContext('2d')!;
    ctx.fillStyle = '#ffffff';
    ctx.fillRect(0, 0, PDF_PAGE_W, PDF_PAGE_H);
    ctx.textBaseline = 'top';
    if (isFirst) {
      // 首页顶部品牌装饰条（Tech Blue）
      const grad = ctx.createLinearGradient(0, 0, PDF_PAGE_W, 0);
      grad.addColorStop(0, '#165dff');
      grad.addColorStop(1, '#3b82f6');
      ctx.fillStyle = grad;
      ctx.fillRect(0, 0, PDF_PAGE_W, 10);
    } else {
      // 续页顶部精简页眉
      ctx.font = `500 17px ${PDF_FONT}`;
      ctx.fillStyle = '#94a3b8';
      ctx.fillText(this.reportTitle.slice(0, 46), PDF_MARGIN_X, 34);
      ctx.strokeStyle = '#eef2f7';
      ctx.lineWidth = 1.5;
      ctx.beginPath();
      ctx.moveTo(PDF_MARGIN_X, 62);
      ctx.lineTo(PDF_PAGE_W - PDF_MARGIN_X, 62);
      ctx.stroke();
    }
    this.pages.push(canvas);
    this.ctx = ctx;
    this.y = isFirst ? PDF_MARGIN_TOP : 82;
  }

  ensureSpace(needH: number): void {
    if (this.y + needH > this.maxY && this.y > PDF_MARGIN_TOP + 20) {
      this.newPage(false);
    }
  }

  drawHeader(title: string, subtitle?: string): void {
    const ctx = this.ctx;
    ctx.font = `700 40px ${PDF_FONT}`;
    ctx.fillStyle = '#0f172a';
    const titleLines = wrapTextLines(ctx, title || '数据分析报告', PDF_CONTENT_W);
    for (const line of titleLines) {
      ctx.fillText(line, PDF_MARGIN_X, this.y);
      this.y += 54;
    }
    if (subtitle) {
      ctx.font = `400 20px ${PDF_FONT}`;
      ctx.fillStyle = '#64748b';
      const subLines = wrapTextLines(ctx, subtitle, PDF_CONTENT_W);
      for (const line of subLines) {
        ctx.fillText(line, PDF_MARGIN_X, this.y);
        this.y += 30;
      }
    }
    this.y += 10;
    ctx.strokeStyle = '#e2e8f0';
    ctx.lineWidth = 2;
    ctx.beginPath();
    ctx.moveTo(PDF_MARGIN_X, this.y);
    ctx.lineTo(PDF_PAGE_W - PDF_MARGIN_X, this.y);
    ctx.stroke();
    this.y += 24;
  }

  drawCallout(label: string, text: string): void {
    const ctx = this.ctx;
    ctx.font = `400 21px ${PDF_FONT}`;
    const lines = wrapTextLines(ctx, text, PDF_CONTENT_W - 52);
    const boxH = 26 + (label ? 30 : 0) + lines.length * 32 + 16;
    this.ensureSpace(boxH);
    const c = this.ctx;
    roundRect(c, PDF_MARGIN_X, this.y, PDF_CONTENT_W, boxH, 14);
    c.fillStyle = '#eff5ff';
    c.fill();
    c.strokeStyle = '#cfe0ff';
    c.lineWidth = 1.5;
    c.stroke();
    roundRect(c, PDF_MARGIN_X, this.y, 7, boxH, 4);
    c.fillStyle = '#165dff';
    c.fill();

    let ty = this.y + 18;
    if (label) {
      c.font = `700 20px ${PDF_FONT}`;
      c.fillStyle = '#0e42d2';
      c.fillText(label, PDF_MARGIN_X + 24, ty);
      ty += 30;
    }
    c.font = `400 21px ${PDF_FONT}`;
    c.fillStyle = '#1e293b';
    for (const line of lines) {
      c.fillText(line, PDF_MARGIN_X + 24, ty);
      ty += 32;
    }
    this.y += boxH + 22;
  }

  drawKpis(kpis: KpiItem[]): void {
    if (!kpis.length) return;
    const cols = Math.min(kpis.length, kpis.length <= 2 ? kpis.length : kpis.length === 4 ? 4 : 3);
    const gap = 16;
    const cardW = (PDF_CONTENT_W - gap * (cols - 1)) / cols;
    const cardH = 126;

    for (let start = 0; start < kpis.length; start += cols) {
      const slice = kpis.slice(start, start + cols);
      this.ensureSpace(cardH + 16);
      const ctx = this.ctx;
      slice.forEach((k, idx) => {
        const cx = PDF_MARGIN_X + idx * (cardW + gap);
        const cy = this.y;
        roundRect(ctx, cx, cy, cardW, cardH, 14);
        ctx.fillStyle = '#f8fafc';
        ctx.fill();
        ctx.strokeStyle = '#e2e8f0';
        ctx.lineWidth = 1.5;
        ctx.stroke();

        ctx.font = `500 18px ${PDF_FONT}`;
        ctx.fillStyle = '#64748b';
        ctx.fillText(k.label.slice(0, 18), cx + 18, cy + 16);

        ctx.font = `700 32px ${PDF_FONT}`;
        ctx.fillStyle = '#0f172a';
        const valText = k.value.slice(0, 14);
        ctx.fillText(valText, cx + 18, cy + 48);
        const valW = ctx.measureText(valText).width;
        if (k.unit) {
          ctx.font = `500 17px ${PDF_FONT}`;
          ctx.fillStyle = '#64748b';
          ctx.fillText(k.unit.slice(0, 8), cx + 22 + valW, cy + 60);
        }
        const foot = k.delta || k.note || '';
        if (foot) {
          ctx.font = `600 17px ${PDF_FONT}`;
          ctx.fillStyle = k.trend === 'up' ? '#059669' : k.trend === 'down' ? '#dc2626' : '#64748b';
          ctx.fillText(foot.slice(0, 22), cx + 18, cy + 92);
        }
      });
      this.y += cardH + 20;
    }
  }

  async drawChart(chart: ChartSpec): Promise<void> {
    const svg = renderChartSvg(chart);
    const img = await rasterizeSvg(svg);
    if (!img) return;
    const natW = img.naturalWidth || 520;
    const natH = img.naturalHeight || 228;
    const drawW = Math.min(PDF_CONTENT_W - 40, 960);
    const drawH = Math.round((drawW * natH) / natW);
    const boxH = drawH + 74;
    this.ensureSpace(boxH + 12);
    const ctx = this.ctx;
    roundRect(ctx, PDF_MARGIN_X, this.y, PDF_CONTENT_W, boxH, 14);
    ctx.fillStyle = '#ffffff';
    ctx.fill();
    ctx.strokeStyle = '#e2e8f0';
    ctx.lineWidth = 1.5;
    ctx.stroke();

    ctx.font = `700 22px ${PDF_FONT}`;
    ctx.fillStyle = '#0f172a';
    ctx.fillText((chart.title || '统计图表').slice(0, 48), PDF_MARGIN_X + 20, this.y + 18);
    if (chart.subtitle) {
      ctx.font = `400 16px ${PDF_FONT}`;
      ctx.fillStyle = '#64748b';
      const tw = ctx.measureText((chart.title || '统计图表').slice(0, 48)).width;
      ctx.fillText(chart.subtitle.slice(0, 30), PDF_MARGIN_X + 34 + tw, this.y + 23);
    }
    const imgX = PDF_MARGIN_X + Math.round((PDF_CONTENT_W - drawW) / 2);
    ctx.drawImage(img, imgX, this.y + 54, drawW, drawH);
    this.y += boxH + 22;
  }

  drawMarkdown(md: string): void {
    if (!md.trim()) return;
    const tokens = marked.lexer(md, { gfm: true });
    for (const tok of tokens) {
      this.drawToken(tok);
    }
  }

  private drawToken(tok: Token): void {
    if (tok.type === 'space') return;
    if (tok.type === 'heading') {
      const h = tok as Tokens.Heading;
      const text = stripInlineMd(h.text);
      const size = h.depth === 1 ? 30 : h.depth === 2 ? 26 : 22;
      const lineH = size + 12;
      this.ensureSpace(lineH + 64); // 避免孤行标题
      this.y += h.depth <= 2 ? 12 : 6;
      const ctx = this.ctx;
      ctx.font = `700 ${size}px ${PDF_FONT}`;
      ctx.fillStyle = '#0f172a';
      for (const line of wrapTextLines(ctx, text, PDF_CONTENT_W)) {
        this.ensureSpace(lineH);
        this.ctx.font = `700 ${size}px ${PDF_FONT}`;
        this.ctx.fillStyle = '#0f172a';
        this.ctx.fillText(line, PDF_MARGIN_X, this.y);
        this.y += lineH;
      }
      if (h.depth <= 2) {
        this.ctx.strokeStyle = '#e8edf5';
        this.ctx.lineWidth = 1.5;
        this.ctx.beginPath();
        this.ctx.moveTo(PDF_MARGIN_X, this.y + 2);
        this.ctx.lineTo(PDF_PAGE_W - PDF_MARGIN_X, this.y + 2);
        this.ctx.stroke();
        this.y += 14;
      } else {
        this.y += 6;
      }
      return;
    }

    if (tok.type === 'paragraph') {
      const p = tok as Tokens.Paragraph;
      const text = stripInlineMd(p.text);
      if (!text) return;
      this.ctx.font = `400 21px ${PDF_FONT}`;
      const lines = wrapTextLines(this.ctx, text, PDF_CONTENT_W);
      for (const line of lines) {
        this.ensureSpace(34);
        this.ctx.font = `400 21px ${PDF_FONT}`;
        this.ctx.fillStyle = '#334155';
        this.ctx.fillText(line, PDF_MARGIN_X, this.y);
        this.y += 33;
      }
      this.y += 10;
      return;
    }

    if (tok.type === 'list') {
      const list = tok as Tokens.List;
      list.items.forEach((item, idx) => {
        const bullet = list.ordered ? `${idx + 1}.` : '•';
        const text = stripInlineMd(item.text);
        this.ctx.font = `400 20px ${PDF_FONT}`;
        const lines = wrapTextLines(this.ctx, text, PDF_CONTENT_W - 34);
        lines.forEach((line, li) => {
          this.ensureSpace(32);
          this.ctx.font = li === 0 ? `700 20px ${PDF_FONT}` : `400 20px ${PDF_FONT}`;
          if (li === 0) {
            this.ctx.fillStyle = '#165dff';
            this.ctx.fillText(bullet, PDF_MARGIN_X + 6, this.y);
          }
          this.ctx.font = `400 20px ${PDF_FONT}`;
          this.ctx.fillStyle = '#334155';
          this.ctx.fillText(line, PDF_MARGIN_X + 34, this.y);
          this.y += 31;
        });
        this.y += 4;
      });
      this.y += 8;
      return;
    }

    if (tok.type === 'blockquote') {
      const bq = tok as Tokens.Blockquote;
      const text = stripInlineMd(bq.text);
      if (text) this.drawCallout('', text);
      return;
    }

    if (tok.type === 'code') {
      const code = tok as Tokens.Code;
      this.ctx.font = `400 17px ${PDF_MONO}`;
      const lines = wrapTextLines(this.ctx, code.text, PDF_CONTENT_W - 36).slice(0, 40);
      const boxH = lines.length * 25 + 24;
      this.ensureSpace(Math.min(boxH, 240));
      roundRect(this.ctx, PDF_MARGIN_X, this.y, PDF_CONTENT_W, boxH, 10);
      this.ctx.fillStyle = '#f8fafc';
      this.ctx.fill();
      this.ctx.strokeStyle = '#e2e8f0';
      this.ctx.lineWidth = 1.5;
      this.ctx.stroke();
      let cy = this.y + 12;
      this.ctx.font = `400 17px ${PDF_MONO}`;
      this.ctx.fillStyle = '#1e293b';
      for (const line of lines) {
        if (cy + 25 > this.maxY) {
          this.newPage(false);
          cy = this.y;
          this.ctx.font = `400 17px ${PDF_MONO}`;
          this.ctx.fillStyle = '#1e293b';
        }
        this.ctx.fillText(line, PDF_MARGIN_X + 18, cy);
        cy += 25;
      }
      this.y = cy + 20;
      return;
    }

    if (tok.type === 'table') {
      const tbl = tok as Tokens.Table;
      const headers = tbl.header.map((c) => stripInlineMd(c.text));
      const rows = tbl.rows.map((r) => r.map((c) => stripInlineMd(c.text)));
      this.drawTable(headers, rows);
      return;
    }

    if (tok.type === 'hr') {
      this.ensureSpace(24);
      this.ctx.strokeStyle = '#e2e8f0';
      this.ctx.lineWidth = 1.5;
      this.ctx.beginPath();
      this.ctx.moveTo(PDF_MARGIN_X, this.y + 8);
      this.ctx.lineTo(PDF_PAGE_W - PDF_MARGIN_X, this.y + 8);
      this.ctx.stroke();
      this.y += 22;
    }
  }

  private drawTable(headers: string[], rows: string[][]): void {
    const colCount = Math.max(headers.length, rows[0]?.length ?? 0);
    if (!colCount) return;
    const colW = PDF_CONTENT_W / colCount;
    const padX = 12;
    const padY = 10;

    const drawRow = (cells: string[], isHeader: boolean, zebra: boolean) => {
      this.ctx.font = `${isHeader ? '700' : '400'} 18px ${PDF_FONT}`;
      const wrapped = cells.map((c) => wrapTextLines(this.ctx, c || '-', colW - padX * 2));
      const maxLines = Math.max(1, ...wrapped.map((w) => w.length));
      const rowH = maxLines * 25 + padY * 2;
      if (!isHeader && this.y + rowH > this.maxY) {
        this.newPage(false);
        drawRow(headers, true, false);
      } else if (isHeader) {
        this.ensureSpace(rowH + 46);
      }
      const ctx = this.ctx;
      ctx.fillStyle = isHeader ? '#f1f5f9' : zebra ? '#fafbfd' : '#ffffff';
      ctx.fillRect(PDF_MARGIN_X, this.y, PDF_CONTENT_W, rowH);
      ctx.strokeStyle = '#e2e8f0';
      ctx.lineWidth = 1.2;
      ctx.strokeRect(PDF_MARGIN_X, this.y, PDF_CONTENT_W, rowH);
      ctx.font = `${isHeader ? '700' : '400'} 18px ${PDF_FONT}`;
      ctx.fillStyle = isHeader ? '#0f172a' : '#334155';
      for (let i = 0; i < colCount; i++) {
        const cx = PDF_MARGIN_X + i * colW;
        if (i > 0) {
          ctx.beginPath();
          ctx.moveTo(cx, this.y);
          ctx.lineTo(cx, this.y + rowH);
          ctx.stroke();
        }
        const lines = wrapped[i] ?? ['-'];
        lines.forEach((line, li) => {
          ctx.fillText(line, cx + padX, this.y + padY + li * 25);
        });
      }
      this.y += rowH;
    };

    drawRow(headers, true, false);
    rows.forEach((r, idx) => drawRow(r, false, idx % 2 === 1));
    this.y += 18;
  }

  finalizeFooters(): void {
    const total = this.pages.length;
    this.pages.forEach((canvas, idx) => {
      const ctx = canvas.getContext('2d')!;
      ctx.strokeStyle = '#eef2f7';
      ctx.lineWidth = 1.5;
      ctx.beginPath();
      ctx.moveTo(PDF_MARGIN_X, PDF_PAGE_H - 64);
      ctx.lineTo(PDF_PAGE_W - PDF_MARGIN_X, PDF_PAGE_H - 64);
      ctx.stroke();

      ctx.font = `400 16px ${PDF_FONT}`;
      ctx.fillStyle = '#94a3b8';
      ctx.textBaseline = 'top';
      ctx.fillText('Pallas 应用 AI 助手 · 结构化分析报告', PDF_MARGIN_X, PDF_PAGE_H - 48);
      const pgLabel = `第 ${idx + 1} / ${total} 页`;
      const pw = ctx.measureText(pgLabel).width;
      ctx.fillText(pgLabel, PDF_PAGE_W - PDF_MARGIN_X - pw, PDF_PAGE_H - 48);
    });
  }
}

function dataUrlToBytes(dataUrl: string): Uint8Array {
  const b64 = dataUrl.slice(dataUrl.indexOf(',') + 1);
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

/** 将多页 A4 Canvas 打包成标准 ISO-32000 PDF 1.4 二进制文件（/DCTDecode，所有阅读器原生支持）。 */
function canvasesToPdfBlob(pages: HTMLCanvasElement[]): Blob {
  const enc = new TextEncoder();
  const chunks: Uint8Array[] = [];
  let offset = 0;
  const pushStr = (s: string) => {
    const b = enc.encode(s);
    chunks.push(b);
    offset += b.length;
  };
  const pushBytes = (b: Uint8Array) => {
    chunks.push(b);
    offset += b.length;
  };

  pushStr('%PDF-1.4\n%\xFF\xFF\xFF\xFF\n');

  const offsets: number[] = [0]; // obj 0 free
  const pageIds = pages.map((_, i) => 3 + i * 3);

  // 1: Catalog
  offsets.push(offset);
  pushStr('1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n');

  // 2: Pages
  offsets.push(offset);
  pushStr(`2 0 obj\n<< /Type /Pages /Kids [${pageIds.map((id) => `${id} 0 R`).join(' ')}] /Count ${pages.length} >>\nendobj\n`);

  pages.forEach((canvas, i) => {
    const pObj = 3 + i * 3;
    const imgObj = pObj + 1;
    const cntObj = pObj + 2;
    const jpeg = dataUrlToBytes(canvas.toDataURL('image/jpeg', 0.92));
    const content = `q\n${PDF_PT_W.toFixed(2)} 0 0 ${PDF_PT_H.toFixed(2)} 0 0 cm\n/Im0 Do\nQ\n`;

    // Page
    offsets.push(offset);
    pushStr(
      `${pObj} 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 ${PDF_PT_W.toFixed(2)} ${PDF_PT_H.toFixed(2)}] ` +
        `/Resources << /XObject << /Im0 ${imgObj} 0 R >> >> /Contents ${cntObj} 0 R >>\nendobj\n`,
    );

    // Image XObject
    offsets.push(offset);
    pushStr(
      `${imgObj} 0 obj\n<< /Type /XObject /Subtype /Image /Width ${canvas.width} /Height ${canvas.height} ` +
        `/ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${jpeg.length} >>\nstream\n`,
    );
    pushBytes(jpeg);
    pushStr('\nendstream\nendobj\n');

    // Content Stream
    offsets.push(offset);
    pushStr(`${cntObj} 0 obj\n<< /Length ${content.length} >>\nstream\n${content}endstream\nendobj\n`);
  });

  const xrefOffset = offset;
  pushStr(`xref\n0 ${offsets.length}\n0000000000 65535 f \n`);
  for (let i = 1; i < offsets.length; i++) {
    pushStr(`${String(offsets[i]).padStart(10, '0')} 00000 n \n`);
  }
  pushStr(`trailer\n<< /Size ${offsets.length} /Root 1 0 R >>\nstartxref\n${xrefOffset}\n%%EOF\n`);

  const merged = new Uint8Array(offset);
  let cursor = 0;
  for (const c of chunks) {
    merged.set(c, cursor);
    cursor += c.length;
  }
  return new Blob([merged], { type: 'application/pdf' });
}

/** 构造真实 A4 多页 PDF Blob（含 KPI 卡、嵌入高清 SVG 图表、Markdown 正文与表格），直接下载不弹打印框。 */
export async function buildReportPdfBlob(report: ReportSpec): Promise<Blob> {
  const layout = new A4PdfLayout(report.title || '数据分析报告');
  layout.drawHeader(report.title || '数据分析报告', report.subtitle);
  if (report.summary) layout.drawCallout('执行摘要', report.summary);
  if (report.kpis?.length) layout.drawKpis(report.kpis);
  if (report.charts?.length) {
    for (const c of report.charts) {
      await layout.drawChart(c);
    }
  }
  if (report.markdown) layout.drawMarkdown(report.markdown);
  layout.finalizeFooters();
  return canvasesToPdfBlob(layout.pages);
}

export async function exportReportPdf(report: ReportSpec): Promise<void> {
  const blob = await buildReportPdfBlob(report);
  triggerDownload(`${report.title || '分析报告'}.pdf`, blob);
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
