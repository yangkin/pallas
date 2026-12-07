import type { ConfirmRequest, FileChange, Message, Mode, Task, TaskStatus, TodoItem, VerifyCheck, Version } from '../api/types';

export const DEFAULT_MODES: Mode[] = ['快速', '适中', '深度'];

export const MODE_META: Record<Mode, { label: string; hint: string }> = {
  快速: { label: '快速', hint: '响应更快，适合文案与局部样式微调' },
  适中: { label: '适中', hint: '速度与质量均衡，日常开发推荐' },
  深度: { label: '深度', hint: '更充分推理与自检，适合复杂逻辑改造' },
};

const MODEL_PREF_KEY = 'zhiye:pref:model:v1';
const MODE_PREF_KEY = 'zhiye:pref:mode:v1';

interface StorageLike {
  getItem: (key: string) => string | null;
  setItem: (key: string, value: string) => void;
  removeItem: (key: string) => void;
}

function defaultStorage(): StorageLike | null {
  try {
    return typeof localStorage !== 'undefined' ? localStorage : null;
  } catch {
    return null;
  }
}

export function loadModelPreference(storage: StorageLike | null = defaultStorage()): string | null {
  try {
    const v = storage?.getItem(MODEL_PREF_KEY)?.trim();
    return v ? v : null;
  } catch {
    return null;
  }
}

export function saveModelPreference(model: string | null, storage: StorageLike | null = defaultStorage()): void {
  try {
    if (!storage) return;
    const v = model?.trim();
    if (v) storage.setItem(MODEL_PREF_KEY, v);
    else storage.removeItem(MODEL_PREF_KEY);
  } catch {
    /* 隐私模式或存储受限时忽略 */
  }
}

export function loadModePreference(storage: StorageLike | null = defaultStorage()): Mode | null {
  try {
    const v = storage?.getItem(MODE_PREF_KEY)?.trim();
    if (v === '快速' || v === '适中' || v === '深度') return v;
    return null;
  } catch {
    return null;
  }
}

export function saveModePreference(mode: Mode, storage: StorageLike | null = defaultStorage()): void {
  try {
    storage?.setItem(MODE_PREF_KEY, mode);
  } catch {
    /* ignore */
  }
}

/**
 * 计算模型列表加载后应生效的模型：
 * - 用户显式选过且持久化了模型（或本次会话已手动点选）：只要该模型仍在可用列表（或列表尚未返回），绝不静默重置为默认模型；
 * - 未持久化偏好时，优先采用服务端推荐的 defaultId。
 */
export function resolvePreferredModel(input: {
  currentModel: string;
  savedModel: string | null;
  touched: boolean;
  defaultId: string | null;
  availableIds: string[];
}): string {
  const { currentModel, savedModel, touched, defaultId, availableIds } = input;
  const preferred = touched ? currentModel : (savedModel ?? currentModel);
  const hasExplicitChoice = touched || savedModel !== null;
  if (hasExplicitChoice && preferred) {
    if (!availableIds.length || availableIds.includes(preferred) || preferred === 'auto') {
      return preferred;
    }
    return defaultId || availableIds[0] || preferred;
  }
  if (defaultId && defaultId !== 'auto' && (!currentModel || currentModel === 'auto')) {
    return defaultId;
  }
  return currentModel || defaultId || 'auto';
}

/** 网关模型名常带「providerId:」与「供应商/」前缀和日期版本后缀（如 csot-sz-cloud/DeepSeek-V4-Flash-0731），界面只显示短名 */
export function shortModelLabel(label: string): string {
  const withoutProvider = label.includes(':') ? label.slice(label.indexOf(':') + 1) : label;
  const base = withoutProvider.includes('/') ? withoutProvider.slice(withoutProvider.lastIndexOf('/') + 1) : withoutProvider;
  return base.replace(/-\d{4}$/, '');
}

export interface ModelBadgeInfo {
  label: string;
  fullLabel: string;
  paid: boolean;
}

export function formatModelBadge(
  model: string | null | undefined,
  modelBilling?: string | null,
  models?: Array<{ id: string; label: string; billingType?: string }>,
): ModelBadgeInfo | null {
  const raw = model?.trim();
  if (!raw) return null;
  const matched = models?.find((m) => m.id === raw);
  const fullLabel = matched?.label || (raw === 'auto' ? 'Auto' : raw);
  const label = raw === 'auto' ? (matched?.label ? shortModelLabel(matched.label) : 'Auto') : shortModelLabel(fullLabel);
  const billing = (modelBilling ?? matched?.billingType ?? '').toUpperCase();
  return {
    label,
    fullLabel,
    paid: billing === 'PAID',
  };
}

