import { Fragment, useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from 'react-router-dom';
import { ApiError, api, errorMessage, newIdempotencyKey } from '../api/client';
import { api as convApi } from '../api/conversation';
import { qk, useMessages, useMeta } from '../api/queries';
import type { TaskStreamState } from '../api/sse';
import { isScriptApp, isServiceApp, isTerminal, type AppDetail, type Asset, type ElementContext, type Message, type QueuedMessage, type Task, type VerifyCheck, type Version } from '../api/types';
import { Icon } from '../lib/icons';
import { copyText, fmtDate, fmtTime, shortDay } from '../lib/format';
import { toast, useChat } from '../lib/store';
import { mergeUniqueAssets, removeSentAssets } from '../lib/uploadWaiter';
import { buildSkillNameMap, resolveSkillBadges } from '../lib/skillBadges';
import {
  BACK_TO_PLAN_RE,
  MAX_STEER_CHARS,
  REGEN_TASK_RE,
  RESUME_TASK_RE,
  applySteerStreamEvent,
  buildAskHistory,
  buildRetryTaskOptions,
  classifyPendingConfirmReply,
  formatConfirmContextExplanation,
  formatModelBadge,
  formatSteerDeliveryToast,
  formatStoppedTaskExplanation,
  formatTaskProgressSummary,
  isProgressQuery,
  isReadOnlyStoppedQuestion,
  isStopReasonQuery,
  recordSteerDelivery,
  resolveComposerStatusBadge,
  resolveSteerDelivery,
  shortModelLabel,
  shouldAuthorizePlanExecution,
  steerDeliveryLabel,
  summarizeCompletionChanges,
  summarizeVerifyChecks,
  validateRunningSendLength,
  type ComposerStatusTone,
  type ModelBadgeInfo,
  type SteerDeliveryEntry,
  type SteerDeliveryStatus,
  type SteerStreamPayload,
} from '../lib/workbenchHelpers';
import { AddMenuButton } from '../components/AddMenu';
import { AssetChips, type ChatAsset } from '../components/AssetChips';
import { ComposerAttachmentList, ComposerDropOverlay, PasteNoticeBanner, useComposerAssets } from '../components/ComposerAssets';
import { MAX_ATTACHMENTS, MAX_PROMPT_CHARS } from '../lib/clipboardPaste';
import { MAX_SKILLS, ModelModeButton, SkillPicker, billingOf, mentionAt, useModelList, useMySkills, type SkillRef } from '../components/ComposerPopovers';
import { ComposerCapabilityTray, EcosystemPickerModal, MessageEcosystemBadges, appendEcosystemContext, parseEcosystemContext, type EcosystemItem } from '../components/EcosystemPicker';
import { AppAssistantModal } from './AppAssistantModal';
import { styleFor } from '../components/Thumbnail';
import { PlanCard } from './PlanCard';
import { TaskCard } from './TaskCard';
import { Timeline, type SteerDeliveryInfo } from './Timeline';
import { computeChatCardPlacement, isDupSystemMessage } from './chatOrdering';
import { Markdown, NextSteps, splitNext } from '../lib/markdown';

import { TodoPanel } from './TodoPanel';
import { CLOUD_CONFIRM_ITEMS, ConfirmCard, ConfirmView } from './ConfirmCard';
import { QuestionCard } from '../components/QuestionCard';
import { plainQuestionsText, splitQuestions } from '../lib/questionCard';
import { ThinkingBlock } from '../pages/ChatParts';

interface Props {
  app: AppDetail;
  stream: TaskStreamState;
  currentVersion: Version | undefined;
  versions: Version[];
  onTaskStarted: (t: Task) => void;
  /** 用户主动放弃/关闭已停止或失败任务卡片 */
  onDismissTask?: (taskId: string) => void;
  /** 点击停止按钮时同步进入 CANCELLING 乐观状态（并在后端返回 COMMITTING 时同步修正） */
  onCancelRequested?: (taskId: string, nextStatus?: Task['status']) => void;
  onEnableCloud?: () => void;
  onRestoreVersion: (version: Version) => void;
  /** 切到「云服务」页 */
  onOpenCloud?: () => void;
  onPublish: () => void;
  onFocusPreview: () => void;
  skill?: boolean;
  /** 本应用进行中的写任务 id（发送按钮变成停止） */
  runningTaskId?: string | null;
  /** 其他应用有进行中的任务 */
  otherBusy?: { id: string; name: string } | null;
  /** 发送前的检查（代码未保存 → 让用户选择；随后等待手动修改草稿写入）。返回 false 取消发送 */
  beforeSend?: () => Promise<boolean>;
  /** 当前未保存的手动修改数量（发送时会先保存） */
  pendingManual?: number;
  /** 右侧预览是否可见（聊天全屏时不可见，「打开预览」可以点它展开） */
  previewVisible?: boolean;
  /** 应用 AI 助手开关/配置变更后通知工作台刷新右侧预览 */
  onAssistantChanged?: () => void;
  /** 取消左侧元素上下文胶囊时，同步清除预览画布上的选中高亮 */
  onClearElementSelection?: () => void;
}

/** 待确认卡片（云服务 / 文件存储 / 新开应用）的对话式肯定与否定回复 */
const CONFIRM_YES_RE = /^(?:确认|确定|好|好的|可以|行|同意|启用|开启|开通|确认启用|确认开通|同意启用|同意开通|是的|要|新开|新开一个|开新的|继续)(?:吧|啦|了)?[。！!～~]*$/;
const CONFIRM_NO_RE = /^(?:取消|不用|不要|算了|拒绝|不启用|不开|不开通|暂不启用|暂不开通|先不启用|先不开通|不了|就在这里|就在当前|就在当前应用|就在当前改|当前应用|不新开)(?:吧|啦|了)?[。！!～~]*$/;

interface LocalReadOnlyNote {
  id: string;
  kind: 'progress' | 'stop_reason' | 'confirm_qa';
  question: string;
  answer: string;
  createdAt: string;
}

type SteerTaskResponse = {
  steerId?: string;
  queuedId?: string;
  queuedPersisted?: boolean;
  message?: Message;
  queued?: QueuedMessage;
  task: Task;
  deliveryStatus?: SteerDeliveryStatus;
  deliveryLabel?: string;
  deliveryDetail?: string;
};

function workbenchStatusPalette(tone: ComposerStatusTone) {
  switch (tone) {
    case 'busy':
      return { background: '#eef4ff', color: '#0e42d2', border: '1px solid #c7daff', dot: '#2563eb' };
    case 'ready':
      return { background: '#ecfdf3', color: '#027a48', border: '1px solid #abefc6', dot: '#12b76a' };
    case 'warn':
      return { background: '#fffaeb', color: '#b54708', border: '1px solid #fedf89', dot: '#f79009' };
    case 'info':
      return { background: '#eff6ff', color: '#1d4ed8', border: '1px solid #bfdbfe', dot: '#2563eb' };
    default:
      return { background: '#f8fafc', color: '#334155', border: '1px solid #cbd5e1', dot: '#64748b' };
  }
}

/** 计划阶段对话自动触发生成：显式携带 triggerSource=auto，接受服务端整轮授权校验 */
async function triggerAutoGenerate(appId: string, content: string): Promise<Task> {
  let res: Response;
  try {
    res = await fetch(`/api/apps/${encodeURIComponent(appId)}/generate`, {
      method: 'POST',
      headers: {
        Accept: 'application/json',
        'Content-Type': 'application/json',
        'Idempotency-Key': newIdempotencyKey(),
      },
      body: JSON.stringify({ content, triggerSource: 'auto' }),
      credentials: 'include',
    });
  } catch {
    throw new ApiError('网络连接中断，请检查网络后重试。', 'NETWORK', 0);
  }
  if (!res.ok) {
    let code = 'HTTP_' + res.status;
    let message = `请求未完成（${res.status}），请稍后重试。`;
    try {
      const data = await res.json();
      if (typeof data?.message === 'string') message = data.message;
      if (typeof data?.code === 'string') code = data.code;
    } catch {
      /* fallback */
    }
    throw new ApiError(message, code, res.status);
  }
  return (await res.json()) as Task;
}

/** 启用云服务后自动发给 AI 的那句话 */
const CLOUD_DESIGN_PROMPT = '云服务已启用。请按这个应用现在的功能设计表结构和数据权限，把数据改成云端读写。';

/** 任务有「继续 / 中途补充（steer）」消息时，把该任务的助手回复与版本卡放到最后一条补充消息之后 */
export function orderMessagesWithSteers(list: Message[]): Message[] {
  const lastSteerIdx = new Map<string, number>();
  list.forEach((m, i) => {
    if (m.role === 'user' && m.steer && m.taskId) lastSteerIdx.set(m.taskId, i);
  });
  if (!lastSteerIdx.size) return list;
  const moveAfter = new Map<number, Message[]>();
  const skip = new Set<number>();
  list.forEach((m, i) => {
    if (m.role !== 'assistant' || !m.taskId) return;
    const target = lastSteerIdx.get(m.taskId);
    if (target !== undefined && target > i) {
      skip.add(i);
      const bucket = moveAfter.get(target) ?? [];
      bucket.push(m);
      moveAfter.set(target, bucket);
    }
  });
  if (!skip.size) return list;
  const out: Message[] = [];
  list.forEach((m, i) => {
    if (!skip.has(i)) out.push(m);
    const trailing = moveAfter.get(i);
    if (trailing) out.push(...trailing);
  });
  return out;
}

export function ChatPanel({ app, stream, currentVersion, versions, onTaskStarted, onDismissTask, onCancelRequested, onEnableCloud, onOpenCloud, onRestoreVersion, onPublish, onFocusPreview, onAssistantChanged, onClearElementSelection, skill = false, runningTaskId = null, otherBusy = null, beforeSend, pendingManual = 0, previewVisible = true }: Props) {
  const qc = useQueryClient();
  const { data: messages } = useMessages(app.id);
  const appTasksQ = useQuery({
    queryKey: qk.appTasks(app.id),
    queryFn: () => api.appTasks(app.id),
    staleTime: 30_000,
  });
  const taskById = new Map<string, Task>();
  for (const t of appTasksQ.data ?? []) taskById.set(t.id, t);
  if (stream.task) taskById.set(stream.task.id, stream.task);
  // 从对话创建的应用：把那段对话显示在应用消息之前，对话和应用在同一个工作台里
  const appConv = useQuery({
    queryKey: ['app-conversation', app.id],
    queryFn: () => api.appConversation(app.id),
    staleTime: 60_000,
  });
  const convMessages = appConv.data?.messages ?? [];
  const meta = useMeta().data;
  const { models: modelList } = useModelList();
  const draft = useChat((s) => s.draft);
  const setDraft = useChat((s) => s.setDraft);
  const ctx = useChat((s) => s.elementContext);
  const setCtx = useChat((s) => s.setElementContext);
  const focusTick = useChat((s) => s.focusTick);
  const [focusPulse, setFocusPulse] = useState(false);
  const [sending, setSending] = useState(false);
  const sendingRef = useRef(false);
  const [stopping, setStopping] = useState(false);
  const navigate = useNavigate();
  const [error, setError] = useState('');
  const input = useRef<HTMLTextAreaElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  /** 用户是否停留在消息列表底部：生成过程中新事件到达时自动跟随，用户上翻查看历史时则不打扰 */
  const stickToBottom = useRef(true);
  // 悬浮在输入框上方的确认卡 / 待办 / 待发送消息：按实际高度给消息列表留白，滚到底时最后一条不被挡住
  const floatRef = useRef<HTMLDivElement>(null);
  const [floatH, setFloatH] = useState(0);
  useEffect(() => {
    const el = floatRef.current;
    if (!el) return;
    const ro = new ResizeObserver(() => {
      const box = scroll.current;
      const atBottom = !!box && box.scrollHeight - box.scrollTop - box.clientHeight < 48;
      setFloatH(el.offsetHeight);
      if (atBottom) requestAnimationFrame(() => box?.scrollTo({ top: box.scrollHeight }));
    });
    ro.observe(el);
    return () => ro.disconnect();
  }, []);
  const keyRef = useRef<string | null>(null);
  const [queueOpen, setQueueOpen] = useState(true);
  const [removingQueued, setRemovingQueued] = useState<string | null>(null);
  /** 任务运行中发送模式：默认直接插话纠偏（steerTask），用户可随时切为加入下一轮队列 */
  const [runningSendMode, setRunningSendMode] = useState<'steer' | 'queue'>('steer');
  /** 只读进度查询 / 停止原因说明气泡（不触发 steer、入队或 resume） */
  const [localNotes, setLocalNotes] = useState<LocalReadOnlyNote[]>([]);
  /** 每条 steer 消息的两阶段真实投递状态（received → applied_current_turn / queued_next_round） */
  const [steerEntries, setSteerEntries] = useState<SteerDeliveryEntry[]>([]);
  const [steerDeliveriesByMsgId, setSteerDeliveriesByMsgId] = useState<Record<string, SteerDeliveryInfo>>({});
  const [steerDeliveriesByText, setSteerDeliveriesByText] = useState<Record<string, SteerDeliveryInfo>>({});
  /** 存在已暂停/可继续的检查点任务时，发送全新指令前的二次确认 */
  const [discardWarn, setDiscardWarn] = useState<null | { rawContent: string; forceModify: boolean }>(null);
  const [planUpdatedTick, setPlanUpdatedTick] = useState(0);
  const [suppressPlanAuto, setSuppressPlanAuto] = useState(false);
  const [planOffscreen, setPlanOffscreen] = useState<null | 'above' | 'below'>(null);
  const planCardRef = useRef<HTMLDivElement | null>(null);
  const askAbortRef = useRef<AbortController | null>(null);
  const scrollToPlan = () => {
    planCardRef.current?.scrollIntoView({ behavior: 'smooth', block: 'start' });
  };
  const elementContext = ctx && ctx.appId === app.id ? ctx : null;
  const queuedQueryEnabled =
    app.phase === 'ready' || app.phase === 'stopped' || app.phase === 'failed' || Boolean(runningTaskId);
  const queuedQuery = useQuery({
    queryKey: ['queued', app.id],
    queryFn: () => api.listQueued(app.id),
    enabled: queuedQueryEnabled,
  });
  const cloudQuery = useQuery({
    queryKey: ['cloud', app.id],
    queryFn: () => api.cloudStatus(app.id),
    enabled: app.phase === 'ready' && !skill && !isServiceApp(app) && !isScriptApp(app),
  });
  const queued = queuedQuery.data ?? [];
  const cloudEnabled = skill ? null : (cloudQuery.data?.cloudEnabled ?? cloudQuery.data?.enabled ?? null);
  const storageEnabled = skill ? false : (cloudQuery.data?.storageEnabled ?? false);
  // 云服务已经排队等着启用（任务进行中确认的）：按钮显示「排队中」，不再弹确认卡
  const cloudQueued = !cloudEnabled && queued.some((q) => q.enableCloud);

  useEffect(() => {
    askAbortRef.current?.abort();
    askAbortRef.current = null;
    setPlanUpdatedTick(0);
    setSuppressPlanAuto(false);
    setDiscardWarn(null);
    setLocalNotes([]);
    setSteerEntries([]);
    setSteerDeliveriesByMsgId({});
    setSteerDeliveriesByText({});
    setError('');
  }, [app.id]);

  // 订阅任务 SSE 转发的 steer / steer_applied / steer_deferred / steer_expired 事件，实时翻转「已收到」→「本轮已采用 / 已加入下一轮 / 本轮未采用」
  const trackedSteerTaskId = runningTaskId ?? stream.taskId ?? null;
  useEffect(() => {
    if (!trackedSteerTaskId) return;
    const onSteerEv = (ev: Event) => {
      const detail = (ev as CustomEvent<{ taskId?: string; type?: string; payload?: SteerStreamPayload }>).detail;
      if (!detail || detail.taskId !== trackedSteerTaskId || !detail.type) return;
      if (detail.type === 'steer_deferred' && detail.payload?.queuedId) {
        void qc.invalidateQueries({ queryKey: ['queued', app.id] });
      }
      setSteerEntries((prev) => {
        const next = applySteerStreamEvent(prev, detail.type!, detail.payload);
        const byMsg: Record<string, SteerDeliveryInfo> = {};
        const byText: Record<string, SteerDeliveryInfo> = {};
        for (const item of next) {
          const info: SteerDeliveryInfo = {
            steerId: item.steerId,
            status: item.status,
            label: item.label,
            detail: item.detail,
          };
          if (item.messageId) byMsg[item.messageId] = info;
          if (item.text) byText[item.text] = info;
        }
        setSteerDeliveriesByMsgId((old) => ({ ...old, ...byMsg }));
        setSteerDeliveriesByText((old) => ({ ...old, ...byText }));
        return next;
      });
    };
    window.addEventListener('zhiye:task-steer-event', onSteerEv as EventListener);
    return () => window.removeEventListener('zhiye:task-steer-event', onSteerEv as EventListener);
  }, [trackedSteerTaskId, app.id, qc]);

  // 挂载/重连回放时同步 stream.timeline 上已携带三态投递信息的 steer 项
  useEffect(() => {
    const timelineSteers = stream.timeline.filter((x) => x.kind === 'steer') as Array<{
      kind: 'steer';
      text: string;
      steerId?: string;
      messageId?: string;
      queuedId?: string;
      queued?: boolean;
      deliveryStatus?: SteerDeliveryStatus;
      deliveryLabel?: string;
      deliveryDetail?: string;
    }>;
    if (!timelineSteers.length) return;
    setSteerEntries((prev) => {
      let cur = prev;
      for (const row of timelineSteers) {
        if (!row.deliveryStatus) continue;
        const evType =
          row.deliveryStatus === 'applied_current_turn'
            ? 'steer_applied'
            : row.deliveryStatus === 'queued_next_round' || row.deliveryStatus === 'not_applied'
              ? 'steer_deferred'
              : 'steer';
        cur = applySteerStreamEvent(cur, evType, {
          steerId: row.steerId,
          messageId: row.messageId,
          queuedId: row.queuedId,
          queued: row.queued,
          text: row.text,
          deliveryStatus: row.deliveryStatus,
          deliveryLabel: row.deliveryLabel,
          deliveryDetail: row.deliveryDetail,
        });
      }
      return cur;
    });
  }, [stream.timeline]);

  useEffect(() => {
    if (app.phase === 'stopped' || app.phase === 'failed') setSuppressPlanAuto(true);
    if (app.phase !== 'plan') setPlanUpdatedTick(0);
  }, [app.phase]);

  // 任务切换或结束时同步待发送队列（成功出队时会变空，失败/停止保留的待发送项会继续展示并可撤回）
  useEffect(() => {
    if (queuedQueryEnabled) void qc.invalidateQueries({ queryKey: ['queued', app.id] });
    else qc.setQueryData(['queued', app.id], []);
  }, [app.id, runningTaskId, queuedQueryEnabled, qc]);

  useEffect(() => {
    if (!focusTick) return;
    const el = input.current;
    if (el) {
      el.focus();
      el.setSelectionRange(el.value.length, el.value.length);
      el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      setFocusPulse(true);
      window.setTimeout(() => setFocusPulse(false), 1200);
    }
  }, [focusTick]);

  const count = messages?.length ?? 0;
  useEffect(() => {
    const id = requestAnimationFrame(() => {
      scroll.current?.scrollTo({ top: scroll.current.scrollHeight, behavior: 'smooth' });
    });
    return () => cancelAnimationFrame(id);
  }, [count, localNotes.length, app.phase, planUpdatedTick, stream.taskId]);

  // 生成中的实时事件/思考/命令输出持续增长，保持贴底跟随；用户主动上翻后暂停，回到底部自动恢复
  useEffect(() => {
    if (!stickToBottom.current) return;
    const id = requestAnimationFrame(() => {
      const box = scroll.current;
      if (box) box.scrollTop = box.scrollHeight;
    });
    return () => cancelAnimationFrame(id);
  }, [stream.lastSeq, stream.timeline.length, stream.tools.length]);

  const chatAssets = useChat((s) => s.assets);
  const chatHint = useChat((s) => s.hint);
  const canDropOrPaste =
    app.phase === 'ready' ||
    app.phase === 'plan' ||
    app.phase === 'stopped' ||
    app.phase === 'failed' ||
    (app.phase === 'generating' && !!runningTaskId);
  const composer = useComposerAssets({
    getAttachments: () => useChat.getState().assets,
    addAttachment: (asset) => {
      const cur = useChat.getState().assets;
      if (cur.length < MAX_ATTACHMENTS && !cur.some((x) => x.id === asset.id)) {
        useChat.getState().setAssets([...cur, asset]);
      }
    },
    removeAttachment: (assetId) => {
      const cur = useChat.getState().assets;
      useChat.getState().setAssets(cur.filter((x) => x.id !== assetId));
    },
    getText: () => useChat.getState().draft,
    setText: (next) => {
      setDraft(next);
      if (error) setError('');
      if (chatHint) useChat.getState().setHint('');
    },
    textareaRef: input,
    maxAttachments: MAX_ATTACHMENTS,
    maxChars: MAX_PROMPT_CHARS,
    disabled: !canDropOrPaste,
  });

  // 切换应用时清理粘贴提示
  useEffect(() => {
    composer.dismissPasteNotice();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [app.id]);

  // 输入框随内容自动伸缩（粘贴多段 Word 文字时舒展可读，最多 180px 后滚动）
  useLayoutEffect(() => {
    const el = input.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${Math.min(180, Math.max(46, el.scrollHeight))}px`;
  }, [draft, app.phase]);
  const [picker, setPicker] = useState<null | { via: 'button' } | { via: 'mention'; start: number; query: string }>(null);
  const [ecoOpen, setEcoOpen] = useState(false);
  const ecoBtn = useRef<HTMLButtonElement>(null);
  const [ecosystems, setEcosystems] = useState<EcosystemItem[]>([]);
  const toggleEco = (item: EcosystemItem) =>
    setEcosystems((prev) => (prev.some((x) => x.id === item.id) ? prev.filter((x) => x.id !== item.id) : [...prev, item]));
  const [assistantModalOpen, setAssistantModalOpen] = useState(false);
  const canHaveAssistant = !skill && !isScriptApp(app);
  const appAssistantQ = useQuery({
    queryKey: ['app-assistant', app.id],
    queryFn: () => api.appAssistant(app.id),
    enabled: canHaveAssistant,
    staleTime: 15_000,
  });
  const appAssistant = appAssistantQ.data;
  const toggleAppAssistant = async (enabled: boolean, preset?: { id: string; name: string }) => {
    if (!canHaveAssistant) return;
    try {
      const saved = await api.saveAppAssistant(app.id, {
        enabled,
        ...(preset ? { presetId: preset.id, applyPreset: true } : {}),
      });
      qc.setQueryData(['app-assistant', app.id], saved);
      void qc.invalidateQueries({ queryKey: ['workspace-assistant-apps'] });
      onAssistantChanged?.();
      toast(
        saved.enabled
          ? `已开启「${saved.name || 'Pallas 应用助手'}」，右侧预览已实时生效`
          : '已关闭应用内 AI 助手',
      );
    } catch (err) {
      toast(errorMessage(err), 'error');
    }
  };
  // 直接回答的问题 / 计划阶段讨论（不创建任务）：流式显示的那一条（带实时思考过程、附件、技能与工具步骤反馈）
  const [asking, setAsking] = useState<null | {
    q: string;
    a: string;
    thinking: string;
    thinkSeconds?: number;
    startedAt: number;
    status: string;
    steps: string[];
    skills: SkillRef[];
    assets: ChatAsset[];
    createdAt: string;
    planUpdating: boolean;
  }>(null);
  useEffect(() => {
    if (!asking) return;
    const el = scroll.current;
    if (el) el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' });
  }, [asking?.q, asking?.a, asking?.thinking, asking?.planUpdating]);
  const skillBtn = useRef<HTMLButtonElement>(null);
  const draftNotes = useChat((s) => s.draftNotes);
  const chatSkills = useChat((s) => s.skills);
  const rememberedSkillsRef = useRef<Map<string, string>>(new Map());
  for (const s of chatSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
  if (asking?.skills?.length) {
    for (const s of asking.skills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
  }
  const hasAnySkillRefs =
    (messages ?? []).some((m) => m.skillAppIds?.length) ||
    convMessages.some((m) => m.skillAppIds?.length) ||
    chatSkills.length > 0 ||
    (asking?.skills.length ?? 0) > 0;
  const mySkills = useMySkills(hasAnySkillRefs);
  const builtinSkillSources = (meta?.builtinSkills ?? []).map((b) => ({ id: `builtin:${b.name}`, title: b.title, name: b.name }));
  const skillNames = buildSkillNameMap(builtinSkillSources, meta?.hubSkills, mySkills.data, rememberedSkillsRef.current);
  // 数据源绑定在应用上：选中即绑定，之后的修改、预览和发布站点都能调用
  const appSources = useQuery({ queryKey: qk.appSources(app.id), queryFn: () => api.appSources(app.id), enabled: !skill });
  const boundSources = appSources.data ?? [];
  const ecoBadgeCount = ecosystems.length + boundSources.length + (appAssistant?.enabled ? 1 : 0);
  const changeSource = async (op: 'bind' | 'unbind', id: string, name: string) => {
    try {
      const next = op === 'bind' ? await api.bindSource(app.id, id) : await api.unbindSource(app.id, id);
      qc.setQueryData(qk.appSources(app.id), next);
      toast(op === 'bind' ? `已绑定数据源「${name}」，下一次修改时 AI 就能使用它。` : `已解绑数据源「${name}」。`);
    } catch (err) {
      toast(errorMessage(err), 'error');
    }
  };
  const clearAllBoundSources = async () => {
    if (!boundSources.length) return;
    try {
      let latest = boundSources;
      for (const s of boundSources) {
        latest = await api.unbindSource(app.id, s.id);
      }
      qc.setQueryData(qk.appSources(app.id), latest);
      toast('已解绑全部数据源。');
    } catch (err) {
      toast(errorMessage(err), 'error');
    }
  };
  // 和 meoo 一样，技能只对这一条消息生效：发出去后从输入框清掉，消息上会标出用了哪些技能
  const saveSkills = (list: { id: string; name: string }[]) => useChat.getState().setSkills(list);
  const cloudAsk = useChat((s) => s.cloudAsk);
  const [cloudBusy, setCloudBusy] = useState(false);
  // 点「共享云服务」弹出的确认卡：确认就启用，再让 AI 设计表结构（不往输入框里填字）。
  // 有任务在跑时不马上启用：启用和这条消息一起排队，轮到它时才启用，撤回消息就不启用——否则撤回后云服务已开、表却没人设计
  const answerCloud = async (accept: boolean) => {
    if (!accept) {
      useChat.getState().setCloudAsk(false);
      return;
    }
    setCloudBusy(true);
    try {
      if (runningTaskId) {
        const selectedModel = app.model ?? 'auto';
        const billing = billingOf(modelList, selectedModel);
        const item = await api.enqueueQueued(runningTaskId, CLOUD_DESIGN_PROMPT, {
          enableCloud: true,
          model: selectedModel,
          ...(billing ? { billingType: billing } : {}),
        });
        qc.setQueryData<QueuedMessage[]>(['queued', app.id], (old) => [...(old ?? []), item]);
        void qc.invalidateQueries({ queryKey: ['queued', app.id] });
        setQueueOpen(true);
        useChat.getState().setCloudAsk(false);
        toast('当前任务完成后启用云服务，并让 AI 设计表结构。在「待发送消息」里撤回就不会启用。');
        return;
      }
      await api.cloudEnable(app.id);
      await qc.invalidateQueries({ queryKey: ['cloud', app.id] });
      void qc.invalidateQueries({ queryKey: ['apps'] });
      useChat.getState().setCloudAsk(false);
      toast('云服务已启用，AI 正在设计表结构。');
      // 这句一定是修改：不走意图判断（模型判断要多等十几秒，判成「提问」还会只回答不改代码）
      void send(CLOUD_DESIGN_PROMPT, true);
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setCloudBusy(false);
    }
  };

  // 输入框上方的悬浮层出现时，最后一条消息滚到它上面，不被挡住
  const floating = `${stream.todos.length > 0 && !!runningTaskId}|${stream.confirm?.state}|${cloudAsk}|${queued.length}`;
  useEffect(() => {
    const el = scroll.current;
    if (el && el.scrollHeight - el.scrollTop - el.clientHeight < 320) requestAnimationFrame(() => el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' }));
  }, [floating]);

  // 一个对话只对应一个应用：说的是另一个无关的应用时，先问要不要新开（对照 meoo 的限制，但给出口）
  const [newApp, setNewApp] = useState<string | null>(null);
  const [newAppBusy, setNewAppBusy] = useState(false);
  const answerNewApp = async (accept: boolean) => {
    const content = newApp;
    if (!content) return;
    if (!accept) {
      setNewApp(null);
      void send(content, true);
      return;
    }
    setNewAppBusy(true);
    try {
      const conv = await convApi.createConversation();
      setNewApp(null);
      setDraft('');
      navigate('/chat/' + conv.id, { state: { initialMessage: content, model: app.model, mode: app.mode, attachments: [], skills: [] } });
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setNewAppBusy(false);
    }
  };

  const activePendingConfirm =
    runningTaskId && stream.taskId === runningTaskId && stream.confirm?.state === 'pending'
      ? stream.confirm
      : null;
  const activeTaskType = stream.task?.type ?? app.activeTask?.type;
  const activeTaskStatus = stream.status ?? app.activeTask?.status ?? null;
  const canSteerNow =
    Boolean(runningTaskId) &&
    !activePendingConfirm &&
    activeTaskStatus === 'RUNNING' &&
    (activeTaskType === 'generate' || activeTaskType === 'modify');
  const effectiveRunningMode: 'steer' | 'queue' = canSteerNow ? runningSendMode : 'queue';

  // ready 阶段存在尚未放弃的暂停/停止检查点任务：发送新指令前提示确认，防止误丢进度
  const resumableCheckpointTask =
    app.phase === 'ready' &&
    !runningTaskId &&
    stream.task &&
    stream.taskId === stream.task.id &&
    !stream.task.discarded &&
    (stream.task.status === 'PAUSED' ||
      (stream.task.status === 'CANCELLED' && stream.task.resumable) ||
      (stream.task.status === 'FAILED' && (stream.task.resumable || stream.task.error?.code === 'PAUSED')))
      ? stream.task
      : null;

  useEffect(() => {
    if (!resumableCheckpointTask && discardWarn) setDiscardWarn(null);
  }, [resumableCheckpointTask, discardWarn]);

  /** forceModify：用户已经确认就在当前应用里做，不再判断意图；skipCheckpointGuard：用户已确认放弃暂停检查点 */
  const send = async (override?: string, forceModify = false, skipCheckpointGuard = false) => {
    if (sendingRef.current || sending) return;
    sendingRef.current = true;
    try {
      let currentAssets = [...useChat.getState().assets];
      if (composer.isUploading()) {
        setSending(true);
        const waited = await composer.waitForUploads();
        currentAssets = mergeUniqueAssets(useChat.getState().assets, waited.uploaded);
        if (waited.uploaded.length) useChat.getState().setAssets(currentAssets);
        if (!waited.ok) {
          setSending(false);
          toast('部分附件上传未成功，已暂缓发送，请检查附件后重试。', 'error');
          return;
        }
        setSending(false);
      }
      const rawContent = (override ?? useChat.getState().draft).trim();
      const content = rawContent || (!runningTaskId && currentAssets.length ? '请根据我附上的参考内容帮我处理' : '');
      if (!content) return;
      composer.dismissPasteNotice();
    // 运行中纯进度查询（如「现在做到哪了？」）：只读拉取最新任务快照并回复，绝不调用 steerTask 或 enqueueQueued
    if (runningTaskId && currentAssets.length === 0 && chatSkills.length === 0 && isProgressQuery(content)) {
      setSending(true);
      setError('');
      try {
        const freshTask = await api.getTask(runningTaskId).catch(() => stream.task);
        const answer = formatTaskProgressSummary({ task: freshTask, stream });
        const nowIso = new Date().toISOString();
        setLocalNotes((prev) => [
          ...prev,
          { id: `local-prog-${Date.now()}`, kind: 'progress', question: content, answer, createdAt: nowIso },
        ]);
        setDraft('');
      } finally {
        setSending(false);
      }
      return;
    }
    let readOnlyGuard = false;
    let readOnlyContextNote: string | null = null;
    let readOnlyFallbackConfirm: typeof stream.confirm = null;

    // 正在等「继续」「方案确认」「云服务确认」或「文件存储确认」：先识别只读风险/代价提问，绝不误提交确认卡或恢复/取消任务
    const waitingConfirm =
      runningTaskId && stream.taskId === runningTaskId && stream.confirm?.state === 'pending'
        ? stream.confirm
        : null;
    if (runningTaskId && waitingConfirm) {
      const replyKind = classifyPendingConfirmReply(content, waitingConfirm);
      if (replyKind === 'question' || (waitingConfirm.kind === 'choice' && replyKind === 'ambiguous')) {
        readOnlyGuard = true;
        readOnlyFallbackConfirm = waitingConfirm;
        const optLines = waitingConfirm.options?.length
          ? `\n待选方案：\n${waitingConfirm.options.map((o, i) => `${i + 1}. ${o}`).join('\n')}`
          : '';
        const itemLines = waitingConfirm.items?.length
          ? `\n涉及变更项：\n${waitingConfirm.items.map((x) => `- ${x}`).join('\n')}`
          : '';
        readOnlyContextNote =
          `【当前任务处于暂停等待确认状态（未提交）】\n` +
          `确认类型：${waitingConfirm.kind}\n` +
          `标题：${waitingConfirm.title || '待确认操作'}\n` +
          (waitingConfirm.reason ? `原因：${waitingConfirm.reason}\n` : '') +
          optLines +
          itemLines +
          `\n请仅基于以上上下文只读解答用户的疑问或帮助其做选择，不要改代码，不要替用户提交确认，并在末尾提示用户确认卡仍在等待其明确选择。`;
      } else if (waitingConfirm.kind === 'continue' || waitingConfirm.kind === 'choice') {
        if (waitingConfirm.kind === 'continue' && replyKind === 'ambiguous') {
          setError('当前任务正在等待确认是否继续：请点击上方确认卡，或回复「同意继续 / 暂不继续」；如需了解风险或代价可直接提问。');
          return;
        }
        const declineContinue = waitingConfirm.kind === 'continue' && replyKind === 'decline';
        setSending(true);
        setError('');
        try {
          await api.confirmTask(runningTaskId, waitingConfirm.id, !declineContinue, declineContinue ? undefined : content);
          setDraft('');
          toast(
            declineContinue
              ? '先停在这里，已做的部分都保留着。'
              : waitingConfirm.kind === 'choice'
                ? '已回复，AI 正在按你的决定继续。'
                : '好的，AI 接着做。',
          );
        } catch (err) {
          setError(errorMessage(err));
        } finally {
          setSending(false);
        }
        return;
      } else if (waitingConfirm.kind === 'cloud' || waitingConfirm.kind === 'storage') {
        const isStorage = waitingConfirm.kind === 'storage';
        if (replyKind === 'accept' || replyKind === 'decline') {
          const accept = replyKind === 'accept';
          setSending(true);
          setError('');
          try {
            await api.confirmTask(runningTaskId, waitingConfirm.id, accept);
            setDraft('');
            if (accept) {
              void qc.invalidateQueries({ queryKey: ['cloud', app.id] });
              void qc.invalidateQueries({ queryKey: ['cloud-console', app.id] });
            }
            toast(
              isStorage
                ? accept
                  ? '已确认开通文件存储，AI 继续执行中。'
                  : '已跳过开通文件存储，AI 继续执行中。'
                : accept
                  ? '已确认启用云服务，AI 继续执行中。'
                  : '已跳过启用云服务，AI 继续执行中。',
            );
          } catch (err) {
            setError(errorMessage(err));
          } finally {
            setSending(false);
          }
          return;
        }
        setError(
          isStorage
            ? '当前正在等待确认是否开通文件存储：请点击上方确认卡，或回复「确认开通 / 暂不开通」；如需了解风险或影响可直接提问。'
            : '当前正在等待确认是否启用云服务：请点击上方确认卡，或回复「确认启用 / 暂不启用」；如需了解风险或影响可直接提问。',
        );
        return;
      }
    }
    // 活跃任务处于 PAUSED（无 pending confirm）时：只读提问绝不触发 steer/入队/resume，显式「继续/同意继续」才恢复
    if (runningTaskId && !readOnlyGuard && activeTaskStatus === 'PAUSED') {
      if (currentAssets.length === 0 && isStopReasonQuery(content)) {
        setSending(true);
        setError('');
        try {
          const freshTask = await api.getTask(runningTaskId).catch(() => stream.task);
          const answer = formatStoppedTaskExplanation({
            task: freshTask,
            phase: app.phase,
            fallbackPhaseLabel: stream.phaseLabel,
            fallbackProgress: stream.progress,
          });
          setLocalNotes((prev) => [
            ...prev,
            { id: `local-stop-${Date.now()}`, kind: 'stop_reason', question: content, answer, createdAt: new Date().toISOString() },
          ]);
          setDraft('');
        } finally {
          setSending(false);
        }
        return;
      }
      if (!forceModify && isReadOnlyStoppedQuestion(content, { hasAssets: currentAssets.length > 0 })) {
        readOnlyGuard = true;
      } else {
        const rm = RESUME_TASK_RE.exec(content);
        if (rm) {
          const extra = (rm[5] ?? '').trim();
          const sentAssets = currentAssets;
          const sentAssetIds = sentAssets.map((a) => a.id);
          setSending(true);
          setError('');
          try {
            const retryOpts = buildRetryTaskOptions(extra, sentAssetIds);
            const next = stream.task?.resumable
              ? await api.resumeTask(runningTaskId, extra || undefined, sentAssetIds.length ? sentAssetIds : undefined, content)
              : await api.retryTask(runningTaskId, undefined, retryOpts);
            setDraft('');
            if (sentAssets.length) {
              useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
            }
            void qc.invalidateQueries({ queryKey: qk.app(app.id) });
            void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
            onTaskStarted(next);
            toast(extra ? '已带着你的补充继续刚才的任务。' : '好的，继续完成刚才暂停的任务。');
          } catch (err) {
            setError(errorMessage(err));
          } finally {
            setSending(false);
          }
          return;
        }
      }
    }
    // 悬浮中的「新开应用」或「启用云服务」确认卡：支持直接通过对话回复「好 / 确认 / 不用 / 就在当前应用」
    if (!runningTaskId && newApp) {
      if (CONFIRM_YES_RE.test(content)) {
        setDraft('');
        void answerNewApp(true);
        return;
      }
      if (CONFIRM_NO_RE.test(content)) {
        setDraft('');
        void answerNewApp(false);
        return;
      }
    }
    if (!runningTaskId && cloudAsk && cloudEnabled === false) {
      if (CONFIRM_YES_RE.test(content)) {
        setDraft('');
        void answerCloud(true);
        return;
      }
      if (CONFIRM_NO_RE.test(content)) {
        setDraft('');
        void answerCloud(false);
        return;
      }
    }
    // 首轮生成已停止 / 失败阶段：先拦截只读原因询问与利弊/风险提问（绝不误触 resume/retry/generate/discard），保留检查点
    if (!runningTaskId && !readOnlyGuard && (app.phase === 'stopped' || app.phase === 'failed')) {
      if (currentAssets.length === 0 && isStopReasonQuery(content)) {
        setSending(true);
        setError('');
        try {
          const targetId = stream.taskId ?? appTasksQ.data?.[0]?.id ?? null;
          const freshTask = targetId ? await api.getTask(targetId).catch(() => stream.task ?? appTasksQ.data?.[0] ?? null) : (stream.task ?? null);
          const answer = formatStoppedTaskExplanation({
            task: freshTask,
            phase: app.phase,
            fallbackPhaseLabel: stream.phaseLabel,
            fallbackProgress: stream.progress,
          });
          setLocalNotes((prev) => [
            ...prev,
            { id: `local-stop-${Date.now()}`, kind: 'stop_reason', question: content, answer, createdAt: new Date().toISOString() },
          ]);
          setDraft('');
        } finally {
          setSending(false);
        }
        return;
      }
      if (!forceModify && isReadOnlyStoppedQuestion(content, { hasAssets: currentAssets.length > 0 })) {
        // 放行进入下方只读 ask 流程，绝不调用 resumeTask / retryTask / generate / discardTask
        readOnlyGuard = true;
      } else {
      if (otherBusy) {
        setError(`「${otherBusy.name}」正在运行任务，完成后再试。`);
        return;
      }
      const sentAssets = currentAssets;
      const sentAssetIds = sentAssets.map((a) => a.id);
      setSending(true);
      setError('');
      const detachStoppedDraft = () => {
        setDraft('');
        if (sentAssets.length) useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
      };
      let detached = false;
      try {
        if (!sentAssetIds.length && BACK_TO_PLAN_RE.test(content)) {
          if (!skill && app.planDoc && stream.taskId) {
            await api.discardTask(stream.taskId);
            setDraft('');
            onDismissTask?.(stream.taskId);
            toast('已放弃未完成进度，已返回「创造计划」。');
            return;
          }
          if (stream.taskId) {
            await api.discardTask(stream.taskId);
            setDraft('');
            onDismissTask?.(stream.taskId);
            toast('已放弃未完成的生成进度；需要时可随时点「重新生成」或重新发起。');
            return;
          }
          setDraft('');
          toast('已取消，不会自动继续生成。');
          return;
        }
        detachStoppedDraft();
        detached = true;
        if (REGEN_TASK_RE.test(content)) {
          const next = !sentAssetIds.length && app.phase === 'failed' && stream.taskId && stream.task?.retryable
            ? await api.retryTask(stream.taskId)
            : await api.generate(app.id, undefined, sentAssetIds.length ? sentAssetIds : undefined, content);
          void qc.invalidateQueries({ queryKey: qk.app(app.id) });
          void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
          void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
          onTaskStarted(next);
          toast(sentAssetIds.length ? '已附带新素材重新开始生成。' : '已重新开始生成。');
          return;
        }
        const isPausedStoppedTask =
          stream.task?.status === 'PAUSED' || stream.task?.error?.code === 'PAUSED';
        if (stream.taskId && (stream.task?.resumable || (isPausedStoppedTask && stream.task?.retryable))) {
          const rm = RESUME_TASK_RE.exec(content);
          const extra = rm ? (rm[5] ?? '').trim() : content;
          const retryOpts = buildRetryTaskOptions(extra, sentAssetIds);
          const next = stream.task?.resumable
            ? await api.resumeTask(
                stream.taskId,
                extra || undefined,
                sentAssetIds.length ? sentAssetIds : undefined,
                content,
              )
            : await api.retryTask(stream.taskId, undefined, retryOpts);
          void qc.invalidateQueries({ queryKey: qk.app(app.id) });
          void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
          void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
          onTaskStarted(next);
          toast(sentAssetIds.length ? '已附带参考文件继续生成。' : extra ? '已带着你的补充继续生成。' : '好的，继续完成刚才的生成。');
          return;
        }
        const next = !sentAssetIds.length && app.phase === 'failed' && stream.taskId && stream.task?.retryable
          ? await api.retryTask(stream.taskId)
          : await api.generate(app.id, undefined, sentAssetIds.length ? sentAssetIds : undefined, content);
        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
        void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
        void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
        onTaskStarted(next);
        toast(sentAssetIds.length ? '已附带参考文件重新开始生成。' : '已重新开始生成。');
      } catch (err) {
        if (detached) {
          setDraft(rawContent);
          if (sentAssets.length) useChat.getState().setAssets(mergeUniqueAssets(useChat.getState().assets, sentAssets));
        }
        setError(errorMessage(err));
      } finally {
        setSending(false);
      }
      return;
      }
    }
    // 运行中发送：支持「直接插话纠偏」（steerTask，默认）或「加入下一轮队列」（enqueueQueued），均保留已选企业生态上下文
    if (runningTaskId && !readOnlyGuard) {
      const ctxNow = useChat.getState().elementContext;
      const hasElement = Boolean(ctxNow && ctxNow.appId === app.id);
      if (currentAssets.length > 0 || chatSkills.length > 0 || hasElement) {
        setError('任务进行中暂不支持同时携带附件、技能或选中页面元素；请等当前任务完成后直接发送，或先移除附件/元素后再发送。');
        return;
      }
      const sentEcosystems = [...ecosystems];
      const fullContent = appendEcosystemContext(content, sentEcosystems);
      const lengthErr = validateRunningSendLength(effectiveRunningMode, fullContent.length);
      if (lengthErr) {
        setError(lengthErr);
        return;
      }
      setSending(true);
      setError('');
      const selectedModel = app.model ?? 'auto';
      const billing = billingOf(modelList, selectedModel);
      const queueOpts = {
        model: selectedModel,
        ...(billing ? { billingType: billing } : {}),
        ...(sentEcosystems.length ? { ecosystems: sentEcosystems } : {}),
      };
      try {
        if (effectiveRunningMode === 'steer') {
          try {
            const res = (await api.steerTask(runningTaskId, fullContent)) as SteerTaskResponse;
            const realQueuedId = (res.queued?.id || res.queuedId || '').trim() || undefined;
            const rawStatus: SteerDeliveryStatus = res.deliveryStatus ?? 'received';
            const status: SteerDeliveryStatus =
              rawStatus === 'queued_next_round' && !realQueuedId
                ? 'not_applied'
                : rawStatus === 'applied_current_turn'
                  ? 'received'
                  : rawStatus;
            const label =
              (status === rawStatus ? res.deliveryLabel?.trim() : undefined) || steerDeliveryLabel(status);
            const detail =
              res.deliveryDetail?.trim() ||
              (status === 'received' ? '已收到，等待执行端模型回合实际消费' : undefined);
            const info: SteerDeliveryInfo = { steerId: res.steerId, status, label, detail };
            setSteerEntries((prev) =>
              recordSteerDelivery(prev, {
                steerId: res.steerId,
                messageId: res.message?.id,
                queuedId: realQueuedId,
                queued: Boolean(realQueuedId),
                text: fullContent,
                status,
                label,
                detail,
              }),
            );
            setSteerDeliveriesByText((prev) => {
              const cur = prev[fullContent];
              const keep =
                (cur?.status === 'applied_current_turn' || cur?.status === 'queued_next_round' || cur?.status === 'not_applied') &&
                (status === 'received' || status === 'pending_steer');
              return keep ? prev : { ...prev, [fullContent]: info, [content]: info };
            });
            if (status === 'queued_next_round' && realQueuedId) {
              if (res.queued) {
                const queuedItem = res.queued;
                qc.setQueryData<QueuedMessage[]>(['queued', app.id], (old) => {
                  const prev = old ?? [];
                  return prev.some((q) => q.id === queuedItem.id) ? prev : [...prev, queuedItem];
                });
              }
              void qc.invalidateQueries({ queryKey: ['queued', app.id] });
              setDraft('');
              setEcosystems([]);
              setQueueOpen(true);
              toast(formatSteerDeliveryToast(status, label));
            } else {
              if (res.message) {
                const msgItem = res.message;
                setSteerDeliveriesByMsgId((prev) => {
                  const cur = prev[msgItem.id];
                  const keep =
                    (cur?.status === 'applied_current_turn' || cur?.status === 'queued_next_round' || cur?.status === 'not_applied') &&
                    (status === 'received' || status === 'pending_steer');
                  return keep ? prev : { ...prev, [msgItem.id]: info };
                });
                qc.setQueryData<Message[]>(qk.messages(app.id), (old) => {
                  const prev = old ?? [];
                  return prev.some((m) => m.id === msgItem.id) ? prev : [...prev, msgItem];
                });
              }
              setDraft('');
              setEcosystems([]);
              toast(formatSteerDeliveryToast(status, label));
            }
          } catch (steerErr) {
            if (steerErr instanceof ApiError && steerErr.code === 'NOT_STEERABLE') {
              const item = await api.enqueueQueued(runningTaskId, fullContent, queueOpts);
              const qInfo: SteerDeliveryInfo = { status: 'queued_next_round', label: steerDeliveryLabel('queued_next_round') };
              setSteerDeliveriesByText((prev) => ({ ...prev, [fullContent]: qInfo, [content]: qInfo }));
              qc.setQueryData<QueuedMessage[]>(['queued', app.id], (old) => [...(old ?? []), item]);
              void qc.invalidateQueries({ queryKey: ['queued', app.id] });
              setDraft('');
              setEcosystems([]);
              setQueueOpen(true);
              toast(formatSteerDeliveryToast('queued_next_round'));
            } else {
              throw steerErr;
            }
          }
        } else {
          const item = await api.enqueueQueued(runningTaskId, fullContent, queueOpts);
          const qInfo: SteerDeliveryInfo = { status: 'queued_next_round', label: steerDeliveryLabel('queued_next_round') };
          setSteerDeliveriesByText((prev) => ({ ...prev, [fullContent]: qInfo, [content]: qInfo }));
          qc.setQueryData<QueuedMessage[]>(['queued', app.id], (old) => [...(old ?? []), item]);
          void qc.invalidateQueries({ queryKey: ['queued', app.id] });
          setDraft('');
          setEcosystems([]);
          setQueueOpen(true);
          toast('已加入下一轮：将在当前任务完成后自动执行。');
        }
      } catch (err) {
        setError(errorMessage(err));
      } finally {
        setSending(false);
      }
      return;
    }
    // ready 阶段若存在未放弃的暂停/停止检查点任务：说「继续」直接续跑；发全新指令前先弹内联确认，防止意外丢失暂停进度
    if (!readOnlyGuard && resumableCheckpointTask && !skipCheckpointGuard) {
      const rm = RESUME_TASK_RE.exec(content);
      if (rm) {
        const extra = (rm[5] ?? '').trim();
        const sentAssets = currentAssets;
        const sentAssetIds = sentAssets.map((a) => a.id);
        setSending(true);
        setError('');
        try {
          const retryOpts = buildRetryTaskOptions(extra, sentAssetIds);
          const next = resumableCheckpointTask.resumable
            ? await api.resumeTask(resumableCheckpointTask.id, extra || undefined, sentAssetIds.length ? sentAssetIds : undefined, content)
            : await api.retryTask(resumableCheckpointTask.id, undefined, retryOpts);
          setDraft('');
          if (sentAssets.length) {
            useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
            void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
          }
          setDiscardWarn(null);
          void qc.invalidateQueries({ queryKey: qk.app(app.id) });
          void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
          onTaskStarted(next);
          toast(sentAssetIds.length ? '已附带参考文件继续刚才的任务。' : extra ? '已带着你的补充继续刚才的任务。' : '好的，继续完成刚才暂停的任务。');
        } catch (err) {
          setError(errorMessage(err));
        } finally {
          setSending(false);
        }
        return;
      }
      // 只读询问停止/失败原因（如「刚才为什么停了？」）：直接用真实任务元数据回复，不恢复也不丢弃检查点
      if (currentAssets.length === 0 && isStopReasonQuery(content)) {
        setSending(true);
        setError('');
        try {
          const freshTask = await api.getTask(resumableCheckpointTask.id).catch(() => resumableCheckpointTask);
          const answer = formatStoppedTaskExplanation({
            task: freshTask,
            phase: app.phase,
            fallbackPhaseLabel: stream.phaseLabel,
            fallbackProgress: stream.progress,
          });
          setLocalNotes((prev) => [
            ...prev,
            { id: `local-stop-${Date.now()}`, kind: 'stop_reason', question: content, answer, createdAt: new Date().toISOString() },
          ]);
          setDraft('');
        } finally {
          setSending(false);
        }
        return;
      }
      // 其他只读利弊/风险/原因疑问句：允许只读问答而不弹出丢弃检查点警告
      if (!forceModify && isReadOnlyStoppedQuestion(content, { hasAssets: currentAssets.length > 0 })) {
        // 放行进入下方只读 ask 流程；保留 resumableCheckpointTask 检查点不动
        readOnlyGuard = true;
      } else {
        setDiscardWarn({ rawContent, forceModify });
        return;
      }
    }
    if (discardWarn) setDiscardWarn(null);
    if (app.phase === 'plan' && !readOnlyGuard) {
      const sentAssets = currentAssets;
      const sentSkills = [...useChat.getState().skills];
      const sentEcosystems = [...ecosystems];
      const planContent = appendEcosystemContext(content, sentEcosystems);
      // 上下文感知计划执行授权：「没问题 / 好的 / 可以」等简短肯定词仅在上一条助手明确询问是否执行完整计划时才直接开工
      const lastAssistantMsg = [...(messages ?? [])]
        .reverse()
        .find((m) => m.role === 'assistant' && m.status !== 'failed' && m.status !== 'cancelled' && m.content.trim())
        ?.content;
      if (
        !sentAssets.length &&
        !sentSkills.length &&
        !ecosystems.length &&
        !otherBusy &&
        shouldAuthorizePlanExecution(content, lastAssistantMsg)
      ) {
        setSending(true);
        setError('');
        try {
          const next = await triggerAutoGenerate(app.id, content);
          setDraft('');
          void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
          onTaskStarted(next);
          toast('收到，正在按计划开始为你生成应用。');
        } catch (err) {
          setError(errorMessage(err));
        } finally {
          setSending(false);
        }
        return;
      }
      const stamp = Date.now();
      setSending(true);
      setError('');
      setDraft('');
      setEcosystems([]);
      useChat.getState().setSkills([]);
      useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
      for (const s of sentSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
      setAsking({
        q: planContent,
        a: '',
        thinking: '',
        startedAt: stamp,
        status: '',
        steps: [],
        skills: sentSkills,
        assets: sentAssets.map((a) => ({ id: a.id, name: a.name, mime: a.mime })),
        createdAt: new Date(stamp).toISOString(),
        planUpdating: false,
      });
      const history = buildAskHistory(messages, app.prompt, { maxContentLen: 4000 });
      const ctrl = new AbortController();
      askAbortRef.current = ctrl;
      try {
        await api.planChat(
          app.id,
          {
            content: planContent,
            ...(history.length ? { history } : {}),
            ...(sentSkills.length ? { skillAppIds: sentSkills.map((k) => k.id) } : {}),
            ...(sentAssets.length ? { assetIds: sentAssets.map((a) => a.id) } : {}),
          },
          {
            onThinking: (t) => setAsking((r) => (r ? { ...r, thinking: r.thinking + t } : r)),
            onDelta: (t) =>
              setAsking((r) =>
                r
                  ? {
                      ...r,
                      a: r.a + t,
                      thinkSeconds:
                        !r.a && r.thinking && r.thinkSeconds === undefined
                          ? Math.max(1, Math.round((Date.now() - r.startedAt) / 1000))
                          : r.thinkSeconds,
                    }
                  : r,
              ),
            onStatus: (label) =>
              setAsking((r) => {
                if (!r) return r;
                const prevClean = r.status.replace(/^正在/, '').replace(/[…\.]+$/, '').trim();
                const steps =
                  prevClean && prevClean !== '整理回复' && !r.steps.includes(prevClean)
                    ? [...r.steps.slice(-4), prevClean]
                    : r.steps;
                return { ...r, status: label, steps };
              }),
            onResetDelta: () => setAsking((r) => (r ? { ...r, a: '' } : r)),
            onPlanUpdating: () => setAsking((r) => (r ? { ...r, planUpdating: true } : r)),
            onPlanUpdated: (nextApp) => {
              qc.setQueryData(qk.app(app.id), nextApp);
              setPlanUpdatedTick((v) => v + 1);
              toast('已同步更新「创造计划」', 'ok', { label: '查看计划', run: scrollToPlan });
            },
            onTaskStarted: (t) => {
              onTaskStarted(t);
              toast('计划已确认，正在为你生成应用。');
            },
          },
          ctrl.signal,
        );
        const freshPlanMsgs = await api.messages(app.id).catch(() => null);
        if (freshPlanMsgs) qc.setQueryData(qk.messages(app.id), freshPlanMsgs);
        else void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
        setAsking(null);
        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
        void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
      } catch (err) {
        if ((err as { name?: string })?.name === 'AbortError') {
          const freshPlanMsgs = await api.messages(app.id).catch(() => null);
          if (freshPlanMsgs) qc.setQueryData(qk.messages(app.id), freshPlanMsgs);
          else void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
        } else {
          setDraft(rawContent);
          if (sentEcosystems.length) setEcosystems(sentEcosystems);
          if (sentAssets.length) useChat.getState().setAssets(mergeUniqueAssets(useChat.getState().assets, sentAssets));
          if (sentSkills.length) useChat.getState().setSkills(sentSkills);
          setError(errorMessage(err));
        }
      } finally {
        if (askAbortRef.current === ctrl) askAbortRef.current = null;
        setAsking(null);
        setSending(false);
      }
      return;
    }
    // 工作台单入口纯模型自主调度：除明确点选预览元素或显式按钮触发的 forceModify 外，
    // 所有自然语言消息统一携带完整对话历史进入主控模型，由模型自主决定回复、查代码、改名/回退、建议新开应用，或在服务端直接拉起修改任务
    const ctxForRoute = useChat.getState().elementContext;
    const hasElement = !!ctxForRoute && ctxForRoute.appId === app.id;
    if ((!forceModify && !hasElement) || readOnlyGuard) {
      // 主控模型在服务端可能直接拉起修改任务：非只读模式下先落盘可视化草稿并处理未保存代码改动，避免互相覆盖
      if (!readOnlyGuard && beforeSend && !(await beforeSend())) {
        return;
      }
      const sentAssets = currentAssets;
      const sentSkills = [...useChat.getState().skills];
      const sentEcosystems = [...ecosystems];
      const askContent = appendEcosystemContext(content, sentEcosystems);
      const stamp = Date.now();
      setSending(true);
      setError('');
      setDraft('');
      setEcosystems([]);
      useChat.getState().setSkills([]);
      useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
      for (const s of sentSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
      setAsking({
        q: askContent,
        a: '',
        thinking: '',
        startedAt: stamp,
        status: '',
        steps: [],
        skills: sentSkills,
        assets: sentAssets.map((a) => ({ id: a.id, name: a.name, mime: a.mime })),
        createdAt: new Date(stamp).toISOString(),
        planUpdating: false,
      });
      // 带上本应用已有的对话，追问、澄清与方案确认才有完整上下文：最近 24 条交服务端合并归一化为 12 轮
      // 首条用户消息是应用最初需求（界面上已单独展示），不再重复喂给模型
      const baseHistory = buildAskHistory(messages, app.prompt, { maxContentLen: 2000, maxFileContentLen: 40000 });
      const history = readOnlyContextNote
        ? [...baseHistory, { role: 'assistant' as const, content: readOnlyContextNote }]
        : baseHistory;
      let handoffReq: { summary?: string; instruction: string } | null = null;
      let startedTask: Task | null = null;
      const ctrl = new AbortController();
      askAbortRef.current = ctrl;
      try {
        await api.ask(
          {
            content: askContent,
            appId: app.id,
            model: app.model ?? 'auto',
            ...(billingOf(modelList, app.model ?? 'auto') ? { billingType: billingOf(modelList, app.model ?? 'auto')! } : {}),
            ...(history.length ? { history } : {}),
            ...(sentSkills.length ? { skillAppIds: sentSkills.map((k) => k.id) } : {}),
            ...(sentAssets.length ? { assetIds: sentAssets.map((a) => a.id) } : {}),
          },
          (t) =>
            setAsking((r) =>
              r
                ? {
                    ...r,
                    a: r.a + t,
                    thinkSeconds:
                      !r.a && r.thinking && r.thinkSeconds === undefined
                        ? Math.max(1, Math.round((Date.now() - r.startedAt) / 1000))
                        : r.thinkSeconds,
                  }
                : r,
            ),
          ctrl.signal,
          (t) => setAsking((r) => (r ? { ...r, thinking: r.thinking + t } : r)),
          (h) => { if (!readOnlyGuard) handoffReq = h; },
          (upd) => {
            void qc.invalidateQueries({ queryKey: qk.app(app.id) });
            void qc.invalidateQueries({ queryKey: qk.versions(app.id) });
            void qc.invalidateQueries({ queryKey: ['apps'] });
            if (upd.action === 'rename' && upd.name) toast(`已将应用改名为「${upd.name}」。`);
            else if (upd.action === 'restore') toast(`已恢复到 V${upd.restoredFrom ?? ''}，预览已同步更新。`);
          },
          {
            onStatus: (label) =>
              setAsking((r) => {
                if (!r) return r;
                const prevClean = r.status.replace(/^正在/, '').replace(/[…\.]+$/, '').trim();
                const steps =
                  prevClean && prevClean !== '整理回复' && !r.steps.includes(prevClean)
                    ? [...r.steps.slice(-4), prevClean]
                    : r.steps;
                return { ...r, status: label, steps };
              }),
            onResetDelta: () => setAsking((r) => (r ? { ...r, a: '' } : r)),
            onTaskStarted: (t) => {
              if (readOnlyGuard) return;
              startedTask = t;
              onTaskStarted(t);
            },
            onTaskDiscarded: (tid) => {
              if (readOnlyGuard) return;
              onDismissTask?.(tid);
              toast('已放弃未完成的任务进度。');
            },
            onSuggestNewApp: (s) => {
              if (readOnlyGuard) return;
              setNewApp(s.prompt || content);
            },
          },
        );
        // 拉取最新消息后与 setAsking(null) 同帧批处理，彻底消除回答收尾瞬间的双气泡闪跳与滚动抖动
        const freshMsgs = await api.messages(app.id).catch(() => null);
        if (freshMsgs) qc.setQueryData(qk.messages(app.id), freshMsgs);
        else void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
        setAsking(null);
        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
        void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
      } catch (err) {
        if ((err as { name?: string })?.name === 'AbortError') {
          // 必须等服务端 /api/chat/ask/stop 完成 markCancelledIfUnlinked 再拉取消息，避免竞态读到旧的 status='ok' 导致未刷新前漏显「已停止」或串入下一轮历史
          await api.stopAsk(app.id).catch(() => undefined);
          const freshMsgs = await api.messages(app.id).catch(() => null);
          if (freshMsgs) qc.setQueryData(qk.messages(app.id), freshMsgs);
          else void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
          toast('已停止本次回答。');
        } else if (readOnlyGuard && readOnlyFallbackConfirm) {
          const fallbackAnswer = formatConfirmContextExplanation(readOnlyFallbackConfirm, content);
          setLocalNotes((prev) => [
            ...prev,
            { id: `local-cfqa-${Date.now()}`, kind: 'confirm_qa', question: content, answer: fallbackAnswer, createdAt: new Date().toISOString() },
          ]);
        } else {
          setDraft(rawContent);
          if (sentEcosystems.length) setEcosystems(sentEcosystems);
          if (sentAssets.length) useChat.getState().setAssets(mergeUniqueAssets(useChat.getState().assets, sentAssets));
          if (sentSkills.length) useChat.getState().setSkills(sentSkills);
          setError(errorMessage(err));
        }
      } finally {
        if (askAbortRef.current === ctrl) askAbortRef.current = null;
        setAsking(null);
        setSending(false);
      }
      if (!readOnlyGuard && !startedTask && handoffReq && !otherBusy) {
        const picked = handoffReq as { summary?: string; instruction: string };
        toast(picked.summary || '已确认方案，自动转入代码修改。');
        setSending(true);
        try {
          if (!beforeSend || (await beforeSend())) {
            const selectedModel = app.model ?? 'auto';
            const billing = billingOf(modelList, selectedModel);
            const res = await api.sendMessage(app.id, {
              content: picked.instruction,
              handoff: true,
              ...(picked.summary ? { summary: picked.summary } : {}),
              ...(sentAssets.length ? { assetIds: sentAssets.map((a) => a.id) } : {}),
              ...(sentSkills.length ? { skillAppIds: sentSkills.map((k) => k.id) } : {}),
              model: selectedModel,
              ...(billing ? { billingType: billing } : {}),
            });
            if (res.message) qc.setQueryData<Message[]>(qk.messages(app.id), (old) => [...(old ?? []), res.message!]);
            onTaskStarted(res.task);
          }
        } catch (err) {
          setError(errorMessage(err));
        } finally {
          setSending(false);
        }
      }
      return;
    }
    if (otherBusy) return;
    const sentAssets = currentAssets;
    const sentSkills = [...useChat.getState().skills];
    setSending(true);
    setError('');
    if (beforeSend && !(await beforeSend())) {
      setSending(false);
      return;
    }
    const n = pendingManual;
    // 代码保存后版本变了：元素上下文可能已过期，由 Workbench 清掉
    const ctxNow = useChat.getState().elementContext;
    const elementContext = ctxNow && ctxNow.appId === app.id ? ctxNow : null;
    keyRef.current ??= newIdempotencyKey();
    const sentEcosystems = [...ecosystems];
    setDraft('');
    setEcosystems([]);
    setCtx(null);
    if (elementContext) onClearElementSelection?.();
    useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
    useChat.getState().setSkills([]);
    for (const s of sentSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
    const selectedModel = app.model ?? 'auto';
    const billing = billingOf(modelList, selectedModel);
    try {
      const res = await api.sendMessage(
        app.id,
        {
          content: appendEcosystemContext(content, sentEcosystems),
          ...(elementContext ? { elementContext } : {}),
          ...(sentAssets.length ? { assetIds: sentAssets.map((a) => a.id) } : {}),
          ...(sentSkills.length ? { skillAppIds: sentSkills.map((k) => k.id) } : {}),
          model: selectedModel,
          ...(billing ? { billingType: billing } : {}),
        },
        keyRef.current,
      );
      keyRef.current = null;
      if (res.message) qc.setQueryData<Message[]>(qk.messages(app.id), (old) => [...(old ?? []), res.message!]);
      void qc.invalidateQueries({ queryKey: qk.app(app.id) });
      void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
      if (n > 0 && res.message) useChat.getState().addDraftNote([res.message.id, res.task.id], n);
      onTaskStarted(res.task);
    } catch (err) {
      // 失败时保留输入、附件与元素上下文
      keyRef.current = null;
      setDraft(rawContent);
      if (sentEcosystems.length) setEcosystems(sentEcosystems);
      if (elementContext) setCtx(elementContext);
      if (sentAssets.length) useChat.getState().setAssets(mergeUniqueAssets(useChat.getState().assets, sentAssets));
      if (sentSkills.length) useChat.getState().setSkills(sentSkills);
      setError(errorMessage(err));
    } finally {
      setSending(false);
    }
    } finally {
      sendingRef.current = false;
    }
  };

  const removeQueued = async (id: string) => {
    if (removingQueued) return;
    setRemovingQueued(id);
    try {
      await api.cancelQueued(id);
      qc.setQueryData<QueuedMessage[]>(['queued', app.id], (old) => (old ?? []).filter((item) => item.id !== id));
      void qc.invalidateQueries({ queryKey: ['queued', app.id] });
      toast('已移除待发送消息');
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setRemovingQueued(null);
    }
  };

  // 工作台里改模型 / 强度：只影响之后的修改任务
  const patchModel = async (patch: { model?: string; mode?: '快速' | '适中' | '深度' }) => {
    try {
      const next = await api.patchApp(app.id, patch);
      qc.setQueryData(qk.app(app.id), next);
      const label = patch.mode
        ? `思考深度：${patch.mode}`
        : patch.model === 'auto'
          ? 'Auto'
          : shortModelLabel(modelList.find((m) => m.id === patch.model)?.label ?? patch.model ?? '');
      toast(`已切换为 ${label}`);
    } catch (err) {
      toast(errorMessage(err), 'error');
    }
  };

  // 服务端消息里若已包含最初需求，就不再重复展示；同时把含 steer 的任务助手回复挂到任务结束处
  const list = orderMessagesWithSteers(
    (messages ?? []).filter((m, i) => !(i === 0 && m.role === 'user' && m.content.trim() === app.prompt.trim())),
  );
  const phase = app.phase;
  const task = stream.task;
  const isCancelling = stopping || stream.status === 'CANCELLING' || app.activeTask?.status === 'CANCELLING';
  const isCommitting = stream.status === 'COMMITTING' || app.activeTask?.status === 'COMMITTING';
  const lastAssistant = list.reduce((acc, m, i) => (m.role === 'assistant' ? i : m.role === 'user' ? -1 : acc), -1);
  // 成功结束的修改任务：进度收成「已处理 N 个任务 · 耗时」一行，挂在它的回复上方（回复自带回退/查看改动/复制/时间），不再在底部重复一张卡片
  const streamStatus = stream.status ?? task?.status ?? null;
  const streamSucceeded = streamStatus === 'SUCCEEDED';
  const hasTimeline = stream.timeline.length > 0 || stream.tools.length > 0;
  const placement = computeChatCardPlacement({
    phase,
    list,
    convMessageCount: convMessages.length,
    streamTaskId: stream.taskId,
    streamStatus: stream.status,
    task: task ?? null,
    hasTimeline,
  });
  const {
    mergedTaskId,
    activeTaskCardId,
    hasVisibleListMessages,
    topPhaseCard,
    bottomPlanCard,
    bottomPhaseTaskCard,
    topGenerateTimeline,
    bottomGenerateTimeline,
    showTopAssistantIntro,
    inlineWriteTaskIdx,
    showBottomWriteTask,
    hasNewerChatAfterTask,
  } = placement;
  useEffect(() => {
    if (app.phase !== 'plan' || skill) {
      setPlanOffscreen(null);
      return;
    }
    const target = planCardRef.current;
    const root = scroll.current;
    if (!target || !root || typeof IntersectionObserver === 'undefined') return;
    const io = new IntersectionObserver(
      (entries) => {
        const entry = entries[0];
        if (!entry || entry.isIntersecting) {
          setPlanOffscreen(null);
        } else {
          const rootTop = entry.rootBounds?.top ?? root.getBoundingClientRect().top;
          setPlanOffscreen(entry.boundingClientRect.top < rootTop ? 'above' : 'below');
        }
      },
      { root, threshold: 0.15 },
    );
    io.observe(target);
    return () => io.disconnect();
  }, [app.id, app.phase, skill, bottomPlanCard]);
  // 若最近一轮写任务被停止/失败（含刷新后落在消息末尾），或最后一条是纯问答而非版本交付，不把旧版本的「已完成页面与交互」强行钉在最底部误导用户
  const lastListMsg = list[list.length - 1];
  const latestWriteInterrupted =
    ((inlineWriteTaskIdx >= 0 || showBottomWriteTask) &&
      !hasNewerChatAfterTask &&
      (streamStatus === 'FAILED' || streamStatus === 'CANCELLED')) ||
    (!!lastListMsg &&
      ((lastListMsg.role === 'user' && lastListMsg.status === 'failed') ||
        (lastListMsg.role === 'system' &&
          (lastListMsg.content.startsWith('Pallas 的回复被用户取消') ||
            lastListMsg.content.startsWith('织页的回复被用户取消') ||
            lastListMsg.content.startsWith('修改失败：') ||
            lastListMsg.content.startsWith('生成失败：') ||
            lastListMsg.content.startsWith('已停止，')))));
  const lastVersionTime = currentVersion?.createdAt ? Date.parse(currentVersion.createdAt) : NaN;
  const lastMsgTime = lastListMsg?.createdAt ? Date.parse(lastListMsg.createdAt) : NaN;
  const latestMsgIsVersionResult =
    !lastListMsg ||
    (lastListMsg.role === 'system' && lastListMsg.content.startsWith('已回到 V')) ||
    (lastListMsg.role === 'assistant' &&
      (!!lastListMsg.versionId ||
        (streamSucceeded && !!stream.taskId && lastListMsg.taskId === stream.taskId) ||
        (currentVersion?.source === 'restore' &&
          !Number.isNaN(lastVersionTime) &&
          !Number.isNaN(lastMsgTime) &&
          Math.abs(lastMsgTime - lastVersionTime) < 30_000)));
  const showCompletionCard =
    phase === 'ready' && !runningTaskId && !asking && !latestWriteInterrupted && latestMsgIsVersionResult;
  const topAssistantText = hasVisibleListMessages
    ? app.source === 'import'
      ? skill
        ? '技能包已导入，可在「代码」中查看、对话迭代，或在「技能」菜单中直接挂载复用。'
        : '代码已经导入并部署，可以继续打磨。'
      : skill
        ? '收到你的想法，已为你启动技能包创作。'
        : app.planDoc
          ? '收到你的想法，我为你整理了一份实现计划。'
          : '收到你的想法，下面我们一起把想法做成看得见的作品。'
    : phase === 'planning'
      ? '收到你的想法，正在为你整理一份实现计划。'
      : phase === 'plan'
        ? skill
          ? '技能包会直接开始生成，不需要确认计划。'
          : '好想法！我为你整理了一份实现计划。确认后，我们就可以开始了。'
        : phase === 'generating'
          ? app.source === 'import'
            ? '正在按社区模板复刻并部署，完成后即可体验与修改。'
            : skill
              ? '正在编写技能包：SKILL.md、参考资料和脚本会逐个出现在下面。'
              : '正在把你的想法，变成看得见的作品。'
          : phase === 'failed'
            ? app.source === 'import'
              ? '这次模板复刻没有完成，应用已保留，可以点「重新复刻」重试。'
              : '这次没能完成生成，已保留当前进度，可以重试。'
            : phase === 'stopped'
              ? app.source === 'import'
                ? '模板复刻已停止，应用已保留，可以点「重新复刻」继续完成。'
                : '生成已停止，进度已保存，可以点「继续」接着做。'
            : app.source === 'import'
              ? skill
                ? '技能包已导入，可在「代码」中查看、对话迭代，或在「技能」菜单中直接挂载复用。'
                : '代码已经导入并部署，可以继续打磨。'
              : '你的想法，已经有了新的模样。';

  const workbenchComposerStatus = resolveComposerStatusBadge({
    surface: 'workbench',
    phase,
    runningTaskType: runningTaskId ? (activeTaskType ?? null) : null,
    runningTaskStatus: runningTaskId ? (activeTaskStatus ?? null) : null,
    hasPendingConfirm: Boolean(activePendingConfirm),
    confirmKind: activePendingConfirm?.kind ?? null,
    pendingPublishReview: Boolean(app.pendingPublishRequest && app.pendingPublishRequest.status === 'pending'),
    hasStoppedCheckpoint: Boolean(resumableCheckpointTask),
    asking: Boolean(asking),
  });

  const renderPhaseCard = () => {
    if (phase === 'planning' || phase === 'generating' || phase === 'failed' || phase === 'stopped') {
      if (stream.taskId) {
        return (
          <TaskCard
            stream={stream}
            type={phase === 'planning' ? 'plan' : undefined}
            onNewTask={onTaskStarted}
            onDismiss={onDismissTask}
            onCancelRequested={onCancelRequested}
            canReturnToPlan={!skill && !!app.planDoc}
          />
        );
      }
      if (phase === 'failed' || phase === 'stopped') {
        return <FailedNoTask app={app} onTaskStarted={onTaskStarted} />;
      }
      return <p className="task-waiting">正在读取任务进度…</p>;
    }
    if (phase === 'plan' && skill) {
      return <SkillStart app={app} onStarted={onTaskStarted} />;
    }
    if (phase === 'plan') {
      return (
        <div ref={planCardRef}>
          <PlanCard
            app={app}
            onStarted={onTaskStarted}
            updatedTick={planUpdatedTick}
            userInteracting={draft.trim().length > 0 || chatAssets.length > 0 || composer.uploading || sending || Boolean(asking)}
            suppressAutoExecute={
              suppressPlanAuto ||
              stream.status === 'CANCELLED' ||
              stream.task?.status === 'CANCELLED' ||
              stream.task?.type === 'generate' ||
              list.some((m) => m.role === 'user' || m.role === 'assistant')
            }
          />
        </div>
      );
    }
    return null;
  };

  return (
    <section className="chat-panel">
      <div
        className="chat-scroll"
        ref={scroll}
        style={floatH ? { paddingBottom: floatH + 20 } : undefined}
        onScroll={() => {
          const box = scroll.current;
          if (!box) return;
          stickToBottom.current = box.scrollHeight - box.scrollTop - box.clientHeight < 80;
        }}
      >
        <div className="chat-day">
          {shortDay(app.createdAt)} · {fmtTime(app.createdAt)}
        </div>
        {convMessages.length ? (
          convMessages.map((m) =>
            m.role === 'user' ? (
              <UserBubble
                key={m.id}
                content={m.content}
                createdAt={m.createdAt}
                canEdit={false}
                skills={resolveSkillBadges(m.skillAppIds, skillNames, { loading: mySkills.isLoading })}
                assets={m.assets ?? []}
              />
            ) : (
              <div className="assistant-message msg-row" key={m.id}>
                <span className="assistant-avatar">
                  <img src="/brand.svg" alt="" />
                </span>
                <div className="assistant-content">
                  <b className="assistant-head">
                    Pallas <small>{fmtTime(m.createdAt)}</small>
                  </b>
                  {m.thinking ? <ThinkingBlock text={m.thinking} live={false} /> : null}
                  {(() => {
                    const qConv = splitQuestions(splitNext(m.content).body);
                    return (
                      <>
                        {qConv.body ? <Markdown text={qConv.body} /> : null}
                        {qConv.questions.length ? (
                          <QuestionCard questions={qConv.questions} answered onSubmit={() => undefined} />
                        ) : null}
                      </>
                    );
                  })()}
                  <div className="msg-actions assistant-actions">
                    <button type="button" aria-label="复制消息" title="复制" onClick={() => void copyMessage(plainQuestionsText(splitNext(m.content).body))}>
                      <Icon name="copy" />
                      复制
                    </button>
                    <time dateTime={m.createdAt}>{msgTime(m.createdAt)}</time>
                  </div>
                </div>
              </div>
            ),
          )
        ) : (
        <UserBubble
          content={app.prompt || (app.source === 'import' ? (skill ? `导入「${app.name}」技能包。` : `导入「${app.name}」代码并部署。`) : '')}
          createdAt={app.createdAt}
          canEdit={phase === 'ready'}
          files={
            app.assets?.length ? (
              <p className="message-files">
                {app.assets.map((f) => (
                  <span key={f.id}>
                    <Icon name="file" />
                    {f.name}
                  </span>
                ))}
              </p>
            ) : null
          }
        />
        )}
        {showTopAssistantIntro ? (
        <div className="assistant-message">
          <span className="assistant-avatar">
            <img src="/brand.svg" alt="" />
          </span>
          <div className="assistant-content">
            {convMessages.length ? null : (
              <b>
                Pallas <small>与你一起创造</small>
              </b>
            )}
            {convMessages.length ? null : <p>{topAssistantText}</p>}
            {topPhaseCard ? renderPhaseCard() : null}
            {topGenerateTimeline ? <Timeline stream={stream} finished summaryOnly steerDeliveries={steerDeliveriesByText} steerEntries={steerEntries} /> : null}
          </div>
        </div>
        ) : null}
        {list.map((m, idx) => {
          const version = m.versionId
            ? (versions.find((v) => v.id === m.versionId) ?? (currentVersion?.id === m.versionId ? currentVersion : undefined))
            : undefined;
          const versionNumber = version?.number ?? (m.versionId && app.currentVersion?.id === m.versionId ? app.currentVersion?.number : undefined);
          const taskForMsg = m.taskId ? taskById.get(m.taskId) : undefined;
          const msgModelBadge = m.role === 'assistant' ? formatModelBadge(taskForMsg?.model, taskForMsg?.modelBilling, modelList) : null;
          // 当前展示该任务的停止/失败卡片时，隐藏同 taskId 的重复系统取消/失败条，避免双卡片重叠
          const hideDupSystem = isDupSystemMessage(m, activeTaskCardId);
          return (
            <Fragment key={m.id}>
              {hideDupSystem ? null : (
                <MessageItem
                  m={m}
                  canEdit={phase === 'ready' || phase === 'plan'}
                  draftNote={draftNotes[m.id]}
                  steerDelivery={
                    m.steer
                      ? (() => {
                          const resolved = resolveSteerDelivery(steerEntries, { messageId: m.id, text: m.content });
                          if (resolved) {
                            return {
                              steerId: resolved.steerId,
                              status: resolved.status,
                              label: resolved.label,
                              detail: resolved.detail,
                            };
                          }
                          return steerDeliveriesByMsgId[m.id] ?? steerDeliveriesByText[m.content];
                        })()
                      : undefined
                  }
                  skillNames={skillNames}
                  skillsLoading={mySkills.isLoading}
                  version={version}
                  versionNumber={versionNumber}
                  modelBadge={msgModelBadge}
                  currentVersionId={currentVersion?.id ?? app.currentVersion?.id ?? null}
                  busy={!!runningTaskId || !!otherBusy}
                  cloudEnabled={phase === 'ready' ? cloudEnabled : null}
                  onEnableCloud={phase === 'ready' ? onEnableCloud : undefined}
                  onRestoreVersion={onRestoreVersion}
                  onRestoreEcosystems={setEcosystems}
                  steps={mergedTaskId && m.role === 'assistant' && m.taskId === mergedTaskId && hasTimeline ? <Timeline stream={stream} finished summaryOnly steerDeliveries={steerDeliveriesByText} steerEntries={steerEntries} /> : null}
                  answeredQuestions={list.slice(idx + 1).some((x) => x.role === 'user')}
                  onAnswerQuestions={!asking && !runningTaskId && (phase === 'ready' || phase === 'plan') ? (s) => void send(s) : undefined}
                  next={idx === lastAssistant && !asking && !runningTaskId && (phase === 'ready' || phase === 'plan') ? (s) => void send(s) : undefined}
                />
              )}
              {idx === inlineWriteTaskIdx ? (
                <div className="assistant-message">
                  <span className="assistant-avatar">
                    <img src="/brand.svg" alt="" />
                  </span>
                  <div className="assistant-content">
                    <TaskCard
                      stream={stream}
                      onNewTask={onTaskStarted}
                      onDismiss={onDismissTask}
                      onCancelRequested={onCancelRequested}
                      compact
                      savedDraftFirst={stream.taskId ? draftNotes[stream.taskId] : undefined}
                    />
                  </div>
                </div>
              ) : null}
            </Fragment>
          );
        })}
        {bottomPlanCard ? (
          <div className="assistant-message">
            <span className="assistant-avatar">
              <img src="/brand.svg" alt="" />
            </span>
            <div className="assistant-content">
              {renderPhaseCard()}
            </div>
          </div>
        ) : null}
        {asking ? (() => {
          const lastM = list[list.length - 1];
          const prevM = list[list.length - 2];
          const userAlreadyInList =
            (lastM?.role === 'user' && lastM.content.trim() === asking.q.trim()) ||
            (lastM?.role === 'assistant' && prevM?.role === 'user' && prevM.content.trim() === asking.q.trim());
          const replyAlreadyInList =
            lastM?.role === 'assistant' &&
            prevM?.role === 'user' &&
            prevM.content.trim() === asking.q.trim() &&
            new Date(lastM.createdAt).getTime() >= asking.startedAt - 2000;
          return (
            <>
              {!userAlreadyInList ? (
                <UserBubble
                  content={asking.q}
                  createdAt={asking.createdAt}
                  canEdit={false}
                  skills={asking.skills}
                  assets={asking.assets}
                />
              ) : null}
              {!replyAlreadyInList ? (
                <div className="assistant-message msg-row" aria-live="polite">
                  <span className="assistant-avatar">
                    <img src="/brand.svg" alt="" />
                  </span>
                  <div className="assistant-content">
                    <b className="assistant-head">
                      Pallas
                    </b>
                    {asking.thinking || asking.steps.length ? (
                      <ThinkingBlock
                        text={asking.thinking}
                        live={!asking.a && !asking.planUpdating}
                        seconds={asking.thinkSeconds}
                        status={asking.status}
                        steps={asking.steps}
                      />
                    ) : null}
                    {!asking.a && !asking.thinking && !asking.planUpdating ? (
                      <p className="asking-thinking" role="status">
                        <span className="thinking-dots" aria-hidden="true"><i /><i /><i /></span>
                        <span>{asking.status || '正在思考…'}</span>
                      </p>
                    ) : null}
                    {asking.a ? (() => {
                      const qLive = splitQuestions(splitNext(asking.a).body);
                      return (
                        <>
                          {qLive.body ? <Markdown className="asking-a" text={qLive.body} /> : null}
                          {qLive.questions.length ? (
                            <QuestionCard questions={qLive.questions} disabled onSubmit={() => undefined} />
                          ) : null}
                          {qLive.pending ? (
                            <p className="question-card-pending" role="status">
                              <Icon name="refresh" className="spinning" />
                              正在整理确认选项…
                            </p>
                          ) : null}
                        </>
                      );
                    })() : null}
                    {asking.planUpdating ? (
                      <p className="plan-updating-pill" role="status">
                        <Icon name="refresh" className="spinning" />
                        正在根据你的意见修订「创造计划」…
                      </p>
                    ) : null}
                  </div>
                </div>
              ) : null}
            </>
          );
        })() : null}
        {bottomPhaseTaskCard ? (
          <div className="assistant-message">
            <span className="assistant-avatar">
              <img src="/brand.svg" alt="" />
            </span>
            <div className="assistant-content">
              {renderPhaseCard()}
            </div>
          </div>
        ) : null}
        {bottomGenerateTimeline ? (
          <div className="assistant-message">
            <span className="assistant-avatar">
              <img src="/brand.svg" alt="" />
            </span>
            <div className="assistant-content">
              <Timeline stream={stream} finished summaryOnly steerDeliveries={steerDeliveriesByText} steerEntries={steerEntries} />
            </div>
          </div>
        ) : null}
        {showBottomWriteTask ? (
          <div className="assistant-message">
            <span className="assistant-avatar">
              <img src="/brand.svg" alt="" />
            </span>
            <div className="assistant-content">
              <TaskCard
                stream={stream}
                onNewTask={onTaskStarted}
                onDismiss={onDismissTask}
                onCancelRequested={onCancelRequested}
                compact
                savedDraftFirst={stream.taskId ? draftNotes[stream.taskId] : undefined}
              />
            </div>
          </div>
        ) : null}
        {showCompletionCard ? (
          <div className="assistant-message">
            <span className="assistant-avatar">
              <img src="/brand.svg" alt="" />
            </span>
            <div className="assistant-content">
              <CompletionCard
                app={app}
                version={currentVersion}
                checks={stream.checks}
                onPublish={onPublish}
                onFocusPreview={onFocusPreview}
                onEnableCloud={onEnableCloud}
                cloudEnabled={cloudEnabled}
                previewVisible={previewVisible}
                skill={skill}
              />
            </div>
          </div>
        ) : null}
        {localNotes.map((note) => (
          <Fragment key={note.id}>
            <UserBubble content={note.question} createdAt={note.createdAt} canEdit={false} />
            <div className="assistant-message msg-row" role="status" aria-live="polite">
              <span className="assistant-avatar">
                <img src="/brand.svg" alt="" />
              </span>
              <div className="assistant-content">
                <b className="assistant-head">
                  Pallas{' '}
                  <small
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      fontSize: 11,
                      fontWeight: 500,
                      padding: '1px 7px',
                      borderRadius: 999,
                      background: '#f1f5f9',
                      color: '#475569',
                      marginLeft: 6,
                    }}
                  >
                    {note.kind === 'progress'
                      ? '只读进度查询'
                      : note.kind === 'confirm_qa'
                        ? '只读解答 · 等待确认'
                        : '只读原因说明'}
                  </small>
                </b>
                <Markdown className="markdown-lite" text={note.answer} />
              </div>
            </div>
          </Fragment>
        ))}
      </div>
      <div className={`chat-composer${composer.dragOver ? ' is-drag-over' : ''}${focusPulse ? ' is-focus-pulse' : ''}`} {...composer.dropHandlers}>
        <ComposerDropOverlay visible={composer.dragOver} />
        {/* 确认卡、待办、待发送消息悬浮在输入框上方，不把输入框撑高 */}
        <div className="composer-float" ref={floatRef}>
        {runningTaskId && stream.taskId === runningTaskId && stream.confirm?.state === 'pending' ? (
          <ConfirmCard taskId={runningTaskId} appId={app.id} confirm={stream.confirm} receivedAt={stream.confirmReceivedAt} />
        ) : newApp ? (
          <ConfirmView
            title="要新开一个应用吗？"
            reason={`这段对话只对应「${app.name}」，这句话看起来是另一个应用，放进来会和当前应用混在一起。`}
            busy={newAppBusy ? 'accept' : null}
            acceptLabel="新开一个应用"
            declineLabel="就在当前应用里做"
            onAnswer={(accept) => void answerNewApp(accept)}
          />
        ) : cloudAsk && cloudEnabled === false ? (
          <ConfirmView
            title="是否要开通共享云数据库？"
            reason="确认后立即开通独立表空间，AI 会按这个应用现在的功能设计数据表，并把数据改成云端保存。"
            items={CLOUD_CONFIRM_ITEMS}
            acceptLabel="确认开通"
            declineLabel="暂不开通"
            busy={cloudBusy ? 'accept' : null}
            onAnswer={(accept) => void answerCloud(accept)}
          />
        ) : null}
        <TodoPanel
          todos={stream.todos}
          running={!!runningTaskId || (!!stream.taskId && !!stream.status && !isTerminal(stream.status))}
          phaseLabel={stream.phaseLabel}
        />
        {queued.length > 0 ? (
          <section className={`queued-card${queueOpen ? ' open' : ''}${!runningTaskId ? ' is-idle' : ''}`} aria-label="待发送消息">
            <button type="button" className="queued-head" aria-expanded={queueOpen} onClick={() => setQueueOpen((open) => !open)}>
              <Icon name="history" />
              <span>{runningTaskId ? `待发送消息 ${queued.length}` : `待发送队列 ${queued.length}`}</span>
              <small>
                {runningTaskId
                  ? '当前任务完成后自动执行'
                  : '上轮未完成，暂未自动触发；下次任务成功后会自动执行，可点击撤回'}
              </small>
              <Icon name="down" className="queued-caret" />
            </button>
            {queueOpen ? (
              <ul className="queued-list">
                {queued.map((item) => (
                  <li key={item.id} className="queued-item">
                    {item.enableCloud ? (
                      <span className="queued-tag" title="轮到这条消息时先启用云服务；撤回就不启用">
                        <Icon name="cloud" />
                        启用云服务
                      </span>
                    ) : null}
                    <span className="queued-summary" title={item.content}>{item.content}</span>
                    <button
                      type="button"
                      className="queued-remove"
                      aria-label="撤回待发送消息"
                      title="撤回"
                      disabled={removingQueued !== null}
                      onClick={() => void removeQueued(item.id)}
                    >
                      <Icon name={removingQueued === item.id ? 'refresh' : 'close'} className={removingQueued === item.id ? 'spinning' : ''} />
                      {!runningTaskId ? <span>撤回</span> : null}
                    </button>
                  </li>
                ))}
              </ul>
            ) : null}
          </section>
        ) : null}
        </div>
        {workbenchComposerStatus ? (() => {
          const pal = workbenchStatusPalette(workbenchComposerStatus.tone);
          return (
            <div
              role="status"
              aria-live="polite"
              title={workbenchComposerStatus.detail}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: 8,
                padding: '6px 10px 4px',
                fontSize: 12,
                color: '#475569',
                flexWrap: 'wrap',
              }}
            >
              <span
                data-testid="composer-system-status"
                data-status-tone={workbenchComposerStatus.tone}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 5,
                  fontSize: 11,
                  fontWeight: 600,
                  padding: '2px 8px',
                  borderRadius: 999,
                  background: pal.background,
                  color: pal.color,
                  border: pal.border,
                  whiteSpace: 'nowrap',
                }}
              >
                <span
                  aria-hidden="true"
                  style={{ width: 6, height: 6, borderRadius: '50%', background: pal.dot, flexShrink: 0 }}
                />
                {workbenchComposerStatus.label}
              </span>
              {workbenchComposerStatus.detail ? (
                <span style={{ fontSize: 12, color: '#64748b' }}>{workbenchComposerStatus.detail}</span>
              ) : null}
            </div>
          );
        })() : null}
        {phase === 'ready' || (phase === 'generating' && !!runningTaskId) ? (
          <>
            {elementContext ? (
              <div className="element-context-chip">
                <Icon name="edit" />
                <span title={elementContext.loc}>
                  {elementContext.tag}
                  {typeof elementContext.instanceIndex === 'number' ? ` #${elementContext.instanceIndex + 1}` : ''}
                  {' · '}
                  {elementContext.text?.slice(0, 30) || '选中元素'}
                </span>
                <button
                  aria-label="取消元素上下文"
                  onClick={() => {
                    setCtx(null);
                    onClearElementSelection?.();
                  }}
                >
                  <Icon name="close" />
                </button>
              </div>
            ) : null}
            {discardWarn && resumableCheckpointTask ? (
              <div className="checkpoint-discard-warn" role="alertdialog" aria-label="确认放弃已暂停进度">
                <div className="checkpoint-discard-copy">
                  <Icon name="alert" />
                  <span>当前有已暂停的任务进度；发送新指令将放弃暂停进度（当前已保存版本不受影响）。</span>
                </div>
                <div className="checkpoint-discard-actions">
                  <button
                    type="button"
                    className="task-pill accent"
                    disabled={sending}
                    onClick={async () => {
                      const targetTask = resumableCheckpointTask;
                      const extraNote = discardWarn.rawContent.trim();
                      const sentAssets = [...useChat.getState().assets];
                      const sentAssetIds = sentAssets.map((a) => a.id);
                      setDiscardWarn(null);
                      setSending(true);
                      try {
                        const retryOpts = buildRetryTaskOptions(extraNote, sentAssetIds);
                        const next = targetTask.resumable
                          ? await api.resumeTask(
                              targetTask.id,
                              extraNote || undefined,
                              sentAssetIds.length ? sentAssetIds : undefined,
                              extraNote || undefined,
                            )
                          : await api.retryTask(targetTask.id, undefined, retryOpts);
                        setDraft('');
                        if (sentAssets.length) {
                          useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
                          void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
                        }
                        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
                        void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
                        onTaskStarted(next);
                        toast(sentAssetIds.length ? '已附带参考文件继续暂停的任务。' : extraNote ? '已带着你的补充继续暂停的任务。' : '好的，继续完成刚才暂停的任务。');
                      } catch (err) {
                        setError(errorMessage(err));
                      } finally {
                        setSending(false);
                      }
                    }}
                  >
                    继续暂停的任务
                  </button>
                  <button
                    type="button"
                    className="task-pill"
                    disabled={sending}
                    onClick={async () => {
                      const pending = discardWarn;
                      const targetId = resumableCheckpointTask.id;
                      setDiscardWarn(null);
                      try {
                        await api.discardTask(targetId);
                        onDismissTask?.(targetId);
                      } catch {
                        /* 后端已处理或已过期时照常继续发送 */
                      }
                      void send(pending.rawContent, pending.forceModify, true);
                    }}
                  >
                    放弃进度并发送
                  </button>
                  <button type="button" className="task-pill ghost" onClick={() => setDiscardWarn(null)}>
                    取消
                  </button>
                </div>
              </div>
            ) : resumableCheckpointTask ? (
              <p className="checkpoint-inline-notice" role="status">
                当前有已暂停的任务进度：输入「继续」可接着做，发送全新指令时会先向你确认。
              </p>
            ) : null}
            {runningTaskId && !activePendingConfirm ? (
              <div className="running-send-mode-bar" role="radiogroup" aria-label="任务运行中发送方式">
                <button
                  type="button"
                  role="radio"
                  aria-checked={effectiveRunningMode === 'steer'}
                  disabled={!canSteerNow}
                  className={effectiveRunningMode === 'steer' ? 'active' : ''}
                  title={canSteerNow ? 'AI 在当前轮次立即吸收你的纠偏意见' : '仅在 AI 编写阶段支持直接插话，当前阶段将加入下一轮队列'}
                  onClick={() => {
                    setRunningSendMode('steer');
                    if (error) setError('');
                  }}
                >
                  直接插话纠偏
                </button>
                <button
                  type="button"
                  role="radio"
                  aria-checked={effectiveRunningMode === 'queue'}
                  className={effectiveRunningMode === 'queue' ? 'active' : ''}
                  title="当前任务完成后自动按顺序执行"
                  onClick={() => {
                    setRunningSendMode('queue');
                    if (error) setError('');
                  }}
                >
                  加入下一轮队列
                </button>
              </div>
            ) : null}
            {chatAssets.length || composer.pending.length || chatSkills.length || ecosystems.length || boundSources.length || appAssistant?.enabled ? (
              <div className="attachments chat-attachments">
                <ComposerCapabilityTray
                  persistentAppLevel
                  assistant={
                    appAssistant?.enabled
                      ? {
                          name: appAssistant.name,
                          onConfigure: () => setAssistantModalOpen(true),
                          onRemove: () => void toggleAppAssistant(false),
                        }
                      : null
                  }
                  sources={boundSources}
                  onRemoveSource={(id) => void changeSource('unbind', id, boundSources.find((s) => s.id === id)?.name ?? '')}
                  onClearSources={() => void clearAllBoundSources()}
                  ecosystems={ecosystems}
                  onRemoveEcosystem={(id) => setEcosystems((prev) => prev.filter((x) => x.id !== id))}
                  onClearEcosystems={() => setEcosystems([])}
                  skills={chatSkills}
                  onRemoveSkill={(id) => saveSkills(useChat.getState().skills.filter((x) => x.id !== id))}
                  onClearSkills={() => saveSkills([])}
                  maxCollapsed={2}
                />
                <ComposerAttachmentList
                  assets={chatAssets}
                  pending={composer.pending}
                  onRemove={(assetId) => useChat.getState().setAssets(chatAssets.filter((x) => x.id !== assetId))}
                />
              </div>
            ) : null}
            <PasteNoticeBanner notice={composer.pasteNotice} onDismiss={composer.dismissPasteNotice} />
            <textarea
              ref={input}
              id="iteration-prompt"
              rows={2}
              maxLength={MAX_PROMPT_CHARS}
              placeholder={
                runningTaskId && activePendingConfirm?.kind === 'continue'
                  ? '说「继续」接着做（可顺便补充要求），或说「先到这里」暂停…'
                  : runningTaskId && activePendingConfirm?.kind === 'choice'
                    ? '可以直接回复你的方案选择或自定义要求…'
                    : runningTaskId && activePendingConfirm?.kind === 'storage'
                      ? '点击上方确认卡，或回复「确认开通 / 暂不开通」…'
                      : runningTaskId && activePendingConfirm?.kind === 'cloud'
                        ? '点击上方确认卡，或回复「确认启用 / 暂不启用」…'
                        : runningTaskId && effectiveRunningMode === 'steer'
                          ? '直接插话纠偏，AI 会在当前轮次立即参考…'
                          : runningTaskId
                            ? '补充要求，当前任务完成后自动执行…'
                            : '告诉 Pallas 你还想调整什么，支持粘贴 Word/图片或 @ 使用技能'
              }
              aria-label="修改需求"
              value={draft}
              onChange={(e) => {
                setDraft(e.target.value);
                if (error) setError('');
                if (chatHint) useChat.getState().setHint('');
                const m = mentionAt(e.target.value, e.target.selectionStart ?? e.target.value.length);
                if (m) setPicker({ via: 'mention', ...m });
                else if (picker?.via === 'mention') setPicker(null);
              }}
              onPaste={composer.handlePaste}
              onKeyDown={(e) => {
                // 与创造页、会话页一致：回车发送，Shift+Enter 换行；输入法组合中、@ 技能弹层打开时不触发
                if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing && !picker) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            {error ? (
              <p className="composer-error" role="alert">
                {error}
              </p>
            ) : null}
            {chatHint ? (
              <p className="ze-busy-hint" role="status">
                {chatHint}
              </p>
            ) : null}
            {pendingManual > 0 && !runningTaskId ? <p className="draft-note">发送时会先保存你的 {pendingManual} 处手动修改</p> : null}
            {otherBusy ? (
              <p className="ze-busy-hint" role="status">
                「{otherBusy.name}」正在进行修改，完成后再发送
                <button type="button" className="limit-link" onClick={() => navigate('/apps/' + otherBusy.id)}>
                  去查看
                </button>
              </p>
            ) : null}
            <div className="composer-bottom workbench-composer-bottom">
              <div className="composer-tools">
                <AddMenuButton
                  variant="workbench"
                  buttonClassName="icon-button"
                  placement="top"
                  attachedCount={chatAssets.length + composer.pending.length}
                  maxAttachments={MAX_ATTACHMENTS}
                  onUploadFiles={composer.uploadBatch}
                />
                <ModelModeButton
                  models={meta?.models ?? []}
                  modes={meta?.modes ?? []}
                  model={app.model ?? 'auto'}
                  mode={app.mode}
                  className="model-button model-button-inline"
                  onModel={(m) => void patchModel({ model: m })}
                  onMode={(m) => void patchModel({ mode: m })}
                />
                <button
                  ref={skillBtn}
                  type="button"
                  className="skill-button"
                  aria-label="选择技能"
                  title="技能"
                  data-tip="技能"
                  aria-expanded={picker !== null}
                  onClick={() => setPicker(picker ? null : { via: 'button' })}
                >
                  <Icon name="book" />
                  <span className="chip-label">技能</span>
                </button>
                {!skill ? (
                  <button
                    ref={ecoBtn}
                    type="button"
                    className={`skill-button eco-chip${ecoBadgeCount ? ' on' : ''}`}
                    aria-label="选择企业生态能力"
                    aria-expanded={ecoOpen}
                    title="一键开启应用 AI 助手，或勾选飞书机器人、多维表格、企业知识 MCP 与 AGW 接口"
                    data-tip={ecoBadgeCount ? `生态 · 已启用 ${ecoBadgeCount} 项` : '生态能力'}
                    onClick={() => setEcoOpen((v) => !v)}
                  >
                    <Icon name="globe" />
                    <span className="chip-label">{ecoBadgeCount ? `生态 · ${ecoBadgeCount}` : '生态'}</span>
                    {ecoBadgeCount ? <span className="chip-badge">{ecoBadgeCount}</span> : null}
                  </button>
                ) : null}
                <EcosystemPickerModal
                  open={ecoOpen}
                  anchor={ecoBtn}
                  onClose={() => setEcoOpen(false)}
                  persistentAppLevel
                  selected={ecosystems}
                  onToggle={toggleEco}
                  onClearEcosystems={() => setEcosystems([])}
                  pickedSourceIds={boundSources.map((s) => s.id)}
                  onPickSource={skill ? undefined : (s) => void changeSource('bind', s.id, s.name)}
                  onRemoveSource={skill ? undefined : (sid) => {
                    const found = boundSources.find((x) => x.id === sid);
                    void changeSource('unbind', sid, found?.name ?? sid);
                  }}
                  onClearSources={skill ? undefined : () => void clearAllBoundSources()}
                  assistantEnabled={Boolean(appAssistant?.enabled)}
                  assistantPresetId={appAssistant?.presetId}
                  onToggleAssistant={canHaveAssistant ? (on, preset) => void toggleAppAssistant(on, preset) : undefined}
                  onConfigureAssistant={canHaveAssistant ? () => setAssistantModalOpen(true) : undefined}
                />
                <SkillPicker
                  open={picker !== null}
                  anchor={picker?.via === 'mention' ? input : skillBtn}
                  picked={chatSkills}
                  mentionQuery={picker?.via === 'mention' ? picker.query : null}
                  onClose={() => setPicker(null)}
                  onPick={(sk) => {
                    const chat = useChat.getState();
                    if (picker?.via === 'mention') {
                      const end = picker.start + 1 + picker.query.length;
                      chat.setDraft(chat.draft.slice(0, picker.start) + chat.draft.slice(end));
                      const at = picker.start;
                      setTimeout(() => {
                        input.current?.focus();
                        input.current?.setSelectionRange(at, at);
                      }, 0);
                    }
                    saveSkills([...chat.skills, sk]);
                    setPicker(null);
                  }}
                />
                {skill || app.projectKind === 'service' ? null : (
                  <button
                    type="button"
                    className={`skill-button cloud-chip${cloudEnabled || storageEnabled ? ' on' : cloudQueued ? ' queued' : ''}`}
                    aria-label={cloudEnabled ? '查看云服务' : cloudQueued ? '云服务排队启用中' : storageEnabled ? '查看文件存储与云服务' : '共享云服务'}
                    title={
                      cloudEnabled
                        ? '这个应用已启用云服务，点击查看数据表与文件存储'
                        : cloudQueued
                          ? '当前任务完成后启用；在「待发送消息」里撤回就不会启用'
                          : storageEnabled
                            ? '已开通独立文件存储，点击管理文件或按需开通云数据库'
                            : '让 AI 设计表结构并启用云服务（会先请你确认）'
                    }
                    data-tip={cloudEnabled ? '云服务已启用' : cloudQueued ? '云服务排队中' : storageEnabled ? '文件存储已开' : '共享云服务'}
                    onClick={() => (cloudEnabled || storageEnabled ? onOpenCloud?.() : cloudQueued ? setQueueOpen(true) : onEnableCloud?.())}
                  >
                    <Icon name={!cloudEnabled && storageEnabled ? 'folder' : 'cloud'} />
                    <span className="chip-label">
                      {cloudEnabled ? '云服务已启用' : cloudQueued ? '云服务排队中' : storageEnabled ? '文件存储已开' : '共享云服务'}
                    </span>
                  </button>
                )}
              </div>
              <div className="composer-actions">
                {runningTaskId && !activePendingConfirm && effectiveRunningMode === 'steer' && draft.length > 1600 ? (
                  <span className={`composer-char-count${draft.length > MAX_STEER_CHARS ? ' is-near' : ''}`}>
                    {draft.length.toLocaleString()} / {MAX_STEER_CHARS.toLocaleString()}
                  </span>
                ) : draft.length > 2000 ? (
                  <span className={`composer-char-count${draft.length > MAX_PROMPT_CHARS - 800 ? ' is-near' : ''}`}>
                    {draft.length.toLocaleString()} / {MAX_PROMPT_CHARS.toLocaleString()}
                  </span>
                ) : null}
                {runningTaskId && draft.trim() ? (
                  <button
                    className="send-button"
                    aria-label={
                      activePendingConfirm
                        ? '回复确认'
                        : effectiveRunningMode === 'steer'
                          ? '直接插话纠偏'
                          : '加入待发送队列'
                    }
                    title={
                      activePendingConfirm
                        ? '回复当前确认请求'
                        : effectiveRunningMode === 'steer'
                          ? '直接插话纠偏（当前轮次立即参考）'
                          : '当前任务完成后自动执行'
                    }
                    disabled={sending || composer.uploading}
                    onClick={() => void send()}
                  >
                    <Icon name={sending ? 'refresh' : 'send'} className={sending ? 'spinning' : ''} />
                  </button>
                ) : null}
                {runningTaskId && isCommitting ? (
                  <button
                    className="send-button stop-button"
                    aria-label="任务正在最终保存，无法中止"
                    title="任务正在最终保存或部署，无法中止，完成后会自动进入预览"
                    disabled
                  >
                    <Icon name="refresh" className="spinning" />
                  </button>
                ) : runningTaskId ? (
                  <button
                    className="send-button stop-button"
                    aria-label={isCancelling ? '正在停止任务' : '停止当前任务'}
                    title={isCancelling ? '正在停止当前任务…' : '停止当前任务（输入的内容会保留）'}
                    disabled={isCancelling}
                    onClick={async () => {
                      setStopping(true);
                      onCancelRequested?.(runningTaskId, 'CANCELLING');
                      try {
                        const updated = await api.cancelTask(runningTaskId);
                        onCancelRequested?.(runningTaskId, updated.status);
                        if (updated.status === 'COMMITTING') {
                          toast('任务已进入最终保存阶段，即将完成。');
                        }
                      } catch (err) {
                        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
                        toast(errorMessage(err), 'error');
                      } finally {
                        setStopping(false);
                      }
                    }}
                  >
                    {isCancelling ? <Icon name="refresh" className="spinning" /> : <i className="stop-glyph" aria-hidden="true" />}
                  </button>
                ) : asking ? (
                  <button
                    type="button"
                    className="send-button stop-button"
                    aria-label="停止回复"
                    title="停止当前回答"
                    onClick={() => {
                      const stopPromise = api.stopAsk(app.id).catch(() => undefined);
                      askAbortRef.current?.abort();
                      void stopPromise.then(() => qc.invalidateQueries({ queryKey: qk.messages(app.id) }));
                    }}
                  >
                    <i className="stop-glyph" aria-hidden="true" />
                  </button>
                ) : otherBusy ? (
                  <button className="send-button" aria-label="提交修改需求" disabled title={`「${otherBusy.name}」正在进行修改，完成后再发送`}>
                    <Icon name="send" />
                  </button>
                ) : (
                  <button
                    className="send-button"
                    aria-label="提交修改需求"
                    title={composer.uploading ? '点击后将在附件上传完成时自动发送' : '提交修改需求'}
                    disabled={(!draft.trim() && !chatAssets.length && !composer.pending.length) || sending}
                    onClick={() => void send()}
                  >
                    <Icon name={sending || composer.uploading ? 'refresh' : 'send'} className={sending || composer.uploading ? 'spinning' : ''} />
                  </button>
                )}
              </div>
            </div>
          </>
        ) : phase === 'plan' ? (
          <>
            {chatAssets.length || composer.pending.length || chatSkills.length || ecosystems.length || boundSources.length || appAssistant?.enabled ? (
              <div className="attachments chat-attachments">
                <ComposerCapabilityTray
                  persistentAppLevel
                  skills={chatSkills}
                  onRemoveSkill={(skillId) => useChat.getState().setSkills(chatSkills.filter((k) => k.id !== skillId))}
                  onClearSkills={() => useChat.getState().setSkills([])}
                  assistant={
                    appAssistant?.enabled
                      ? {
                          name: appAssistant.name,
                          onConfigure: () => setAssistantModalOpen(true),
                          onRemove: () => void toggleAppAssistant(false),
                        }
                      : null
                  }
                  sources={boundSources}
                  onRemoveSource={(id) => void changeSource('unbind', id, boundSources.find((s) => s.id === id)?.name ?? '')}
                  onClearSources={() => void clearAllBoundSources()}
                  ecosystems={ecosystems}
                  onRemoveEcosystem={(id) => setEcosystems((prev) => prev.filter((x) => x.id !== id))}
                  onClearEcosystems={() => setEcosystems([])}
                  maxCollapsed={2}
                />
                <ComposerAttachmentList
                  assets={chatAssets}
                  pending={composer.pending}
                  onRemove={(assetId) => useChat.getState().setAssets(chatAssets.filter((x) => x.id !== assetId))}
                />
              </div>
            ) : null}
            <PasteNoticeBanner notice={composer.pasteNotice} onDismiss={composer.dismissPasteNotice} />
            <textarea
              ref={input}
              id="plan-feedback"
              rows={2}
              maxLength={MAX_PROMPT_CHARS}
              placeholder="继续讨论、修改计划，支持 @ 使用技能，或直接说「开始做」立即生成…"
              aria-label="讨论、优化或开始执行计划"
              value={draft}
              onChange={(e) => {
                setDraft(e.target.value);
                if (error) setError('');
                const m = mentionAt(e.target.value, e.target.selectionStart ?? e.target.value.length);
                if (m) setPicker({ via: 'mention', ...m });
                else if (picker?.via === 'mention') setPicker(null);
              }}
              onPaste={composer.handlePaste}
              onKeyDown={(e) => {
                // 与创造页、会话页一致：回车发送，Shift+Enter 换行；输入法组合中、@ 技能弹层打开时不触发
                if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing && !picker) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            {error ? <p className="composer-error" role="alert">{error}</p> : null}
            <div className="composer-bottom workbench-composer-bottom">
              <div className="composer-tools">
                <AddMenuButton
                  variant="workbench"
                  buttonClassName="icon-button"
                  placement="top"
                  attachedCount={chatAssets.length + composer.pending.length}
                  maxAttachments={MAX_ATTACHMENTS}
                  onUploadFiles={composer.uploadBatch}
                />
                <ModelModeButton
                  models={meta?.models ?? []}
                  modes={meta?.modes ?? []}
                  model={app.model ?? 'auto'}
                  mode={app.mode}
                  className="model-button model-button-inline"
                  onModel={(m) => void patchModel({ model: m })}
                  onMode={(m) => void patchModel({ mode: m })}
                />
                <button
                  ref={skillBtn}
                  type="button"
                  className="skill-button"
                  aria-label="选择技能"
                  title="技能"
                  data-tip="技能"
                  aria-expanded={picker !== null}
                  onClick={() => setPicker(picker ? null : { via: 'button' })}
                >
                  <Icon name="book" />
                  <span className="chip-label">技能</span>
                </button>
                {!skill ? (
                  <button
                    ref={ecoBtn}
                    type="button"
                    className={`skill-button eco-chip${ecoBadgeCount ? ' on' : ''}`}
                    aria-label="选择企业生态能力"
                    aria-expanded={ecoOpen}
                    title="计划阶段也可开启应用 AI 助手或勾选飞书、知识库 MCP、AGW 接口"
                    data-tip={ecoBadgeCount ? `生态 · 已启用 ${ecoBadgeCount} 项` : '生态能力'}
                    onClick={() => setEcoOpen((v) => !v)}
                  >
                    <Icon name="globe" />
                    <span className="chip-label">{ecoBadgeCount ? `生态 · ${ecoBadgeCount}` : '生态'}</span>
                    {ecoBadgeCount ? <span className="chip-badge">{ecoBadgeCount}</span> : null}
                  </button>
                ) : null}
                <EcosystemPickerModal
                  open={ecoOpen}
                  anchor={ecoBtn}
                  onClose={() => setEcoOpen(false)}
                  persistentAppLevel
                  selected={ecosystems}
                  onToggle={toggleEco}
                  onClearEcosystems={() => setEcosystems([])}
                  pickedSourceIds={boundSources.map((s) => s.id)}
                  onPickSource={skill ? undefined : (s) => void changeSource('bind', s.id, s.name)}
                  onRemoveSource={skill ? undefined : (sid) => {
                    const found = boundSources.find((x) => x.id === sid);
                    void changeSource('unbind', sid, found?.name ?? sid);
                  }}
                  onClearSources={skill ? undefined : () => void clearAllBoundSources()}
                  assistantEnabled={Boolean(appAssistant?.enabled)}
                  assistantPresetId={appAssistant?.presetId}
                  onToggleAssistant={canHaveAssistant ? (on, preset) => void toggleAppAssistant(on, preset) : undefined}
                  onConfigureAssistant={canHaveAssistant ? () => setAssistantModalOpen(true) : undefined}
                />
                <SkillPicker
                  open={picker !== null}
                  anchor={picker?.via === 'mention' ? input : skillBtn}
                  picked={chatSkills}
                  mentionQuery={picker?.via === 'mention' ? picker.query : null}
                  onClose={() => setPicker(null)}
                  onPick={(sk) => {
                    const chat = useChat.getState();
                    if (picker?.via === 'mention') {
                      const end = picker.start + 1 + picker.query.length;
                      chat.setDraft(chat.draft.slice(0, picker.start) + chat.draft.slice(end));
                      const at = picker.start;
                      setTimeout(() => {
                        input.current?.focus();
                        input.current?.setSelectionRange(at, at);
                      }, 0);
                    }
                    chat.setSkills([...chat.skills, sk]);
                    setPicker(null);
                  }}
                />
                {!skill && planOffscreen ? (
                  <button type="button" className="plan-jump-btn" onClick={scrollToPlan}>
                    {planOffscreen === 'below' ? '查看计划 ↓' : '查看计划 ↑'}
                  </button>
                ) : null}
              </div>
              <div className="composer-actions">
                {draft.length > 2000 ? (
                  <span className={`composer-char-count${draft.length > MAX_PROMPT_CHARS - 800 ? ' is-near' : ''}`}>
                    {draft.length.toLocaleString()} / {MAX_PROMPT_CHARS.toLocaleString()}
                  </span>
                ) : null}
                {sending ? (
                  <button
                    type="button"
                    className="send-button stop-button"
                    aria-label="停止回复"
                    title="停止当前回复"
                    onClick={async () => {
                      askAbortRef.current?.abort();
                      await api.stopPlanChat(app.id).catch(() => undefined);
                      await qc.invalidateQueries({ queryKey: qk.messages(app.id) });
                    }}
                  >
                    <i className="stop-glyph" aria-hidden="true" />
                  </button>
                ) : (
                  <button
                    className="send-button"
                    aria-label="发送消息"
                    title={composer.uploading ? '点击后将在附件上传完成时自动发送' : '发送'}
                    disabled={!draft.trim() && !chatAssets.length && !composer.pending.length}
                    onClick={() => void send()}
                  >
                    <Icon name={composer.uploading ? 'refresh' : 'send'} className={composer.uploading ? 'spinning' : ''} />
                  </button>
                )}
              </div>
            </div>
          </>
        ) : phase === 'failed' || phase === 'stopped' ? (() => {
          const isPausedGen = task?.status === 'PAUSED' || task?.error?.code === 'PAUSED';
          const canContinueStopped = Boolean(stream.taskId && (task?.resumable || (isPausedGen && task?.retryable)));
          return (
          <>
            <div className="stopped-composer-bar is-conversational">
              <span>
                <Icon name={phase === 'failed' && !isPausedGen ? 'alert' : 'stop'} />{' '}
                {app.source === 'import'
                  ? phase === 'failed'
                    ? '模板复刻未完成'
                    : '模板复刻已停止'
                  : isPausedGen
                    ? '生成已暂停 · 进度已保存'
                    : phase === 'failed'
                      ? '生成未完成'
                      : '生成已停止'}
              </span>
              <div className="stopped-composer-actions">
                {canContinueStopped ? (
                  <button
                    type="button"
                    className="task-pill accent"
                    disabled={sending}
                    onClick={async () => {
                      if (!stream.taskId) return;
                      const extra = draft.trim();
                      const sentAssets = [...useChat.getState().assets];
                      const sentIds = sentAssets.map((a) => a.id);
                      setSending(true);
                      try {
                        const retryOpts = buildRetryTaskOptions(extra, sentIds);
                        const next = task?.resumable
                          ? await api.resumeTask(stream.taskId, extra || undefined, sentIds.length ? sentIds : undefined)
                          : await api.retryTask(stream.taskId, undefined, retryOpts);
                        onTaskStarted(next);
                        if (extra) setDraft('');
                        void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
                        if (sentIds.length) {
                          useChat.getState().setAssets(removeSentAssets(useChat.getState().assets, sentAssets));
                          void qc.invalidateQueries({ queryKey: qk.app(app.id) });
                          void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
                        }
                      } catch (err) {
                        toast(errorMessage(err), 'error');
                      } finally {
                        setSending(false);
                      }
                    }}
                  >
                    <i className="pill-play" aria-hidden="true" />
                    继续
                  </button>
                ) : null}
                <button
                  type="button"
                  className={app.source === 'import' ? 'task-pill accent' : 'task-pill'}
                  disabled={sending}
                  onClick={async () => {
                    const sentAssets = [...useChat.getState().assets];
                    const sentIds = sentAssets.map((a) => a.id);
                    setSending(true);
                    try {
                      const next = !sentIds.length && phase === 'failed' && !isPausedGen && stream.taskId && task?.retryable
                        ? await api.retryTask(stream.taskId)
                        : await api.generate(app.id, undefined, sentIds.length ? sentIds : undefined, draft.trim() || undefined);
                      if (draft.trim()) setDraft('');
                      void qc.invalidateQueries({ queryKey: qk.messages(app.id) });
                      if (sentIds.length) {
                        useChat.getState().setAssets([]);
                        void qc.invalidateQueries({ queryKey: qk.app(app.id) });
                        void qc.invalidateQueries({ queryKey: ['app-files', app.id] });
                      }
                      onTaskStarted(next);
                    } catch (err) {
                      toast(errorMessage(err), 'error');
                    } finally {
                      setSending(false);
                    }
                  }}
                >
                  <Icon name="refresh" />
                  {app.source === 'import' ? '重新复刻' : phase === 'failed' && !isPausedGen ? '重试生成' : '重新生成'}
                </button>
                {!skill && app.planDoc && stream.taskId ? (
                  <button
                    type="button"
                    className="task-pill ghost"
                    disabled={sending}
                    onClick={async () => {
                      if (!stream.taskId) return;
                      setSending(true);
                      try {
                        await api.discardTask(stream.taskId);
                        onDismissTask?.(stream.taskId);
                        toast('已放弃未完成进度，已返回「创造计划」。');
                      } catch (err) {
                        toast(errorMessage(err), 'error');
                      } finally {
                        setSending(false);
                      }
                    }}
                  >
                    返回修改计划
                  </button>
                ) : null}
              </div>
            </div>
            {chatAssets.length || composer.pending.length ? (
              <div className="attachments chat-attachments">
                <ComposerAttachmentList
                  assets={chatAssets}
                  pending={composer.pending}
                  onRemove={(assetId) => useChat.getState().setAssets(chatAssets.filter((x) => x.id !== assetId))}
                />
              </div>
            ) : null}
            <PasteNoticeBanner notice={composer.pasteNotice} onDismiss={composer.dismissPasteNotice} />
            <textarea
              ref={input}
              id="stopped-followup"
              rows={2}
              maxLength={MAX_PROMPT_CHARS}
              placeholder={
                !skill && app.planDoc
                  ? canContinueStopped
                    ? '直接说「继续」、附带 HTML/文档补充要求，或说「重新生成」「返回改计划」…'
                    : '直接说「重新生成」「返回改计划」，也可拖入参考文件…'
                  : canContinueStopped
                    ? '直接说「继续」、附带 HTML/文档补充要求，或说「重新生成」「放弃」…'
                    : '直接说「重新生成」或附带参考文件重新开始…'
              }
              aria-label="继续或调整生成"
              value={draft}
              onChange={(e) => {
                setDraft(e.target.value);
                if (error) setError('');
              }}
              onPaste={composer.handlePaste}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            {error ? <p className="composer-error" role="alert">{error}</p> : null}
            <div className="composer-bottom workbench-composer-bottom">
              <div className="composer-tools">
                <AddMenuButton
                  variant="workbench"
                  buttonClassName="icon-button"
                  placement="top"
                  attachedCount={chatAssets.length + composer.pending.length}
                  maxAttachments={MAX_ATTACHMENTS}
                  onUploadFiles={composer.uploadBatch}
                />
                <ModelModeButton
                  models={meta?.models ?? []}
                  modes={meta?.modes ?? []}
                  model={app.model ?? 'auto'}
                  mode={app.mode}
                  className="model-button model-button-inline"
                  onModel={(m) => void patchModel({ model: m })}
                  onMode={(m) => void patchModel({ mode: m })}
                />
              </div>
              <div className="composer-actions">
                <button
                  className="send-button"
                  aria-label="发送指令"
                  title={composer.uploading ? '点击后将在附件上传完成时自动发送' : '发送指令'}
                  disabled={(!draft.trim() && !chatAssets.length && !composer.pending.length) || sending}
                  onClick={() => void send()}
                >
                  <Icon name={sending || composer.uploading ? 'refresh' : 'send'} className={sending || composer.uploading ? 'spinning' : ''} />
                </button>
              </div>
            </div>
          </>
          );
        })() : (
          <span>
            <Icon name="spark" /> {stream.phaseLabel || '任务进行中，完成后可以继续修改。'}
          </span>
        )}
      </div>
      {assistantModalOpen && canHaveAssistant ? (
        <AppAssistantModal
          appId={app.id}
          appName={app.name}
          initial={appAssistant}
          onClose={() => setAssistantModalOpen(false)}
          onSaved={() => onAssistantChanged?.()}
        />
      ) : null}
    </section>
  );
}

export function msgTime(iso: string) {
  const d = new Date(iso);
  const now = new Date();
  const y = new Date();
  y.setDate(now.getDate() - 1);
  const day = d.toDateString() === now.toDateString() ? '今天' : d.toDateString() === y.toDateString() ? '昨天' : fmtDate(iso);
  return `${day} ${fmtTime(iso)}`;
}

export async function copyMessage(text: string) {
  const ok = await copyText(text);
  toast(ok ? '已复制' : '复制没有成功，请手动选择文字复制。', ok ? 'ok' : 'error');
}

/** 用户消息：名字 + 气泡 + 悬停操作（时间 / 复制 / 编辑）。编辑只把内容放回输入框，不改历史。 */
function UserBubble({
  content,
  elementContext,
  createdAt,
  failed,
  cancelled,
  steer,
  steerDelivery,
  files,
  canEdit,
  currentVersionId,
  skills = [],
  assets = [],
  onRestoreEcosystems,
}: {
  content: string;
  elementContext?: ElementContext | null;
  createdAt: string;
  failed?: boolean;
  cancelled?: boolean;
  steer?: boolean;
  steerDelivery?: SteerDeliveryInfo;
  files?: ReactNode;
  canEdit: boolean;
  currentVersionId?: string | null;
  skills?: { id: string; name: string }[];
  assets?: ChatAsset[];
  onRestoreEcosystems?: (items: EcosystemItem[]) => void;
}) {
  const user = useMeta().data?.auth?.user ?? null;
  const name = user?.realName || '我';
  const parsed = parseEcosystemContext(content);
  return (
    <div className="user-message msg-row" tabIndex={-1}>
      <span className="mini-avatar" aria-hidden="true">
        {name.slice(0, 1)}
      </span>
      <section className="msg-col">
        <span className="msg-name">{name}</span>
        <div className="msg-bubble">
          {steer ? (
            <>
              <span className="steer-tag bubble-tag">补充要求</span>
              {steerDelivery ? (
                <span
                  className="bubble-tag"
                  data-steer-status={steerDelivery.status}
                  title={steerDelivery.detail || undefined}
                  style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    fontSize: 11,
                    fontWeight: 500,
                    padding: '1px 7px',
                    borderRadius: 999,
                    marginLeft: 4,
                    ...(steerDelivery.status === 'applied_current_turn'
                      ? { background: '#ecfdf3', color: '#027a48', border: '1px solid #abefc6' }
                      : steerDelivery.status === 'queued_next_round'
                        ? { background: '#eef4ff', color: '#1d4ed8', border: '1px solid #c7d7fe' }
                        : steerDelivery.status === 'not_applied'
                          ? { background: '#f8fafc', color: '#475569', border: '1px solid #cbd5e1' }
                          : { background: '#fffaeb', color: '#b54708', border: '1px solid #fedf89' }),
                  }}
                >
                  {steerDelivery.label}
                </span>
              ) : null}
            </>
          ) : null}
          {elementContext ? (
            <span className="message-element">
              <Icon name="edit" />
              {elementContext.tag} · {elementContext.text?.slice(0, 30) || '选中元素'}
            </span>
          ) : null}
          {skills.length ? (
            <span className="msg-skills">
              {skills.map((k) => (
                <span key={k.id} className="skill-chip">
                  <Icon name="book" />
                  技能 · {k.name}
                </span>
              ))}
            </span>
          ) : null}
          <MessageEcosystemBadges items={parsed.items} />
          <AssetChips assets={assets} />
          {parsed.text}
          {files}
          {failed ? <small className="message-failed">未完成</small> : null}
          {!failed && cancelled ? <small className="message-cancelled">已停止</small> : null}
        </div>
        <div className="msg-actions">
          <time dateTime={createdAt}>{msgTime(createdAt)}</time>
          <button type="button" aria-label="复制消息" title="复制" onClick={() => void copyMessage(parsed.text)}>
            <Icon name="copy" />
            复制
          </button>
          {canEdit ? (
            <button
              type="button"
              aria-label="编辑消息"
              title="编辑后重新发送"
              onClick={() => {
                const chat = useChat.getState();
                chat.setDraft(parsed.text);
                const ctxValid =
                  elementContext &&
                  elementContext.appId === chat.appId &&
                  (!currentVersionId || !elementContext.baseVersionId || elementContext.baseVersionId === currentVersionId);
                chat.setElementContext(ctxValid ? elementContext : null);
                if (elementContext && !ctxValid) {
                  chat.setHint('页面版本已更新，原选中元素已失效，如需指定元素请重新选择');
                }
                if (skills.length) chat.setSkills(skills.filter((k) => k.name !== '已删除的技能' && k.name !== '已选技能').slice(0, MAX_SKILLS));
                if (assets.length) {
                  const restoredAssets: Asset[] = assets.map((a) => ({
                    id: a.id,
                    name: a.name,
                    mime: a.mime ?? 'application/octet-stream',
                    size: 0,
                    url: `/api/assets/${encodeURIComponent(a.id)}/content`,
                    createdAt,
                  }));
                  chat.setAssets(mergeUniqueAssets(chat.assets, restoredAssets).slice(0, MAX_ATTACHMENTS));
                }
                if (parsed.items.length) onRestoreEcosystems?.(parsed.items);
                chat.requestFocus();
              }}
            >
              <Icon name="edit" />
              编辑
            </button>
          ) : null}
        </div>
      </section>
    </div>
  );
}

