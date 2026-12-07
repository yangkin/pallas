import test from 'node:test';
import assert from 'node:assert/strict';
import {
  RESUME_TASK_RE,
  formatSteerDeliveryToast,
  formatStoppedTaskExplanation,
  formatTaskProgressSummary,
  isAdvisoryQuestion,
  isDeferredBuildRequest,
  isProgressQuery,
  isReadOnlyStoppedQuestion,
  isStopReasonQuery,
  looksLikePureStaticPrompt,
  nextBuildWaitState,
  shouldBlockAutoBuild,
  shouldForceStartBuild,
  steerDeliveryLabel,
  summarizeCompletionChanges,
  summarizeVerifyChecks,
  type ConversationBuildWaitState,
} from '../src/lib/workbenchHelpers.ts';

test('Scenario 1: advisory question never triggers force start build', () => {
  const q = '设备报修流程应该从哪里开始梳理？';
  assert.equal(isAdvisoryQuestion(q), true);
  assert.equal(shouldForceStartBuild(q), false);

  const moreAdvisory = [
    '怎么开始准备设备台账？',
    '如何开始学习这个系统？',
    '应该从何开始梳理业务流程？',
    '先梳理一下角色与字段',
    '要不要加审批流？',
    '应该怎么开始做报修流程？',
  ];
  for (const s of moreAdvisory) {
    assert.equal(shouldForceStartBuild(s), false, `should NOT force start: ${s}`);
  }
});

test('Scenario 2: persisted waiting_materials state holds across field/attachment/question turns until explicit start', () => {
  let state: ConversationBuildWaitState = 'idle';

  const deferTurn = '我先发旧表，流程稍后给你，先别开始。';
  assert.equal(isDeferredBuildRequest(deferTurn), true);
  assert.equal(shouldBlockAutoBuild({ text: deferTurn, buildWaitState: state }), true);
  state = nextBuildWaitState(state, deferTurn);
  assert.equal(state, 'waiting_materials');

  const followUps = [
    '再补一个紧急程度字段',
    '请根据我附上的参考内容帮我处理',
    '要不要加审批流？',
    '旧表里还有停机时长字段，先记下来',
  ];
  for (const turn of followUps) {
    assert.equal(shouldBlockAutoBuild({ text: turn, buildWaitState: state }), true, `must stay blocked: ${turn}`);
    state = nextBuildWaitState(state, turn);
    assert.equal(state, 'waiting_materials', `must remain waiting_materials: ${turn}`);
  }

  const readyTurn = '材料齐了，开始做';
  assert.equal(isDeferredBuildRequest(readyTurn), false);
  assert.equal(shouldForceStartBuild(readyTurn), true);
  assert.equal(shouldBlockAutoBuild({ text: readyTurn, buildWaitState: state }), false);
  state = nextBuildWaitState(state, readyTurn);
  assert.equal(state, 'ready_to_build');
});

test('Scenario 3: clear fast-path pure static counter detection', () => {
  const prompt = '直接生成一个静态点检计数器。';
  assert.equal(shouldForceStartBuild(prompt), true);
  assert.equal(looksLikePureStaticPrompt(prompt), true);

  assert.equal(looksLikePureStaticPrompt('做一个静态工时计算器'), true);
  assert.equal(looksLikePureStaticPrompt('生成一个静态设备台账'), true);
  assert.equal(looksLikePureStaticPrompt('做一个带数据库的静态点检计数器'), false);
  assert.equal(looksLikePureStaticPrompt('用云服务做一个静态看板'), false);
  assert.equal(looksLikePureStaticPrompt('用 React 做一个静态点检计数器'), false);
  assert.equal(looksLikePureStaticPrompt('用 Vue 做一个静态表单'), false);
});