/** 判断 TaskCard 是否应展示「查看实际修改指令」折叠区 */
export function shouldShowTaskInstruction(
  task: Pick<Task, 'type' | 'instruction' | 'rawUserContent'> | null | undefined,
  displayTitle?: string | null,
): boolean {
  const inst = task?.instruction?.trim();
  if (!inst) return false;
  if (task?.type === 'modify') return true;
  const title = (displayTitle ?? '').trim();
  const raw = task?.rawUserContent?.trim() ?? '';
  return inst !== title && (!raw || inst !== raw);
}

/** 判断任务是否处于暂停 / 等待确认继续态（覆盖 PAUSED 状态、FAILED+error.code=PAUSED、运行中 pending continue 确认） */
export function isTaskPausedState(input: {
  status?: TaskStatus | null;
  errorCode?: string | null;
  confirm?: ConfirmRequest | null;
}): {
  awaitingConfirm: boolean;
  awaitingContinue: boolean;
  pausedCheckpoint: boolean;
} {
  const status = input.status ?? null;
  const isDone = status === 'SUCCEEDED' || status === 'FAILED' || status === 'CANCELLED';
  const awaitingConfirm = !isDone && input.confirm?.state === 'pending';
  const awaitingContinue = awaitingConfirm && input.confirm?.kind === 'continue';
  const pausedCheckpoint =
    status === 'PAUSED' || (status === 'FAILED' && input.errorCode === 'PAUSED');
  return { awaitingConfirm, awaitingContinue, pausedCheckpoint };
}

/** 将秒数格式化为 mm:ss（等待确认倒计时/已等待时长） */
export function formatTimerClock(totalSeconds: number): string {
  const s = Math.max(0, Math.floor(totalSeconds));
  const mins = Math.floor(s / 60);
  const secs = s % 60;
  return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
}

/** 计算待确认卡的倒计时（有截止/超时配置时）或已等待时长 */
export function computeConfirmWaitDisplay(
  confirm: ConfirmRequest | null | undefined,
  nowMs: number,
  receivedAtMs: number | null,
): { mode: 'countdown' | 'elapsed'; seconds: number; text: string } | null {
  if (!confirm || confirm.state !== 'pending') return null;
  let deadlineMs: number | null = null;
  if (confirm.deadlineAt) {
    const parsed = Date.parse(confirm.deadlineAt);
    if (Number.isFinite(parsed)) deadlineMs = parsed;
  } else if (typeof confirm.timeoutMinutes === 'number' && confirm.timeoutMinutes > 0) {
    const baseMs = confirm.createdAt && Number.isFinite(Date.parse(confirm.createdAt))
      ? Date.parse(confirm.createdAt)
      : receivedAtMs;
    if (baseMs) deadlineMs = baseMs + confirm.timeoutMinutes * 60_000;
  }
  if (deadlineMs !== null) {
    const remaining = Math.max(0, Math.ceil((deadlineMs - nowMs) / 1000));
    return {
      mode: 'countdown',
      seconds: remaining,
      text: remaining > 0 ? `剩余 ${formatTimerClock(remaining)}` : '即将自动暂停',
    };
  }
  const baseMs = confirm.createdAt && Number.isFinite(Date.parse(confirm.createdAt))
    ? Date.parse(confirm.createdAt)
    : receivedAtMs;
  const elapsed = baseMs ? Math.max(0, Math.floor((nowMs - baseMs) / 1000)) : 0;
  return {
    mode: 'elapsed',
    seconds: elapsed,
    text: `已等待 ${formatTimerClock(elapsed)}`,
  };
}

/** CodeStore 版本切换时同步 changesVersion 的纯状态转移 */
export function syncChangesVersionState(
  state: { lastVersionId: string | null; changesVersion: string | null },
  nextVersionId: string | null,
): { lastVersionId: string | null; changesVersion: string | null } {
  if (state.lastVersionId === nextVersionId) return state;
  const hadPrev = state.lastVersionId !== null;
  return {
    lastVersionId: nextVersionId,
    changesVersion: hadPrev && state.changesVersion !== null ? nextVersionId : state.changesVersion,
  };
}

