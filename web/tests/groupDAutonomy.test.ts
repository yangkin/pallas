import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
  RESUME_TASK_RE,
  applySteerEventToTimeline,
  applySteerStreamEvent,
  canEmitBuildDirective,
  classifyPendingConfirmReply,
  countMaterialTurns,
  formatConfirmContextExplanation,
  formatSteerDeliveryToast,
  formatStoppedTaskExplanation,
  formatTaskProgressSummary,
  hasExplicitBuildAuthorization,
  isAdvisoryQuestion,
  isAssistantAwaitingConfirmation,
  isDeferredBuildRequest,
  isHesitationOrOptionQuestion,
  isMissedStartClaim,
  isProgressQuery,
  isReadOnlyAnalysisQuestion,
  isReadOnlyStoppedQuestion,
  isShortNonChoiceReply,
  isStopReasonQuery,
  looksLikePureStaticPrompt,
  nextBuildWaitState,
  recordSteerDelivery,
  resolveComposerStatusBadge,
  resolveSteerDelivery,
  shouldAuthorizePlanExecution,
  shouldBlockAutoBuild,
  shouldForceStartBuild,
  shouldShowMissedStartRetry,
  steerDeliveryLabel,
  stripAllBuildMarkers,
  stripQuotedMentions,
  summarizeCompletionChanges,
  summarizeVerifyChecks,
  type ConversationBuildWaitState,
  type SteerDeliveryEntry,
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

  assert.equal(steerDeliveryLabel('applied_current_turn'), '本轮已采用');
  assert.equal(steerDeliveryLabel('pending_steer'), '等待本轮处理');
  assert.equal(steerDeliveryLabel('queued_next_round'), '已加入下一轮');
  assert.equal(steerDeliveryLabel('not_applied'), '本轮未采用');
  assert.ok(formatSteerDeliveryToast('pending_steer').includes('等待本轮处理'));
  assert.ok(!formatSteerDeliveryToast('pending_steer').includes('本轮已采用'));
  assert.ok(formatSteerDeliveryToast('queued_next_round').includes('已加入下一轮'));
  assert.ok(formatSteerDeliveryToast('not_applied').includes('本轮未采用'));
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

  // CompletionCard 必须包含实际改动、验证结果与版本回退入口（zhiye:open-versions）
  const chatPanelSrc = readFileSync('src/workbench/ChatPanel.tsx', 'utf8');
  assert.ok(chatPanelSrc.includes('实际改动'));
  assert.ok(chatPanelSrc.includes('验证结果'));
  assert.ok(chatPanelSrc.includes('版本回退'));
  assert.ok(chatPanelSrc.includes('zhiye:open-versions'));
});

