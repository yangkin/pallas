import type { ConfirmRequest, Message, Mode, Task, TaskStatus, Version } from '../api/types';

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
