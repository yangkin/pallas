import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  buildTableCsv,
  extractPartialJsonStringField,
  formatCsvCell,
  parseAssistantContent,
} from '../src/assistant/protocol.ts';
import {
  applyProvenanceExtras,
  canExportMessage,
  finalizeAssistantMessage,
  prepareRetryInPlace,
  recordVerifiedMetric,
  type StoredMessage,
  type VerifiedMetric,
} from '../src/assistant/state.ts';

test('extractPartialJsonStringField stops at unknown sibling keys without leaking trailing JSON', () => {
  const truncatedWithUnknown =
    '{"title":"2026-10-15 巡检汇总","markdown":"## 一、结论\\n共 **3** 条未处理（A班 2 条，B班 1 条）。",' +
    '"generatedAt":"2026-10-15T12:00:00Z","tables":[{"title":"明细","rows":[{"shift":"A班"}]}';

  const md = extractPartialJsonStringField(truncatedWithUnknown, 'markdown');
  assert.equal(md, '## 一、结论\n共 **3** 条未处理（A班 2 条，B班 1 条）。');
  assert.ok(!md?.includes('generatedAt'));
  assert.ok(!md?.includes('"tables"'));

  const malformedClosed =
    ':::report\n' +
    '{"title":"巡检报告","markdown":"含"未转义"引号的正文\\n第二行","extra_meta":{"version":2},"author":"张三","broken":}\n' +
    ':::';
  const parts = parseAssistantContent(malformedClosed, false);
  assert.equal(parts.length, 1);
  assert.equal(parts[0].kind, 'incomplete_block');
  if (parts[0].kind === 'incomplete_block') {
    assert.equal(parts[0].reason, 'malformed');
    assert.equal(parts[0].partialMarkdown, '含"未转义"引号的正文\n第二行');
  }

  // CJK sibling key & truncated empty value after colon
  const cjkSibling = '{"markdown":"核心结论正文","来源":"巡检台账","备注":';
  assert.equal(extractPartialJsonStringField(cjkSibling, 'markdown'), '核心结论正文');
});

test('formatCsvCell and buildTableCsv neutralize formula injection while preserving plain numbers', () => {
  assert.equal(formatCsvCell('=SUM(A1:A2)'), "'=SUM(A1:A2)");
  assert.equal(formatCsvCell("+CMD|'/C calc'!A0"), "'+CMD|'/C calc'!A0");
  assert.equal(formatCsvCell('-1+1'), "'-1+1");
  assert.equal(formatCsvCell('@SUM(1+1)'), "'@SUM(1+1)");
  assert.equal(formatCsvCell('=1+1,2'), `"'=1+1,2"`);
  assert.equal(formatCsvCell('=HYPERLINK("http://evil")'), `"'=HYPERLINK(""http://evil"")"`);

  // Plain numbers (including negative decimals) must stay unprefixed
  assert.equal(formatCsvCell(-42.5), '-42.5');
  assert.equal(formatCsvCell('-10'), '-10');
  assert.equal(formatCsvCell(0), '0');
  assert.equal(formatCsvCell('3.14'), '3.14');
  assert.equal(formatCsvCell('正常中文'), '正常中文');

  const csv = buildTableCsv(
    [
      { key: 'name', label: '名称' },
      { key: 'formula', label: '=表头公式' },
      { key: 'delta', label: '变化' },
    ],
    [
      { name: 'A班', formula: '=1+2', delta: -3.5 },
      { name: 'B班', formula: '@IMPORT("x")', delta: 2 },
    ],
  );
  assert.ok(csv.startsWith('\uFEFF'));
  const lines = csv.slice(1).split('\r\n');
  assert.equal(lines[0], "名称,'=表头公式,变化");
  assert.equal(lines[1], "A班,'=1+2,-3.5");
  assert.equal(lines[2], `B班,"'@IMPORT(""x"")",2`);
});

test('canExportMessage blocks incomplete, failed, and live messages', () => {
  const base: StoredMessage = { id: 'a1', role: 'assistant', content: '完整回复' };
  assert.equal(canExportMessage(base, false), true);
  assert.equal(canExportMessage(base, true), false);
  assert.equal(canExportMessage({ ...base, incomplete: true }, false), false);
  assert.equal(canExportMessage({ ...base, error: '网络中断' }, false), false);
});