function MessageItem({
  m,
  canEdit,
  draftNote,
  steerDelivery,
  skillNames,
  skillsLoading = false,
  currentVersionId,
  busy,
  version,
  versionNumber,
  modelBadge,
  cloudEnabled,
  onEnableCloud,
  onRestoreVersion,
  onRestoreEcosystems,
  answeredQuestions = false,
  onAnswerQuestions,
  next,
  steps,
}: {
  m: Message;
  /** 刚结束的任务的折叠进度行，显示在回复正文前 */
  steps?: ReactNode;
  /** 本条提问卡之后是否已有新的用户消息 */
  answeredQuestions?: boolean;
  /** 用户点选结构化提问卡并提交时发送回复 */
  onAnswerQuestions?: (s: string) => void;
  /** 只有最后一条回答显示「下一步」；点一下当作下一句话发出 */
  next?: (s: string) => void;
  canEdit: boolean;
  draftNote?: number;
  steerDelivery?: SteerDeliveryInfo;
  skillNames: Map<string, string>;
  skillsLoading?: boolean;
  currentVersionId?: string | null;
  busy?: boolean;
  /** 这条回答产出的版本对象（有才显示与版本相关的操作） */
  version?: Version;
  /** 这条回答产出的版本号（有才显示 Vn 徽标） */
  versionNumber?: number;
  /** 执行该任务所用的模型微标 */
  modelBadge?: ModelBadgeInfo | null;
  cloudEnabled?: boolean | null;
  onEnableCloud?: () => void;
  onRestoreVersion?: (version: Version) => void;
  onRestoreEcosystems?: (items: EcosystemItem[]) => void;
}) {
  const { body, next: nextItems } = splitNext(m.content);
  const qParsed = splitQuestions(body);
  const copyableBody = plainQuestionsText(body);
  if (m.role === 'system' && (m.content.startsWith('Pallas 的回复被用户取消') || m.content.startsWith('织页的回复被用户取消') || m.content.startsWith('已停止，') || m.content.startsWith('已停止上一轮')))
    return (
      <p className="stop-note">
        <Icon name="stop" />
        <span>{m.content.replace(/^织页的回复被用户取消/, 'Pallas 的回复被用户取消')}</span>
      </p>
    );
  if (m.role === 'system')
    return (
      <div className="chat-day system-message">
        {m.content}
      </div>
    );
  if (m.role === 'user')
    return (
      <>
        <UserBubble
          content={m.content}
          elementContext={m.elementContext}
          createdAt={m.createdAt}
          failed={m.status === 'failed'}
          cancelled={m.status === 'cancelled'}
          steer={m.steer}
          steerDelivery={steerDelivery}
          canEdit={canEdit}
          currentVersionId={currentVersionId}
          skills={resolveSkillBadges(m.skillAppIds, skillNames, { loading: skillsLoading })}
          assets={m.assets ?? []}
          onRestoreEcosystems={onRestoreEcosystems}
        />
        {draftNote ? <p className="draft-note msg-draft-note">将先保存你的 {draftNote} 处手动修改，再进行 AI 修改</p> : null}
      </>
    );
  return (
    <div className="assistant-message msg-row">
      <span className="assistant-avatar">
        <img src="/brand.svg" alt="" />
      </span>
      <div className="assistant-content">
        <b className="assistant-head">
          Pallas <small>{fmtTime(m.createdAt)}</small>
          {versionNumber ? (
            <span className="tiny-badge current" title={version?.title ? `V${versionNumber} · ${version.title}` : `V${versionNumber}`}>
              V{versionNumber}
            </span>
          ) : null}
          {modelBadge ? (
            <span
              className={`msg-model-badge${modelBadge.paid ? ' is-paid' : ''}`}
              title={`执行模型：${modelBadge.fullLabel}${modelBadge.paid ? '（计入个人额度）' : ''}`}
            >
              {modelBadge.label}
            </span>
          ) : null}
        </b>
        {m.thinking ? <ThinkingBlock text={m.thinking} live={false} /> : null}
        {steps}
        {/* 与流式气泡一致：落库后的回答也按 markdown 渲染（renderMarkdown 内部已做清洗） */}
        {m.content ? (
          <>
            {qParsed.body ? <Markdown className={m.status === 'failed' ? 'message-failed-text' : ''} text={qParsed.body} /> : null}
            {qParsed.questions.length ? (
              <QuestionCard
                questions={qParsed.questions}
                answered={answeredQuestions}
                disabled={busy || !onAnswerQuestions}
                onSubmit={(reply) => onAnswerQuestions?.(reply)}
              />
            ) : null}
          </>
        ) : (
          <p className={m.status === 'failed' ? 'message-failed-text' : ''}>
            {m.status === 'pending' ? '正在处理…' : ''}
          </p>
        )}
        {next ? <NextSteps items={nextItems} onPick={next} /> : null}
        {m.content ? (
          <AssistantActions
            content={copyableBody}
            versionId={m.versionId}
            currentVersionId={currentVersionId}
            busy={busy}
            createdAt={m.createdAt}
            messageId={m.id}
            cloudEnabled={cloudEnabled}
            onEnableCloud={onEnableCloud}
            onRestoreVersion={version && onRestoreVersion ? () => onRestoreVersion(version) : undefined}
          />
        ) : null}
      </div>
    </div>
  );
}