test('Scenario 7: strict independent build authorization gate blocks temporal preconditions, quoted mentions, and rogue [[build:react]]', () => {
  // 真实复现的两轮对话
  let state: ConversationBuildWaitState = 'idle';
  const turn1 = '先别开始做，我会分两次给你材料';
  assert.equal(isDeferredBuildRequest(turn1), true);
  assert.equal(isDeferredBuildRequest('分两次给你'), true);
  assert.equal(isDeferredBuildRequest('分批给你'), true);
  assert.equal(isDeferredBuildRequest('先列出来让我确认'), true);
  assert.equal(hasExplicitBuildAuthorization(turn1, false), false);
  state = nextBuildWaitState(state, turn1);
  assert.equal(state, 'waiting_materials');

  const turn2 = '开始做之前，能把字段列出来让我确认吗？';
  assert.equal(hasExplicitBuildAuthorization(turn2, true), false);
  assert.equal(hasExplicitBuildAuthorization(turn2, false), false);
  assert.equal(shouldForceStartBuild(turn2), false);
  assert.equal(canEmitBuildDirective(turn2, true), false);
  assert.equal(canEmitBuildDirective(turn2, false), false);
  assert.equal(shouldBlockAutoBuild({ text: turn2, buildWaitState: state }), true);
  state = nextBuildWaitState(state, turn2);
  assert.equal(state, 'waiting_materials');

  // 引号提及「开始做」绝不视为祈使命令
  assert.equal(stripQuotedMentions('说完“开始做”才会生成吗？'), '说完 才会生成吗？');
  for (const quoted of [
    '说完“开始做”才会生成吗？',
    '你说完“开始做”就会建应用吗？',
    '你说完「开始做」就会建应用',
    '发送 `直接生成` 就会创建吗？',
  ]) {
    assert.equal(hasExplicitBuildAuthorization(quoted, false), false, quoted);
    assert.equal(hasExplicitBuildAuthorization(quoted, true), false, quoted);
    assert.equal(canEmitBuildDirective(quoted, false), false, quoted);
    assert.equal(shouldBlockAutoBuild({ text: quoted, buildWaitState: 'idle' }), true, quoted);
  }

  // waiting_materials 下拒绝宽松肯定/假设条件，仅接受严格放行开工指令
  for (const loose of ['按你的', '好的', '没问题', '可以', '如果没问题就开始做', '等会儿开始做', '确认后再开始做']) {
    assert.equal(hasExplicitBuildAuthorization(loose, true), false, loose);
    assert.equal(nextBuildWaitState('waiting_materials', loose), 'waiting_materials', loose);
  }
  for (const release of [
    '材料齐了，开始做',
    '材料都发完了，开始吧',
    '资料齐了，开始生成',
    '现在开始做',
    '可以开始做了',
    '直接开始生成',
    '开始生成吧',
    '动手做吧',
    '不用等了，开始做',
    '字段没问题。材料齐了，开始做！',
  ]) {
    assert.equal(hasExplicitBuildAuthorization(release, true), true, release);
    assert.equal(shouldBlockAutoBuild({ text: release, buildWaitState: 'waiting_materials' }), false, release);
  }

  // 即使异常模型吐出 [[build:react]]，咨询问答与 waiting_materials 必须拦截且剥离标记
  assert.equal(
    shouldBlockAutoBuild({ text: '设备报修流程应该从哪里开始梳理？', buildWaitState: 'idle' }),
    true,
  );
  assert.equal(
    shouldBlockAutoBuild({ text: '材料齐了，开始做', buildWaitState: 'waiting_materials', serverBuildAuthorized: false }),
    true,
  );
  assert.equal(
    stripAllBuildMarkers('[[build:react]] 建议先梳理报修单核心字段。\n[[BUILD:日常开发]]'),
    '建议先梳理报修单核心字段。\n',
  );

  // 非 waiting 直接祈使构建 + 双纯静态计数器快速路径
  assert.equal(hasExplicitBuildAuthorization('直接生成一个静态计数器', false), true);
  assert.equal(hasExplicitBuildAuthorization('直接生成一个静态点检计数器。', false), true);
  assert.equal(hasExplicitBuildAuthorization('帮我做一个设备报修台账', false), true);
  assert.equal(hasExplicitBuildAuthorization('开发前端页面', false), true);
  assert.equal(looksLikePureStaticPrompt('直接生成一个静态计数器'), true);
  assert.equal(looksLikePureStaticPrompt('直接生成一个静态点检计数器。'), true);
});