/** 生成 Diff 面板清晰的版本对比标题，例如 V4 vs V3 */
export function formatDiffComparisonLabel(
  changesVersionId: string | null,
  baseVersionId: string | null | undefined,
  versions: Array<Pick<Version, 'id' | 'number'>>,
): string {
  if (!changesVersionId) return '本次修改';
  const target = versions.find((v) => v.id === changesVersionId);
  if (!target) return '本次修改';
  const base = baseVersionId ? versions.find((v) => v.id === baseVersionId) : null;
  if (base) return `V${target.number} vs V${base.number}`;
  if (target.number > 1) return `V${target.number} vs V${target.number - 1}`;
  return `V${target.number}（初始版本）`;
}

/** 构造 /api/chat/ask 与 /plan-chat 的上下文历史，严格排除 failed 与 cancelled 消息，防止已停止的输入混入下一轮 */
export function buildAskHistory(
  messages: ReadonlyArray<Pick<Message, 'role' | 'content' | 'status' | 'assets'>> | undefined,
  appPrompt: string,
  opts?: { maxContentLen?: number; maxFileContentLen?: number; limit?: number },
): Array<{ role: 'user' | 'assistant'; content: string }> {
  const maxContentLen = opts?.maxContentLen ?? 2000;
  const maxFileContentLen = opts?.maxFileContentLen ?? maxContentLen;
  const limit = opts?.limit ?? 24;
  return (messages ?? [])
    .filter((m, i) => !(i === 0 && m.role === 'user' && m.content.trim() === appPrompt.trim()))
    .filter(
      (m): m is Pick<Message, 'content' | 'status' | 'assets'> & { role: 'user' | 'assistant' } =>
        (m.role === 'user' || m.role === 'assistant') &&
        Boolean(m.content.trim()) &&
        m.status !== 'failed' &&
        m.status !== 'cancelled',
    )
    .slice(-limit)
    .map((m) => {
      const assetTag =
        m.role === 'user' && m.assets?.length
          ? `\n（附带文件：${m.assets.map((a) => a.name).join('、')}）`
          : '';
      const cap = m.content.includes('[[file:') ? maxFileContentLen : maxContentLen;
      return { role: m.role, content: (m.content + assetTag).slice(0, cap) };
    });
}

/** 构造续跑 PAUSED 任务（POST /api/tasks/:id/retry）的可选补充参数，空值自动省略 */
export function buildRetryTaskOptions(
  content?: string | null,
  assetIds?: readonly string[] | null,
): { content?: string; assetIds?: string[] } | undefined {
  const trimmed = (content ?? '').trim();
  const ids = assetIds?.length ? [...assetIds] : undefined;
  if (!trimmed && !ids) return undefined;
  return {
    ...(trimmed ? { content: trimmed } : {}),
    ...(ids ? { assetIds: ids } : {}),
  };
}

export const MAX_STEER_CHARS = 2000;
export const MAX_QUEUED_CHARS = 12000;

/** 校验任务运行中发送消息的字数上限：steer 限 2,000 字，queue 与后端 TaskQueueService 对齐支持 12,000 字 */
export function validateRunningSendLength(mode: 'steer' | 'queue', length: number): string | null {
  if (mode === 'steer' && length > MAX_STEER_CHARS) {
    return `直接插话纠偏最多支持 ${MAX_STEER_CHARS} 字，请精简描述或切换为「加入下一轮队列」（支持最多 ${MAX_QUEUED_CHARS.toLocaleString()} 字）。`;
  }
  if (mode === 'queue' && length > MAX_QUEUED_CHARS) {
    return `加入下一轮队列最多支持 ${MAX_QUEUED_CHARS.toLocaleString()} 字（含已选生态上下文），请适当精简后再发送。`;
  }
  return null;
}

export type ConversationBuildWaitState = 'idle' | 'waiting_materials' | 'ready_to_build' | 'building';
export type SteerDeliveryStatus = 'applied_current_turn' | 'pending_steer' | 'queued_next_round';

