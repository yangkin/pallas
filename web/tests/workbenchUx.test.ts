import test from 'node:test';
import assert from 'node:assert/strict';
import {
  appendQueryParam,
  buildPreviewErrorFixPrompt,
  hasPreviewAuthExpiredError,
  shouldAutoRefreshServicePreview,
  withCacheBust,
} from '../src/workbench/previewHelpers.ts';
import {
  buildAskHistory,
  buildRetryTaskOptions,
  computeConfirmWaitDisplay,
  formatDiffComparisonLabel,
  formatModelBadge,
  isTaskPausedState,
  loadModelPreference,
  resolvePreferredModel,
  saveModelPreference,
  shouldShowTaskInstruction,
  syncChangesVersionState,
  validateRunningSendLength,
} from '../src/lib/workbenchHelpers.ts';
import { emptyTaskStream, reduceEvent } from '../src/lib/taskStreamReducer.ts';

test('buildPreviewErrorFixPrompt includes url, method, status, responseSnippet, route, and previewAs role', () => {
  const prompt = buildPreviewErrorFixPrompt(
    [
      {
        kind: 'api',
        message: 'POST /cloud/db/orders 返回 HTTP 500',
        url: '/cloud/db/orders',
        method: 'POST',
        status: 500,
        responseSnippet: 'column "total_price" does not exist',
        route: '/orders#/create',
      },
      {
        kind: 'js',
        message: 'Cannot read properties of undefined',
        source: 'App.tsx',
        line: 42,
        route: '/orders#/create',
      },
    ],
    { previewAs: 'member', cloudOn: true },
  );

  assert.match(prompt, /POST \/cloud\/db\/orders \[HTTP 500\]/);
  assert.match(prompt, /column "total_price" does not exist/);
  assert.match(prompt, /所在页面路由：\/orders#\/create/);
  assert.match(prompt, /普通员工（member）/);
  assert.match(prompt, /App\.tsx:42/);
  assert.equal(hasPreviewAuthExpiredError([{ kind: 'api', message: 'HTTP 401', status: 401 }]), true);
  assert.equal(hasPreviewAuthExpiredError([{ kind: 'api', message: 'HTTP 500', status: 500 }]), false);
});

test('withCacheBust & appendQueryParam preserve existing query params and hash cleanly', () => {
  assert.equal(
    appendQueryParam('https://demo.site/?_zhiye_preview=abc#sec1', '__as', 'member'),
    'https://demo.site/?_zhiye_preview=abc&__as=member#sec1',
  );
  assert.equal(
    withCacheBust('https://demo.site/p/b1/index.html?__as=anon#home', 1733550000000),
    'https://demo.site/p/b1/index.html?__as=anon&_r=1733550000000#home',
  );
  assert.equal(withCacheBust('https://demo.site/p/b1/index.html', 0), 'https://demo.site/p/b1/index.html');
});

test('shouldAutoRefreshServicePreview triggers only on building -> running/ready transition', () => {
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'building', previewStatus: 'building' },
      { status: 'running', previewStatus: 'running', previewReady: true },
    ),
    true,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'running', previewStatus: 'running' },
      { status: 'running', previewStatus: 'running', previewReady: true },
    ),
    false,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'building', previewStatus: 'building' },
      { status: 'building', previewStatus: 'building', previewReady: false },
    ),
    false,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'building', previewStatus: 'building' },
      { status: 'failed', previewStatus: 'failed', previewReady: false },
    ),
    false,
  );
  // 生产环境仍在 running，但预览实例从 building 变为 failed -> 绝不误判为构建就绪并刷新预览
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'running', previewStatus: 'building' },
      { status: 'running', previewStatus: 'failed', previewReady: false },
    ),
    false,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'running', previewStatus: 'building' },
      { status: 'running', previewStatus: 'failed', previewReady: true },
    ),
    false,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'running', previewStatus: 'building' },
      { status: 'running', previewStatus: 'stopped', previewReady: false },
    ),
    false,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'running', previewStatus: 'building' },
      { status: 'running', previewStatus: 'running', previewReady: true },
    ),
    true,
  );
  // 无 previewStatus 时回退判断主服务 status: building -> running
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'building', previewStatus: null },
      { status: 'running', previewStatus: null },
    ),
    true,
  );
  assert.equal(
    shouldAutoRefreshServicePreview(
      { status: 'building', previewStatus: null },
      { status: 'failed', previewStatus: null, previewReady: false },
    ),
    false,
  );
});