test('Scenario 8: plan-phase context-aware short affirmative authorization', () => {
  // 追问细节后回复「没问题 / 好的 / 可以 / OK / 同意」不得直接开工
  for (const shortReply of ['没问题', '好的', '好', '可以', '行', 'OK', 'ok', '同意', '嗯', '赞同', '收到']) {
    assert.equal(shouldAuthorizePlanExecution(shortReply, '要不要加优先级字段？'), false, shortReply);
    assert.equal(shouldAuthorizePlanExecution(shortReply, '你更倾向于方案 A 还是方案 B？'), false, shortReply);
    assert.equal(shouldAuthorizePlanExecution(shortReply, '应用名称叫「报修台账」可以吗？'), false, shortReply);
    assert.equal(shouldAuthorizePlanExecution(shortReply, '开始生成之前，先确认要不要导出 Excel？'), false, shortReply);
    assert.equal(shouldAuthorizePlanExecution(shortReply, null), false, shortReply);
  }

  // 含未回答细节问句即使末尾附带套话也不得仅凭「没问题」开工
  assert.equal(
    shouldAuthorizePlanExecution('没问题', '要不要加优先级字段？确认按以上计划开始生成吗？'),
    false,
  );

  // 助手明确询问执行完整计划时放行
  assert.equal(shouldAuthorizePlanExecution('没问题', '确认按以上计划开始生成吗？'), true);
  assert.equal(shouldAuthorizePlanExecution('同意', '确认执行当前计划吗？'), true);
  assert.equal(shouldAuthorizePlanExecution('可以', '可以开始生成了吗？'), true);
  assert.equal(shouldAuthorizePlanExecution('没问题', '如无异议请回复确认开始开发。'), true);
  assert.equal(shouldAuthorizePlanExecution('开始吧', '点击开始开发或回复没问题即开始。'), true);

  // 显式计划执行命令始终放行
  for (const cmd of ['按这个计划开始做', '开始生成', '确认执行计划', '同意并开始开发']) {
    assert.equal(shouldAuthorizePlanExecution(cmd, '要不要加优先级字段？'), true, cmd);
  }
});

test('Scenario 9: running progress queries, paused benefit/risk questions, resume commands, and pending confirm card guard', () => {
  // 运行中新增进度问句
  for (const q of ['进度多少了', '大概完成百分之多少', '完成百分之几了', '现在做到哪了？', '还要多久', '目前状态是什么']) {
    assert.equal(isProgressQuery(q), true, q);
  }
  assert.equal(isProgressQuery('进度多少了，顺便把按钮改蓝'), false);
  assert.equal(isProgressQuery('进度多少了，把按钮改蓝'), false);
  assert.equal(isProgressQuery('签收先别做'), false);

  // 暂停/停止阶段只读利弊与风险问题（即使不含问号或包含「改成」）
  for (const q of [
    '改成每页 20 条有什么好处',
    '这样做有什么风险',
    '刚才为什么停了？',
    '为什么',
    '有什么影响',
    '优缺点',
    '区别是什么',
    'A 和 B 各有什么代价',
  ]) {
    assert.equal(isReadOnlyStoppedQuestion(q), true, q);
    assert.equal(RESUME_TASK_RE.test(q), false, q);
  }
  assert.equal(isReadOnlyAnalysisQuestion('改成每页 20 条有什么好处'), true);
  assert.equal(isReadOnlyAnalysisQuestion('改成每页 20 条有什么好处，顺便帮我改一下'), false);

  // 显式继续命令干净恢复
  for (const r of ['继续', '同意继续', '继续刚才的任务', '继续！']) {
    assert.equal(RESUME_TASK_RE.test(r), true, r);
    assert.equal(isReadOnlyStoppedQuestion(r), false, r);
  }
  assert.equal(RESUME_TASK_RE.exec('继续，把导出按钮放右侧')?.[5], '把导出按钮放右侧');

  // Pending confirm / choice 确认卡等待期间：提问风险/代价绝不自动提交
  assert.equal(classifyPendingConfirmReply('这样做有什么风险', { kind: 'continue' }), 'question');
  assert.equal(classifyPendingConfirmReply('这样做有什么风险', { kind: 'choice' }), 'question');
  assert.equal(classifyPendingConfirmReply('A 和 B 各有什么代价', { kind: 'choice' }), 'question');
  assert.equal(classifyPendingConfirmReply('这样做有什么风险', { kind: 'cloud' }), 'question');
  assert.equal(classifyPendingConfirmReply('同意继续', { kind: 'continue' }), 'accept');
  assert.equal(classifyPendingConfirmReply('继续', { kind: 'continue' }), 'accept');
  assert.equal(classifyPendingConfirmReply('暂不继续', { kind: 'continue' }), 'decline');
  assert.equal(classifyPendingConfirmReply('选方案 A', { kind: 'choice' }), 'choice_reply');

  const fallback = formatConfirmContextExplanation(
    {
      id: 'cf_choice',
      kind: 'choice',
      state: 'pending',
      title: '分页方案选择',
      reason: '需要确认列表分页方式',
      options: ['方案 A：前端静态分页', '方案 B：服务端游标分页'],
    },
    'A 和 B 各有什么代价',
  );
  assert.ok(fallback.includes('方案 A'));
  assert.ok(fallback.includes('方案 B'));
  assert.ok(fallback.includes('任务仍保持暂停'));
});

