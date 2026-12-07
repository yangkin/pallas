import test from 'node:test';
import assert from 'node:assert/strict';
import {
  extractPartialJsonStringField,
  parseAssistantContent,
} from '../src/assistant/protocol.ts';
import {
  buildChatHistory,
  canExportMessage,
  finalizeAssistantMessage,
  prepareRetryInPlace,
  type StoredMessage,
} from '../src/assistant/state.ts';
import {
  AssistantStreamError,
  streamAssistantChat,
  type AssistantRuntimeCfg,
  type DoneMeta,
} from '../src/assistant/sseClient.ts';

test('unclosed :::report after stream ends rescues readable partial fields instead of blank []', () => {
  const truncated =
    ':::report\n' +
    '{"title":"2026-12-07 班组异常汇总报告",' +
    '"subtitle":"来源：shift_tickets",' +
    '"summary":"今日共 7 条未处理，较昨日 +3 条",' +
    '"markdown":"## 一、概览\\n甲班 4 条未处理\\n| 班组 | 未处理 |\\n| --- | ---: |\\n| 甲班 | 4 |\\n| 乙班 | 2 |';
  const parts = parseAssistantContent(truncated, false);
  assert.equal(parts.length, 1);
  const p = parts[0];
  assert.equal(p.kind, 'incomplete_block');
  if (p.kind === 'incomplete_block') {
    assert.equal(p.blockType, 'report');
    assert.equal(p.reason, 'unclosed');
    assert.equal(p.title, '2026-12-07 班组异常汇总报告');
    assert.equal(p.subtitle, '来源：shift_tickets');
    assert.equal(p.summary, '今日共 7 条未处理，较昨日 +3 条');
    assert.ok(p.partialMarkdown?.includes('## 一、概览'));
    assert.ok(p.partialMarkdown?.includes('甲班 | 4'));
  }
});

test('malformed closed :::report JSON with unescaped inner quotes rescues title and markdown', () => {
  const malformed =
    ':::report\n' +
    '{"title":"坏JSON报告","summary":"摘要内容","markdown":"第一行包含"未转义"引号\\n第二行正常"}\n' +
    ':::';
  const parts = parseAssistantContent(malformed, false);
  assert.equal(parts.length, 1);
  const p = parts[0];
  assert.equal(p.kind, 'incomplete_block');
  if (p.kind === 'incomplete_block') {
    assert.equal(p.reason, 'malformed');
    assert.equal(p.title, '坏JSON报告');
    assert.ok(p.partialMarkdown?.includes('第一行包含"未转义"引号'));
    assert.ok(p.partialMarkdown?.includes('第二行正常'));
  }
});

test('extractPartialJsonStringField tolerates trailing dangling backslash and unicode escapes', () => {
  assert.equal(
    extractPartialJsonStringField('{"markdown":"hello \\u4e2d\\u6587\\nline2\\', 'markdown'),
    'hello 中文\nline2',
  );
});

test('unclosed :::next is silently ignored so optional chips never mark answer incomplete', () => {
  const raw = '今天还有 **7** 条未处理。\n:::next\n{"items":["按班组';
  const parts = parseAssistantContent(raw, false);
  assert.equal(parts.length, 1);
  assert.equal(parts[0].kind, 'markdown');
});

test('finalizeAssistantMessage never leaves blank whitespace or unclosed report as success', () => {
  const wsMsg: StoredMessage = {
    id: 'a1',
    role: 'assistant',
    content: '   \n\n  ',
    steps: [{ label: '查询云表「shift_tickets」', detail: '读取 19 行' }],
    retryPrompt: '只告诉我今天还有几条未处理。',
  };
  finalizeAssistantMessage(wsMsg, {
    aborted: false,
    parts: parseAssistantContent(wsMsg.content, false),
  });
  assert.equal(wsMsg.incomplete, true);
  assert.equal(canExportMessage(wsMsg, false), false);
  assert.deepEqual(wsMsg.completedSteps, ['查询云表「shift_tickets」（读取 19 行）']);
  assert.ok(wsMsg.uncompletedStep);

  const halfReport: StoredMessage = {
    id: 'a2',
    role: 'assistant',
    content: ':::report\n{"title":"班组汇总","markdown":"## 一、概览',
    retryPrompt: '按班组汇总，给我一份可以转发的报告。',
  };
  finalizeAssistantMessage(halfReport, {
    aborted: false,
    parts: parseAssistantContent(halfReport.content, false),
  });
  assert.equal(halfReport.incomplete, true);
  assert.equal(canExportMessage(halfReport, false), false);
});

test('finalizeAssistantMessage marks user stop (aborted) as incomplete with retry prompt kept', () => {
  const stopped: StoredMessage = {
    id: 'a3',
    role: 'assistant',
    content: '## 班组汇总报告\n甲班 4 条',
    retryPrompt: '按班组汇总，给我一份可以转发的报告。',
  };
  finalizeAssistantMessage(stopped, {
    aborted: true,
    parts: parseAssistantContent(stopped.content, false),
  });
  assert.equal(stopped.incomplete, true);
  assert.ok(stopped.incompleteReason?.includes('停止'));
  assert.equal(canExportMessage(stopped, false), false);
});

