/**
 * 格式化模型 Token 数量（例如 850、12.5K、900K、90M、90.2M、1.25B）。
 * 自动剥离尾随 .0 / .00，并在四舍五入跨级时平滑进位（如 999,950 → 1M）。
 */
export function fmtTokens(n: number | null | undefined): string {
  const raw = Number(n ?? 0);
  if (!Number.isFinite(raw) || raw === 0) return '0';
  const sign = raw < 0 ? '-' : '';
  const v = Math.abs(raw);
  if (v < 1_000) return sign + String(Math.round(v));
  if (v < 999_950) {
    const s = (v / 1_000).toFixed(1).replace(/\.0$/, '');
    return sign + s + 'K';
  }
  if (v < 999_950_000) {
    const s = (v / 1_000_000).toFixed(1).replace(/\.0$/, '');
    return sign + s + 'M';
  }
  const s = (v / 1_000_000_000).toFixed(2).replace(/\.?0+$/, '');
  return sign + s + 'B';
}
