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
export type SteerDeliveryStatus =
  | 'received'
  | 'applied_current_turn'
  | 'pending_steer'
  | 'queued_next_round'
  | 'not_applied';

/** 引用片段（提及「开始做」等词而非发出祈使指令时须先剥离） */
const QUOTED_MENTION_RE = /(?:「[^」]*」|『[^』]*』|“[^”]*”|"[^"]*"|'[^']*'|`[^`]*`)/g;
const TEST_DIRECTIVE_PREFIX_RE = /^\[(?:slowstream|doc|big|vue|confirm|turnlimit)\]\s*/i;

/** 进行中/尚未完成的会签、审批、签批状态（与后端 AskService.PENDING_APPROVAL_OR_PROCESS_STATE 一致） */
const PENDING_APPROVAL_OR_PROCESS_STATE_RE =
  /(?:(?:还在|仍在|正在|尚在|目前在|当前在|还由|仍由|正由|尚由|目前由|当前由)[^\n。！!]{0,26}(?:会签|联签|签字|签批|签核|核签|审批|审核|初审|复审|终审|内审|外审|评审|复核|核对|核准|批准|批复|批示|批阅|盖章|用印|确认|拍板|定稿|定案|过会|上会|立项|报批|送审|评估|走流程|流转|商议|拉通|核实)(?!中的?(?:工单|单据|任务|记录|列表|台账|申请|数据|事项|卡片))|(?:会签|联签|签字|签批|签核|核签|审批|审核|初审|复审|终审|内审|外审|评审|复核|核准|批准|批复|报批|送审|立项|过会|盖章|用印|定稿)(?:中(?![心的间]|的?(?:工单|单据|任务|记录|列表|台账|申请|数据|事项|卡片))|流程中|尚未完成|还没完|还没结束|未完成|未通过|还没通过|未过|待完成)|(?<!状态为)(?<!标记为)(?<!显示为)(?<!筛选)(?<!过滤)(?:等待|尚待|有待|亟待)[^\n。！!]{0,18}(?:会签|联签|签字|签批|签核|核签|审批|审核|复审|终审|评审|复核|核准|批准|批复|批示|批阅|盖章|用印|确认|拍板|定稿|过会|同意|反馈|回复|放行|点头)|(?:还没|尚未|还未|暂未|仍未|未经)[^\n。！!]{0,14}(?:会签|联签|签字|签完|签过|签批|签核|核签|审批|审核|审过|通过|批准|批复|批过|批完|批示|核准|盖章|用印|确认|拍板|定稿|评审|过会|对齐|准备好|备齐|收齐|补齐|凑齐|拿到|收到|到位|决定|想好|敲定|完成|出来|落地|点头|放行))/;

const PREREQUISITE_APPROVAL_MODAL_RE =
  /(?:需要|需|须|必须|要先|得先|还得|还要)(?:先)?(?:等|经|经过|由|找|让|报|送)?[^\n。！!]{0,18}(?:会签|联签|签字|签批|签核|核签|审批|审核|复审|终审|评审|复核|核准|批准|批复|批示|批过|盖章|用印|拍板|定稿|过会|点头|放行)/;

const TEMPORAL_GATE_TAIL_RE =
  /(?:之后|以后|过后|之时|的时候|的话|前提下|的前提下|(?:完|过|下来|出来|通过|到位|就绪|生效|签字|会签|盖章|用印|定稿|拍板|点头|放行|审批|审核|评审|批准|核准|过会|复核|确认|核对|补齐|收齐|备齐)(?:了)?后(?![端台续果期备面]))(?:[，,\s]*(?:我(?:们)?|咱们|大家|团队|你|您|这边|这里|它)?(?:就|便|也|再|才|还)?(?:可以|能|能够|会|将|要)?)?$/;

const CONDITIONAL_GATE_LEAD_RE =
  /^(?:(?:等到?|待到?)|如果|假如|要是|万一|一旦|倘若|假设|只要|只有|除非|若|若是|须经|需经|待经|当).+/;

const FULFILLED_COMPLETION_MARKER_RE =
  /(?:已经|(?<![不得可])已(?:经)?(?:完成|通过|签|批|审|核|会签|盖|用印|确认|定稿|拍板|发完|传完|补齐|收齐|备齐|齐|好|到位|拿到|收到|就绪|生效|过会)|不用等|不必等|无需等|无需再等|不再等|别等)/;

const UNFULFILLED_PASSIVE_GATE_RE =
  /(?:^|[，,\s])(?:经|经过|待经|须经|需经|由)[^\n，,。！!]{1,16}(?:批过|批完|批准|批复|批示|批阅|签过|签完|签字|签批|签核|会签|联签|审过|审完|审批|审核|核过|核准|复核|评审|看过|确认|同意|拍板|盖章|用印|过会|放行|点头)(?!了$)/;

const BARE_GATE_EVENT_TAIL_RE =
  /(?:批过|批完|批下来|签过|签完字?|签字|签批|签核|会签完?|联签完?|审过|审完|审批通过|审核通过|评审通过|批准|批复|核准|拍板|定稿|定下来|敲定|确认过|确认完|核对完|讨论完|聊完|开完会|改完|整理完|补齐|收齐|凑齐|备齐|发完|传完|拿到|收到|到位|开通|盖章|用印|过会|点头|放行|出来|下来)$/;

const CONTINGENT_CONSEQUENCE_LEAD_RE = /^(?:我(?:们)?|咱们|大家|团队|你|您|这边|这里)?(?:就|便|再|才)/;

const TRAILING_GATE_CLAUSE_RE =
  /^(?:(?:等到?|待到?|前提是|须等|要等|需等|等一下|除非).+|(?:经|经过)[^\n，,。！!]{1,14}(?:批|签|审|核|会签|确认|过会|盖章)[^\n，,。！!]{0,6}(?:之后|以后|过后|后)|[^\n，,。！!]{0,16}(?:签完字?|批过|批完|会签完?|审批通过|审核通过|评审通过|盖章|用印|定稿|拍板|过会)(?:之后|以后|过后|后))$/;

const INLINE_BUILD_ANCHOR_RE =
  /(?:(?:我(?:们)?|咱们|大家|你|您)?(?:就|便|也|再|才)?(?:可以|能|能够|会|将|要)?(?:请|麻烦|帮我|帮忙|给我)?(?:正式|直接|立刻|马上|立即|现在)?(?:开始(?:做|生成|开发|创建|搭建|构建|执行)?|动手(?:做|写|吧)?|开工|开干|直接(?:做|写|建|生成|开发|创建|搭建|构建)|立刻(?:生成|创建|开发|搭建|构建|开始)|立即(?:执行|生成|创建|开始)|马上(?:生成|创建|开发|开始)|按(?:照)?(?:当前|这个|以上|这份|上述|该|你的|默认)?(?:方案|计划|需求|原型|页面)(?:直接|立刻|马上)?(?:开始|做|生成|开发|创建|搭建|构建|动手|开工|执行)|(?:请|麻烦|帮我|帮忙|给我|我要|我想)(?:直接|立刻|马上|立即)?(?:做|写|建|生成|开发|创建|搭建|构建)(?!过)))/;