/** 暂缓构建/分步给料表达（与后端 AskService.DEFER_BUILD_REQUEST 保持一致） */
export const DEFER_BUILD_REQUEST_RE =
  /(先不(?:要)?(?:开始|动手|做|写|建|生成|开发|搭建|构建)|先别(?:开始|动手|做|写|建|生成|开发|搭建|构建)|(?:别|不要|不用|暂不|暂时不|先不|先不要|先别)(?:直接|急着|马上)?(?:开始|动手|构建|创建|生成|开发|搭框架|搭建|写代码|做应用)|(?:再|才)(?:开始|动手|生成|做|开发|写|建|搭建|执行)|(?:等|待)(?:我|下|一下|会儿|一会|后面|稍后|后续|给你|发你|发给|传给|上传|收到|提供).{0,20}(?:再|才|开始|动手|做|开发|生成|写)|(?:后面|稍后|后续|一会|待会|回头|等会|接下来)(?:我)?(?:再|会|再把|把)?(?:给你?|发你?|传给你?|提供|上传)|到时(?:候)?(?:再|基于|按|照|根据)|(?:这|这个|上面|这份|当前|目前)(?:只|仅|仅仅|还只)是(?:需求|文档|参考|背景|资料|草稿|说明|原型|大纲|素材)|先(?:发你看看|给你看看|了解一下|消化|记住|记下来|聊|讨论|对齐))/;

/** 咨询/疑问句式（未搭配明确构建动词时绝不误判为立即开工） */
export const ADVISORY_QUESTION_RE =
  /(从哪(?:里|儿)?开始|怎么开始|如何开始|应该[^\n。！!]*开始|从何开始|开始梳理|开始学习|开始准备|先梳理|？$|\?$)/;

/** 明确构建动作动词（排除否定/延迟/疑问修饰词） */
export const EXPLICIT_BUILD_ACTION_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!怎么)(?<!如何)(?<!从何)(开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|现在开始做|直接生成|直接做|动手做|动手写|立刻生成|立即执行|材料齐了[^\n。！!]{0,12}开始)/;

/** 明确立即开工指令（与后端 AskService.START_REQUEST 及 ChatPage.START_REQUEST 对齐） */
export const START_REQUEST_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!怎么)(?<!如何)(?<!从何)(开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|现在开始|开始吧|动手做|动手写|动手吧|直接做|直接生成|立刻生成|立即执行|生成吧|写吧|按你的|按默认|就按这个|材料齐了[^\n。！!]{0,12}开始)/;

/** 显式继续/恢复中断任务 */
export const RESUME_TASK_RE =
  /^(继续|接着做|继续做|恢复)(这个|那个|刚才的?|上个|上一轮|当前)?(任务|修改|生成)?(吧)?(?:[，,。.:：\s]+([\s\S]+))?$/;

/** 显式重新生成 */
export const REGEN_TASK_RE =
  /^(?:重新生成|重新开始|重来|重新做|重试|再试一次|再生成一次)(?:吧|了)?[。！!～~]*$/;

/** 显式放弃或返回计划 */
export const BACK_TO_PLAN_RE =
  /^(?:返回修改计划|返回计划|修改计划|改计划|回到计划|放弃|算了|先不做|不要做了?|取消)(?:吧|了)?[。！!～~]*$/;

const PROGRESS_QUERY_RE =
  /(现在做到哪|做到哪(?:里|儿|一步)?了?|当前进度|进度(?:如何|怎么样|到哪)|进展(?:如何|怎么样|到哪)|还有多久|还要多久|大概多久|跑到哪(?:一步|里)?了?|执行到哪(?:一步|里)?了?|进行到哪(?:一步|里)?了?|正在干嘛|现在在干嘛|正在做什么|现在在做什么|到哪一步了|卡住了吗)/;

const IMPERATIVE_EDIT_RE =
  /(先别做|不要做|别做|暂不做|顺便(?:把|加|改|删|调)|请把|帮我(?:把|改|加|删|调|移|换)|改成|改为|换成|移到|放到|加上|新增|添加|补充|去掉|删除|移除|隐藏|修改|调整|修复|保留[^？?。]*逻辑)/;

const STOP_REASON_QUERY_RE =
  /(刚才为什么停|为什么停|为啥停|怎么停了|为何停|为何中断|为什么中断|怎么中断|为什么失败|为啥失败|怎么失败|报错原因|失败原因|中断原因|停止原因|停在哪里|停在哪了|停在哪一步|卡在哪里|卡在哪了|出了什么错|发生什么错|怎么暂停|为什么暂停|为何暂停)/;

