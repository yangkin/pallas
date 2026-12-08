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
export type SteerDeliveryStatus = 'received' | 'applied_current_turn' | 'pending_steer' | 'queued_next_round';

/** 引用片段（提及「开始做」等词而非发出祈使指令时须先剥离） */
const QUOTED_MENTION_RE = /(?:「[^」]*」|『[^』]*』|“[^”]*”|"[^"]*"|'[^']*'|`[^`]*`)/g;

/** 暂缓构建/分步给料表达（与后端 AskService.DEFER_BUILD_REQUEST 保持一致） */
export const DEFER_BUILD_REQUEST_RE =
  /(先不(?:要)?(?:开始|动手|做|写|建|生成|开发|搭建|构建)|先别(?:开始|动手|做|写|建|生成|开发|搭建|构建)|(?:别|不要|不用|暂不|暂时不|先不|先不要|先别)(?:直接|急着|马上)?(?:开始|动手|构建|创建|生成|开发|搭框架|搭建|写代码|做应用)|(?:再|才)(?:开始|动手|生成|做|开发|写|建|搭建|执行)|(?<!不用)(?<!不要)(?<!别)(?:等|待)(?:我|下|一下|会儿|一会|后面|稍后|后续|给你|发你|发给|传给|上传|收到|提供).{0,20}(?:再|才|开始|动手|做|开发|生成|写)|(?:后面|稍后|后续|一会|待会|回头|等会|接下来)(?:我)?(?:再|会|再把|把)?(?:给你?|发你?|传给你?|提供|上传)|分[两三四五六七八九十\d一二]+次(?:给你?|发你?|传给你?|提供|上传|给)|分批(?:给你?|发你?|传给你?|提供|上传|给)|先(?:把[^\n。！!]{0,16})?列(?:出来|一下)?(?:让我|给我)确认|到时(?:候)?(?:再|基于|按|照|根据)|(?:这|这个|上面|这份|当前|目前)(?:只|仅|仅仅|还只)是(?:需求|文档|参考|背景|资料|草稿|说明|原型|大纲|素材)|先(?:发你看看|给你看看|了解一下|消化|记住|记下来|聊|讨论|对齐))/;

/** 咨询/疑问句式（未搭配明确构建动词时绝不误判为立即开工） */
export const ADVISORY_QUESTION_RE =
  /(从哪(?:里|儿)?开始|怎么开始|如何开始|应该[^\n。！!]*开始|从何开始|开始梳理|开始学习|开始准备|先梳理|？$|\?$)/;

/** 时间前置条件（如「开始做之前，能把字段列出来让我确认吗？」）：绝非开工授权 */
const TEMPORAL_PRECONDITION_RE =
  /(?:开始|动手|生成|开发|创建|搭建|构建)(?:做|写)?(?:之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 疑问/确认请求标记 */
const QUESTION_OR_CONFIRM_RE =
  /(?:[？?]$|吗(?=[，,。！!？?\s]|$)|么(?=[，,。！!？?\s]|$)|呢(?=[，,。！!？?\s]|$)|能不能|可不可以|能否|是否|要不要|能把|先列|列出|让我确认|给我看看|怎么|怎样|如何|为什么|为啥|为何|从哪|从何|会不会|有什么风险|有哪些风险|有什么代价|各有什么代价|有什么好处|有哪些好处|有什么影响|有哪些影响|优缺点|区别是什么|有什么区别|行不行|好不好|对不对|什么是|有哪些)/;

/** 假设/条件/延后表达 */
const HYPOTHETICAL_CONDITIONAL_RE =
  /(?:如果|假如|要是|万一|一旦|倘若|假设|等会儿|等一会|等会|待会儿|待一会|待会|稍后|确认后再|确认完再|核对后再|看完再|聊完再|讨论完再|补完再)/;

/** 讨论「开始/生成」本身的元问题 */
const META_BUILD_DISCUSSION_RE =
  /(?:(?:关于|讨论|聊聊|说说|问一下|请问|解释一下|什么时候|何时)[^\n。！!]{0,12}(?:开始|生成|开发|创建|搭建|构建)|(?:说完|发完|输入|回复)[^\n。！!]{0,10}(?:就会|才会|就能|才能)(?:开始|建|做|生成|创建|开发|搭建|构建)|(?:开始|动手|生成|开发|创建|搭建|构建)(?:做|写)?的(?:时候|步骤|流程|条件|前提|风险|顺序|方式|方法))/;

const SENTENCE_SPLIT_RE = /(?<=[。！!；;？?\n])/;

/** waiting_materials 状态下的严格放行并开工授权（拒绝「好的」「按你的」等宽松短语） */
const WAITING_RELEASE_START_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:(?:材料|资料|素材|文档|需求|内容|信息)(?:都|已|已经)?(?:齐了|发完了|发齐了|给完了|给齐了|传完了|传齐了|补齐了|准备好了)[^\n。！!]{0,12}(?:开始|生成|动手|开发|做吧|建吧|执行)|(?:不用等了|不必等了|不用再等了|别等了|不用等我了|别等我了)[^\n。！!]{0,12}(?:开始|生成|动手|开发|做吧|执行)|(?:现在|可以|直接|立刻|马上|正式)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始吧|开始|动手做|动手写|动手吧|生成吧|生成|执行)|(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|动手做|动手写|动手吧|立即执行|立刻生成)(?:吧|啦|了)?(?=[，,。！!\s]|$))/;