/** 尚未发生的前置条件/未来时间/待审批触发（与后端 AskService.UNFULFILLED_CONDITION 保持一致） */
export const UNFULFILLED_CONDITION_RE =
  /(?:(?:签完字?|签好字?|签字|签过|签批|签核|核签|会签(?:完|完成)?|联签(?:完|完成)?|盖章|用印|审批(?:通过|完|完成)?|审核(?:通过|完|完成)?|审过|复审(?:通过|完)?|终审(?:通过|完)?|评审(?:通过|完|完成)?|复核(?:通过|完|完成)?|核对(?:完|完成|好)?|核准|确认(?:过|完|完成|好)?|通过|同意|批准|批复|批过|批完|批好|批示|批阅|批下来|回复|反馈|拍板|点头|放行|定稿|定案|定下来|定好|确定|敲定|搞定|落实|过会|上会|立项|对齐|沟通(?:完|好)?|讨论(?:完|好)?|聊完|看过|看完|读完|检查(?:完|好)?|验收(?:通过|完)?|测试(?:通过|完)?|修改(?:完|好)?|调整(?:完|好)?|整理(?:完|好)?|梳理(?:完|好)?|收集(?:完|齐)?|补充(?:完|齐)?|补齐|收齐|凑齐|备齐|发齐|传齐|发完|传完|给完|交完|提交(?:完)?|上传(?:完)?|拿到|收到|获取|到位|就绪|就位|准备好|备好|开完会|散会|结束|完成|完事|办完|做完|写完|改完|跑通|打通|开通|接入|生效|回来|到岗|上班|下发|发布|上线|出来|下来|[\u4e00-\u9fff][完过](?:成|毕|事|字|会|料|表|稿)?)(?:了)?(?:之后|以后|过后|后(?![端台续果期备面]))[，,、\s]*(?:我(?:们)?|咱们|大家|团队|你|您|这边|这里|它)?[，,\s]*(?:就|便|也|再|才|还)?(?:可以|能|能够|会|将|要|继续|准备|打算)?(?:请|请你|麻烦|帮我|帮忙|给我|替我)?(?:正式|直接|立刻|马上|立即|一起|按[^\n。！!，,]{0,10})?(?:开始|动手|开工|开干|启动(?=[，,。！!？?\s]|$|开发|生成|构建|创建|搭建|项目|任务)|建应用|创建(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张])|生成(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张])|开发|搭建|构建|写代码|执行(?=[，,。！!？?\s]|$|吧|啦|了|计划|方案|构建|生成|开发)|通知你|告诉你|再说|再定|再聊|再看|发你|给你|做(?=[，,。！!？?\s]|$|吧|啦|了|起来|这个|它|应用|系统|页面|台账|看板|一?[个份套张]))|(?<!已经)(?<!已)(?:签完字?|签字|签过|签批|签核|会签完?|联签完?|盖章|用印|审批通过|审核通过|评审通过|批准|批复|批过|批完|批下来|核准|拍板|点头|放行|过会|定稿|定下来|敲定|确认过|确认完|核对完|讨论完|聊完|开完会|改完|整理完|补齐|收齐|凑齐|备齐|发完|传完|拿到|收到|到位|开通)[，,\s]*(?:我们|咱们|大家|你|您|我|这边)?(?:就|便)(?:可以|能|能够|会)?(?:请|麻烦|帮我|帮忙|给我)?(?:直接|立刻|马上|立即)?(?:开始|动手|开工|开干|启动(?=[，,。！!？?\s]|$|开发|生成|构建|创建|搭建|项目|任务)|开发|搭建|构建|创建(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张])|生成(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张]))|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!无需)(?<!不再)(?:等到|待到|等|待)[^\n。！!]{0,20}(?:审核|审批|复审|终审|会签|联签|确认|通过|同意|回复|拍板|点头|放行|定下来|敲定|评审|过会|签完字?|签字|签批|签核|盖章|用印|定稿|批准|批复|批过|批示|核准|到位|回来|开完会|齐|完)[，,\s]*(?:后|之后|以后|过后|再|才|就|便|可以|能|我们|咱们|请|帮我|直接|开始|动手|开工|做|开发|生成|创建|写|建|搭建|构建)|(?:明天|后天|大后天|下周[一二三四五六日天]?|下个?月|月底|年底|今晚|明早|明天[上下]午|过[两几]天|下个?阶段|稍后|晚点|晚些(?:时候)?|届时|到时候|到时|预计|预期|有望|大概|大约|可能|也许|或许|打算|(?<!这个)(?<!当前)(?<!以上)(?<!这份)(?<!上述)(?<!该)(?<!按)(?<!执行)计划(?:在|于|等|下|明|后|稍|晚))[^\n。！!]{0,16}(?:再|才|就|可以|能|会|要)?(?:请|帮我)?(?:正式|直接)?(?:开始|动手|开工|开干|启动(?=[，,。！!？?\s]|$|开发|生成|构建|创建|搭建|项目|任务)|开发|搭建|构建|创建(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张])|生成(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板|表单|工作台|单页|一?[个份套张]))|(?:应该|似乎|好像|大概)(?:可以|能)?(?:开始|动手|开工|生成|开发|创建|搭建|构建)[^\n。！!]{0,6}吧|准备(?!(?:好了?|完毕|完成|齐全|齐了?))(?:开始|动手|开工|做成|做一个?|写一个?|建一个?|生成|开发|创建|搭建|构建))/;

/** 暂缓构建/分步给料表达（与后端 AskService.DEFER_BUILD_REQUEST 保持一致） */
export const DEFER_BUILD_REQUEST_RE =
  /(先不(?:要)?(?:开始|动手|做|写|建|生成|开发|搭建|构建)|先别(?:开始|动手|做|写|建|生成|开发|搭建|构建)|(?:别|不要|不用|暂不|暂时不|先不|先不要|先别)(?:直接|急着|马上)?(?:开始|动手|构建|创建|生成|开发|搭框架|搭建|写代码|做应用)|(?:再|才)(?:开始|动手|生成|做|开发|写|建|搭建|执行)|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!再)(?:等|待)(?:我|下|一下|会儿|一会|后面|稍后|后续|给你|发你|发给|传给|上传|收到|提供).{0,20}(?:再|才|开始|动手|做|开发|生成|写)|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!再)(?:等|待)[^\n。！!]{0,16}(?:审核|审批|确认|通过|同意|回复|拍板|定下来|评审|签字|定稿)[^\n。！!]{0,14}(?:后|之后|以后|再|才|可以|我们|开始|动手|做|开发|生成|写)|(?:还缺|还差|缺少|少了|缺了?|差了?)[^\n。！!]{0,14}(?:材料|资料|素材|文档|文件|数据|接口|字段|信息|截图|原型|附件|清单|内容|规则|权限)|(?:材料|资料|素材|文档|需求|数据|信息)?(?:还?没齐|没备齐|未齐|尚未齐|还?没准备好|还没收集完|还没整理完|还不全|不完整)|(?:还?没想好|还没决定|拿不定主意|再想想|先想想|再考虑(?:一下)?|先考虑(?:一下)?|暂缓|先等等|先放一放)|(?:后面|稍后|后续|一会|待会|回头|等会|接下来)(?:我)?(?:再|会|再把|把)?(?:给你?|发你?|传给你?|提供|上传)|分[两三四五六七八九十\d一二]+次(?:给你?|发你?|传给你?|提供|上传|给)|分批(?:给你?|发你?|传给你?|提供|上传|给)|先(?:把[^\n。！!]{0,16})?列(?:出来|一下)?(?:让我|给我)确认|到时(?:候)?(?:再|基于|按|照|根据)|(?:这|这个|上面|这份|当前|目前)(?:只|仅|仅仅|还只)是(?:需求|文档|参考|背景|资料|草稿|说明|原型|大纲|素材)|先(?:发你看看|给你看看|了解一下|消化|记住|记下来|聊|讨论|对齐))/;

/** 后置转折/缺料前提（如「我觉得可以开始做，但还缺两份材料」）：整轮否决开工授权 */
const TRAILING_CAVEAT_RE =
  /(?:但是|但|不过|只是|前提是|除非|可惜|然而)[^\n。！!]{0,30}(?:缺|差|少|没|未|还没|需要先|要先|先确认|再|等|不能|别|不[行够全齐能要]|待)/;

/** 犹豫未决或询问选项含义（如「我还没想好」「两个选项分别是什么意思」） */
const HESITATION_OR_OPTION_QUESTION_RE =
  /(?:我?还?没想好|还没决定|拿不定主意|不确定(?:选|用|要|做)?|再考虑(?:一下)?|先考虑(?:一下)?|再想想|先想想|(?:这|那)?(?:两个|几个|两种|几种|各项|各个)?选项(?:分别|各)?(?:是什么|什么意思|代表什么|有何区别|有什么区别)|(?:分别|各)是什么意思|选项[^\n。！!]{0,10}(?:区别|差异|意思|含义)|方案[^\n。！!]{0,10}(?:区别|差异|意思|含义)|怎么选|选哪个|推荐哪个|哪个(?:更)?合适|哪个更好)/;

/** 咨询/疑问句式（未搭配明确构建动词时绝不误判为立即开工） */
export const ADVISORY_QUESTION_RE =
  /(从哪(?:里|儿)?开始|怎么开始|如何开始|应该[^\n。！!]*开始|从何开始|开始梳理|开始学习|开始准备|先梳理|？$|\?$)/;