/**
 * 助手回复的悬停操作：回到此版本 / 查看改动 / 复制 / 反馈 / 时间。
 * 「回到此版本」在已是当前版本时有任务进行中时不可用（一次只能有一个修改）。
 */
function AssistantActions({
  content,
  versionId,
  currentVersionId,
  busy,
  createdAt,
  messageId,
  cloudEnabled,
  onEnableCloud,
  onRestoreVersion,
}: {
  content: string;
  versionId?: string | null;
  currentVersionId?: string | null;
  busy?: boolean;
  createdAt: string;
  messageId: string;
  cloudEnabled?: boolean | null;
  onEnableCloud?: () => void;
  /** 由父组件弹出确认框；没有时保持原行为（直接恢复） */
  onRestoreVersion?: () => void;
}) {
  const qc = useQueryClient();
  const [restoring, setRestoring] = useState(false);
  const [vote, setVote] = useState<null | 'up' | 'down'>(() => {
    const v = localStorage.getItem('zhiye:vote:' + messageId);
    return v === 'up' || v === 'down' ? v : null;
  });
  const isCurrent = !!versionId && versionId === currentVersionId;

  const restore = async () => {
    if (!versionId || restoring || busy) return;
    if (onRestoreVersion) { onRestoreVersion(); return; }
    setRestoring(true);
    try {
      const v = await api.restoreVersion(versionId);
      await qc.invalidateQueries();
      toast(`已回到 V${v.number}`);
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setRestoring(false);
    }
  };

  const openChanges = () => {
    if (versionId) window.dispatchEvent(new CustomEvent('zhiye:open-changes', { detail: { versionId } }));
  };

  const setV = (v: 'up' | 'down') => {
    const next = vote === v ? null : v;
    setVote(next);
    if (next) localStorage.setItem('zhiye:vote:' + messageId, next);
    else localStorage.removeItem('zhiye:vote:' + messageId);
  };

  return (
    <div className="msg-actions assistant-actions">
      {versionId ? (
        <button
          type="button"
          aria-label="回到此版本"
          title={isCurrent ? '已是当前最新预览版本' : busy ? '有修改正在进行，完成后再回到这个版本' : '以这个版本的内容新建一个版本'}
          disabled={isCurrent || restoring || busy}
          onClick={() => void restore()}
        >
          <Icon name={restoring ? 'refresh' : 'history'} className={restoring ? 'spinning' : ''} />
          {restoring ? '回退中' : '回到此版本'}
        </button>
      ) : null}
      {versionId ? (
        <button type="button" aria-label="查看改动" title="看看这次改了什么" onClick={openChanges}>
          <Icon name="diff" />
          查看改动
        </button>
      ) : null}
      {!versionId && !cloudEnabled && onEnableCloud ? (
        <button type="button" aria-label="启用云服务" title="让这个应用真正存数据" onClick={onEnableCloud}>
          <Icon name="cloud" />
          云服务
        </button>
      ) : null}
      <button type="button" aria-label="复制消息" title="复制" onClick={() => void copyMessage(content)}>
        <Icon name="copy" />
        复制
      </button>
      <button type="button" className={vote === 'up' ? 'voted' : ''} aria-label="有帮助" aria-pressed={vote === 'up'} title="有帮助" onClick={() => setV('up')}>
        <Icon name="like" />
      </button>
      <button type="button" className={vote === 'down' ? 'voted' : ''} aria-label="没帮助" aria-pressed={vote === 'down'} title="没帮助" onClick={() => setV('down')}>
        <Icon name="dislike" />
      </button>
      <time dateTime={createdAt}>{msgTime(createdAt)}</time>
    </div>
  );
}