const ECO_BLOCK_STRIP_RE = /\n*【已选企业生态能力[^】]*】[\s\S]*$/;

function stripEco(text: string): string {
  return (text || '').replace(ECO_BLOCK_STRIP_RE, '').trim();
}

export function isDeferredBuildRequest(text: string): boolean {
  const clean = stripEco(text);
  return Boolean(clean) && DEFER_BUILD_REQUEST_RE.test(clean);
}

export function isAdvisoryQuestion(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  return ADVISORY_QUESTION_RE.test(clean) && !EXPLICIT_BUILD_ACTION_RE.test(clean);
}

export function shouldForceStartBuild(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  if (DEFER_BUILD_REQUEST_RE.test(clean)) return false;
  if (ADVISORY_QUESTION_RE.test(clean) && !EXPLICIT_BUILD_ACTION_RE.test(clean)) return false;
  return START_REQUEST_RE.test(clean);
}

export function nextBuildWaitState(
  current: ConversationBuildWaitState | null | undefined,
  userText: string,
): ConversationBuildWaitState {
  const cur: ConversationBuildWaitState = current ?? 'idle';
  if (isDeferredBuildRequest(userText)) return 'waiting_materials';
  if (cur === 'waiting_materials') {
    return shouldForceStartBuild(userText) ? 'ready_to_build' : 'waiting_materials';
  }
  return cur;
}

/** 是否应阻止本轮自动触发建应用（本轮暂缓，或会话处于 waiting_materials 且本轮未明确开工） */
export function shouldBlockAutoBuild(input: {
  text: string;
  buildWaitState?: ConversationBuildWaitState | null;
}): boolean {
  if (isDeferredBuildRequest(input.text)) return true;
  if (input.buildWaitState === 'waiting_materials') {
    return !shouldForceStartBuild(input.text);
  }
  return false;
}

const PURE_STATIC_PROMPT_RE =
  /(纯静态|纯\s*html|单个?\s*html|静态\s*html|静态网页|静态页面|静态[^\n。！？，,]{0,12}(?:计数器|计算器|看板|工具|页面|网页|表单|台账|单页))/i;
const NON_STATIC_STACK_RE =
  /(数据库|postgres|postgresql|mysql|sqlite|云服务|云数据库|云函数|后端|服务端|全栈|前后端|spring\s*boot|springboot|fastapi|flask|django|express|nestjs|\bnode\.?js\b|\breact\b|\bvue(?:\s*3)?\b)/i;

/** 客户端镜像判定：是否属于轻量纯静态快速路径需求 */
export function looksLikePureStaticPrompt(text: string): boolean {
  const clean = stripEco(text);
  if (!clean || NON_STATIC_STACK_RE.test(clean)) return false;
  return PURE_STATIC_PROMPT_RE.test(clean);
}

/** 运行中纯进度查询（如「现在做到哪了？」）：不触发 steer，也不入队 */
export function isProgressQuery(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  if (IMPERATIVE_EDIT_RE.test(clean)) return false;
  return PROGRESS_QUERY_RE.test(clean);
}

/** 停止/失败/暂停原因查询（如「刚才为什么停了？」）：排除显式「继续…」 */
export function isStopReasonQuery(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  if (RESUME_TASK_RE.test(clean)) return false;
  return STOP_REASON_QUERY_RE.test(clean);
}

/** 在 stopped / failed / resumableCheckpoint 阶段判定是否为只读问答（绝不触发 resume / retry / generate / discard） */
export function isReadOnlyStoppedQuestion(text: string, opts?: { hasAssets?: boolean }): boolean {
  if (opts?.hasAssets) return false;
  const clean = stripEco(text);
  if (!clean) return false;
  if (RESUME_TASK_RE.test(clean) || REGEN_TASK_RE.test(clean) || BACK_TO_PLAN_RE.test(clean)) return false;
  if (isStopReasonQuery(clean)) return true;
  if (/[？?]$/.test(clean) && !IMPERATIVE_EDIT_RE.test(clean)) return true;
  return false;
}

export function steerDeliveryLabel(status: SteerDeliveryStatus | string | null | undefined): string {
  switch (status) {
    case 'applied_current_turn':
      return '已用于本轮';
    case 'queued_next_round':
      return '已安排到下一轮';
    default:
      return '等待本轮处理';
  }
}