test('Scenario 10: real three-way honest steer delivery status (received -> applied_current_turn / queued_next_round with queuedId / not_applied)', () => {
  assert.equal(steerDeliveryLabel('received'), '已收到');
  assert.ok(formatSteerDeliveryToast('received').includes('已收到'));
  assert.ok(!formatSteerDeliveryToast('received').includes('本轮已采用'));

  // 1) POST /steer 初始响应：严格停留在 received（已收到）
  let ledger: SteerDeliveryEntry[] = [];
  ledger = recordSteerDelivery(ledger, {
    steerId: 'str_001',
    messageId: 'msg_001',
    text: '签收先别做',
    status: 'received',
    label: '已收到',
    detail: '已收到，等待执行端模型回合实际消费',
  });
  ledger = recordSteerDelivery(ledger, {
    steerId: 'str_002',
    messageId: 'msg_002',
    text: '导出按钮放右侧',
    status: 'received',
    label: '已收到',
    detail: '已收到，等待执行端模型回合实际消费',
  });
  ledger = recordSteerDelivery(ledger, {
    steerId: 'str_003',
    messageId: 'msg_003',
    text: '字体换小一号',
    status: 'received',
    label: '已收到',
  });
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_001' })?.status, 'received');
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_001' })?.label, '已收到');

  // 2) 仅在收到 runner steer_applied 消费回执 SSE 时才翻转为 applied_current_turn（本轮已采用）
  ledger = applySteerStreamEvent(ledger, 'steer_applied', {
    steerId: 'str_001',
    text: '签收先别做',
    deliveryStatus: 'applied_current_turn',
    deliveryLabel: '本轮已采用',
  });
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_001' })?.status, 'applied_current_turn');
  assert.equal(resolveSteerDelivery(ledger, { messageId: 'msg_001' })?.label, '本轮已采用');
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_002' })?.status, 'received');

  // 乱序到达的旧 steer(received) 绝不能把已采纳的 steer 倒退回 received
  ledger = applySteerStreamEvent(ledger, 'steer', {
    steerId: 'str_001',
    messageId: 'msg_001',
    text: '签收先别做',
    deliveryStatus: 'received',
    deliveryLabel: '已收到',
  });
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_001' })?.status, 'applied_current_turn');

  // 3) 仅当 steer_deferred 携带真实落库 queuedId 时，才翻转为 queued_next_round（已加入下一轮）
  ledger = applySteerStreamEvent(ledger, 'steer_deferred', {
    steerId: 'str_002',
    queuedId: 'queue_real_001',
    queued: true,
    text: '导出按钮放右侧',
    deliveryStatus: 'queued_next_round',
    deliveryLabel: '已加入下一轮',
    expired: true,
  });
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_002' })?.status, 'queued_next_round');
  assert.equal(resolveSteerDelivery(ledger, { messageId: 'msg_002' })?.label, '已加入下一轮');
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_002' })?.queuedId, 'queue_real_001');

  // 4) 若 steer_deferred 缺少真实 queuedId（例如任务取消/入队失败），绝不伪称「已加入下一轮」，必须降级为 not_applied（本轮未采用）
  ledger = applySteerStreamEvent(ledger, 'steer_deferred', {
    steerId: 'str_003',
    text: '字体换小一号',
    deliveryStatus: 'queued_next_round',
    deliveryLabel: '已加入下一轮',
    expired: true,
  });
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_003' })?.status, 'not_applied');
  assert.equal(resolveSteerDelivery(ledger, { steerId: 'str_003' })?.label, '本轮未采用');

  // 5) 无 steerId 时按 text 匹配最早一条未采纳记录
  let dupLedger: SteerDeliveryEntry[] = [
    { steerId: 'str_a', text: '调大字号', status: 'received', label: '已收到' },
    { steerId: 'str_b', text: '调大字号', status: 'received', label: '已收到' },
  ];
  dupLedger = applySteerStreamEvent(dupLedger, 'steer_applied', { text: '调大字号' });
  assert.equal(dupLedger[0].status, 'applied_current_turn');
  assert.equal(dupLedger[0].label, '本轮已采用');
  assert.equal(dupLedger[1].status, 'received');

  // 6) Timeline 同步更新验证（含真实 queuedId 与无 queuedId 降级）
  let tl: Array<{
    kind: string;
    key: string;
    text?: string;
    steerId?: string;
    queuedId?: string;
    deliveryStatus?: string;
    deliveryLabel?: string;
  }> = [
    { kind: 'steer', key: 'sr1', text: '签收先别做' },
    { kind: 'steer', key: 'sr2', text: '导出按钮放右侧' },
    { kind: 'steer', key: 'sr3', text: '字体换小一号' },
  ];
  tl = applySteerEventToTimeline(tl, 'steer', { steerId: 'str_001', text: '签收先别做', deliveryStatus: 'received', deliveryLabel: '已收到' });
  tl = applySteerEventToTimeline(tl, 'steer', { steerId: 'str_002', text: '导出按钮放右侧', deliveryStatus: 'received', deliveryLabel: '已收到' });
  tl = applySteerEventToTimeline(tl, 'steer', { steerId: 'str_003', text: '字体换小一号', deliveryStatus: 'received', deliveryLabel: '已收到' });
  tl = applySteerEventToTimeline(tl, 'steer_applied', { steerId: 'str_001', text: '签收先别做', deliveryStatus: 'applied_current_turn', deliveryLabel: '本轮已采用' });
  tl = applySteerEventToTimeline(tl, 'steer_deferred', { steerId: 'str_002', queuedId: 'queue_tl_1', queued: true, text: '导出按钮放右侧', deliveryStatus: 'queued_next_round', deliveryLabel: '已加入下一轮' });
  tl = applySteerEventToTimeline(tl, 'steer_deferred', { steerId: 'str_003', queued: false, text: '字体换小一号', deliveryStatus: 'not_applied', deliveryLabel: '本轮未采用' });
  assert.equal(tl[0].deliveryStatus, 'applied_current_turn');
  assert.equal(tl[0].deliveryLabel, '本轮已采用');
  assert.equal(tl[1].deliveryStatus, 'queued_next_round');
  assert.equal(tl[1].deliveryLabel, '已加入下一轮');
  assert.equal(tl[1].queuedId, 'queue_tl_1');
  assert.equal(tl[2].deliveryStatus, 'not_applied');
  assert.equal(tl[2].deliveryLabel, '本轮未采用');
});

