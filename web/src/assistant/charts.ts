import type { ChartSpec } from './protocol';

/**
 * 零依赖矢量 SVG 图表引擎（Pallas 科技蓝视觉体系）：
 * 支持 bar（柱状图）/ line（折线图）/ area（面积图）/ donut（环形占比）/ hbar（横向排行条）
 * 并提供 SVG → 2x 高清 PNG 导出能力。
 */

const PALETTE = ['#165DFF', '#0FC6C2', '#722ED1', '#FF7D00', '#00B42A', '#F53F3F', '#3491FA', '#F7BA1E'];

function esc(s: unknown): string {
  return String(s ?? '').replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;');
}

function toNum(v: unknown): number {
  if (typeof v === 'number') return Number.isFinite(v) ? v : 0;
  const cleaned = String(v ?? '').replace(/[,￥¥$%\s]/g, '');
  const n = Number(cleaned);
  return Number.isFinite(n) ? n : 0;
}

export function fmtNum(n: number): string {
  const abs = Math.abs(n);
  if (abs >= 1e8) return (n / 1e8).toFixed(2).replace(/\.00$/, '') + '亿';
  if (abs >= 1e4) return (n / 1e4).toFixed(1).replace(/\.0$/, '') + '万';
  if (Number.isInteger(n)) return n.toLocaleString('zh-CN');
  return Number(n.toFixed(2)).toLocaleString('zh-CN');
}

export function resolveKeys(spec: ChartSpec): { xKey: string; yKey: string } {
  const first = spec.data[0] || {};
  const keys = Object.keys(first);
  let xKey = spec.xKey && spec.xKey in first ? spec.xKey : '';
  let yKey = spec.yKey && spec.yKey in first ? spec.yKey : '';
  if (!xKey) {
    xKey = keys.find((k) => typeof first[k] === 'string') ?? keys[0] ?? 'name';
  }
  if (!yKey) {
    yKey = keys.find((k) => k !== xKey && (typeof first[k] === 'number' || !Number.isNaN(Number(String(first[k] ?? '').replace(/[,%]/g, ''))))) ?? keys[1] ?? keys[0] ?? 'value';
  }
  return { xKey, yKey };
}

export function renderChartSvg(spec: ChartSpec): string {
  if (!spec.data.length) return '';
  const { xKey, yKey } = resolveKeys(spec);
  const pts = spec.data.map((d) => ({
    label: String(d[xKey] ?? ''),
    value: toNum(d[yKey]),
  }));
  const unit = spec.unit ? ` ${spec.unit}` : '';

  if (spec.type === 'donut') return renderDonut(pts, unit);
  if (spec.type === 'hbar') return renderHbar(pts, unit);
  if (spec.type === 'line' || spec.type === 'area') return renderLine(pts, unit, spec.type === 'area');
  return renderBar(pts, unit);
}

function niceAxisMax(rawMax: number): number {
  const target = Math.max(rawMax * 1.12, 1);
  const rawStep = target / 4;
  const mag = Math.pow(10, Math.floor(Math.log10(rawStep)));
  const norm = rawStep / mag;
  const step = (norm <= 1 ? 1 : norm <= 2 ? 2 : norm <= 2.5 ? 2.5 : norm <= 5 ? 5 : 10) * mag;
  return step * 4;
}