export function formatSteerDeliveryToast(
  status: SteerDeliveryStatus | string | null | undefined,
  label?: string | null,
): string {
  const tag = label?.trim() || steerDeliveryLabel(status);
  if (status === 'applied_current_turn') {
    return `${tag}：补充要求已注入当前执行会话。`;
  }
  if (status === 'queued_next_round') {
    return `${tag}：当前任务已进入校验/保存阶段，已加入下一轮队列。`;
  }
  return `${tag}：已提交补充要求，等待执行节点轮询注入（若本轮先结束将提示安排到下一轮）。`;
}

const TASK_STATUS_LABEL: Record<string, string> = {
  QUEUED: '排队中',
  PREPARING: '准备中',
  RUNNING: '编写中',
  VERIFYING: '校验中',
  COMMITTING: '保存版本中',
  CANCELLING: '正在停止',
  PAUSED: '已暂停',
  CANCELLED: '已停止',
  FAILED: '执行失败',
  SUCCEEDED: '已完成',
};

/** 格式化运行中任务的只读进度回复 */
export function formatTaskProgressSummary(input: {
  task?: Pick<Task, 'status' | 'phaseLabel' | 'progress' | 'todos'> | null;
  stream?: {
    status?: TaskStatus | null;
    phaseLabel?: string;
    progress?: number;
    todos?: TodoItem[];
    tools?: Array<{ name: string; summary: string; state: 'start' | 'end'; ok?: boolean }>;
  } | null;
}): string {
  const task = input.task;
  const stream = input.stream;
  const status = task?.status ?? stream?.status ?? 'RUNNING';
  const statusText = TASK_STATUS_LABEL[status] ?? status;
  const phaseLabel = task?.phaseLabel?.trim() || stream?.phaseLabel?.trim() || statusText;
  const progress = Math.max(
    0,
    Math.min(100, Math.max(task?.progress ?? 0, stream?.progress ?? 0)),
  );
  const todos = (task?.todos && task.todos.length > 0 ? task.todos : stream?.todos) ?? [];
  const completed = todos.filter((t) => t.status === 'completed');
  const active = todos.find((t) => t.status === 'in_progress');
  const tools = (stream?.tools ?? []).filter((t) => t.name !== 'todo_write');
  const latestTool = tools.length > 0 ? tools[tools.length - 1] : null;

  const lines: string[] = [
    `**当前进度：${progress}%（${phaseLabel} · ${statusText}）**`,
  ];
  if (todos.length > 0) {
    lines.push(`- 待办完成：**${completed.length} / ${todos.length}**`);
    if (active?.content) lines.push(`- 正在处理：${active.content}`);
    const recentDone = completed.slice(-3).map((t) => t.content).filter(Boolean);
    if (recentDone.length > 0) lines.push(`- 最近完成：${recentDone.join('、')}`);
  } else {
    lines.push('- 待办清单：暂未生成或正在规划中');
  }
  if (latestTool) {
    const prefix = latestTool.state === 'start' ? '正在执行' : latestTool.ok === false ? '最近异常步骤' : '最近完成步骤';
    lines.push(`- ${prefix}：${latestTool.summary || latestTool.name}`);
  }
  lines.push('\n> 仅查询当前实时进度，未向运行中任务插话或排入下一轮队列。');
  return lines.join('\n');
}