test('buildChatHistory excludes incomplete/error assistant turns and their paired user prompts', () => {
  const messages: StoredMessage[] = [
    { id: 'u1', role: 'user', content: '只告诉我今天还有几条未处理。' },
    { id: 'a1', role: 'assistant', content: '今天还有 **7** 条未处理。' },
    { id: 'u2', role: 'user', content: '按班组汇总，给我一份可以转发的报告。' },
    { id: 'a2', role: 'assistant', content: '半份报告...', incomplete: true, incompleteReason: '已截断' },
    { id: 'u3', role: 'user', content: '为什么比昨天多？' },
    { id: 'a3', role: 'assistant', content: '今日比昨日多 3 条。' },
  ];
  assert.deepEqual(buildChatHistory(messages), [
    { role: 'user', content: '只告诉我今天还有几条未处理。' },
    { role: 'assistant', content: '今天还有 **7** 条未处理。' },
    { role: 'user', content: '为什么比昨天多？' },
    { role: 'assistant', content: '今日比昨日多 3 条。' },
  ]);
});

test('prepareRetryInPlace preserves original prompt, keeps single user/assistant pair, avoids duplicates across repeated retries', () => {
  const messages: StoredMessage[] = [
    { id: 'u1', role: 'user', content: '只告诉我今天还有几条未处理。' },
    { id: 'a1', role: 'assistant', content: '今天还有 **7** 条未处理。', retryPrompt: '只告诉我今天还有几条未处理。' },
    { id: 'u2', role: 'user', content: '按班组汇总，给我一份可以转发的报告。' },
    {
      id: 'a2',
      role: 'assistant',
      content: ':::report\n{"title":"半份报告',
      incomplete: true,
      incompleteReason: '响应中断',
      completedSteps: ['查询云表「shift_tickets」（读取 19 行）'],
      uncompletedStep: '补全报告',
      retryPrompt: '按班组汇总，给我一份可以转发的报告。',
    },
  ];

  // 第一次重试
  const plan1 = prepareRetryInPlace(messages, 'a2');
  assert.ok(plan1);
  assert.equal(plan1.prompt, '按班组汇总，给我一份可以转发的报告。');
  assert.equal(messages.length, 4); // 绝不新增重复气泡
  assert.equal(messages.filter((m) => m.role === 'user').length, 2);
  assert.equal(messages.filter((m) => m.role === 'assistant').length, 2);
  assert.equal(messages[3].id, 'a2');
  assert.equal(messages[3].content, '');
  assert.equal(messages[3].incomplete, undefined);
  assert.equal(messages[3].retryPrompt, '按班组汇总，给我一份可以转发的报告。');
  assert.deepEqual(plan1.history, [
    { role: 'user', content: '只告诉我今天还有几条未处理。' },
    { role: 'assistant', content: '今天还有 **7** 条未处理。' },
  ]);

  // 模拟再次中断后第二次重试，原问题仍完整保留
  messages[3].content = '再次中断的半截内容';
  messages[3].error = '网络中断';
  messages[3].incomplete = true;
  const plan2 = prepareRetryInPlace(messages, 'a2');
  assert.ok(plan2);
  assert.equal(plan2.prompt, '按班组汇总，给我一份可以转发的报告。');
  assert.equal(messages.length, 4);
});

test('streamAssistantChat parses incomplete done metadata and throws AssistantStreamError on premature EOF', async () => {
  const cfg: AssistantRuntimeCfg = { appId: 'app_test', api: 'http://mock.local/cloud/app_test', token: 'tok' };
  const origFetch = globalThis.fetch;
  try {
    // 1. done with incomplete=true
    globalThis.fetch = (async () =>
      new Response(
        'event:delta\ndata:{"text":"已查询数据，但未完成"}\n\n' +
          'event:done\ndata:{"tokens":321,"incomplete":true,"reason":"EMPTY_AFTER_TOOLS","message":"模型未输出正文","completedSteps":["查询云表「shift_tickets」（读取 19 行）"],"uncompletedStep":"生成最终结论","retryable":true}\n\n',
        { status: 200, headers: { 'Content-Type': 'text/event-stream' } },
      )) as typeof fetch;
    let text = '';
    let doneMeta: DoneMeta | undefined;
    await streamAssistantChat(
      cfg,
      { runId: 'r1', message: 'q', history: [] },
      { onDelta: (t) => (text += t), onDone: (m) => (doneMeta = m) },
      new AbortController().signal,
    );
    assert.equal(text, '已查询数据，但未完成');
    assert.equal(doneMeta?.incomplete, true);
    assert.equal(doneMeta?.reason, 'EMPTY_AFTER_TOOLS');
    assert.deepEqual(doneMeta?.completedSteps, ['查询云表「shift_tickets」（读取 19 行）']);
    assert.equal(doneMeta?.uncompletedStep, '生成最终结论');

    // 2. premature EOF without done
    globalThis.fetch = (async () =>
      new Response('event:delta\ndata:{"text":"半截正文"}\n\n', {
        status: 200,
        headers: { 'Content-Type': 'text/event-stream' },
      })) as typeof fetch;
    await assert.rejects(
      () =>
        streamAssistantChat(
          cfg,
          { runId: 'r2', message: 'q', history: [] },
          { onDelta: () => {} },
          new AbortController().signal,
        ),
      (err: unknown) => err instanceof AssistantStreamError && err.incomplete === true && err.code === 'STREAM_INTERRUPTED',
    );
  } finally {
    globalThis.fetch = origFetch;
  }
});