/** 时间前置条件（如「开始做之前，能把字段列出来让我确认吗？」）：绝非开工授权 */
const TEMPORAL_PRECONDITION_RE =
  /(?:开始|动手|生成|开发|创建|搭建|构建)(?:做|写)?(?:之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 疑问/确认请求标记（含不带问号的追问字段/说明请求） */
const QUESTION_OR_CONFIRM_RE =
  /(?:[？?]$|吗(?=[，,。！!？?\s]|$)|么(?=[，,。！!？?\s]|$)|呢(?=[，,。！!？?\s]|$)|能不能|可不可以|能否|是否|要不要|是不是|有没有|能把|先列|列出|让我确认|给我看看|追问(?:一下)?|问(?:一下|个问题)|请问|先了解|了解一下|先确认|确认一下|先说明|说明一下|解释一下|介绍一下|梳理一下|核对一下|盘点一下|对比一下|比较一下|怎么|怎样|如何|为什么|为啥|为何|从哪|从何|会不会|有什么风险|有哪些风险|有什么代价|各有什么代价|有什么好处|有哪些好处|有什么影响|有哪些影响|优缺点|区别是什么|有什么区别|行不行|好不好|对不对|什么是|什么意思|有哪些|哪些字段|什么字段)/;

/** 假设/条件/延后表达（避免误伤「如果状态异常就标红」这类业务规则描述，条件连词须关联构建/开工动作） */
const HYPOTHETICAL_CONDITIONAL_RE =
  /(?:(?:如果|假如|要是|万一|一旦|倘若|假设|只要|只有|除非|若|若是|当[^\n。！!]{1,18}(?:时|的时候|后|之后|以后))[^\n。！!]{0,28}(?:开始|动手|开工|开干|启动(?=[，,。！!？?\s]|$|开发|生成|构建|创建|搭建|项目|任务)|开发|搭建|构建|创建应用|生成(?=[，,。！!？?\s]|$|吧|啦|了|应用|页面|网站|系统|代码|项目|工具|台账|看板)|做(?=[，,。！!？?\s]|$|吧|啦|了|起来|这个|它|应用|系统|页面|台账|看板))|等会儿|等一会|等会|待会儿|待一会|待会|稍后|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!无需)(?<!不再)(?:等|待)[^\n。！!]{0,20}(?:审核|审批|确认|通过|同意|回复|拍板|定下来|敲定|评审|签完字?|签字|签批|盖章|定稿|批准|齐|完)[^\n。！!]{0,12}(?:后|之后|以后|再|才|就|开始|动手|开工)|确认后再|确认完再|核对后再|看完再|聊完再|讨论完再|补完再|签完再|审完再)/;

/** 讨论「开始/生成」本身的元问题 */
const META_BUILD_DISCUSSION_RE =
  /(?:(?:关于|讨论|聊聊|说说|问一下|请问|解释一下|什么时候|何时)[^\n。！!]{0,12}(?:开始|生成|开发|创建|搭建|构建)|(?:说完|发完|输入|回复)[^\n。！!]{0,10}(?:就会|才会|就能|才能)(?:开始|建|做|生成|创建|开发|搭建|构建)|(?:开始|动手|生成|开发|创建|搭建|构建)(?:做|写)?的(?:时候|步骤|流程|条件|前提|风险|顺序|方式|方法))/;

const SENTENCE_SPLIT_RE = /(?<=[。！!；;？?\n])/;
const CLAUSE_SPLIT_RE = /[，,；;。！!？?\n]+/;

/** waiting_materials 状态下的严格放行并开工授权（拒绝「好的」「按你的」等宽松短语） */
const WAITING_RELEASE_START_RE =
  /(?<![别不勿没非无再才后就])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?<!能否)(?<!是否)(?<!应该)(?<!就会)(?<!才会)(?<!将会)(?<!就能)(?<!就可以)(?:(?:材料|资料|素材|文档|需求|内容|信息|表格|数据|规则|附件)(?:都|全部|已|已经)?(?:齐了|齐全了?|发完了?|发齐了?|给完了?|给齐了?|传完了?|传齐了?|补齐了?|准备好了?|整理好了?|到位了?)[^\n。！!]{0,18}(?:开始|生成|动手|开发|创建|搭建|构建|开工|开干|做吧|建吧|执行)|(?:已经|已)(?:签字|签完字?|签批|盖章|审批|审核|评审|批准|批复|确认|拍板|定稿|通过|对齐|沟通好|谈妥|准备好|备齐|补齐|收齐|发完|传完)[^\n。！!]{0,20}(?:开始|生成|动手|开发|创建|搭建|构建|开工|开干|执行|做吧|建吧)|(?:不用等了|不必等了|不用再等了|别等了|不用等我了|别等我了|无需再等|无需等待|不再等|不用等[^\n。！!，,]{1,8}了)[^\n。！!]{0,16}(?:开始|生成|动手|开发|创建|搭建|构建|开工|做吧|执行)|按(?:照)?(?:当前|这个|以上|这份|上述|该|你的|默认|确认的|既定)(?:的)?(?:方案|计划|需求|原型|页面|设计|模板|版本|思路)?(?:[，,、\s]*(?:直接|立刻|马上|立即|正式|现在))?(?:开始(?:做|生成|开发|创建|搭建|构建|执行)?|生成|开发|创建|搭建|构建|动手|开工|开干|执行)|(?:现在|可以|直接|立刻|马上|立即|正式)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|开始吧|开始|动手做|动手写|动手吧|生成吧|生成|创建|搭建|开发|构建|开工|开干|执行)|(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|动手做|动手写|动手吧|开工|开干|立即执行|立刻生成|直接生成|直接创建)(?:吧|啦|了)?(?=[，,。！!\s]|$))/;

/** 非 waiting 状态下的直接祈使建应用分句表达（保留首轮直达体验，排除「我们目前用 Excel 做台账」「去年建过系统」等普通背景陈述） */
const DIRECT_IMPERATIVE_BUILD_RE =
  /^(?:(?:基于|按(?:照)?|根据)[^\n，,。！!？?]{1,18}[，,\s]*)?(?:(?:请|请你|麻烦|帮我|帮忙|给我|替我|我要|我想|我们想|我们要|需要你|直接|立刻|马上|立即|现在|正式|用[^\n，,。！!？?]{1,14}(?:帮我|给我|请|直接|立刻|马上))\s*){0,3}(?:(?:做|写|建|生成|开发|创建|搭建|构建)(?!过)(?:一?[个份套张款页])?[^\n。！!？?]{0,30}(?:应用|系统|网站|网页|页面|台账|看板|小工具|工具|计数器|计算器|表单|工作台|仪表盘|平台|门户|官网|落地页|活动页|原型|脚本|skill|技能包|文档站|知识库|管理系统|小程序|单页|html|demo|界面|大屏|清单|助手)|(?:照着|按照|根据)[^\n。！!？?]{0,16}(?:做|写|建|生成|复刻|还原)(?!过)(?:一?个|一?份|一?套|出来))/i;