/** 格式化已停止/暂停/失败任务的只读原因说明（绝不触发 resume/retry/discard） */
export function formatStoppedTaskExplanation(input: {
  task?: Pick<Task, 'status' | 'phaseLabel' | 'progress' | 'error' | 'resumable' | 'retryable'> | null;
  phase?: string;
  fallbackPhaseLabel?: string;
  fallbackProgress?: number;
}): string {
  const t = input.task;
  const status = t?.status ?? (input.phase === 'failed' ? 'FAILED' : 'CANCELLED');
  const statusText = TASK_STATUS_LABEL[status] ?? status;
  const phaseLabel = t?.phaseLabel?.trim() || input.fallbackPhaseLabel?.trim() || statusText;
  const progress = Math.max(0, Math.min(100, t?.progress ?? input.fallbackProgress ?? 0));
  const errCode = t?.error?.code?.trim();
  const errMsg = t?.error?.message?.trim();

  let reasonLine: string;
  if (errMsg) {
    reasonLine = errCode ? `${errMsg}（错误码：\`${errCode}\`）` : errMsg;
  } else if (status === 'PAUSED' || errCode === 'PAUSED') {
    reasonLine = '任务已暂停并等待你的确认，尚未自动继续。';
  } else if (status === 'CANCELLED') {
    reasonLine = '上次任务由手动停止或主动中断结束，未报错。';
  } else if (errCode === 'TURN_LIMIT') {
    reasonLine = '任务达到单轮最大执行步数上限后自动停下（错误码：`TURN_LIMIT`）。';
  } else if (errCode === 'worker_lost') {
    reasonLine = '执行节点退出或重启导致任务租约过期（错误码：`worker_lost`）。';
  } else if (errCode) {
    reasonLine = `任务异常中断（错误码：\`${errCode}\`）。`;
  } else {
    reasonLine = '服务端未记录额外报错信息，任务在当前阶段停下。';
  }

  const lines: string[] = [
    `**上次任务未完成原因（${statusText}）**`,
    `- 停止原因：${reasonLine}`,
    `- 停留阶段：${phaseLabel}（进度 **${progress}%**）`,
    t?.resumable
      ? '- 检查点状态：已保留中断前进度（本次仅说明原因，**未自动继续，也未丢弃进度**）'
      : '- 检查点状态：本次仅说明原因，**未自动重试或重新生成**',
    '\n如需接着做，请直接发送 **「继续刚才的任务」** 或点击上方卡片按钮。',
  ];
  return lines.join('\n');
}

function normChangePath(path: string): string {
  return (path || '').replace(/\\/g, '/').replace(/^\.\//, '');
}

/** 汇总版本改动文件数、增删行与核心云表/权限保留项提示 */
export function summarizeCompletionChanges(
  data: { files: FileChange[]; totalAdded: number; totalRemoved: number } | null | undefined,
  opts?: { maxFiles?: number },
): {
  fileCount: number;
  totalAdded: number;
  totalRemoved: number;
  topFiles: FileChange[];
  remainingCount: number;
  schemaUntouched: boolean;
  policiesUntouched: boolean;
  preservedSummary: string;
} {
  const maxFiles = opts?.maxFiles ?? 4;
  const files = Array.isArray(data?.files) ? data.files : [];
  const totalAdded = typeof data?.totalAdded === 'number' ? data.totalAdded : files.reduce((s, f) => s + (f.added || 0), 0);
  const totalRemoved = typeof data?.totalRemoved === 'number' ? data.totalRemoved : files.reduce((s, f) => s + (f.removed || 0), 0);
  const paths = new Set(files.map((f) => normChangePath(f.path)));
  const schemaUntouched = !paths.has('cloud/schema.sql');
  const policiesUntouched = !paths.has('cloud/policies.json');

  let preservedSummary: string;
  if (schemaUntouched && policiesUntouched) {
    preservedSummary = '保留项未改动：cloud/schema.sql（字段/表结构）、cloud/policies.json（权限策略）';
  } else if (schemaUntouched) {
    preservedSummary = '保留项：cloud/schema.sql 未改动（cloud/policies.json 有更新）';
  } else if (policiesUntouched) {
    preservedSummary = '保留项：cloud/policies.json 未改动（cloud/schema.sql 有更新）';
  } else {
    preservedSummary = '提示：本次同步更新了 cloud/schema.sql 与 cloud/policies.json，建议核对改动';
  }

  return {
    fileCount: files.length,
    totalAdded,
    totalRemoved,
    topFiles: files.slice(0, maxFiles),
    remainingCount: Math.max(0, files.length - maxFiles),
    schemaUntouched,
    policiesUntouched,
    preservedSummary,
  };
}

/** 汇总实时 verify 检查明细 */
export function summarizeVerifyChecks(checks: ReadonlyArray<VerifyCheck> | null | undefined): {
  total: number;
  passed: number;
  failed: number;
  skipped: number;
  active: number;
} {
  const list = checks ?? [];
  let passed = 0;
  let failed = 0;
  let skipped = 0;
  for (const c of list) {
    if (c.skipped) skipped++;
    else if (c.ok) passed++;
    else failed++;
  }
  return { total: list.length, passed, failed, skipped, active: passed + failed };
}