/** 非 waiting 状态下的直接祈使建应用表达（不含咨询问句） */
const DIRECT_IMPERATIVE_BUILD_RE =
  /(?<![别不勿没非无再才后会能])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?<!应该)(?<!能否)(?<!是否)(?<!就会)(?<!才会)(?<!将会)(?:(?:请|帮我|给我|我要|我想|直接)?(?:做|写|建|生成|开发|创建|搭建|构建)(?:一?[个份套张款页])?[^\n。！!？?]{0,28}(?:应用|系统|网站|网页|页面|台账|看板|小工具|工具|计数器|计算器|表单|工作台|仪表盘|平台|门户|官网|落地页|活动页|原型|脚本|skill|技能包|文档站|知识库|管理系统|小程序|单页|html)|(?:照着|按照|根据)[^\n。！!？?]{0,16}(?:做|写|建|生成|复刻|还原)(?:一个|个))/i;

/** 明确构建动作动词（排除否定/延迟/疑问修饰词及「开始做之前」等时间前置词） */
export const EXPLICIT_BUILD_ACTION_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|现在开始做|直接生成|直接做|动手做|动手写|立刻生成|立即执行|材料齐了[^\n。！!]{0,12}开始)(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 明确立即开工指令（与后端 AskService.START_REQUEST 及 ChatPage.START_REQUEST 对齐） */
export const START_REQUEST_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|现在开始|开始吧|动手做|动手写|动手吧|直接做|直接生成|立刻生成|立即执行|生成吧|写吧|按你的|按默认|就按这个|材料齐了[^\n。！!]{0,12}开始)(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 计划阶段显式执行/生成指令（不依赖上一条助手提问） */
const EXPLICIT_PLAN_EXECUTE_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:(?:按(?:这个|以上|当前|这份)?计划|按当前方案|确认|同意)(?:[，,、并和且\s]*(?:直接|立刻|马上)?)?(?:开始(?:做|生成|开发|搭建|构建|创建|执行)?|执行(?:当前|以上|这个)?计划|生成|开发|动手|开工)|(?:立即|立刻|马上|直接|正式)(?:执行|生成|开始做|开始生成|开始开发|开始搭建|开始构建|开始执行|开工|动手)|(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|动手做|动手写|动手吧|开工|开干|生成吧|写代码吧)(?:吧|啦|了)?(?=[，,。！!\s]|$))(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 计划阶段简短肯定词：必须结合上一条助手消息是否明确询问执行完整计划 */
const SHORT_AFFIRMATIVE_RE =
  /^(?:没问题|没有问题|没意见|没有意见|好的?|可以了?|行|行啊|行的|ok|同意|嗯|嗯嗯|赞同|收到|明白|了解|认可|通过|满意|就这样|就这么定|对|是的|没错|开始吧|可以开始)(?:啊|呀|哦|吧|啦|了|的)?[。！!～~]*$/i;

/** 助手明确询问是否确认执行当前完整计划并开始生成/开发 */
const PLAN_EXECUTION_PROMPT_RE =
  /(?:确认(?:按(?:以上|当前|这个|该|这份)?)?(?:计划|方案)?(?:开始(?:生成|开发|做|搭建|构建|创建|执行)|执行(?:当前|以上|这个|这份)?计划)|(?:可以|是否|要不?要)(?:现在)?(?:开始(?:生成|开发|做|搭建|构建|执行)|执行(?:当前|以上|这个|这份)?计划)|(?:如无|若无|没有)(?:其他)?(?:异议|问题|修改|调整)[^\n。！？?]{0,20}(?:开始(?:生成|开发|做|搭建|执行)|执行计划)|(?:点击|点)[^\n。！？?]{0,12}(?:开始开发|开始生成|立即执行)[^\n。！？?]{0,16}(?:回复|说)[^\n。！？?]{0,12}(?:开始|生成|开发|执行)|回复[^\n。！？?]{0,14}(?:即|就)?(?:可)?开始(?:生成|开发|做|搭建|执行))/;

/** 显式继续/恢复中断任务（含「继续」「同意继续」「继续刚才的任务」；捕获组 5 为可选补充说明） */
export const RESUME_TASK_RE =
  /^(?:(?:同意|确认|好的?|可以)[，,、\s]*)?(继续|接着做|继续做|恢复)(这个|那个|刚才的?|上个|上一轮|当前)?(任务|修改|生成)?(吧|啦|了)?(?:[。！!～~]*$|[，,。.:：\s]+([\s\S]+)$)/;

/** 显式重新生成 */
export const REGEN_TASK_RE =
  /^(?:重新生成|重新开始|重来|重新做|重试|再试一次|再生成一次)(?:吧|了)?[。！!～~]*$/;

/** 显式放弃或返回计划 */
export const BACK_TO_PLAN_RE =
  /^(?:返回修改计划|返回计划|修改计划|改计划|回到计划|放弃|算了|先不做|不要做了?|取消)(?:吧|了)?[。！!～~]*$/;

const PROGRESS_QUERY_RE =
  /(现在做到哪|做到哪(?:里|儿|一步)?了?|当前进度|进度(?:如何|怎么样|怎样|到哪|多少|百分之几|百分比|了)|进展(?:如何|怎么样|怎样|到哪|多少)|(?:大概|大约|目前|现在)?完成(?:了)?(?:百分之(?:多少|几)|多少|度)|(?:目前|当前|现在|任务)状态(?:是什么|如何|怎么样)?|还有多久|还要多久|大概多久|跑到哪(?:一步|里)?了?|执行到哪(?:一步|里)?了?|进行到哪(?:一步|里)?了?|正在干嘛|现在在干嘛|正在做什么|现在在做什么|到哪一步了|卡住了吗)/;

const IMPERATIVE_EDIT_RE =
  /(先别做|不要做|别做|暂不做|顺便(?:把|加|改|删|调)|请把|把[^\n。！？?]{1,12}改|帮我(?:把|改|加|删|调|移|换)|改成|改为|换成|移到|放到|加上|新增|添加|补充|去掉|删除|移除|隐藏|修改|调整|修复|保留[^？?。]*逻辑)/;

/** 只读利弊/风险/对比/原因类提问（例如「改成每页 20 条有什么好处」「这样做有什么风险」「A 和 B 各有什么代价」） */
const READ_ONLY_ANALYSIS_QUERY_RE =
  /(?:有什么好处|有哪些好处|好处是什么|有什么风险|有哪些风险|风险是什么|风险大吗|有什么代价|各有什么代价|代价是什么|有什么影响|有哪些影响|影响是什么|有什么隐患|有什么利弊|利弊是什么|优缺点|优势和劣势|区别是什么|有什么区别|差异是什么|为什么|为啥|为何|怎么选|选哪个|哪种更好|哪个更好|会不会(?:影响|破坏|丢失|出错|导致|覆盖|报错)|是否会(?:影响|破坏|丢失|出错)|值得吗|合理吗|有必要吗)/;

/** 显式附带动作请求（与分析问句混合时不再视为纯只读） */
const EXPLICIT_ACTION_OVERRIDE_RE =
  /(?:顺便(?:把|改|加|删|做|调|修)|请(?:直接|马上|立刻|帮我)(?:改成|改为|修改|调整|新增|添加|删除|继续|执行|开始)|直接(?:改成|改为|修改|调整|继续|执行)|帮我(?:改一下|改掉|改成|改为|修改|加上|删掉|修复))/;

const CONFIRM_QUESTION_HINT_RE =
  /(?:先解释|解释一下|说明一下|对比一下|比较一下|分析一下|各自(?:有什么|的)(?:优缺点|代价|风险|区别|影响))/;

const CONFIRM_YES_SHORT_RE =
  /^(?:确认|确定|好|好的|可以|行|同意|同意继续|确认继续|启用|开启|开通|确认启用|确认开通|同意启用|同意开通|是的|要|继续)(?:吧|啦|了)?[。！!～~]*$/;
const CONFIRM_NO_SHORT_RE =
  /^(?:取消|不用|不要|算了|拒绝|不启用|不开|不开通|暂不启用|暂不开通|先不启用|先不开通|不了)(?:吧|啦|了)?[。！!～~]*$/;
const CONTINUE_DECLINE_SHORT_RE =
  /^(?:先到这里|先停|停吧|停止|暂停|不用继续|不要继续|暂不继续|不了|算了)(?:吧|了)?[。！!～~]*$/;

const STOP_REASON_QUERY_RE =
  /(刚才为什么停|为什么停|为啥停|怎么停了|为何停|为何中断|为什么中断|怎么中断|为什么失败|为啥失败|怎么失败|报错原因|失败原因|中断原因|停止原因|停在哪里|停在哪了|停在哪一步|卡在哪里|卡在哪了|出了什么错|发生什么错|怎么暂停|为什么暂停|为何暂停)/;

const ECO_BLOCK_STRIP_RE = /\n*【已选企业生态能力[^】]*】[\s\S]*$/;
const ANY_BUILD_MARKER_RE = /\[\[build(?::[^\]]*)?\]\][ \t]*\r?\n?/gi;
const PARTIAL_BUILD_MARKER_END_RE = /\[(?:\[(?:b(?:u(?:i(?:l(?:d(?::[^\]\r\n]*)?)?)?)?)?)?)?\]?$/i;