/** 明确构建动作动词（排除否定/延迟/疑问修饰词及「开始做之前」等时间前置词） */
export const EXPLICIT_BUILD_ACTION_RE =
  /(?<![别不勿没非无再才后就])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|现在开始做|直接生成|直接创建|直接做|直接开发|直接搭建|直接构建|动手做|动手写|立刻生成|立刻创建|立即执行|立即创建|材料齐了[^\n。！!]{0,12}开始)(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 明确立即开工指令（与后端 AskService.START_REQUEST 及 ChatPage.START_REQUEST 对齐） */
export const START_REQUEST_RE =
  /(?<![别不勿没非无再才后就])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|现在开始|开始吧|动手做|动手写|动手吧|开工|开干|直接做|直接生成|直接创建|直接开发|直接搭建|直接构建|立刻生成|立刻创建|立即执行|立即创建|马上生成|马上开始|马上创建|生成吧|写吧|(?:就)?按(?:照)?(?:你的|默认|这个|当前|以上|这份|上述|该)(?:默认)?(?:方案|计划)?(?:直接|立刻|马上|立即|正式)?(?:开始|做|生成|开发|创建|搭建|构建|动手|开工|执行)|材料齐了[^\n。！!]{0,16}开始)(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 计划阶段显式执行/生成指令（不依赖上一条助手提问） */
const EXPLICIT_PLAN_EXECUTE_RE =
  /(?<![别不勿没非无再才后])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:(?:按(?:这个|以上|当前|这份)?(?:计划|方案)|确认|同意)(?:[，,、并和且\s]*(?:直接|立刻|马上)?)?(?:开始(?:做|生成|开发|搭建|构建|创建|执行)?|执行(?:当前|以上|这个)?计划|生成|开发|动手|开工)|(?:立即|立刻|马上|直接|正式)(?:执行|生成|开始做|开始生成|开始开发|开始搭建|开始构建|开始执行|开工|动手)|(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|动手做|动手写|动手吧|开工|开干|生成吧|写代码吧)(?:吧|啦|了)?(?=[，,。！!\s]|$))(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;

/** 计划阶段简短肯定词：必须结合上一条助手消息是否明确询问执行完整计划 */
const SHORT_AFFIRMATIVE_RE =
  /^(?:没问题|没有问题|没意见|没有意见|好的?|可以了?|行|行啊|行的|ok|同意|嗯|嗯嗯|赞同|收到|明白|了解|认可|通过|满意|就这样|就这么定|对|是的|没错|开始吧|可以开始)(?:啊|呀|哦|吧|啦|了|的)?[。！!～~]*$/i;

/** 非决策简短肯定词（如「没问题」「收到」等）：确认字段或面对方案选择卡时绝不自动提交选项或开工 */
const SHORT_NON_CHOICE_AFFIRMATIVE_RE =
  /^(?:没问题|没有问题|没意见|没有意见|好的?|可以了?|行|行啊|行的|ok|嗯|嗯嗯|赞同|收到|明白|了解|认可|通过|满意|对|是的|没错)(?:啊|呀|哦|吧|啦|了|的)?[。！!～~]*$/i;

/** 助手明确询问是否确认执行当前完整计划并开始生成/开发/创建 */
const PLAN_EXECUTION_PROMPT_RE =
  /(?:确认(?:按(?:以上|当前|这个|该|这份)?)?(?:计划|方案)?(?:开始(?:生成|开发|做|搭建|构建|创建|执行)|创建应用|执行(?:当前|以上|这个|这份)?计划)|(?:可以|是否|要不?要)(?:现在)?(?:开始(?:生成|开发|做|搭建|构建|创建|执行)|创建应用|执行(?:当前|以上|这个|这份)?计划)|(?:如无|若无|没有)(?:其他)?(?:异议|问题|修改|调整)[^\n。！？?]{0,20}(?:开始(?:生成|开发|做|搭建|创建|执行)|创建应用|执行计划)|(?:点击|点)[^\n。！？?]{0,12}(?:开始开发|开始生成|立即执行)[^\n。！？?]{0,16}(?:回复|说)[^\n。！？?]{0,12}(?:开始|生成|开发|执行)|回复[^\n。！？?]{0,14}(?:即|就)?(?:可)?开始(?:生成|开发|做|搭建|创建|执行))/;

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
  /(?:有什么好处|有哪些好处|好处是什么|有什么风险|有哪些风险|风险是什么|风险大吗|有什么代价|各有什么代价|代价是什么|有什么影响|有哪些影响|影响是什么|有什么隐患|有什么利弊|利弊是什么|优缺点|优势和劣势|区别是什么|有什么区别|差异是什么|分别是什么意思|各是什么意思|什么意思|为什么|为啥|为何|怎么选|选哪个|推荐哪个|哪种更好|哪个更好|会不会(?:影响|破坏|丢失|出错|导致|覆盖|报错)|是否会(?:影响|破坏|丢失|出错)|值得吗|合理吗|有必要吗)/;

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

function normalizeTurnText(text: string): string {
  return stripEco(text).replace(TEST_DIRECTIVE_PREFIX_RE, '').trim();
}

function sentenceMatchesDirectImperative(sentence: string): boolean {
  if (!sentence.trim()) return false;
  return sentence
    .split(CLAUSE_SPLIT_RE)
    .map((c) => c.trim())
    .some((c) => Boolean(c) && DIRECT_IMPERATIVE_BUILD_RE.test(c));
}

function isUnfulfilledGatePrefix(prefix: string, nextClause?: string): boolean {
  if (!prefix.trim()) return false;
  if (TEMPORAL_GATE_TAIL_RE.test(prefix)) return true;
  const fulfilled = FULFILLED_COMPLETION_MARKER_RE.test(prefix);
  if (!fulfilled && CONDITIONAL_GATE_LEAD_RE.test(prefix)) return true;
  if (!fulfilled && UNFULFILLED_PASSIVE_GATE_RE.test(prefix)) return true;
  if (
    !fulfilled &&
    BARE_GATE_EVENT_TAIL_RE.test(prefix) &&
    Boolean(nextClause && CONTINGENT_CONSEQUENCE_LEAD_RE.test(nextClause))
  ) {
    return true;
  }
  return false;
}

/** 按整条消息结构化判断条件是否尚未满足（与后端 AskService.sentenceHasUnfulfilledCondition 一致） */
function sentenceHasUnfulfilledCondition(sentence: string): boolean {
  if (!sentence.trim()) return false;
  if (UNFULFILLED_CONDITION_RE.test(sentence) || PENDING_APPROVAL_OR_PROCESS_STATE_RE.test(sentence)) {
    return true;
  }
  const clauses = sentence
    .split(CLAUSE_SPLIT_RE)
    .map((c) => c.trim())
    .filter(Boolean);
  if (!clauses.length) return false;

  let buildIdx = -1;
  let inlineBuildStart = -1;
  for (let i = 0; i < clauses.length; i++) {
    const c = clauses[i];
    const m = INLINE_BUILD_ANCHOR_RE.exec(c);
    if (m) {
      buildIdx = i;
      inlineBuildStart = m.index;
      break;
    }
    if (DIRECT_IMPERATIVE_BUILD_RE.test(c) || WAITING_RELEASE_START_RE.test(c) || START_REQUEST_RE.test(c)) {
      buildIdx = i;
      inlineBuildStart = 0;
      break;
    }
  }
  if (buildIdx < 0) {
    return PREREQUISITE_APPROVAL_MODAL_RE.test(sentence);
  }
  const buildClause = clauses[buildIdx];
  const inlinePrefix = inlineBuildStart > 0 ? buildClause.slice(0, inlineBuildStart).trim() : '';
  if (inlinePrefix && isUnfulfilledGatePrefix(inlinePrefix, buildClause.slice(inlineBuildStart).trim())) {
    return true;
  }
  for (let i = 0; i < buildIdx; i++) {
    const prev = clauses[i];
    if (PREREQUISITE_APPROVAL_MODAL_RE.test(prev)) return true;
    if (isUnfulfilledGatePrefix(prev, i === buildIdx - 1 ? buildClause : clauses[i + 1])) return true;
  }
  for (let i = buildIdx + 1; i < clauses.length; i++) {
    if (TRAILING_GATE_CLAUSE_RE.test(clauses[i])) return true;
  }
  return false;
}

function hasUnfulfilledWholeMessageCondition(unquoted: string): boolean {
  if (!unquoted.trim()) return false;
  if (UNFULFILLED_CONDITION_RE.test(unquoted) || PENDING_APPROVAL_OR_PROCESS_STATE_RE.test(unquoted)) {
    return true;
  }
  return splitSentences(unquoted).some(sentenceHasUnfulfilledCondition);
}

function sentenceHasBuildBlocker(sentence: string): boolean {
  if (!sentence.trim()) return false;
  return (
    sentenceHasUnfulfilledCondition(sentence) ||
    TEMPORAL_PRECONDITION_RE.test(sentence) ||
    QUESTION_OR_CONFIRM_RE.test(sentence) ||
    HYPOTHETICAL_CONDITIONAL_RE.test(sentence) ||
    META_BUILD_DISCUSSION_RE.test(sentence) ||
    TRAILING_CAVEAT_RE.test(sentence) ||
    HESITATION_OR_OPTION_QUESTION_RE.test(sentence) ||
    ADVISORY_QUESTION_RE.test(sentence) ||
    READ_ONLY_ANALYSIS_QUERY_RE.test(sentence)
  );
}

function hasWholeTurnBuildVeto(unquoted: string): boolean {
  if (!unquoted.trim()) return true;
  if (
    DEFER_BUILD_REQUEST_RE.test(unquoted) ||
    hasUnfulfilledWholeMessageCondition(unquoted) ||
    TRAILING_CAVEAT_RE.test(unquoted) ||
    HESITATION_OR_OPTION_QUESTION_RE.test(unquoted)
  ) {
    return true;
  }
  return splitSentences(unquoted).some(sentenceHasBuildBlocker);
}

function matchesAuthorizedSentence(
  unquoted: string,
  authTest: (sentence: string) => boolean,
  strictTrailingOnly: boolean,
): boolean {
  if (hasWholeTurnBuildVeto(unquoted)) return false;
  const sentences = splitSentences(unquoted);
  if (!sentences.length) return false;
  const last = sentences[sentences.length - 1];
  if (authTest(last)) return true;
  if (strictTrailingOnly || sentences.length === 1) return false;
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
  const clean = normalizeTurnText(text);
  const unquoted = stripQuotedMentions(clean);
  return (
    Boolean(unquoted) &&
    (DEFER_BUILD_REQUEST_RE.test(unquoted) ||
      hasUnfulfilledWholeMessageCondition(unquoted) ||
      TRAILING_CAVEAT_RE.test(unquoted))
  );
}

/** 犹豫未决或询问选项含义（如「我还没想好」「两个选项分别是什么意思」） */
export function isHesitationOrOptionQuestion(text: string): boolean {
  const clean = normalizeTurnText(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  return Boolean(unquoted) && HESITATION_OR_OPTION_QUESTION_RE.test(unquoted);
}

/** 非决策简短肯定词（如「没问题」「收到」等） */
export function isShortNonChoiceReply(text: string): boolean {
  const clean = normalizeTurnText(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  return Boolean(unquoted) && SHORT_NON_CHOICE_AFFIRMATIVE_RE.test(unquoted);
}

const FIELD_SHORT_OK_RE =
  /^(?:(?:这些|这几个|上述|以上)?(?:字段|列|表头|规则|结构))(?:都)?(?:没问题|可以|好的|行|OK|ok)[。！!~～]*$/;

/** 独立构建授权门禁（白名单 fail-closed，与后端 AskService.hasExplicitBuildAuthorization 严格一致） */
export function hasExplicitBuildAuthorization(raw: string, waitingForMaterials: boolean): boolean {
  const clean = normalizeTurnText(raw);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || hasWholeTurnBuildVeto(unquoted)) return false;
  if (SHORT_NON_CHOICE_AFFIRMATIVE_RE.test(unquoted) || FIELD_SHORT_OK_RE.test(unquoted)) return false;
  if (waitingForMaterials) {
    return matchesAuthorizedSentence(unquoted, (s) => WAITING_RELEASE_START_RE.test(s), true);
  }
  return matchesAuthorizedSentence(
    unquoted,
    (s) => WAITING_RELEASE_START_RE.test(s) || START_REQUEST_RE.test(s) || sentenceMatchesDirectImperative(s),
    false,
  );
}

/** 创造页会话构建授权校验（白名单 fail-closed）：仅依据当前用户回合的明确授权，绝不因模型正文、默认放行或普通背景陈述/字段追问/未发生条件而开工 */
export function canEmitBuildDirective(
  raw: string,
  wasWaitingForMaterials: boolean,
  _lastAssistantMessage?: string | null,
): boolean {
  return hasExplicitBuildAuthorization(raw, wasWaitingForMaterials);
}

export function isAdvisoryQuestion(text: string): boolean {
  const clean = normalizeTurnText(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted) return false;
  if (
    !hasWholeTurnBuildVeto(unquoted) &&
    matchesAuthorizedSentence(unquoted, (s) => WAITING_RELEASE_START_RE.test(s) || START_REQUEST_RE.test(s), true)
  ) {
    return false;
  }
  return (
    ADVISORY_QUESTION_RE.test(unquoted) ||
    TEMPORAL_PRECONDITION_RE.test(unquoted) ||
    HESITATION_OR_OPTION_QUESTION_RE.test(unquoted) ||
    isReadOnlyAnalysisQuestion(clean)
  );
}

export function shouldForceStartBuild(text: string): boolean {
  const clean = normalizeTurnText(text);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || hasWholeTurnBuildVeto(unquoted)) return false;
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
  if (cur === 'ready_to_build') {
    return hasExplicitBuildAuthorization(userText, false) ? 'ready_to_build' : 'idle';
  }
  return cur;
}

/** 是否应阻止本轮自动触发建应用（服务端拒绝、本轮暂缓/未发生条件/背景陈述/字段追问，或未收到当前回合明确开工授权） */
export function shouldBlockAutoBuild(input: {
  text: string;
  buildWaitState?: ConversationBuildWaitState | null;
  serverBuildAuthorized?: boolean;
  lastAssistantMessage?: string | null;
}): boolean {
  if (input.serverBuildAuthorized === false) return true;
  if (isDeferredBuildRequest(input.text) || isHesitationOrOptionQuestion(input.text)) return true;
  const wasWaiting = input.buildWaitState === 'waiting_materials';
  return !hasExplicitBuildAuthorization(input.text, wasWaiting);
}

/** 计划阶段上下文感知执行授权：整轮否决暂缓/缺料转折/犹豫提问；简短肯定词（「没问题」「好的」「可以」等）必须结合上一条助手是否明确询问执行完整计划 */
export function shouldAuthorizePlanExecution(
  userMessage: string,
  lastAssistantMessage?: string | null,
): boolean {
  const clean = stripEco(userMessage);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted || hasWholeTurnBuildVeto(unquoted)) return false;
  const sentences = splitSentences(unquoted);
  if (!sentences.length) return false;
  if (sentences.some((s) => EXPLICIT_PLAN_EXECUTE_RE.test(s))) return true;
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

/** 在 PAUSED / pending confirm 确认卡等待期间判定用户输入意图，避免把风险/代价/犹豫/选项提问或简短确认误提交成确认决定 */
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
    isHesitationOrOptionQuestion(clean) ||
    CONFIRM_QUESTION_HINT_RE.test(unquoted) ||
    (/[？?]$/.test(unquoted) && !EXPLICIT_ACTION_OVERRIDE_RE.test(unquoted));
  if (isQuestion) return 'question';
  if (confirm.kind === 'continue') {
    if (CONTINUE_DECLINE_SHORT_RE.test(clean)) return 'decline';
    if (RESUME_TASK_RE.test(clean) || CONFIRM_YES_SHORT_RE.test(clean)) return 'accept';
    return 'ambiguous';
  }
  if (confirm.kind === 'choice') {
    if (isShortNonChoiceReply(clean) || isDeferredBuildRequest(clean)) {
      return 'ambiguous';
    }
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
      return '本轮已采用';
    case 'queued_next_round':
      return '已加入下一轮';
    case 'not_applied':
      return '本轮未采用';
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
    return `${tag}：已送达执行端，等待模型回合实际消费。`;
  }
  if (status === 'applied_current_turn') {
    return `${tag}：补充要求已被当前模型回合消费。`;
  }
  if (status === 'queued_next_round') {
    return `${tag}：已真实写入下一轮队列，将在当前任务完成后自动执行。`;
  }
  if (status === 'not_applied') {
    return `${tag}：任务已结束或未能入队，本轮未采用该补充要求。`;
  }
  return `${tag}：已提交补充要求，等待执行端模型回合实际消费。`;
}