function FailedNoTask({ app, onTaskStarted }: { app: AppDetail; onTaskStarted: (t: Task) => void }) {
  const [busy, setBusy] = useState(false);
  const isClone = app.source === 'import';
  return (
    <div className={`progress-card task-card ${app.phase === 'stopped' ? '' : 'is-failed'}`}>
      <div className="progress-title">
        <span>
          <Icon name={app.phase === 'stopped' ? 'stop' : 'alert'} />
        </span>
        <b>{isClone ? (app.phase === 'stopped' ? '模板复刻已停止' : '模板复刻没有完成') : app.phase === 'stopped' ? '生成已停止' : '生成没有完成'}</b>
      </div>
      <div className="task-actions">
        <button
          className="subtle-button"
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            try {
              onTaskStarted(await api.generate(app.id));
            } catch (err) {
              toast(errorMessage(err), 'error');
            } finally {
              setBusy(false);
            }
          }}
        >
          <Icon name="refresh" />
          {busy ? '正在开始…' : isClone ? '重新复刻' : app.phase === 'stopped' ? '重新生成' : '重试'}
        </button>
      </div>
    </div>
  );
}

function CompletionCard({
  app,
  version: v,
  checks = [],
  onPublish,
  onFocusPreview,
  onEnableCloud,
  cloudEnabled = false,
  previewVisible = true,
  skill = false,
}: {
  app: AppDetail;
  version: Version | undefined;
  checks?: VerifyCheck[];
  onPublish: () => void;
  onFocusPreview: () => void;
  onEnableCloud?: () => void;
  cloudEnabled?: boolean | null;
  previewVisible?: boolean;
  skill?: boolean;
}) {
  const qc = useQueryClient();
  const ref = app.currentVersion;
  const versionId = v?.id ?? ref?.id ?? null;
  const isOnline = !!ref && app.publishedVersionId === ref.id;
  const imported = app.source === 'import';
  const isFollowUpEdit = (ref?.number ?? 0) > 1 && !imported;
  const changesQ = useQuery({
    queryKey: ['version-changes', app.id, versionId],
    queryFn: () => api.versionChanges(app.id, versionId!),
    enabled: Boolean(versionId),
    staleTime: 60_000,
  });
  const diffSummary = summarizeCompletionChanges(changesQ.data);
  const checkSummary = summarizeVerifyChecks(checks);
  const openChanges = () => {
    if (versionId) window.dispatchEvent(new CustomEvent('zhiye:open-changes', { detail: { versionId } }));
  };
  const openVersions = () => {
    window.dispatchEvent(new CustomEvent('zhiye:open-versions', { detail: { versionId, appId: app.id } }));
  };
  const toggleFav = async () => {
    if (!v) return;
    try {
      await api.patchVersion(v.id, { favorite: !v.favorite });
      void qc.invalidateQueries({ queryKey: qk.versions(app.id) });
      void qc.invalidateQueries({ queryKey: ['history'] });
    } catch (err) {
      toast(errorMessage(err), 'error');
    }
  };
  return (
    <div className="completion-content">
      <div className="completed-line">
        <Icon name="check" />
        {imported ? (skill ? '技能包导入完成' : '代码导入与部署') : skill ? '已完成技能包' : isFollowUpEdit ? '已完成本轮修改' : '已完成页面与交互'}
      </div>
      <div className="next-steps">
        <button type="button" className="text-button" onClick={() => { useChat.getState().requestFocus(); toast('在下方输入框继续描述要改的地方'); }}>
          继续修改
        </button>
        {versionId ? (
          <button type="button" className="text-button" onClick={openChanges}>
            查看改动
          </button>
        ) : null}
        {versionId ? (
          <button type="button" className="text-button" onClick={openVersions} title="打开历史版本列表，支持一键回退">
            版本回退
          </button>
        ) : null}
        {!skill && app.projectKind !== 'script' && !cloudEnabled && onEnableCloud ? (
          <button type="button" className="text-button" onClick={onEnableCloud}>
            启用云服务
          </button>
        ) : null}
      </div>
      <div className="completed-points" style={{ display: 'flex', flexDirection: 'column', gap: 8 }}>
        <div>
          <p style={{ fontWeight: 600 }}>
            <Icon name="check" />
            实际改动
          </p>
          {changesQ.isLoading ? (
            <p style={{ paddingLeft: 20, opacity: 0.75, fontSize: 12 }}>正在读取本次版本改动…</p>
          ) : diffSummary.fileCount > 0 ? (
            <div style={{ paddingLeft: 20, fontSize: 12, display: 'flex', flexDirection: 'column', gap: 4 }}>
              <span>
                共 <b>{diffSummary.fileCount}</b> 个文件（
                <em className="diff-add">+{diffSummary.totalAdded}</em> / <em className="diff-del">-{diffSummary.totalRemoved}</em> 行）
              </span>
              <span style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                {diffSummary.topFiles.map((f) => (
                  <code
                    key={f.path}
                    style={{
                      fontSize: 11,
                      padding: '1px 6px',
                      borderRadius: 4,
                      background: 'rgba(15, 23, 42, 0.05)',
                    }}
                  >
                    {f.path}
                  </code>
                ))}
                {diffSummary.remainingCount > 0 ? (
                  <span style={{ opacity: 0.7 }}>等 +{diffSummary.remainingCount} 个文件</span>
                ) : null}
              </span>
              {!skill && app.projectKind !== 'script' ? (
                <span style={{ opacity: 0.85 }}>{diffSummary.preservedSummary}</span>
              ) : null}
            </div>
          ) : (
            <p style={{ paddingLeft: 20, opacity: 0.8, fontSize: 12 }}>
              {imported
                ? skill
                  ? 'SKILL.md、参考资料与脚本文件已保存'
                  : `${app.framework ?? '项目'} 源码已保存并完成预览部署`
                : skill
                  ? 'SKILL.md、参考资料与脚本已生成'
                  : `页面布局与 ${app.type} 适配已保存`}
            </p>
          )}
        </div>

        <div>
          <p style={{ fontWeight: 600 }}>
            <Icon name="check" />
            怎么试 &amp; 待确认
          </p>
          <p style={{ paddingLeft: 20, opacity: 0.85, fontSize: 12 }}>
            {skill
              ? '可在「代码」中核对 SKILL.md 与脚本引用，确认无误后发布到 SkillHub。'
              : app.projectKind === 'script'
                ? '可点击「在线运行」验证输出，确认无误后导出源码。'
                : isFollowUpEdit
                  ? '先在预览中核对本次调整效果，并抽查原有字段、权限与查询逻辑是否保持正常；确认后点击「发布应用」。'
                  : '预览已就绪，建议核对核心交互、表单字段与示例数据后再发布。'}
          </p>
        </div>

        <details style={{ fontSize: 12, paddingLeft: 2 }}>
          <summary style={{ cursor: 'pointer', fontWeight: 600, userSelect: 'none' }}>
            {checkSummary.total > 0
              ? `验证结果（${checkSummary.passed}/${checkSummary.active} 项通过${checkSummary.skipped ? ` · ${checkSummary.skipped} 项跳过` : ''}${checkSummary.failed ? ` · ${checkSummary.failed} 项需关注` : ''}）`
              : '验证结果（可展开）'}
          </summary>
          {checkSummary.total > 0 ? (
            <ul style={{ margin: '6px 0 0', paddingLeft: 18, display: 'flex', flexDirection: 'column', gap: 3 }}>
              {checks.map((c) => (
                <li key={c.name} style={{ listStyle: 'none' }}>
                  <span
                    style={{
                      display: 'inline-block',
                      width: 24,
                      fontWeight: 700,
                      color: c.skipped ? '#64748b' : c.ok ? '#027a48' : '#b42318',
                    }}
                  >
                    {c.skipped ? '–' : c.ok ? 'ok' : '!'}
                  </span>
                  <span>{c.name}</span>
                  {c.skipped ? (
                    <small style={{ marginLeft: 6, opacity: 0.7 }}>已跳过</small>
                  ) : c.detail ? (
                    <small style={{ marginLeft: 6, opacity: 0.75 }}>{c.detail}</small>
                  ) : null}
                </li>
              ))}
            </ul>
          ) : (
            <p style={{ margin: '6px 0 0', paddingLeft: 18, opacity: 0.75 }}>
              当前会话无实时 verify 明细，可点击「查看改动」核对本次版本差异。
            </p>
          )}
        </details>
      </div>
      <div className="version-card">
        <div className="version-card-top">
          <div className={`version-art ${styleFor(app.id, app.style)}`}>
            <Icon name={skill ? 'skill' : 'web'} />
          </div>
          <div>
            <strong>
              V{ref?.number ?? 0} <span>{isOnline ? '线上版本' : '最新版本'}</span>
            </strong>
            <p>{ref?.title || '应用已生成'}</p>
          </div>
          <button
            className={`icon-button bookmark ${v?.favorite ? 'is-starred' : ''}`}
            aria-label={v?.favorite ? '取消收藏当前版本' : '收藏当前版本'}
            disabled={!v}
            onClick={() => void toggleFav()}
          >
            <Icon name="star" />
          </button>
        </div>
        <div className="version-card-actions" style={{ flexWrap: 'wrap' }}>
          <button
            className="subtle-button"
            onClick={onFocusPreview}
            title={!skill && app.projectKind !== 'script' && previewVisible ? '聚焦到预览面板' : undefined}
          >
            <Icon name={app.projectKind === 'script' ? 'play' : skill ? 'code' : 'eye'} />
            {app.projectKind === 'script' ? '在线运行' : skill ? '查看文件' : '打开预览'}
          </button>
          {versionId ? (
            <button type="button" className="subtle-button" onClick={openChanges}>
              <Icon name="code" />
              查看改动
            </button>
          ) : null}
          {versionId ? (
            <button type="button" className="subtle-button" onClick={openVersions} title="查看历史版本并按需回退">
              <Icon name="history" />
              版本回退
            </button>
          ) : null}
          {skill ? (
            <button className="dark-button" aria-label="发布技能" onClick={onPublish}>
              <Icon name="cloud" />
              发布技能
            </button>
          ) : app.projectKind === 'script' ? (
            <button className="dark-button" aria-label="导出源码" onClick={onPublish}>
              <Icon name="download" />
              导出源码
            </button>
          ) : (
            <button className="dark-button" onClick={onPublish}>
              <Icon name="cloud" />
              {app.pendingPublishRequest ? '审核中' : isOnline ? '已发布' : '发布应用'}
            </button>
          )}
        </div>
      </div>
      <small className="completion-time">{fmtTime(v?.createdAt ?? app.updatedAt)} · 已保存到你的应用</small>
    </div>
  );
}

/** 旧的技能包应用停在 plan 阶段时：不显示计划卡，只给「开始生成」。 */
function SkillStart({ app, onStarted }: { app: AppDetail; onStarted: (t: Task) => void }) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  return (
    <div className="progress-card task-card">
      <div className="progress-title">
        <span>
          <Icon name="spark" />
        </span>
        <b>准备生成技能包</b>
      </div>
      {error ? (
        <p className="task-error" role="alert">
          {error}
        </p>
      ) : null}
      <div className="task-actions">
        <button
          className="primary-button small"
          disabled={busy}
          onClick={async () => {
            setBusy(true);
            setError('');
            try {
              onStarted(await api.generate(app.id));
            } catch (err) {
              setError(errorMessage(err));
            } finally {
              setBusy(false);
            }
          }}
        >
          {busy ? '正在启动…' : '开始生成'}
        </button>
      </div>
    </div>
  );
}