test('syncChangesVersionState updates/resets changesVersion on versionId change without clobbering initial view', () => {
  // Initial mount with explicit openChanges('v2') before versionId='v4' syncs
  const mounted = syncChangesVersionState({ lastVersionId: null, changesVersion: 'v2' }, 'v4');
  assert.deepEqual(mounted, { lastVersionId: 'v4', changesVersion: 'v2' });

  // New version arrives ('v4' -> 'v5') while diff view is open -> updates to 'v5'
  const updated = syncChangesVersionState(mounted, 'v5');
  assert.deepEqual(updated, { lastVersionId: 'v5', changesVersion: 'v5' });

  // Version cleared ('v5' -> null) -> resets changesVersion to null
  const cleared = syncChangesVersionState(updated, null);
  assert.deepEqual(cleared, { lastVersionId: null, changesVersion: null });

  // When browsing files (changesVersion === null), version change keeps changesVersion null
  const onFiles = syncChangesVersionState({ lastVersionId: 'v4', changesVersion: null }, 'v5');
  assert.deepEqual(onFiles, { lastVersionId: 'v5', changesVersion: null });

  // Diff comparison header formatting
  const versions = [
    { id: 'v1', number: 1 },
    { id: 'v2', number: 2 },
    { id: 'v3', number: 3 },
  ];
  assert.equal(formatDiffComparisonLabel('v3', 'v2', versions), 'V3 vs V2');
  assert.equal(formatDiffComparisonLabel('v1', null, versions), 'V1（初始版本）');
});

test('model preference persists across reloads and is not reset by defaultId once models load', () => {
  const store = new Map<string, string>();
  const storage = {
    getItem: (k: string) => store.get(k) ?? null,
    setItem: (k: string, v: string) => { store.set(k, v); },
    removeItem: (k: string) => { store.delete(k); },
  };

  saveModelPreference('prov:claude-opus', storage);
  const loaded = loadModelPreference(storage);
  assert.equal(loaded, 'prov:claude-opus');

  // Even when /api/llm/models returns a different defaultId, user's persisted choice stays active
  const kept = resolvePreferredModel({
    currentModel: loaded!,
    savedModel: loaded,
    touched: true,
    defaultId: 'prov:free-flash',
    availableIds: ['auto', 'prov:free-flash', 'prov:claude-opus'],
  });
  assert.equal(kept, 'prov:claude-opus');

  // If the persisted model is no longer available in loaded list, gracefully fall back to defaultId
  const fallback = resolvePreferredModel({
    currentModel: 'prov:retired-model',
    savedModel: 'prov:retired-model',
    touched: true,
    defaultId: 'prov:free-flash',
    availableIds: ['auto', 'prov:free-flash'],
  });
  assert.equal(fallback, 'prov:free-flash');

  // Fresh user with no saved pref adopts defaultId
  const fresh = resolvePreferredModel({
    currentModel: 'auto',
    savedModel: null,
    touched: false,
    defaultId: 'prov:free-flash',
    availableIds: ['auto', 'prov:free-flash'],
  });
  assert.equal(fresh, 'prov:free-flash');
});