export interface SteerDeliveryEntry {
  steerId?: string;
  messageId?: string;
  queuedId?: string;
  queued?: boolean;
  text: string;
  status: SteerDeliveryStatus;
  label: string;
  detail?: string;
}

export interface SteerStreamPayload {
  steerId?: string;
  messageId?: string;
  queuedId?: string;
  queued?: boolean;
  text?: string;
  deliveryStatus?: string;
  deliveryLabel?: string;
  deliveryDetail?: string;
  expired?: boolean;
  note?: string;
}

function isTerminalSteerStatus(s?: string | null): boolean {
  return s === 'applied_current_turn' || s === 'queued_next_round' || s === 'not_applied';
}

function normalizeSteerStatus(raw?: string | null, queuedId?: string, queuedFlag?: boolean): SteerDeliveryStatus {
  if (raw === 'applied_current_turn' || raw === 'not_applied' || raw === 'pending_steer' || raw === 'received') {
    return raw;
  }
  if (raw === 'queued_next_round') {
    return queuedId && queuedFlag !== false ? 'queued_next_round' : 'not_applied';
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

/** 登记 POST /api/tasks/:id/steer 初始响应（若 SSE 已抢先回报终态回执，绝不倒退回 received；无真实 queuedId 时绝不伪称已加入下一轮） */
export function recordSteerDelivery(
  list: ReadonlyArray<SteerDeliveryEntry>,
  entry: SteerDeliveryEntry,
): SteerDeliveryEntry[] {
  const safeQueuedId = entry.queuedId?.trim() || undefined;
  const safeStatus: SteerDeliveryStatus =
    entry.status === 'queued_next_round' && (!safeQueuedId || entry.queued === false)
      ? 'not_applied'
      : entry.status;
  const normalizedEntry: SteerDeliveryEntry = {
    ...entry,
    queuedId: safeQueuedId,
    status: safeStatus,
    label: safeStatus === entry.status ? entry.label : steerDeliveryLabel(safeStatus),
  };
  const idx = findSteerEntryIndex(list, {
    steerId: normalizedEntry.steerId,
    messageId: normalizedEntry.messageId,
  });
  if (idx < 0) {
    return [...list, normalizedEntry];
  }
  const prev = list[idx];
  const keepPrevStatus =
    isTerminalSteerStatus(prev.status) &&
    (normalizedEntry.status === 'received' || normalizedEntry.status === 'pending_steer');
  const merged: SteerDeliveryEntry = {
    ...prev,
    ...normalizedEntry,
    steerId: normalizedEntry.steerId || prev.steerId,
    messageId: normalizedEntry.messageId || prev.messageId,
    queuedId: normalizedEntry.queuedId || prev.queuedId,
    status: keepPrevStatus ? prev.status : normalizedEntry.status,
    label: keepPrevStatus ? prev.label : normalizedEntry.label,
    detail: keepPrevStatus ? prev.detail : (normalizedEntry.detail ?? prev.detail),
  };
  return list.map((x, i) => (i === idx ? merged : x));
}

/** 将任务 SSE 的 steer / steer_applied / steer_deferred / steer_expired 事件折叠进三态真实投递账本 */
export function applySteerStreamEvent(
  list: ReadonlyArray<SteerDeliveryEntry>,
  eventType: string,
  payload: SteerStreamPayload | null | undefined,
): SteerDeliveryEntry[] {
  const p = payload ?? {};
  const steerId = typeof p.steerId === 'string' && p.steerId.trim() ? p.steerId.trim() : undefined;
  const messageId = typeof p.messageId === 'string' && p.messageId.trim() ? p.messageId.trim() : undefined;
  const queuedId = typeof p.queuedId === 'string' && p.queuedId.trim() ? p.queuedId.trim() : undefined;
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
              detail: '已被当前模型回合实际消费',
            }
          : e,
      );
    }
    return [...list, { steerId, messageId, text, status: 'applied_current_turn', label, detail: '已被当前模型回合实际消费' }];
  }

  if (
    eventType === 'steer_deferred' ||
    eventType === 'steer_expired' ||
    (eventType === 'steer' && (p.expired || p.deliveryStatus === 'queued_next_round' || p.deliveryStatus === 'not_applied'))
  ) {
    const isRealQueued = Boolean(queuedId) && p.deliveryStatus !== 'not_applied' && p.queued !== false;
    const targetStatus: SteerDeliveryStatus = isRealQueued ? 'queued_next_round' : 'not_applied';
    const label =
      (isRealQueued ? p.deliveryLabel?.trim() : undefined) ||
      (targetStatus === 'not_applied' && p.deliveryStatus === 'not_applied' ? p.deliveryLabel?.trim() : undefined) ||
      steerDeliveryLabel(targetStatus);
    const detail =
      p.note?.trim() ||
      (isRealQueued ? '未在当前轮采用，已真实加入下一轮队列' : '本轮未采用，未加入下一轮队列');
    const idx = findSteerEntryIndex(list, { steerId, messageId, text, unappliedOnly: true });
    if (idx >= 0) {
      return list.map((e, i) =>
        i === idx
          ? {
              ...e,
              steerId: e.steerId || steerId,
              messageId: e.messageId || messageId,
              queuedId: isRealQueued ? queuedId : e.queuedId,
              queued: isRealQueued,
              status: targetStatus,
              label,
              detail,
            }
          : e,
      );
    }
    return [...list, { steerId, messageId, queuedId: isRealQueued ? queuedId : undefined, queued: isRealQueued, text, status: targetStatus, label, detail }];
  }

  if (eventType === 'steer') {
    const status = normalizeSteerStatus(p.deliveryStatus, queuedId, p.queued);
    const label = p.deliveryLabel?.trim() || steerDeliveryLabel(status);
    const detail = p.deliveryDetail?.trim() || (status === 'received' ? '已收到，等待执行端模型回合实际消费' : undefined);
    return recordSteerDelivery(list, { steerId, messageId, queuedId, queued: p.queued, text, status, label, detail });
  }

  return [...list];
}