function stripEco(text: string): string {
  return (text || '').replace(ECO_BLOCK_STRIP_RE, '').trim();
}

export function stripQuotedMentions(text: string): string {
  return (text || '').replace(QUOTED_MENTION_RE, ' ').trim();
}

function splitSentences(text: string): string[] {
  if (!text.trim()) return [];
  return text
    .split(SENTENCE_SPLIT_RE)
    .map((s) => s.trim())
    .filter(Boolean);
}

function sentenceHasBuildBlocker(sentence: string): boolean {
  if (!sentence.trim()) return false;
  return (
    TEMPORAL_PRECONDITION_RE.test(sentence) ||
    QUESTION_OR_CONFIRM_RE.test(sentence) ||
    HYPOTHETICAL_CONDITIONAL_RE.test(sentence) ||
    META_BUILD_DISCUSSION_RE.test(sentence)
  );
}

function matchesAuthorizedSentence(
  unquoted: string,
  authTest: (sentence: string) => boolean,
  strictTrailingOnly: boolean,
): boolean {
  const sentences = splitSentences(unquoted);
  if (!sentences.length) return false;
  const last = sentences[sentences.length - 1];
  if (sentenceHasBuildBlocker(last)) return false;
  if (authTest(last)) return true;
  if (strictTrailingOnly || sentences.length === 1) return false;
  if (sentences.some(sentenceHasBuildBlocker)) return false;
  return sentences.some(authTest);
}