function renderBar(pts: { label: string; value: number }[], unit: string): string {
  const W = 520, H = 228;
  const padL = 52, padR = 16, padT = 18, padB = 40;
  const cw = W - padL - padR, ch = H - padT - padB;
  const maxVal = niceAxisMax(Math.max(...pts.map((p) => p.value), 1));
  const minVal = Math.min(0, ...pts.map((p) => p.value));
  const range = Math.max(maxVal - minVal, 1);
  const yOf = (v: number) => padT + ch - ((v - minVal) / range) * ch;
  const baseY = yOf(0);
  const step = cw / Math.max(pts.length, 1);
  const barW = Math.max(10, Math.min(34, step * 0.56));
  const gid = 'pg' + Math.random().toString(36).slice(2, 7);

  let grid = '';
  for (let i = 0; i <= 4; i++) {
    const val = minVal + (range * i) / 4;
    const y = yOf(val);
    grid += `<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" stroke="#e2e8f0" stroke-dasharray="3 3"/>`;
    grid += `<text x="${padL - 8}" y="${(y + 4).toFixed(1)}" text-anchor="end" fill="#64748b" font-size="10.5">${esc(fmtNum(val))}</text>`;
  }

  let bars = '';
  const skipStep = pts.length > 10 ? Math.ceil(pts.length / 8) : 1;
  pts.forEach((p, idx) => {
    const cx = padL + step * idx + step / 2;
    const x = cx - barW / 2;
    const yTop = Math.min(baseY, yOf(p.value));
    const h = Math.max(2, Math.abs(baseY - yOf(p.value)));
    const tip = `${p.label}: ${fmtNum(p.value)}${unit}`;
    bars += `<rect class="p-svg-hit" data-tip="${esc(tip)}" x="${x.toFixed(1)}" y="${yTop.toFixed(1)}" width="${barW.toFixed(1)}" height="${h.toFixed(1)}" rx="5" fill="url(#${gid})"/>`;
    if (pts.length <= 8) {
      bars += `<text x="${cx.toFixed(1)}" y="${(yTop - 5).toFixed(1)}" text-anchor="middle" fill="#1e293b" font-size="10" font-weight="600">${esc(fmtNum(p.value))}</text>`;
    }
    if (idx % skipStep === 0) {
      const lbl = p.label.length > 7 ? p.label.slice(0, 6) + '…' : p.label;
      bars += `<text x="${cx.toFixed(1)}" y="${H - 14}" text-anchor="middle" fill="#64748b" font-size="10.5">${esc(lbl)}</text>`;
    }
  });

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" class="p-chart-svg">
    <defs><linearGradient id="${gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#165DFF"/><stop offset="100%" stop-color="#6AA1FF"/></linearGradient></defs>
    ${grid}${bars}
  </svg>`;
}

function renderLine(pts: { label: string; value: number }[], unit: string, area: boolean): string {
  const W = 520, H = 228;
  const padL = 52, padR = 18, padT = 20, padB = 40;
  const cw = W - padL - padR, ch = H - padT - padB;
  const maxVal = niceAxisMax(Math.max(...pts.map((p) => p.value), 1));
  const minVal = Math.min(...pts.map((p) => p.value), 0);
  const range = Math.max(maxVal - minVal, 1);
  const yOf = (v: number) => padT + ch - ((v - minVal) / range) * ch;
  const xOf = (i: number) => pts.length <= 1 ? padL + cw / 2 : padL + (cw * i) / (pts.length - 1);
  const gid = 'ag' + Math.random().toString(36).slice(2, 7);

  let grid = '';
  for (let i = 0; i <= 4; i++) {
    const val = minVal + (range * i) / 4;
    const y = yOf(val);
    grid += `<line x1="${padL}" y1="${y.toFixed(1)}" x2="${W - padR}" y2="${y.toFixed(1)}" stroke="#e2e8f0" stroke-dasharray="3 3"/>`;
    grid += `<text x="${padL - 8}" y="${(y + 4).toFixed(1)}" text-anchor="end" fill="#64748b" font-size="10.5">${esc(fmtNum(val))}</text>`;
  }

  const coords = pts.map((p, i) => ({ x: xOf(i), y: yOf(p.value), ...p }));
  const lineD = coords.map((c, i) => `${i === 0 ? 'M' : 'L'}${c.x.toFixed(1)},${c.y.toFixed(1)}`).join(' ');
  const areaD = area && coords.length > 1
    ? `${lineD} L${coords[coords.length - 1].x.toFixed(1)},${(padT + ch).toFixed(1)} L${coords[0].x.toFixed(1)},${(padT + ch).toFixed(1)} Z`
    : '';

  const skipStep = pts.length > 9 ? Math.ceil(pts.length / 7) : 1;
  let dots = '';
  coords.forEach((c, i) => {
    const tip = `${c.label}: ${fmtNum(c.value)}${unit}`;
    dots += `<circle class="p-svg-hit" data-tip="${esc(tip)}" cx="${c.x.toFixed(1)}" cy="${c.y.toFixed(1)}" r="4.5" fill="#fff" stroke="#165DFF" stroke-width="2.5"/>`;
    if (i % skipStep === 0 || i === coords.length - 1) {
      const lbl = c.label.length > 7 ? c.label.slice(0, 6) + '…' : c.label;
      dots += `<text x="${c.x.toFixed(1)}" y="${H - 14}" text-anchor="middle" fill="#64748b" font-size="10.5">${esc(lbl)}</text>`;
    }
  });

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" class="p-chart-svg">
    <defs><linearGradient id="${gid}" x1="0" y1="0" x2="0" y2="1"><stop offset="0%" stop-color="#165DFF" stop-opacity="0.24"/><stop offset="100%" stop-color="#165DFF" stop-opacity="0.01"/></linearGradient></defs>
    ${grid}
    ${areaD ? `<path d="${areaD}" fill="url(#${gid})"/>` : ''}
    <path d="${lineD}" fill="none" stroke="#165DFF" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/>
    ${dots}
  </svg>`;
}

function renderHbar(pts: { label: string; value: number }[], unit: string): string {
  const shown = pts.slice(0, 12);
  const rowH = 28;
  const W = 520, H = Math.max(100, shown.length * rowH + 20);
  const padL = 112, padR = 72;
  const maxW = W - padL - padR;
  const maxVal = Math.max(...shown.map((p) => Math.abs(p.value)), 1);

  let body = '';
  shown.forEach((p, i) => {
    const y = 10 + i * rowH;
    const w = Math.max(4, (Math.abs(p.value) / maxVal) * maxW);
    const lbl = p.label.length > 9 ? p.label.slice(0, 8) + '…' : p.label;
    const tip = `${p.label}: ${fmtNum(p.value)}${unit}`;
    const col = i === 0 ? '#165DFF' : i === 1 ? '#3491FA' : '#6AA1FF';
    body += `<text x="${padL - 10}" y="${y + 16}" text-anchor="end" fill="#334155" font-size="11.5" font-weight="500">${esc(lbl)}</text>`;
    body += `<rect x="${padL}" y="${y + 5}" width="${maxW}" height="14" rx="7" fill="#f1f5f9"/>`;
    body += `<rect class="p-svg-hit" data-tip="${esc(tip)}" x="${padL}" y="${y + 5}" width="${w.toFixed(1)}" height="14" rx="7" fill="${col}"/>`;
    body += `<text x="${padL + maxW + 8}" y="${y + 16}" fill="#0f172a" font-size="11" font-weight="600">${esc(fmtNum(p.value))}${esc(unit)}</text>`;
  });
  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" class="p-chart-svg">${body}</svg>`;
}