/** 按 steerId → messageId → text 查找最新的三态投递状态 */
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
  const queuedId = typeof p.queuedId === 'string' && p.queuedId.trim() ? p.queuedId.trim() : undefined;
  const text = typeof p.text === 'string' ? p.text : '';
  type SteerRow = T & {
    steerId?: string;
    messageId?: string;
    queuedId?: string;
    queued?: boolean;
    deliveryStatus?: SteerDeliveryStatus;
    deliveryLabel?: string;
    deliveryDetail?: string;
  };
  const isUnapplied = (r: SteerRow) =>
    !r.deliveryStatus || r.deliveryStatus === 'received' || r.deliveryStatus === 'pending_steer';

  if (eventType === 'steer') {
    const status = normalizeSteerStatus(p.deliveryStatus, queuedId, p.queued);
    const label =
      (status === p.deliveryStatus ? p.deliveryLabel?.trim() : undefined) || steerDeliveryLabel(status);
    const detail =
      p.deliveryDetail?.trim() ||
      (status === 'received'
        ? '已收到，等待执行端模型回合实际消费'
        : p.note?.trim());
    const next = [...timeline] as SteerRow[];
    if (p.expired || status === 'queued_next_round' || status === 'not_applied') {
      const targetIdx = next.findIndex(
        (x) =>
          x.kind === 'steer' &&
          ((steerId && x.steerId === steerId) || (!steerId && x.text === text && isUnapplied(x))),
      );
      if (targetIdx >= 0 && targetIdx < next.length - 1 && next[next.length - 1].kind === 'steer' && next[next.length - 1].text === text) {
        next.pop();
        next[targetIdx] = {
          ...next[targetIdx],
          ...(queuedId ? { queuedId, queued: true } : { queued: false }),
          deliveryStatus: status,
          deliveryLabel: label,
          deliveryDetail: detail,
        };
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
          ...(queuedId ? { queuedId, queued: true } : {}),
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
    const isRealQueued =
      eventType !== 'steer_applied' && Boolean(queuedId) && p.deliveryStatus !== 'not_applied' && p.queued !== false;
    const targetStatus: SteerDeliveryStatus =
      eventType === 'steer_applied'
        ? 'applied_current_turn'
        : isRealQueued
          ? 'queued_next_round'
          : 'not_applied';
    const targetLabel =
      (targetStatus === p.deliveryStatus || eventType === 'steer_applied' ? p.deliveryLabel?.trim() : undefined) ||
      steerDeliveryLabel(targetStatus);
    const targetDetail =
      eventType === 'steer_applied'
        ? '已被当前模型回合实际消费'
        : p.note?.trim() || (isRealQueued ? '未在当前轮采用，已真实加入下一轮队列' : '本轮未采用，未加入下一轮队列');
    const next = [...timeline] as SteerRow[];
    let idx = steerId ? next.findIndex((x) => x.kind === 'steer' && x.steerId === steerId) : -1;
    if (idx < 0 && text) {
      idx = next.findIndex((x) => x.kind === 'steer' && x.text === text && isUnapplied(x));
    }
    if (idx >= 0) {
      next[idx] = {
        ...next[idx],
        ...(steerId ? { steerId } : {}),
        ...(isRealQueued ? { queuedId, queued: true } : eventType !== 'steer_applied' ? { queued: false } : {}),
        deliveryStatus: targetStatus,
        deliveryLabel: targetLabel,
        deliveryDetail: targetDetail,
      };
    }
    return next;
  }

  return [...timeline];
}

const ASSISTANT_AWAITING_CONFIRM_RE =
  /(?:等你确认|等待确认|等待你确认|请先?确认|确认后再|确认之后再|等你回复|等你补充|等待补充|待你确认|还有待确认|先确认一下|是否需要|请回复确认|确认后(?:我再|再|即可|我们再)(?:开始|生成|创建|动手)|材料齐[全备]?后|补齐后再)/;

/** 仅当助手明确声明“先等确认/补齐后再构建”或发出提问卡时，才压制已授权回合的 [[build:...]]（避免正文中描述「是否需要维保」等业务字段误拦） */
const ASSISTANT_WAITING_BEFORE_BUILD_RE =
  /(?:等你确认|等待确认|等待你确认|确认后再|确认之后再|等你回复|等你补充|等待补充|待你确认|请回复确认|确认后(?:我再|再|即可|我们再)(?:开始|生成|创建|动手)|材料齐[全备]?后|补齐后再|签字(?:通过)?后再|审批(?:通过)?后再)/;

const STARTED_CLAIM_RE =
  /(系统(?:已经|正在)(?:开始)?(?:构建|创建|生成|编写)|已经(?:开始|在)(?:构建|创建|生成|编写|写)|正在(?:生成|编写|创建|写)(?:代码|文件|后端|前端|项目)|正在落盘|开始创建项目文件|开始写代码)/;

/** 判断助手消息是否正在等待用户确认/补充（此类回复下方绝不闪现「创建应用未完成 · 点击重试」） */
export function isAssistantAwaitingConfirmation(content?: string | null): boolean {
  const text = (content ?? '').trim();
  if (!text) return false;
  if (text.includes('[[questions]]')) return true;
  return ASSISTANT_AWAITING_CONFIRM_RE.test(text);
}

/** 判断助手消息是否明确声明“等待确认/补齐/签字后再开始”（用于已授权回合避免误拦含「是否需要」等业务词的 [[build]]） */
export function isAssistantWaitingBeforeBuild(content?: string | null): boolean {
  const text = (content ?? '').trim();
  if (!text) return false;
  if (text.includes('[[questions]]')) return true;
  return ASSISTANT_WAITING_BEFORE_BUILD_RE.test(text);
}

/** 严苛判定助手是否漏掉了 [[build]] 却声称已经开工；只要包含「等你确认 / 请确认后再继续」或用户未明确授权，一律返回 false */
export function isMissedStartClaim(
  messages: ReadonlyArray<{ role: string; content: string }>,
  index: number,
  waitState: ConversationBuildWaitState = 'idle',
): boolean {
  if (waitState === 'waiting_materials' || waitState === 'building') return false;
  const answer = messages[index];
  if (!answer || answer.role !== 'assistant') return false;
  if (isAssistantAwaitingConfirmation(answer.content)) return false;
  if (!STARTED_CLAIM_RE.test(answer.content)) return false;
  if (messages.slice(index + 1).some((m) => m.role === 'assistant')) return false;
  let userIdx = -1;
  for (let i = index - 1; i >= 0; i--) {
    if (messages[i].role === 'user') {
      userIdx = i;
      break;
    }
  }
  if (userIdx < 0) return false;
  const userText = stripEco(messages[userIdx].content);
  let prevAssistant: string | null = null;
  for (let i = userIdx - 1; i >= 0; i--) {
    if (messages[i].role === 'assistant' && messages[i].content.trim()) {
      prevAssistant = messages[i].content;
      break;
    }
  }
  return (
    !isDeferredBuildRequest(userText) &&
    !isAdvisoryQuestion(userText) &&
    !isHesitationOrOptionQuestion(userText) &&
    canEmitBuildDirective(userText, false, prevAssistant) &&
    shouldForceStartBuild(userText) &&
    hasExplicitBuildAuthorization(userText, false)
  );
}

/** 是否在会话助手气泡下方展示「创建应用未完成 · 点击重试」（仅限已授权创建确实失败，或真正满足 isMissedStartClaim） */
export function shouldShowMissedStartRetry(input: {
  messages: ReadonlyArray<{ role: string; content: string; pending?: boolean; builtApp?: boolean }>;
  index: number;
  waitState?: ConversationBuildWaitState | null;
  hasAppId?: boolean;
  buildFailed?: boolean;
  building?: boolean;
}): boolean {
  const waitState = input.waitState ?? 'idle';
  if (input.hasAppId || input.building || waitState === 'waiting_materials' || waitState === 'building') {
    return false;
  }
  const answer = input.messages[input.index];
  if (!answer || answer.role !== 'assistant' || answer.pending) return false;
  if (isAssistantAwaitingConfirmation(answer.content)) return false;
  if (input.messages.slice(input.index + 1).some((m) => m.role === 'assistant')) return false;
  let userIdx = -1;
  for (let i = input.index - 1; i >= 0; i--) {
    if (input.messages[i].role === 'user') {
      userIdx = i;
      break;
    }
  }
  if (userIdx < 0) return false;
  const userText = stripEco(input.messages[userIdx].content);
  let prevAssistant: string | null = null;
  for (let i = userIdx - 1; i >= 0; i--) {
    if (input.messages[i].role === 'assistant' && input.messages[i].content.trim()) {
      prevAssistant = input.messages[i].content;
      break;
    }
  }
  if (
    isDeferredBuildRequest(userText) ||
    isAdvisoryQuestion(userText) ||
    isHesitationOrOptionQuestion(userText) ||
    !canEmitBuildDirective(userText, false, prevAssistant)
  ) {
    return false;
  }
  if (input.buildFailed && answer.builtApp) {
    return true;
  }
  return isMissedStartClaim(input.messages, input.index, waitState);
}

const APPROVAL_WAIT_REASON_RE =
  /(?:签完字?|签好字?|签字|签过|签批|签核|核签|会签|联签|盖章|用印|审批|审核|审过|初审|复审|终审|内审|外审|评审|复核|核准|批准|批复|批过|批完|批示|批阅|批下来|拍板|点头|放行|定稿|定案|过会|上会|立项|报批|送审|总经理|总监|负责人|领导|老板|主管)/;

const HESITATION_WAIT_REASON_RE =
  /(?:没想好|还没决定|拿不定主意|再想想|先想想|再考虑|先考虑)/;

const PURE_MISSING_WITHOUT_CONTENT_RE =
  /(?:还缺|还差|缺少|少了|缺了?|差了?|还没[发传给收齐备]|未[发传给收齐备]|稍后(?:再)?(?:发|传|给|补|提供|上传)|后面(?:再)?(?:发|传|给|补|提供|上传)|回头(?:再)?(?:发|传|给|补|提供|上传))/;

const SUPPLEMENT_SIGNAL_RE =
  /(?:(?:再|先|我|这里|另外|顺便)?(?:补充|补上|补发|补录|补一?[个条份项张列]|加上|新增|添加|增加|附上)|(?:这是|以下是|下面(?:是|附上)|附件(?:是|为|里))|(?:字段|列|表头|角色|权限|状态|枚举|流程|规则|示例数据|样表|指标|接口|部门|车间|人员)(?:包括|包含|有|为|如下|是|分为|清单|定义|流转)[:：]?|(?:管理员|操作员|维修员|普通员工|班组长|主管|审核人|负责人)(?:可以|可|能|只能|仅能?|负责|查看|编辑|删除|新增|审批))/;

/** 判断一条用户后续消息是否「确实提供了补充材料」（附件、结构化表格/列表、字段/规则/角色说明）；纯提问、犹豫、简短肯定、纯等待/缺料声明一律返回 false */
export function isSupplementaryMaterialTurn(msg: {
  role: string;
  content: string;
  assets?: ReadonlyArray<{ id?: string; name?: string }>;
}): boolean {
  if (!msg || msg.role !== 'user') return false;
  if (msg.assets && msg.assets.length > 0) return true;
  const clean = normalizeTurnText(msg.content);
  if (!clean) return false;
  const unquoted = stripQuotedMentions(clean);
  if (!unquoted) return false;
  if (isShortNonChoiceReply(clean) || FIELD_SHORT_OK_RE.test(unquoted) || isHesitationOrOptionQuestion(clean)) {
    return false;
  }

  const lines = clean
    .split(/\r?\n/)
    .map((l) => l.trim())
    .filter(Boolean);
  const structuredLines = lines.filter(
    (l) =>
      !/[？?]$/.test(l) &&
      (/\|.+\|/.test(l) ||
        /^[-*•]\s+\S/.test(l) ||
        /^\d+[.、)]\s+\S/.test(l) ||
        /[,，\t].+[,，\t]/.test(l) ||
        /^[^：:？?]{1,16}[：:]\s*\S/.test(l)),
  );
  if (structuredLines.length >= 2) return true;

  const isQuestionSentence = (s: string) =>
    QUESTION_OR_CONFIRM_RE.test(s) ||
    ADVISORY_QUESTION_RE.test(s) ||
    READ_ONLY_ANALYSIS_QUERY_RE.test(s) ||
    HESITATION_OR_OPTION_QUESTION_RE.test(s) ||
    META_BUILD_DISCUSSION_RE.test(s);
  const sentences = splitSentences(unquoted);
  if (sentences.length > 0 && sentences.every(isQuestionSentence)) return false;

  return sentences.some((s) => {
    if (isQuestionSentence(s)) return false;
    // 纯会签/审批/签字进行中或纯等待签批说明（即使含冒号如「备注：还在会签」且无补充信号）绝不计为已收到材料
    if (PENDING_APPROVAL_OR_PROCESS_STATE_RE.test(s) && !SUPPLEMENT_SIGNAL_RE.test(s)) return false;
    const hasInlineList =
      /[^、，,]{1,14}、[^、，,]{1,14}、[^、，,]{1,14}/.test(s) || /[^：:？?]{1,16}[：:]\s*\S{2,}/.test(s);
    if (hasInlineList) return true;
    if (SUPPLEMENT_SIGNAL_RE.test(s) && !PURE_MISSING_WITHOUT_CONTENT_RE.test(s)) return true;
    if (isDeferredBuildRequest(s) || PURE_MISSING_WITHOUT_CONTENT_RE.test(s)) return false;
    return s.length >= 16;
  });
}