/** 剥离回答任意位置的 [[build:...]] 标记（含流式末尾尚未闭合的前缀） */
export function stripAllBuildMarkers(text: string): string {
  return (text || '')
    .replace(ANY_BUILD_MARKER_RE, '')
    .replace(PARTIAL_BUILD_MARKER_END_RE, '')
    .trimStart();
}

export function isDeferredBuildRequest(text: string): boolean {
  const clean = stripEco(text);
  const unquoted = stripQuotedMentions(clean);
  return Boolean(unquoted) && DEFER_BUILD_REQUEST_RE.test(unquoted);
}

/** 独立构建授权门禁（与后端 AskService.hasExplicitBuildAuthorization 严格一致） */
export function hasExplicitBuildAuthorization(raw: string, waitingForMaterials: boolean): boolean {
  const clean = stripEco(raw);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || DEFER_BUILD_REQUEST_RE.test(unquoted)) return false;
  if (waitingForMaterials) {
    return matchesAuthorizedSentence(unquoted, (s) => WAITING_RELEASE_START_RE.test(s), true);
  }
  return matchesAuthorizedSentence(
    unquoted,
    (s) => WAITING_RELEASE_START_RE.test(s) || START_REQUEST_RE.test(s) || DIRECT_IMPERATIVE_BUILD_RE.test(s),
    false,
  );
}

/** 判断本轮会话是否允许模型 [[build...]] 标记生效（即使模型违规吐出也据此拦截） */
export function canEmitBuildDirective(raw: string, wasWaitingForMaterials: boolean): boolean {
  const clean = stripEco(raw);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || DEFER_BUILD_REQUEST_RE.test(unquoted)) return false;
  if (wasWaitingForMaterials) {
    return hasExplicitBuildAuthorization(raw, true);
  }
  const sentences = splitSentences(unquoted);
  if (!sentences.length) return false;
  const last = sentences[sentences.length - 1];
  if (
    sentenceHasBuildBlocker(last) ||
    ADVISORY_QUESTION_RE.test(last) ||
    READ_ONLY_ANALYSIS_QUERY_RE.test(last)
  ) {
    return false;
  }
  const trailingExplicit =
    WAITING_RELEASE_START_RE.test(last) || START_REQUEST_RE.test(last) || DIRECT_IMPERATIVE_BUILD_RE.test(last);
  if (!trailingExplicit) {
    for (let i = 0; i < sentences.length - 1; i++) {
      const s = sentences[i];
      if (sentenceHasBuildBlocker(s) || ADVISORY_QUESTION_RE.test(s) || READ_ONLY_ANALYSIS_QUERY_RE.test(s)) {
        return false;
      }
    }
  }
  if (unquoted !== clean && !hasExplicitBuildAuthorization(raw, false) && START_REQUEST_RE.test(clean)) {
    return false;
  }
  return true;
}

