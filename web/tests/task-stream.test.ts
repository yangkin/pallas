import test from 'node:test';
import assert from 'node:assert/strict';
import { emptyTaskStream, mergePolledTodos, reduceEvent } from '../src/lib/taskStreamReducer.ts';

test('reduceEvent enforces monotonic progress and never regresses on verify-fix rounds', () => {
  let s = emptyTaskStream('task_1');
  s = reduceEvent(s, { seq: 1, createdAt: '2026-12-04T00:00:01Z', type: 'status', payload: { status: 'VERIFYING', phaseLabel: '正在校验', progress: 78 } });
  assert.equal(s.progress, 78);
  s = reduceEvent(s, { seq: 2, createdAt: '2026-12-04T00:00:02Z', type: 'status', payload: { status: 'RUNNING', phaseLabel: '正在自动修复', progress: 50 } });
  assert.equal(s.progress, 78);
  s = reduceEvent(s, { seq: 3, createdAt: '2026-12-04T00:00:03Z', type: 'status', payload: { status: 'COMMITTING', phaseLabel: '正在保存版本', progress: 92 } });
  assert.equal(s.progress, 92);
});

test('mergePolledTodos never clobbers live SSE todos with an empty polled array', () => {
  const live = [
    { content: '搭建看板布局', status: 'completed' as const },
    { content: '接入图表与筛选', status: 'in_progress' as const },
  ];
  assert.deepEqual(mergePolledTodos([], live), live);
  assert.deepEqual(mergePolledTodos(undefined, live), live);
  const updated = [
    { content: '搭建看板布局', status: 'completed' as const },
    { content: '接入图表与筛选', status: 'completed' as const },
  ];
  assert.deepEqual(mergePolledTodos(updated, live), updated);
});

test('reduceEvent updates draftPreview monotonically and clears it upon task finish', () => {
  let s = emptyTaskStream('task_1');
  s = reduceEvent(s, { seq: 1, createdAt: '2026-12-04T00:00:01Z', type: 'draft_preview', payload: { url: '/api/tasks/task_1/draft-preview/tok123/', rev: 1 } });
  assert.deepEqual(s.draftPreview, { url: '/api/tasks/task_1/draft-preview/tok123/', rev: 1 });

  s = reduceEvent(s, { seq: 2, createdAt: '2026-12-04T00:00:02Z', type: 'draft_preview', payload: { url: '/api/tasks/task_1/draft-preview/tok123/', rev: 2 } });
  assert.deepEqual(s.draftPreview, { url: '/api/tasks/task_1/draft-preview/tok123/', rev: 2 });

  s = reduceEvent(s, { seq: 3, createdAt: '2026-12-04T00:00:03Z', type: 'finished', payload: { status: 'SUCCEEDED', versionId: 'ver_1' } });
  assert.equal(s.draftPreview, null);
  assert.equal(s.progress, 100);
});

test('reduceEvent ignores empty todo SSE arrays when todos already exist and preserves verify imageUrl', () => {
  let s = emptyTaskStream('task_2');
  s = reduceEvent(s, {
    seq: 1,
    createdAt: '2026-12-04T00:00:01Z',
    type: 'todo',
    payload: { items: [{ content: '搭建页面', status: 'in_progress' }] },
  });
  assert.equal(s.todos.length, 1);

  s = reduceEvent(s, {
    seq: 2,
    createdAt: '2026-12-04T00:00:02Z',
    type: 'todo',
    payload: { items: [] },
  });
  assert.equal(s.todos.length, 1);

  s = reduceEvent(s, {
    seq: 3,
    createdAt: '2026-12-04T00:00:03Z',
    type: 'verify',
    payload: { checks: [{ name: '冒烟测试', ok: true }], imageUrl: '/api/tasks/task_2/shots/sh_abc' },
  });
  const vf = s.timeline.find((x) => x.kind === 'verify');
  assert.ok(vf && vf.kind === 'verify');
  assert.equal(vf.imageUrl, '/api/tasks/task_2/shots/sh_abc');
});