test('Scenario 11: whole-turn veto blocks conditional futures, trailing caveats, hesitation, option questions, and field confirmations', () => {
  const blockedPhrases = [
    '等负责人审核通过后，我们可以开始做',
    '我觉得可以开始做，但还缺两份材料',
    '我还没想好',
    '两个选项分别是什么意思',
  ];
  for (const phrase of blockedPhrases) {
    assert.equal(hasExplicitBuildAuthorization(phrase, false), false, `idle auth blocked: ${phrase}`);
    assert.equal(hasExplicitBuildAuthorization(phrase, true), false, `waiting auth blocked: ${phrase}`);
    assert.equal(canEmitBuildDirective(phrase, false), false, `canEmit blocked: ${phrase}`);
    assert.equal(shouldForceStartBuild(phrase), false, `forceStart blocked: ${phrase}`);
    assert.equal(shouldBlockAutoBuild({ text: phrase, buildWaitState: 'idle' }), true, `autoBuild blocked: ${phrase}`);
    assert.equal(shouldAuthorizePlanExecution(phrase, '确认按以上计划开始生成吗？'), false, `planExec blocked: ${phrase}`);
  }

  assert.equal(isDeferredBuildRequest('等负责人审核通过后，我们可以开始做'), true);
  assert.equal(isDeferredBuildRequest('我觉得可以开始做，但还缺两份材料'), true);
  assert.equal(isDeferredBuildRequest('我还没想好'), true);
  assert.equal(isHesitationOrOptionQuestion('我还没想好'), true);
  assert.equal(isHesitationOrOptionQuestion('两个选项分别是什么意思'), true);
  assert.equal(isShortNonChoiceReply('没问题'), true);

  // 确认字段时回复「没问题」：0 create, 0 generate, 0 confirm
  const fieldPrompt = '报修单包含设备编号、故障现象、紧急程度三个字段，这些字段可以吗？';
  assert.equal(canEmitBuildDirective('没问题', false, fieldPrompt), false);
  assert.equal(shouldBlockAutoBuild({ text: '没问题', buildWaitState: 'idle', lastAssistantMessage: fieldPrompt }), true);
  assert.equal(shouldAuthorizePlanExecution('没问题', fieldPrompt), false);

  // 确认卡/方案选择卡：我还没想好 / 两个选项分别是什么意思 / 没问题 绝不触发 confirm 提交
  assert.equal(classifyPendingConfirmReply('我还没想好', { kind: 'choice' }), 'question');
  assert.equal(classifyPendingConfirmReply('两个选项分别是什么意思', { kind: 'choice' }), 'question');
  assert.equal(classifyPendingConfirmReply('没问题', { kind: 'choice' }), 'ambiguous');
  assert.equal(classifyPendingConfirmReply('没问题', { kind: 'continue' }), 'ambiguous');
  assert.equal(classifyPendingConfirmReply('没问题', { kind: 'cloud' }), 'ambiguous');

  // 明确授权「材料齐了，按这个方案开始做」干净放行
  const explicitAuth = '材料齐了，按这个方案开始做';
  assert.equal(hasExplicitBuildAuthorization(explicitAuth, true), true);
  assert.equal(hasExplicitBuildAuthorization(explicitAuth, false), true);
  assert.equal(shouldBlockAutoBuild({ text: explicitAuth, buildWaitState: 'waiting_materials' }), false);
  assert.equal(shouldAuthorizePlanExecution(explicitAuth, fieldPrompt), true);
});