export function isAdvisoryQuestion(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted) return false;
  if (
    !DEFER_BUILD_REQUEST_RE.test(unquoted) &&
    matchesAuthorizedSentence(unquoted, (s) => WAITING_RELEASE_START_RE.test(s) || START_REQUEST_RE.test(s), true)
  ) {
    return false;
  }
  return (
    ADVISORY_QUESTION_RE.test(unquoted) ||
    TEMPORAL_PRECONDITION_RE.test(unquoted) ||
    isReadOnlyAnalysisQuestion(clean)
  );
}

export function shouldForceStartBuild(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || DEFER_BUILD_REQUEST_RE.test(unquoted)) return false;
  return matchesAuthorizedSentence(
    unquoted,
    (s) => WAITING_RELEASE_START_RE.test(s) || START_REQUEST_RE.test(s),
    false,
  );
}

export function nextBuildWaitState(
  current: ConversationBuildWaitState | null | undefined,
  userText: string,
): ConversationBuildWaitState {
  const cur: ConversationBuildWaitState = current ?? 'idle';
  if (isDeferredBuildRequest(userText)) return 'waiting_materials';
  if (cur === 'waiting_materials') {
    return hasExplicitBuildAuthorization(userText, true) ? 'ready_to_build' : 'waiting_materials';
  }
  return cur;
}

/** 是否应阻止本轮自动触发建应用（服务端拒绝、本轮暂缓、咨询/前置条件问句，或 waiting_materials 未收到严格放行开工指令） */
export function shouldBlockAutoBuild(input: {
  text: string;
  buildWaitState?: ConversationBuildWaitState | null;
  serverBuildAuthorized?: boolean;
}): boolean {
  if (input.serverBuildAuthorized === false) return true;
  if (isDeferredBuildRequest(input.text)) return true;
  const wasWaiting = input.buildWaitState === 'waiting_materials';
  if (wasWaiting) {
    return !hasExplicitBuildAuthorization(input.text, true);
  }
  return !canEmitBuildDirective(input.text, false);
}

/** 计划阶段上下文感知执行授权：简短肯定词（「没问题」「好的」「可以」等）必须结合上一条助手是否明确询问执行完整计划 */
export function shouldAuthorizePlanExecution(
  userMessage: string,
  lastAssistantMessage?: string | null,
): boolean {
  const clean = stripEco(userMessage);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || DEFER_BUILD_REQUEST_RE.test(unquoted)) return false;
  const sentences = splitSentences(unquoted);
  if (!sentences.length) return false;
  const last = sentences[sentences.length - 1];
  if (sentenceHasBuildBlocker(last)) return false;
  if (EXPLICIT_PLAN_EXECUTE_RE.test(last)) return true;
  if (sentences.length > 1 && !sentences.some(sentenceHasBuildBlocker)) {
    if (sentences.some((s) => EXPLICIT_PLAN_EXECUTE_RE.test(s))) return true;
  }
  if (SHORT_AFFIRMATIVE_RE.test(unquoted)) {
    return assistantExplicitlyAskedToExecutePlan(lastAssistantMessage);
  }
  return false;
}

function assistantExplicitlyAskedToExecutePlan(lastAssistantMessage?: string | null): boolean {
  const raw = (lastAssistantMessage ?? '').trim();
  if (!raw || raw.includes('[[questions]]')) return false;
  const stripped = raw
    .replace(/```[\s\S]*?```/g, ' ')
    .replace(/^\s*\[\[next\]\].*$/gm, '')
    .trim();
  if (!stripped) return false;
  const sentences = splitSentences(stripped);
  if (!sentences.length) return false;
  for (const s of sentences) {
    if (/[？?]$/.test(s) && !PLAN_EXECUTION_PROMPT_RE.test(s)) {
      return false;
    }
  }
  const last = sentences[sentences.length - 1];
  const tail = sentences.length >= 2 && last.length <= 10 ? `${sentences[sentences.length - 2]} ${last}` : last;
  if (TEMPORAL_PRECONDITION_RE.test(tail)) return false;
  return PLAN_EXECUTION_PROMPT_RE.test(tail);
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

/** 运行中纯进度查询（如「现在做到哪了？」「进度多少了」「大概完成百分之多少」）：不触发 steer，也不入队 */
export function isProgressQuery(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  if (IMPERATIVE_EDIT_RE.test(clean) || EXPLICIT_ACTION_OVERRIDE_RE.test(clean)) return false;
  return PROGRESS_QUERY_RE.test(clean);
}

/** 只读利弊/风险/原因/对比咨询（如「改成每页 20 条有什么好处」「这样做有什么风险」「A 和 B 各有什么代价」） */
export function isReadOnlyAnalysisQuestion(text: string): boolean {
  const clean = stripEco(text);
  if (!clean || RESUME_TASK_RE.test(clean)) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || EXPLICIT_ACTION_OVERRIDE_RE.test(unquoted)) return false;
  return READ_ONLY_ANALYSIS_QUERY_RE.test(unquoted);
}

