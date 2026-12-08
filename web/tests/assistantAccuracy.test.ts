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
  appendCsvCoverageHeader,
  applyProvenanceExtras,
  buildChatHistory,
  buildVerifiedCoverageLines,
  canExportMessage,
  composeMessageReportSpec,
  finalizeAssistantMessage,
  prepareRetryInPlace,
  recordVerifiedMetric,
  type StoredMessage,
  type VerifiedMetric,
} from '../src/assistant/state.ts';
import {
  streamAssistantChat,
  type AssistantRuntimeCfg,
  type DoneMeta,
} from '../src/assistant/sseClient.ts';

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

  // Per-source identity label & honest header scope subtitle + partial coverage warning badge
  assert.ok(entrySrc.includes('云表按本人权限（外部源见溯源）'));
  assert.ok(entrySrc.includes('data-auth-identity='));
  assert.ok(entrySrc.includes('连接器身份'));
  assert.ok(entrySrc.includes('应用凭据'));
  assert.ok(entrySrc.includes('应用文档快照'));
  assert.ok(entrySrc.includes('data-partial-warning="true"'));
  assert.ok(entrySrc.includes('仅统计部分数据（已取'));
  assert.ok(entrySrc.includes('VERIFIED_METRIC_MISSING'));
});

test('canonicalContent overwrites contradictory streamed prose and keeps next-turn buildChatHistory clean', async () => {
  const cfg: AssistantRuntimeCfg = { appId: 'app_c', api: 'http://mock.local/cloud/app_c', token: 'tok' };
  const origFetch = globalThis.fetch;
  try {
    // 模拟模型流式先输出“2 条”，服务端发送 reset_delta + 纠偏后 delta + done.canonicalContent（以及仅靠 done.canonicalContent 兜底）
    globalThis.fetch = (async () =>
      new Response(
        'event:delta\ndata:{"text":"昨天还有 **2** 条未处理。"}\n\n' +
          'event:done\ndata:{"tokens":88,"verifiedValue":3,"verifiedCorrected":true,"canonicalContent":"昨天还有 **3** 条未处理。","expectedVerifiedMetric":true,"verifiedMetrics":[{"label":"匹配记录数","value":3,"unit":"条","matchedRows":3,"sourceTotalRows":5,"returnedRows":5,"totalRows":5,"partial":false,"countMode":"row_count"}]}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;

    const messages: StoredMessage[] = [
      { id: 'u1', role: 'user', content: '昨天日报里还有几条没处理' },
      { id: 'a1', role: 'assistant', content: '', retryPrompt: '昨天日报里还有几条没处理' },
    ];
    const msg = messages[1];
    let doneMeta: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r_canon', message: '昨天日报里还有几条没处理', history: [] },
      {
        onResetDelta: () => { msg.content = ''; },
        onDelta: (t) => { msg.content += t; },
        onDone: (meta) => { doneMeta = meta; },
      },
      new AbortController().signal,
    );

    assert.equal(doneMeta?.canonicalContent, '昨天还有 **3** 条未处理。');
    assert.equal(doneMeta?.verifiedCorrected, true);
    assert.equal(doneMeta?.expectedVerifiedMetric, true);

    finalizeAssistantMessage(msg, {
      aborted: false,
      doneMeta,
      parts: parseAssistantContent(msg.content, false),
    });

    assert.equal(msg.incomplete, undefined);
    assert.equal(msg.content, '昨天还有 **3** 条未处理。');
    assert.ok(!msg.content.includes('2 条'));
    assert.ok(!msg.content.includes('**2**'));
    assert.equal(canExportMessage(msg, false), true);

    // localStorage 持久化后仅保留纠偏后的 3 条，且下轮 buildChatHistory 不含旧错数 2 条
    const reloaded = JSON.parse(JSON.stringify(messages)) as StoredMessage[];
    assert.equal(reloaded[1].content, '昨天还有 **3** 条未处理。');
    const history = buildChatHistory(reloaded);
    assert.deepEqual(history, [
      { role: 'user', content: '昨天日报里还有几条没处理' },
      { role: 'assistant', content: '昨天还有 **3** 条未处理。' },
    ]);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('dropped verified_metric SSE frame hydrates from done.verifiedMetrics and marks incomplete when missing', async () => {
  const cfg: AssistantRuntimeCfg = { appId: 'app_c', api: 'http://mock.local/cloud/app_c', token: 'tok' };
  const origFetch = globalThis.fetch;
  try {
    // 场景 A：verified_metric 与 provenance 帧全部丢失，仅收到携带 verifiedMetrics 的 done 帧（含部分覆盖 3/30 元数据）
    globalThis.fetch = (async () =>
      new Response(
        'event:delta\ndata:{"text":"已取 3 / 共 30 行，命中 3 条。"}\n\n' +
          'event:done\ndata:{"tokens":90,"expectedVerifiedMetric":true,"verifiedMetrics":[{"label":"匹配记录数","value":3,"unit":"条","aggregationOp":"count","matchedRows":3,"grandTotal":3,"totalRows":30,"sourceTotalRows":30,"returnedRows":3,"groupCount":2,"returnedGroupCount":2,"truncated":true,"groupTruncated":false,"partial":true,"coverageNote":"仅获取 3 / 共 30 行，以下统计仅覆盖已返回的部分数据，不可当成全量结论","table":"inspections","sourceTool":"aggregate_dataset"}]}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;

    const msgHydrated: StoredMessage = { id: 'a_hyd', role: 'assistant', content: '' };
    let doneA: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r_hyd', message: '查数', history: [] },
      { onDelta: (t) => { msgHydrated.content += t; }, onDone: (m) => { doneA = m; } },
      new AbortController().signal,
    );
    finalizeAssistantMessage(msgHydrated, {
      aborted: false,
      doneMeta: doneA,
      parts: parseAssistantContent(msgHydrated.content, false),
    });
    assert.equal(msgHydrated.incomplete, undefined);
    assert.equal(canExportMessage(msgHydrated, false), true);
    assert.equal(msgHydrated.verifiedMetrics?.length, 1);

    // 模拟 localStorage 重载持久化校验
    const persisted = JSON.parse(JSON.stringify(msgHydrated)) as StoredMessage;
    assert.equal(persisted.verifiedMetrics?.[0].value, 3);
    assert.equal(persisted.verifiedMetrics?.[0].sourceTotalRows, 30);
    assert.equal(persisted.verifiedMetrics?.[0].returnedRows, 3);
    assert.equal(persisted.verifiedMetrics?.[0].partial, true);
    assert.equal(persisted.verifiedMetrics?.[0].truncated, true);

    // 场景 B：done 声明 expectedVerifiedMetric=true，但 verified_metric 丢失且 done.verifiedMetrics 为空 → 标记未完成并禁止导出
    globalThis.fetch = (async () =>
      new Response(
        'event:delta\ndata:{"text":"共 3 条。"}\n\n' +
          'event:done\ndata:{"tokens":60,"expectedVerifiedMetric":true,"verifiedMetrics":[]}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;

    const msgsMissing: StoredMessage[] = [
      { id: 'u_miss', role: 'user', content: '昨天还有几条没处理' },
      {
        id: 'a_miss',
        role: 'assistant',
        content: '',
        steps: [{ label: '精确汇总', detail: '3 行', ok: true }],
        retryPrompt: '昨天还有几条没处理',
      },
    ];
    let doneB: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r_miss', message: '昨天还有几条没处理', history: [] },
      { onDelta: (t) => { msgsMissing[1].content += t; }, onDone: (m) => { doneB = m; } },
      new AbortController().signal,
    );
    finalizeAssistantMessage(msgsMissing[1], {
      aborted: false,
      doneMeta: doneB,
      parts: parseAssistantContent(msgsMissing[1].content, false),
    });
    assert.equal(msgsMissing[1].incomplete, true);
    assert.equal(msgsMissing[1].incompleteReason, 'VERIFIED_METRIC_MISSING');
    assert.equal(msgsMissing[1].uncompletedStep, '接收系统核验指标');
    assert.equal(canExportMessage(msgsMissing[1], false), false);
    assert.deepEqual(buildChatHistory(msgsMissing), []);

    // 场景 C：无权重分组 avg 省略全局值（value=null, totalOmitted=true）不会被 Number(null) 错转成 0
    const avgMsg: StoredMessage = { id: 'a_avg', role: 'assistant', content: 'A组均值 2，B组均值 6。' };
    recordVerifiedMetric(avgMsg, {
      label: 'avg_score',
      value: null,
      aggregationOp: 'avg',
      weighted: false,
      totalOmitted: true,
      aggregationNote: '缺少各组行数权重（count），已省略全局汇总值',
      matchedRows: 2,
      groups: [{ key: 'A', value: 2 }, { key: 'B', value: 6 }],
    });
    assert.equal(avgMsg.verifiedMetrics?.length, 1);
    assert.equal(avgMsg.verifiedMetrics?.[0].value, null);
    assert.equal(avgMsg.verifiedMetrics?.[0].totalOmitted, true);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('verified-driven empty-prose synthesis succeeds cleanly while interrupted stream without verified metric stays retryable', async () => {
  const cfg: AssistantRuntimeCfg = { appId: 'app_v', api: 'http://mock.local/cloud/app_v', token: 'tok' };
  const origFetch = globalThis.fetch;
  try {
    // 场景 A：模型空正文但服务端直接以核验结果合成 canonicalContent + verifiedDriven=true + incomplete=false
    globalThis.fetch = (async () =>
      new Response(
        'event:verified_metric\ndata:{"label":"匹配记录数","value":3,"unit":"条","aggregationOp":"count","matchedRows":3,"rawRowCount":3,"sourceTotalRows":5,"returnedRows":5,"totalRows":5,"partial":false,"dateScope":"2026-10-15","table":"inspections"}\n\n' +
          'event:done\ndata:{"tokens":64,"incomplete":false,"verifiedDriven":true,"verifiedValue":3,"canonicalContent":"共 **3** 条（时间范围：2026-10-15；来源：inspections）。","expectedVerifiedMetric":true,"verifiedMetrics":[{"label":"匹配记录数","value":3,"unit":"条","aggregationOp":"count","matchedRows":3,"rawRowCount":3,"sourceTotalRows":5,"returnedRows":5,"totalRows":5,"partial":false,"dateScope":"2026-10-15","table":"inspections"}]}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;

    const msgSynth: StoredMessage = { id: 'a_synth', role: 'assistant', content: '', retryPrompt: '昨天日报完成率是多少' };
    let doneSynth: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r_synth', message: '昨天日报完成率是多少', history: [] },
      {
        onVerifiedMetric: (vm) => recordVerifiedMetric(msgSynth, vm),
        onDelta: (t) => { msgSynth.content += t; },
        onDone: (m) => { doneSynth = m; },
      },
      new AbortController().signal,
    );
    assert.equal(doneSynth?.verifiedDriven, true);
    assert.equal(doneSynth?.incomplete, false);
    finalizeAssistantMessage(msgSynth, {
      aborted: false,
      doneMeta: doneSynth,
      parts: parseAssistantContent(msgSynth.content, false),
    });
    assert.equal(msgSynth.incomplete, undefined);
    assert.equal(msgSynth.content, '共 **3** 条（时间范围：2026-10-15；来源：inspections）。');
    assert.equal(canExportMessage(msgSynth, false), true);

    // 场景 B：无核验指标且中途断流 → 保留已完成部分正文并标记 incomplete=true（可重试、禁导出）
    globalThis.fetch = (async () =>
      new Response(
        'event:delta\ndata:{"text":"已完成前半段分析：甲班共 2 条"}\n\n' +
          'event:done\ndata:{"tokens":45,"incomplete":true,"reason":"STREAM_INTERRUPTED","message":"连接中断","retryable":true,"expectedVerifiedMetric":false,"verifiedMetrics":[]}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;

    const msgPartial: StoredMessage = { id: 'a_part', role: 'assistant', content: '', retryPrompt: '做个总结' };
    let donePartial: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r_part', message: '做个总结', history: [] },
      { onDelta: (t) => { msgPartial.content += t; }, onDone: (m) => { donePartial = m; } },
      new AbortController().signal,
    );
    assert.equal(donePartial?.retryable, true);
    finalizeAssistantMessage(msgPartial, {
      aborted: false,
      doneMeta: donePartial,
      parts: parseAssistantContent(msgPartial.content, false),
    });
    assert.equal(msgPartial.incomplete, true);
    assert.equal(msgPartial.content, '已完成前半段分析：甲班共 2 条');
    assert.equal(canExportMessage(msgPartial, false), false);
  } finally {
    globalThis.fetch = origFetch;
  }
});

test('export specs and CSV propagate truncated 3/30 and Feishu has_more unknown-total coverage warnings consistently', () => {
  // 1) 截断 3/30 且原始记录行数(3)与分组数(2)明确区分
  const truncVm: VerifiedMetric = {
    label: '待处理条数',
    value: 3,
    unit: '条',
    aggregationOp: 'count',
    matchedRows: 3,
    rawRowCount: 3,
    sourceTotalRows: 30,
    returnedRows: 3,
    groupCount: 2,
    returnedGroupCount: 2,
    truncated: true,
    groupTruncated: false,
    partial: true,
    coverageNote: '仅获取 3 / 共 30 行，以下统计仅覆盖已返回的部分数据，不可当成全量结论',
    dateScope: '2026-10-15',
    filterSummary: 'status != 已处理',
    table: 'inspections',
  };
  const spec = composeMessageReportSpec(
    parseAssistantContent('共 **3** 条待处理（A班 2 条、B班 1 条）。', false),
    '巡检汇总',
    [truncVm],
  );
  assert.equal(spec.kpis?.[0].label, '待处理条数');
  assert.equal(spec.kpis?.[0].value, '3');
  assert.ok(spec.kpis?.[0].note?.includes('部分数据'));
  assert.ok(spec.markdown.includes('## 数据覆盖范围说明'));
  assert.ok(spec.markdown.includes('原始记录行数：3 行'));
  assert.ok(spec.markdown.includes('源表共 30 行'));
  assert.ok(spec.markdown.includes('分组数：2 组'));
  assert.ok(spec.markdown.includes('⚠ 部分数据 / 截断提示'));
  assert.ok(spec.markdown.includes('仅获取 3 / 共 30 行'));

  // 2) 飞书 has_more=true 且无总条数（sourceTotalUnknown=true）
  const feishuVm: VerifiedMetric = {
    label: '匹配记录数',
    value: 3,
    unit: '条',
    aggregationOp: 'count',
    matchedRows: 3,
    rawRowCount: 3,
    returnedRows: 3,
    hasMore: true,
    sourceTotalUnknown: true,
    truncated: true,
    partial: true,
    groupCount: 2,
    coverageNote: '仅获取当前分页 3 行（飞书返回 has_more=true 且未提供总条数），以下统计仅为部分数据，不可当成全量结论',
    table: '飞书巡检表',
  };
  const fsLines = buildVerifiedCoverageLines([feishuVm]).join('\n');
  assert.ok(fsLines.includes('源表总条数未知（has_more=true）'));
  assert.ok(fsLines.includes('飞书返回 has_more=true 且未提供总条数'));
  assert.ok(fsLines.includes('分组数：2 组'));

  // 3) CSV 覆盖提示行保持 UTF-8 BOM 并防公式注入
  const baseCsv = buildTableCsv([{ key: 'shift', label: '班组' }, { key: 'cnt', label: '条数' }], [{ shift: 'A班', cnt: 2 }]);
  const csvWithNote = appendCsvCoverageHeader(baseCsv, truncVm.coverageNote);
  assert.ok(csvWithNote.startsWith('\uFEFF'));
  const csvLines = csvWithNote.slice(1).split('\r\n');
  assert.ok(csvLines[0].includes('仅获取 3 / 共 30 行'));
  assert.equal(csvLines[1], '班组,条数');
  assert.equal(csvLines[2], 'A班,2');

  // 4) entry.ts 紧凑核验卡（首屏主数值/时间/来源 + 折叠明细）与导出接线校验
  const entrySrc = readFileSync(new URL('../src/assistant/entry.ts', import.meta.url), 'utf8');
  assert.ok(entrySrc.includes('<details class="p-vm-details">'));
  assert.ok(entrySrc.includes('查看口径与明细（原始'));
  assert.ok(entrySrc.includes('时间范围：'));
  assert.ok(entrySrc.includes('messageToReportSpec(parts, title, m.verifiedMetrics)'));
  assert.ok(entrySrc.includes('entry.coverageNote'));
  assert.ok(entrySrc.includes('auth-workspace_owner'));
  assert.ok(entrySrc.includes('class="p-disclaimer"'));
  assert.ok(entrySrc.includes('AI 回答仅供参考'));
});