test('task metadata helpers format model badge, instruction visibility, and PAUSED confirm timers accurately', () => {
  const badge = formatModelBadge('p1:csot/DeepSeek-V4-0731', 'PAID');
  assert.deepEqual(badge, {
    label: 'DeepSeek-V4',
    fullLabel: 'p1:csot/DeepSeek-V4-0731',
    paid: true,
  });

  assert.equal(
    shouldShowTaskInstruction({ type: 'modify', instruction: '把顶栏改成深色', rawUserContent: '把顶栏改成深色' }, '修改已完成'),
    true,
  );
  assert.equal(
    shouldShowTaskInstruction({ type: 'generate', instruction: '', rawUserContent: '' }, '应用已生成'),
    false,
  );

  // PAUSED checkpoint & awaitingContinue detection
  const pausedErr = isTaskPausedState({ status: 'FAILED', errorCode: 'PAUSED', confirm: null });
  assert.equal(pausedErr.pausedCheckpoint, true);
  assert.equal(pausedErr.awaitingContinue, false);

  const awaiting = isTaskPausedState({
    status: 'RUNNING',
    errorCode: null,
    confirm: { id: 'c1', kind: 'continue', state: 'pending', timeoutMinutes: 5, createdAt: '2026-12-07T06:00:00Z' },
  });
  assert.equal(awaiting.awaitingConfirm, true);
  assert.equal(awaiting.awaitingContinue, true);

  const countdown = computeConfirmWaitDisplay(
    { id: 'c1', kind: 'continue', state: 'pending', timeoutMinutes: 5, createdAt: '2026-12-07T06:00:00Z' },
    Date.parse('2026-12-07T06:01:30Z'),
    null,
  );
  assert.equal(countdown?.mode, 'countdown');
  assert.equal(countdown?.text, '剩余 03:30');

  const elapsed = computeConfirmWaitDisplay(
    { id: 'c2', kind: 'continue', state: 'pending' },
    Date.parse('2026-12-07T06:01:05Z'),
    Date.parse('2026-12-07T06:00:00Z'),
  );
  assert.equal(elapsed?.mode, 'elapsed');
  assert.equal(elapsed?.text, '已等待 01:05');

  // TaskStream reducer tracks confirmReceivedAt on pending and clears on accepted
  let s = emptyTaskStream('task_p');
  s = reduceEvent(s, {
    seq: 1,
    createdAt: '2026-12-07T06:00:00Z',
    type: 'confirm',
    payload: { id: 'cf_1', kind: 'storage', state: 'pending', title: '开通文件存储' },
  });
  assert.equal(s.confirm?.kind, 'storage');
  assert.equal(s.confirmReceivedAt, Date.parse('2026-12-07T06:00:00Z'));

  s = reduceEvent(s, {
    seq: 2,
    createdAt: '2026-12-07T06:00:10Z',
    type: 'confirm',
    payload: { id: 'cf_1', kind: 'storage', state: 'accepted' },
  });
  assert.equal(s.confirmReceivedAt, null);
});

test('buildAskHistory filters out cancelled and failed messages so stopped prompts never merge into next turn', () => {
  const history = buildAskHistory(
    [
      { role: 'user', content: '做一个审批看板', status: 'ok' },
      { role: 'assistant', content: '已生成审批看板 V1', status: 'ok' },
      { role: 'user', content: '这条消息被用户中途停止了', status: 'cancelled' },
      { role: 'system', content: 'Pallas 的回复被用户取消', status: 'ok' },
      { role: 'user', content: '这条消息发送失败了', status: 'failed' },
      {
        role: 'user',
        content: '帮我加个筛选栏',
        status: 'ok',
        assets: [{ id: 'a1', name: '设计稿.png', mime: 'image/png' }],
      },
      { role: 'assistant', content: '好的，已经补充了筛选栏', status: 'ok' },
    ],
    '做一个审批看板',
    { maxContentLen: 2000, maxFileContentLen: 40000 },
  );

  assert.deepEqual(history, [
    { role: 'assistant', content: '已生成审批看板 V1' },
    { role: 'user', content: '帮我加个筛选栏\n（附带文件：设计稿.png）' },
    { role: 'assistant', content: '好的，已经补充了筛选栏' },
  ]);
});

test('buildRetryTaskOptions preserves extra instructions and assetIds; running send limit allows 2000 steer and 12000 queue', () => {
  assert.equal(buildRetryTaskOptions('', []), undefined);
  assert.equal(buildRetryTaskOptions('   ', undefined), undefined);
  assert.deepEqual(buildRetryTaskOptions('  把按钮改成蓝色  ', []), { content: '把按钮改成蓝色' });
  assert.deepEqual(buildRetryTaskOptions('', ['asset_1']), { assetIds: ['asset_1'] });
  assert.deepEqual(buildRetryTaskOptions('参考新原型图', ['asset_1', 'asset_2']), {
    content: '参考新原型图',
    assetIds: ['asset_1', 'asset_2'],
  });

  assert.equal(validateRunningSendLength('steer', 2000), null);
  assert.match(validateRunningSendLength('steer', 2001) ?? '', /加入下一轮队列/);
  assert.equal(validateRunningSendLength('queue', 2001), null);
  assert.equal(validateRunningSendLength('queue', 12000), null);
  assert.match(validateRunningSendLength('queue', 12001) ?? '', /12,000/);
});