/** 停止/失败/暂停原因查询（如「刚才为什么停了？」）：排除显式「继续…」 */
export function isStopReasonQuery(text: string): boolean {
  const clean = stripEco(text);
  if (!clean) return false;
  if (RESUME_TASK_RE.test(clean)) return false;
  return STOP_REASON_QUERY_RE.test(clean);
}

/** 在 stopped / failed / paused / resumableCheckpoint 阶段判定是否为只读问答（绝不触发 resume / retry / generate / discard） */
export function isReadOnlyStoppedQuestion(text: string, opts?: { hasAssets?: boolean }): boolean {
  if (opts?.hasAssets) return false;
  const clean = stripEco(text);
  if (!clean) return false;
  if (RESUME_TASK_RE.test(clean) || REGEN_TASK_RE.test(clean) || BACK_TO_PLAN_RE.test(clean)) return false;
  if (isStopReasonQuery(clean)) return true;
  if (isReadOnlyAnalysisQuestion(clean)) return true;
  if (/[？?]$/.test(clean) && !IMPERATIVE_EDIT_RE.test(clean) && !EXPLICIT_ACTION_OVERRIDE_RE.test(clean)) return true;
  return false;
}

export type PendingConfirmReplyKind = 'question' | 'accept' | 'decline' | 'choice_reply' | 'ambiguous';

/** 在 PAUSED / pending confirm 确认卡等待期间判定用户输入意图，避免把风险/代价提问误提交成确认决定 */
export function classifyPendingConfirmReply(
  text: string,
  confirm: Pick<ConfirmRequest, 'kind'>,
): PendingConfirmReplyKind {
  const clean = stripEco(text);
  if (!clean) return 'ambiguous';
  const unquoted = stripQuotedMentions(clean);
  const isQuestion =
    isStopReasonQuery(clean) ||
    isReadOnlyAnalysisQuestion(clean) ||
    CONFIRM_QUESTION_HINT_RE.test(unquoted) ||
    (/[？?]$/.test(unquoted) && !EXPLICIT_ACTION_OVERRIDE_RE.test(unquoted));
  if (isQuestion) return 'question';
  if (confirm.kind === 'continue') {
    if (CONTINUE_DECLINE_SHORT_RE.test(clean)) return 'decline';
    if (RESUME_TASK_RE.test(clean) || CONFIRM_YES_SHORT_RE.test(clean)) return 'accept';
    return 'ambiguous';
  }
  if (confirm.kind === 'choice') {
    return 'choice_reply';
  }
  if (CONFIRM_YES_SHORT_RE.test(clean)) return 'accept';
  if (CONFIRM_NO_SHORT_RE.test(clean)) return 'decline';
  return 'ambiguous';
}

/** 当待确认卡问答回退为本地只读说明时，基于 confirm 卡片上下文生成回复并强调任务仍保持暂停等待确认 */
export function formatConfirmContextExplanation(confirm: ConfirmRequest, question?: string): string {
  const title = confirm.title?.trim() || (confirm.kind === 'choice' ? '方案选择确认' : '待确认操作');
  const lines: string[] = [`**关于「${title}」的只读说明**`];
  if (question?.trim()) lines.push(`- 你的问题：${question.trim()}`);
  if (confirm.reason?.trim()) lines.push(`- 暂停原因：${confirm.reason.trim()}`);
  if (confirm.options?.length) {
    lines.push('- 当前待选方案：');
    confirm.options.forEach((opt, idx) => lines.push(`  ${idx + 1}. ${opt}`));
  }
  if (confirm.items?.length) {
    lines.push('- 涉及变更项：');
    confirm.items.forEach((item) => lines.push(`  - ${item}`));
  }
  lines.push('\n> 本次仅为只读解答，**任务仍保持暂停，确认卡尚未提交**。决定好后请点击上方确认卡按钮，或明确回复选项 /「同意继续」。');
  return lines.join('\n');
}

export function steerDeliveryLabel(status: SteerDeliveryStatus | string | null | undefined): string {
  switch (status) {
    case 'received':
      return '已收到';
    case 'applied_current_turn':
      return '已用于本轮';
    case 'queued_next_round':
      return '已安排到下一轮';
    case 'pending_steer':
      return '等待本轮处理';
    default:
      return '已收到';
  }
}

export function formatSteerDeliveryToast(
  status: SteerDeliveryStatus | string | null | undefined,
  label?: string | null,
): string {
  const tag = label?.trim() || steerDeliveryLabel(status);
  if (status === 'received') {
    return `${tag}：已收到，等待执行端采用。`;
  }
  if (status === 'applied_current_turn') {
    return `${tag}：补充要求已被执行端采纳并用于本轮。`;
  }
  if (status === 'queued_next_round') {
    return `${tag}：未在当前编写阶段采用，已安排到下一轮。`;
  }
  return `${tag}：已提交补充要求，等待执行节点轮询注入（若本轮先结束将提示安排到下一轮）。`;
}