test('verifiedMetrics and failed step status are retained across provenance, finalize, persistence, and cleared on retry', () => {
  const sampleMetric: VerifiedMetric = {
    label: '待处理条数',
    value: 3,
    unit: '条',
    matchedRows: 3,
    grandTotal: 3,
    totalRows: 5,
    countMode: 'row_count',
    groupBy: ['shift'],
    groups: [
      { key: 'A班', value: 2 },
      { key: 'B班', value: 1 },
    ],
    groupSum: 3,
    groupSumMatchesTotal: true,
    filterSummary: 'created_at = 2026-10-15；status ∉ [已处理]',
    dateScope: '2026-10-15',
    sourceTool: 'aggregate_dataset',
    table: 'inspections',
  };

  const messages: StoredMessage[] = [
    { id: 'u1', role: 'user', content: '昨天日报里还有几条没处理' },
    {
      id: 'a1',
      role: 'assistant',
      content: '昨天还有 **3** 条未处理。',
      steps: [
        { label: '查询云表「inspections」', detail: '读取 5 行' },
        { label: '用精确统计引擎汇总与对比数据', detail: '统计参数异常' },
        { label: '用精确统计引擎汇总与对比数据', detail: '精确汇总 3 行 → 2 组' },
      ],
      retryPrompt: '昨天日报里还有几条没处理',
    },
  ];
  const msg = messages[1];

  // Simulate provenance carrying verifiedMetrics + server step ok statuses
  applyProvenanceExtras(msg, {
    visitorScope: '员工本人权限（zhangsan，角色：supervisor）',
    sources: [{ name: '云表 `inspections`', kind: 'cloud', rows: 5 }],
    verifiedMetrics: [sampleMetric],
    steps: [
      { label: '查询云表「inspections」', detail: '读取 5 行', ok: true },
      { label: '用精确统计引擎汇总与对比数据', detail: '统计参数异常', ok: false },
      { label: '用精确统计引擎汇总与对比数据', detail: '精确汇总 3 行 → 2 组', ok: true },
    ],
  } as unknown as Parameters<typeof applyProvenanceExtras>[1]);

  // Duplicate metric recording is deduplicated
  recordVerifiedMetric(msg, sampleMetric);
  assert.equal(msg.verifiedMetrics?.length, 1);
  assert.equal(msg.verifiedMetrics?.[0].value, 3);
  assert.equal(msg.verifiedMetrics?.[0].groupSum, 3);
  assert.equal(msg.steps?.[1].ok, false);
  assert.equal(msg.steps?.[2].ok, true);

  // Finalize incomplete turn separates ok steps from failed steps while retaining verifiedMetrics
  finalizeAssistantMessage(msg, {
    aborted: false,
    doneMeta: {
      tokens: 120,
      incomplete: true,
      message: '响应中断',
      uncompletedStep: '补全剩余说明',
    },
    parts: parseAssistantContent(msg.content, false),
  });
  assert.equal(msg.incomplete, true);
  assert.equal(canExportMessage(msg, false), false);
  assert.equal(msg.verifiedMetrics?.length, 1);
  assert.equal(msg.completedSteps?.length, 2);
  assert.deepEqual(msg.failedSteps, ['用精确统计引擎汇总与对比数据（统计参数异常）']);

  // Simulate localStorage round-trip persistence
  const restored = JSON.parse(JSON.stringify(messages)) as StoredMessage[];
  assert.equal(restored[1].verifiedMetrics?.[0].matchedRows, 3);
  assert.equal(restored[1].steps?.[1].ok, false);

  // In-place retry clears stale verifiedMetrics & failedSteps and keeps single user/assistant pair
  const plan = prepareRetryInPlace(restored, 'a1');
  assert.ok(plan);
  assert.equal(plan.prompt, '昨天日报里还有几条没处理');
  assert.equal(restored.length, 2);
  assert.equal(restored[1].verifiedMetrics, undefined);
  assert.equal(restored[1].failedSteps, undefined);
});

test('entry.ts guards chart/table exports, renders error cross for failed steps, shows 3-part recovery card, and guards finally race', () => {
  const entrySrc = readFileSync(new URL('../src/assistant/entry.ts', import.meta.url), 'utf8');
  assert.ok(entrySrc.includes('renderChartCard(key, entry, allowExport)'));
  assert.ok(entrySrc.includes('renderTableCard(key, entry, allowExport)'));
  assert.ok(entrySrc.includes('if (entry && entry.allowExport)'));
  assert.ok(entrySrc.includes("failed ? '✗' : '✓'"));
  assert.ok(entrySrc.includes('① 已取得什么'));
  assert.ok(entrySrc.includes('② 哪里没完成'));
  assert.ok(entrySrc.includes('③ 怎么重试'));
  assert.ok(entrySrc.includes('原题重试'));
  assert.ok(!entrySrc.includes('if (!hasBodyText && (doneSteps.length > 0 || m.uncompletedStep))'));
  assert.ok(entrySrc.includes('data-verified-metric="true"'));
  // finally block guards finalizeAssistantMessage / renderMessages inside if (this.abortCtrl === ctrl)
  const finallyIdx = entrySrc.indexOf('if (this.abortCtrl === ctrl) {');
  const renderIdx = entrySrc.indexOf('this.renderMessages(scrollBottom);', finallyIdx);
  assert.ok(finallyIdx > 0 && renderIdx > finallyIdx);
  const blockAfterGuard = entrySrc.slice(finallyIdx, renderIdx + 60);
  assert.ok(blockAfterGuard.includes('finalizeAssistantMessage(assistantMsg'));

  const exportSrc = readFileSync(new URL('../src/assistant/reportExport.ts', import.meta.url), 'utf8');
  assert.ok(exportSrc.includes('buildTableCsv(columns, rows)'));
});
