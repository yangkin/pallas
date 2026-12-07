import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fmtTokens } from '../src/lib/tokenFormat.ts';

test('fmtTokens formats raw, K, M, and B ranges cleanly without trailing .0', () => {
  assert.equal(fmtTokens(0), '0');
  assert.equal(fmtTokens(null), '0');
  assert.equal(fmtTokens(undefined), '0');
  assert.equal(fmtTokens(Number.NaN), '0');
  assert.equal(fmtTokens(850), '850');
  assert.equal(fmtTokens(999), '999');
  assert.equal(fmtTokens(1_000), '1K');
  assert.equal(fmtTokens(12_500), '12.5K');
  assert.equal(fmtTokens(900_000), '900K');
  assert.equal(fmtTokens(999_900), '999.9K');
  assert.equal(fmtTokens(999_950), '1M');
  assert.equal(fmtTokens(90_000_000), '90M');
  assert.equal(fmtTokens(90_240_000), '90.2M');
  assert.equal(fmtTokens(999_900_000), '999.9M');
  assert.equal(fmtTokens(999_950_000), '1B');
  assert.equal(fmtTokens(1_250_000_000), '1.25B');
  assert.equal(fmtTokens(1_200_000_000), '1.2B');
  assert.equal(fmtTokens(2_000_000_000), '2B');
});

test('DashboardCharts re-exports fmtTokens', () => {
  const src = readFileSync('src/components/DashboardCharts.tsx', 'utf8');
  assert.match(src, /export\s+\{\s*fmtTokens\s*\}/);
});