test('Scenario 4: running task progress query vs imperative steer and honest delivery labels', () => {
  assert.equal(isProgressQuery('现在做到哪了？'), true);
  assert.equal(isProgressQuery('做到哪了'), true);
  assert.equal(isProgressQuery('当前进度怎么样'), true);
  assert.equal(isProgressQuery('进展如何？'), true);
  assert.equal(isProgressQuery('还有多久'), true);
  assert.equal(isProgressQuery('跑到哪一步了？'), true);
  assert.equal(isProgressQuery('正在干嘛'), true);

  // Mid-run edit / mixed imperative instructions MUST NOT be swallowed as progress query
  assert.equal(isProgressQuery('签收先别做'), false);
  assert.equal(isProgressQuery('现在做到哪了？顺便把签收先别做'), false);
  assert.equal(isProgressQuery('把按钮改大一点'), false);

  const summary = formatTaskProgressSummary({
    task: {
      status: 'RUNNING',
      phaseLabel: 'AI 正在编写页面',
      progress: 55,
      todos: [
        { content: '搭建布局', status: 'completed' },
        { content: '实现筛选栏', status: 'in_progress' },
        { content: '联调校验', status: 'pending' },
      ],
    },
    stream: {
      tools: [{ name: 'edit', summary: '编辑 src/App.tsx +22 行', state: 'end', ok: true }],
    },
  });
  assert.ok(summary.includes('55%'));
  assert.ok(summary.includes('AI 正在编写页面'));
  assert.ok(summary.includes('1 / 3'));
  assert.ok(summary.includes('实现筛选栏'));
  assert.ok(summary.includes('编辑 src/App.tsx +22 行'));

  assert.equal(steerDeliveryLabel('applied_current_turn'), '已用于本轮');
  assert.equal(steerDeliveryLabel('pending_steer'), '等待本轮处理');
  assert.equal(steerDeliveryLabel('queued_next_round'), '已安排到下一轮');
  assert.ok(formatSteerDeliveryToast('pending_steer').includes('等待本轮处理'));
  assert.ok(!formatSteerDeliveryToast('pending_steer').includes('已用于本轮'));
  assert.ok(formatSteerDeliveryToast('queued_next_round').includes('已安排到下一轮'));
});

test('Scenario 5: stopped/paused reason query never matches explicit resume', () => {
  const stopQ = '刚才为什么停了？';
  assert.equal(isStopReasonQuery(stopQ), true);
  assert.equal(isReadOnlyStoppedQuestion(stopQ), true);
  assert.equal(RESUME_TASK_RE.test(stopQ), false);

  assert.equal(isStopReasonQuery('报错原因是什么'), true);
  assert.equal(isStopReasonQuery('停在哪一步了？'), true);
  assert.equal(isReadOnlyStoppedQuestion('这个页面现在有哪些字段？'), true);
  assert.equal(isReadOnlyStoppedQuestion(stopQ, { hasAssets: true }), false);

  const resumeCmd = '继续刚才的任务';
  assert.equal(RESUME_TASK_RE.test(resumeCmd), true);
  assert.equal(isStopReasonQuery(resumeCmd), false);
  assert.equal(isReadOnlyStoppedQuestion(resumeCmd), false);

  const explanation = formatStoppedTaskExplanation({
    task: {
      status: 'FAILED',
      phaseLabel: 'AI 正在编写',
      progress: 68,
      error: { code: 'TURN_LIMIT', message: '超过最大轮数 60，已停止' },
      resumable: true,
      retryable: true,
    },
  });
  assert.ok(explanation.includes('TURN_LIMIT'));
  assert.ok(explanation.includes('超过最大轮数 60，已停止'));
  assert.ok(explanation.includes('68%'));
  assert.ok(explanation.includes('未自动继续'));
});

test('Scenario 6: completion card diff and verify checks summary preserves untouched schema/policies hints', () => {
  const diff = summarizeCompletionChanges({
    files: [
      { path: 'src/App.tsx', status: 'M', added: 18, removed: 12 },
      { path: 'src/styles/filter.css', status: 'M', added: 9, removed: 4 },
    ],
    totalAdded: 27,
    totalRemoved: 16,
  });
  assert.equal(diff.fileCount, 2);
  assert.equal(diff.totalAdded, 27);
  assert.equal(diff.totalRemoved, 16);
  assert.equal(diff.schemaUntouched, true);
  assert.equal(diff.policiesUntouched, true);
  assert.ok(diff.preservedSummary.includes('cloud/schema.sql'));
  assert.ok(diff.preservedSummary.includes('cloud/policies.json'));

  const touched = summarizeCompletionChanges({
    files: [{ path: 'cloud/schema.sql', status: 'M', added: 5, removed: 0 }],
    totalAdded: 5,
    totalRemoved: 0,
  });
  assert.equal(touched.schemaUntouched, false);
  assert.equal(touched.policiesUntouched, true);

  const checks = summarizeVerifyChecks([
    { name: 'typecheck', ok: true },
    { name: 'build', ok: true },
    { name: 'smoke', ok: false, detail: 'warning' },
    { name: 'skill-check', ok: true, skipped: true },
  ]);
  assert.deepEqual(checks, { total: 4, passed: 2, failed: 1, skipped: 1, active: 3 });
});