test('Scenario 12: no spurious retry banner under awaiting-confirm replies and accurate composer status pill', () => {
  // 助手回复「等你确认」「请确认后再继续」时，missedStart 与 shouldShowMissedStartRetry 均必须返回 false
  assert.equal(isAssistantAwaitingConfirmation('字段已整理完毕，等你确认后再开始创建。'), true);
  assert.equal(isAssistantAwaitingConfirmation('以上方案请确认后再继续。'), true);

  const awaitingMessages = [
    { role: 'user', content: '材料齐了，开始做' },
    { role: 'assistant', content: '系统已经准备好方案，等你确认后再开始构建。', builtApp: true },
  ];
  assert.equal(isMissedStartClaim(awaitingMessages, 1, 'ready_to_build'), false);
  assert.equal(
    shouldShowMissedStartRetry({
      messages: awaitingMessages,
      index: 1,
      waitState: 'ready_to_build',
      hasAppId: false,
      buildFailed: true,
    }),
    false,
  );

  const confirmContinueMessages = [
    { role: 'user', content: '开始做' },
    { role: 'assistant', content: '已整理字段清单，请确认后再继续。', builtApp: true },
  ];
  assert.equal(isMissedStartClaim(confirmContinueMessages, 1, 'idle'), false);
  assert.equal(
    shouldShowMissedStartRetry({
      messages: confirmContinueMessages,
      index: 1,
      waitState: 'idle',
      hasAppId: false,
      buildFailed: false,
    }),
    false,
  );

  // 真正已授权且未询问确认的失败才允许展示重试按钮
  const genuineFailedMessages = [
    { role: 'user', content: '材料齐了，按这个方案开始做' },
    { role: 'assistant', content: '收到，系统正在为你创建应用。', builtApp: true },
  ];
  assert.equal(
    shouldShowMissedStartRetry({
      messages: genuineFailedMessages,
      index: 1,
      waitState: 'ready_to_build',
      hasAppId: false,
      buildFailed: true,
    }),
    true,
  );

  // resolveComposerStatusBadge 准确映射全部真实系统状态
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'chat',
      waitState: 'waiting_materials',
      materialTurns: countMaterialTurns([{ role: 'user', content: '先别开始，先发旧表' }]),
    })?.label,
    '等待补充材料',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'chat',
      waitState: 'waiting_materials',
      materialTurns: countMaterialTurns([
        { role: 'user', content: '先别开始，先发旧表' },
        { role: 'assistant', content: '好的，已记下。' },
        { role: 'user', content: '再补一个紧急程度字段' },
      ]),
    })?.label,
    '已收到补充材料',
  );
  // 连续两轮都带延期/补料措辞（例如「我觉得可以开始做，但还缺权限规则」）仍应累计为已收到补充材料
  assert.equal(
    countMaterialTurns([
      { role: 'user', content: '先别开始做，我先发一张合成设备台账表给你' },
      { role: 'assistant', content: '已收到表格，请继续补充。' },
      { role: 'user', content: '我觉得可以开始做，但还缺权限规则，我先发给你' },
    ]),
    2,
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'chat',
      waitState: 'waiting_materials',
      materialTurns: countMaterialTurns([
        { role: 'user', content: '先别开始做，我先发一张合成设备台账表给你' },
        { role: 'assistant', content: '已收到表格，请继续补充。' },
        { role: 'user', content: '我觉得可以开始做，但还缺权限规则，我先发给你' },
      ]),
    })?.label,
    '已收到补充材料',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'chat',
      waitState: 'idle',
      awaitingConfirm: true,
    })?.label,
    '等待确认',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'workbench',
      phase: 'ready',
      pendingPublishReview: true,
    })?.label,
    '等待审核',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'workbench',
      phase: 'generating',
      runningTaskType: 'generate',
      runningTaskStatus: 'RUNNING',
    })?.label,
    '正在生成',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'workbench',
      phase: 'ready',
      runningTaskType: 'modify',
      runningTaskStatus: 'RUNNING',
    })?.label,
    '正在修改',
  );
  assert.equal(
    resolveComposerStatusBadge({
      surface: 'workbench',
      phase: 'generating',
      runningTaskType: 'generate',
      runningTaskStatus: 'RUNNING',
      hasPendingConfirm: true,
      confirmKind: 'choice',
    })?.label,
    '等待确认',
  );

  // 确认 ChatPage.tsx 与 ChatPanel.tsx 均渲染了 composer-system-status 状态胶囊
  const chatPageSrc = readFileSync('src/pages/ChatPage.tsx', 'utf8');
  const chatPanelSrc = readFileSync('src/workbench/ChatPanel.tsx', 'utf8');
  assert.ok(chatPageSrc.includes('data-testid="composer-system-status"'));
  assert.ok(chatPanelSrc.includes('data-testid="composer-system-status"'));
  assert.ok(chatPageSrc.includes("triggerSource: opts?.manual ? 'manual_button' : 'auto'"));
  assert.ok(chatPanelSrc.includes("triggerSource: 'auto'"));
});