/** 计算自进入等待阶段以来「确实收到补充材料」的有效轮次（1=仍在等待，尚未收到实质补充材料；>1=确实收到附件/表格/字段/规则等补充材料；纯提问不递增） */
export function countMaterialTurns(
  messages: ReadonlyArray<{ role: string; content: string; assets?: ReadonlyArray<{ id?: string; name?: string }> }>,
): number {
  let anchorIdx = -1;
  for (let i = 0; i < messages.length; i++) {
    const m = messages[i];
    if (m.role !== 'user' || !m.content.trim()) continue;
    if (isDeferredBuildRequest(m.content)) {
      if (anchorIdx < 0) {
        anchorIdx = i;
      } else if (APPROVAL_WAIT_REASON_RE.test(normalizeTurnText(m.content)) && !isSupplementaryMaterialTurn(m)) {
        // 后续若明确进入纯等待签字/审批状态且未附带新材料，重置锚点以优先反映等待审核
        anchorIdx = i;
      }
    }
  }
  const hasAnyUser = messages.some((m) => m.role === 'user' && (m.content.trim() || (m.assets && m.assets.length > 0)));
  if (!hasAnyUser) return 0;
  let supplementaryCount = 0;
  const start = anchorIdx >= 0 ? anchorIdx + 1 : 1;
  for (let i = start; i < messages.length; i++) {
    if (isSupplementaryMaterialTurn(messages[i])) supplementaryCount++;
  }
  return 1 + supplementaryCount;
}