export interface SteerDeliveryEntry {
  steerId?: string;
  messageId?: string;
  text: string;
  status: SteerDeliveryStatus;
  label: string;
  detail?: string;
}

export interface SteerStreamPayload {
  steerId?: string;
  messageId?: string;
  text?: string;
  deliveryStatus?: string;
  deliveryLabel?: string;
  deliveryDetail?: string;
  expired?: boolean;
  note?: string;
}

function normalizeSteerStatus(raw?: string | null): SteerDeliveryStatus {
  if (raw === 'applied_current_turn' || raw === 'queued_next_round' || raw === 'pending_steer' || raw === 'received') {
    return raw;
  }
  return 'received';
}

function findSteerEntryIndex(
  list: ReadonlyArray<SteerDeliveryEntry>,
  query: { steerId?: string; messageId?: string; text?: string; unappliedOnly?: boolean },
): number {
  const sid = query.steerId?.trim();
  if (sid) {
    const idx = list.findIndex((e) => e.steerId === sid);
    if (idx >= 0) return idx;
  }
  const mid = query.messageId?.trim();
  if (mid) {
    const idx = list.findIndex((e) => e.messageId === mid);
    if (idx >= 0) return idx;
  }
  const text = query.text?.trim();
  if (text) {
    if (query.unappliedOnly) {
      const idx = list.findIndex(
        (e) => e.text.trim() === text && (e.status === 'received' || e.status === 'pending_steer'),
      );
      if (idx >= 0) return idx;
    } else {
      for (let i = list.length - 1; i >= 0; i--) {
        if (list[i].text.trim() === text) return i;
      }
    }
  }
  return -1;
}

/** 登记 POST /api/tasks/:id/steer 初始响应（若 SSE 已抢先回报 applied_current_turn / queued_next_round，则绝不倒退回 received） */
export function recordSteerDelivery(
  list: ReadonlyArray<SteerDeliveryEntry>,
  entry: SteerDeliveryEntry,
): SteerDeliveryEntry[] {
  const idx = findSteerEntryIndex(list, {
    steerId: entry.steerId,
    messageId: entry.messageId,
  });
  if (idx < 0) {
    return [...list, entry];
  }
  const prev = list[idx];
  const keepPrevStatus =
    (prev.status === 'applied_current_turn' || prev.status === 'queued_next_round') &&
    (entry.status === 'received' || entry.status === 'pending_steer');
  const merged: SteerDeliveryEntry = {
    ...prev,
    ...entry,
    steerId: entry.steerId || prev.steerId,
    messageId: entry.messageId || prev.messageId,
    status: keepPrevStatus ? prev.status : entry.status,
    label: keepPrevStatus ? prev.label : entry.label,
    detail: keepPrevStatus ? prev.detail : (entry.detail ?? prev.detail),
  };
  return list.map((x, i) => (i === idx ? merged : x));
}

/** 将任务 SSE 的 steer / steer_applied / steer_deferred / steer_expired 事件折叠进两阶段投递账本 */
export function applySteerStreamEvent(
  list: ReadonlyArray<SteerDeliveryEntry>,
  eventType: string,
  payload: SteerStreamPayload | null | undefined,
): SteerDeliveryEntry[] {
  const p = payload ?? {};
  const steerId = typeof p.steerId === 'string' && p.steerId.trim() ? p.steerId.trim() : undefined;
  const messageId = typeof p.messageId === 'string' && p.messageId.trim() ? p.messageId.trim() : undefined;
  const text = typeof p.text === 'string' ? p.text : '';

  if (eventType === 'steer_applied') {
    const label = p.deliveryLabel?.trim() || steerDeliveryLabel('applied_current_turn');
    const idx = findSteerEntryIndex(list, { steerId, messageId, text, unappliedOnly: true });
    if (idx >= 0) {
      return list.map((e, i) =>
        i === idx
          ? {
              ...e,
              steerId: e.steerId || steerId,
              messageId: e.messageId || messageId,
              status: 'applied_current_turn',
              label,
              detail: '已用于本轮执行',
            }
          : e,
      );
    }
    return [...list, { steerId, messageId, text, status: 'applied_current_turn', label, detail: '已用于本轮执行' }];
  }

  if (
    eventType === 'steer_deferred' ||
    eventType === 'steer_expired' ||
    (eventType === 'steer' && (p.expired || p.deliveryStatus === 'queued_next_round'))
  ) {
    const label = p.deliveryLabel?.trim() || steerDeliveryLabel('queued_next_round');
    const detail = p.note?.trim() || '未在当前轮采用，已安排到下一轮';
    const idx = findSteerEntryIndex(list, { steerId, messageId, text, unappliedOnly: true });
    if (idx >= 0) {
      return list.map((e, i) =>
        i === idx
          ? {
              ...e,
              steerId: e.steerId || steerId,
              messageId: e.messageId || messageId,
              status: 'queued_next_round',
              label,
              detail,
            }
          : e,
      );
    }
    return [...list, { steerId, messageId, text, status: 'queued_next_round', label, detail }];
  }

  if (eventType === 'steer') {
    const status = normalizeSteerStatus(p.deliveryStatus);
    const label = p.deliveryLabel?.trim() || steerDeliveryLabel(status);
    const detail = p.deliveryDetail?.trim() || (status === 'received' ? '已收到，等待执行端采用' : undefined);
    return recordSteerDelivery(list, { steerId, messageId, text, status, label, detail });
  }

  return [...list];
}