function renderDonut(pts: { label: string; value: number }[], unit: string): string {
  const positive = pts.filter((p) => p.value > 0).slice(0, 8);
  const total = positive.reduce((a, b) => a + b.value, 0) || 1;
  const W = 520, H = 204;
  const cx = 116, cy = 102, R = 72, r = 44;
  let angle = -Math.PI / 2;
  let slices = '';
  let legend = '';

  positive.forEach((p, i) => {
    const ratio = p.value / total;
    const sweep = ratio * Math.PI * 2;
    const end = angle + sweep;
    const large = sweep > Math.PI ? 1 : 0;
    const x1 = cx + R * Math.cos(angle), y1 = cy + R * Math.sin(angle);
    const x2 = cx + R * Math.cos(end), y2 = cy + R * Math.sin(end);
    const ix1 = cx + r * Math.cos(end), iy1 = cy + r * Math.sin(end);
    const ix2 = cx + r * Math.cos(angle), iy2 = cy + r * Math.sin(angle);
    const col = PALETTE[i % PALETTE.length];
    const pct = (ratio * 100).toFixed(1) + '%';
    const tip = `${p.label}: ${fmtNum(p.value)}${unit} (${pct})`;
    if (positive.length === 1) {
      slices += `<circle class="p-svg-hit" data-tip="${esc(tip)}" cx="${cx}" cy="${cy}" r="${(R + r) / 2}" fill="none" stroke="${col}" stroke-width="${R - r}"/>`;
    } else {
      const d = `M${x1.toFixed(1)},${y1.toFixed(1)} A${R},${R} 0 ${large} 1 ${x2.toFixed(1)},${y2.toFixed(1)} L${ix1.toFixed(1)},${iy1.toFixed(1)} A${r},${r} 0 ${large} 0 ${ix2.toFixed(1)},${iy2.toFixed(1)} Z`;
      slices += `<path class="p-svg-hit" data-tip="${esc(tip)}" d="${d}" fill="${col}" stroke="#fff" stroke-width="1.5"/>`;
    }
    const ly = 24 + i * 22;
    const lbl = p.label.length > 10 ? p.label.slice(0, 9) + '…' : p.label;
    legend += `<rect x="228" y="${ly - 9}" width="10" height="10" rx="3" fill="${col}"/>`;
    legend += `<text x="244" y="${ly}" fill="#334155" font-size="11.5">${esc(lbl)}</text>`;
    legend += `<text x="${W - 14}" y="${ly}" text-anchor="end" fill="#0f172a" font-size="11.5" font-weight="600">${esc(fmtNum(p.value))}${esc(unit)} · ${pct}</text>`;
    angle = end;
  });

  const center = `<text x="${cx}" y="${cy - 3}" text-anchor="middle" fill="#64748b" font-size="10.5">总计</text>`
    + `<text x="${cx}" y="${cy + 14}" text-anchor="middle" fill="#0f172a" font-size="13.5" font-weight="700">${esc(fmtNum(total))}</text>`;

  return `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 ${W} ${H}" class="p-chart-svg">${slices}${center}${legend}</svg>`;
}

/** 把 SVG 字符串转成 2x 高清 PNG 并触发浏览器下载。 */
export function downloadSvgAsPng(svgHtml: string, filename: string): void {
  try {
    const blob = new Blob([svgHtml], { type: 'image/svg+xml;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = () => {
      const scale = 2;
      const w = img.naturalWidth || 520;
      const h = img.naturalHeight || 228;
      const canvas = document.createElement('canvas');
      canvas.width = w * scale;
      canvas.height = h * scale;
      const ctx = canvas.getContext('2d');
      if (ctx) {
        ctx.fillStyle = '#ffffff';
        ctx.fillRect(0, 0, canvas.width, canvas.height);
        ctx.scale(scale, scale);
        ctx.drawImage(img, 0, 0, w, h);
        canvas.toBlob((png) => {
          if (png) {
            const a = document.createElement('a');
            const pu = URL.createObjectURL(png);
            a.href = pu;
            a.download = filename.replace(/[\\/:*?"<>|]+/g, '-') + '.png';
            document.body.appendChild(a);
            a.click();
            a.remove();
            setTimeout(() => URL.revokeObjectURL(pu), 1500);
          }
        }, 'image/png');
      }
      URL.revokeObjectURL(url);
    };
    img.src = url;
  } catch {
    // 忽略异常环境下的导出错误
  }
}