export type ComposerStatusTone = 'wait' | 'info' | 'busy' | 'ready' | 'warn';

export interface ComposerStatusBadge {
  tone: ComposerStatusTone;
  label: string;
  detail?: string;
}

export type ComposerStatusInput =
  | {
      surface: 'chat';
      waitState?: ConversationBuildWaitState | null;
      building?: boolean;
      asking?: boolean;
      hasApp?: boolean;
      materialTurns?: number;
      awaitingConfirm?: boolean;
      waitReason?: string | null;
    }
  | {
      surface: 'workbench';
      phase?: string | null;
      runningTaskType?: string | null;
      runningTaskStatus?: TaskStatus | null;
      hasPendingConfirm?: boolean;
      confirmKind?: string | null;
      pendingPublishReview?: boolean;
      hasStoppedCheckpoint?: boolean;
      asking?: boolean;
    };

/** 计算输入框旁实时系统状态胶囊（严格反映真实后端/运行时状态：只提问继续显示等待，确实收到材料才显示「已收到补充材料」） */
export function resolveComposerStatusBadge(input: ComposerStatusInput): ComposerStatusBadge | null {
  if (input.surface === 'chat') {
    if (input.building || input.waitState === 'building') {
      return { tone: 'busy', label: '正在创建应用', detail: '正在初始化工作台与项目结构…' };
    }
    if (input.hasApp) return null;
    if (input.waitState === 'waiting_materials') {
      const reason = (input.waitReason ?? '').trim();
      if ((input.materialTurns ?? 0) > 1) {
        return {
          tone: 'wait',
          label: '已收到补充材料',
          detail: '材料齐备后，回复「按当前方案开始做」',
        };
      }
      if (reason && APPROVAL_WAIT_REASON_RE.test(reason)) {
        return {
          tone: 'wait',
          label: '等待负责人签字',
          detail: '签字通过后，回复「按当前方案开始做」',
        };
      }
      if (reason && HESITATION_WAIT_REASON_RE.test(reason)) {
        return {
          tone: 'info',
          label: '等待确认',
          detail: '确定方案后，回复「按当前方案开始做」',
        };
      }
      return {
        tone: 'wait',
        label: '等待补充材料',
        detail: '发齐材料后，回复「材料齐了，开始做」',
      };
    }
    if (input.waitState === 'ready_to_build') {
      return {
        tone: 'ready',
        label: '已授权 · 准备开始',
        detail: '已获得开工授权，可点击右侧「开始生成」立即创建',
      };
    }
    if (input.awaitingConfirm) {
      return {
        tone: 'info',
        label: '等待确认',
        detail: '回复确认或补充细节后继续',
      };
    }
    return null;
  }

  // Workbench / ChatPanel
  if (input.hasPendingConfirm) {
    return {
      tone: 'warn',
      label: '等待确认',
      detail:
        input.confirmKind === 'choice'
          ? '请点选上方方案确认卡，或先提问了解各选项差异'
          : input.confirmKind === 'continue'
            ? '请确认是否继续当前任务'
            : '请确认上方操作卡片后继续',
    };
  }
  const activeTask =
    Boolean(input.runningTaskType) &&
    input.runningTaskStatus !== 'SUCCEEDED' &&
    input.runningTaskStatus !== 'FAILED' &&
    input.runningTaskStatus !== 'CANCELLED';
  if (activeTask) {
    if (input.runningTaskStatus === 'PAUSED') {
      return {
        tone: 'warn',
        label: '等待确认',
        detail: '任务已暂停，可先提问原因或说「继续」恢复',
      };
    }
    if (input.runningTaskType === 'plan') {
      return { tone: 'busy', label: '正在规划', detail: '正在整理创造计划…' };
    }
    if (
      input.runningTaskType === 'modify' ||
      input.runningTaskType === 'visual_save' ||
      input.runningTaskType === 'code_save'
    ) {
      return {
        tone: 'busy',
        label: '正在修改',
        detail:
          input.runningTaskStatus === 'VERIFYING'
            ? '正在构建与校验改动…'
            : input.runningTaskStatus === 'COMMITTING'
              ? '正在保存新版本…'
              : 'AI 正在修改中',
      };
    }
    return {
      tone: 'busy',
      label: '正在生成',
      detail:
        input.runningTaskStatus === 'VERIFYING'
          ? '正在校验构建结果…'
          : input.runningTaskStatus === 'COMMITTING'
            ? '正在保存版本…'
            : 'AI 正在生成中',
    };
  }
  if (input.pendingPublishReview) {
    return {
      tone: 'wait',
      label: '等待审核',
      detail: '发布申请审核中，线上版本暂未切换',
    };
  }
  if (input.phase === 'plan') {
    return {
      tone: 'info',
      label: '等待确认方案',
      detail: '可继续讨论修改计划，或说「按这个计划开始做」启动生成',
    };
  }
  if (input.hasStoppedCheckpoint || input.phase === 'stopped' || input.phase === 'failed') {
    return {
      tone: 'warn',
      label: '任务已暂停',
      detail: '已保留中断进度，可先提问原因或说「继续」恢复',
    };
  }
  if (input.phase === 'planning') {
    return { tone: 'busy', label: '正在规划', detail: '正在整理创造计划…' };
  }
  if (input.phase === 'generating') {
    return { tone: 'busy', label: '正在生成', detail: '正在生成应用…' };
  }
  return null;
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