/** 按 steerId → messageId → text 查找最新的两阶段投递状态 */
export function resolveSteerDelivery(
  list: ReadonlyArray<SteerDeliveryEntry>,
  query: { steerId?: string; messageId?: string; text?: string },
): SteerDeliveryEntry | undefined {
  const idx = findSteerEntryIndex(list, query);
  return idx >= 0 ? list[idx] : undefined;
}

/** 同步更新 TaskStreamState.timeline 上的 steer 行状态（不修改 taskStreamReducer.ts） */
export function applySteerEventToTimeline<T extends { kind: string; key: string; text?: string }>(
  timeline: ReadonlyArray<T>,
  eventType: string,
  payload: SteerStreamPayload | null | undefined,
): T[] {
  const p = payload ?? {};
  const steerId = typeof p.steerId === 'string' && p.steerId.trim() ? p.steerId.trim() : undefined;
  const messageId = typeof p.messageId === 'string' && p.messageId.trim() ? p.messageId.trim() : undefined;
  const text = typeof p.text === 'string' ? p.text : '';
  type SteerRow = T & {
    steerId?: string;
    messageId?: string;
    deliveryStatus?: SteerDeliveryStatus;
    deliveryLabel?: string;
    deliveryDetail?: string;
  };
  const isUnapplied = (r: SteerRow) =>
    !r.deliveryStatus || r.deliveryStatus === 'received' || r.deliveryStatus === 'pending_steer';

  if (eventType === 'steer') {
    const status = normalizeSteerStatus(p.deliveryStatus);
    const label = p.deliveryLabel?.trim() || steerDeliveryLabel(status);
    const detail = p.deliveryDetail?.trim() || (status === 'received' ? '已收到，等待执行端采用' : p.note?.trim());
    // 找到刚刚追加的最后一条匹配 text 且尚未绑定 steerId 的 steer 行，或已同 steerId 的行
    const next = [...timeline] as SteerRow[];
    if (p.expired || status === 'queued_next_round') {
      const targetIdx = next.findIndex(
        (x) =>
          x.kind === 'steer' &&
          ((steerId && x.steerId === steerId) || (!steerId && x.text === text && isUnapplied(x))),
      );
      if (targetIdx >= 0 && targetIdx < next.length - 1 && next[next.length - 1].kind === 'steer' && next[next.length - 1].text === text) {
        next.pop();
        next[targetIdx] = { ...next[targetIdx], deliveryStatus: 'queued_next_round', deliveryLabel: label, deliveryDetail: detail };
        return next;
      }
    }
    for (let i = next.length - 1; i >= 0; i--) {
      const row = next[i];
      if (row.kind === 'steer' && row.text === text && !row.deliveryStatus) {
        next[i] = {
          ...row,
          ...(steerId ? { steerId } : {}),
          ...(messageId ? { messageId } : {}),
          deliveryStatus: status,
          deliveryLabel: label,
          ...(detail ? { deliveryDetail: detail } : {}),
        };
        return next;
      }
    }
    return next;
  }

  if (eventType === 'steer_applied' || eventType === 'steer_deferred' || eventType === 'steer_expired') {
    const targetStatus: SteerDeliveryStatus =
      eventType === 'steer_applied' ? 'applied_current_turn' : 'queued_next_round';
    const targetLabel = p.deliveryLabel?.trim() || steerDeliveryLabel(targetStatus);
    const targetDetail =
      eventType === 'steer_applied'
        ? '已用于本轮执行'
        : (p.note?.trim() || '未在当前轮采用，已安排到下一轮');
    const next = [...timeline] as SteerRow[];
    let idx = steerId ? next.findIndex((x) => x.kind === 'steer' && x.steerId === steerId) : -1;
    if (idx < 0 && text) {
      idx = next.findIndex((x) => x.kind === 'steer' && x.text === text && isUnapplied(x));
    }
    if (idx >= 0) {
      next[idx] = {
        ...next[idx],
        ...(steerId ? { steerId } : {}),
        deliveryStatus: targetStatus,
        deliveryLabel: targetLabel,
        deliveryDetail: targetDetail,
      };
    }
    return next;
  }

  return [...timeline];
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
