import { useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { Markdown, splitNext } from '../lib/markdown';
import { Link, useLocation, useNavigate, useParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ASK_INTERRUPTED, ApiError, errorMessage } from '../api/client';
import { api, type ConversationMessage } from '../api/conversation';
import { useActiveTask, useMeta } from '../api/queries';
import type { AppType, Asset, Mode } from '../api/types';
import { AddMenuButton } from '../components/AddMenu';
import { AssetChips } from '../components/AssetChips';
import { ComposerAttachmentList, ComposerDropOverlay, PasteNoticeBanner, useComposerAssets } from '../components/ComposerAssets';
import { MAX_ATTACHMENTS, MAX_PROMPT_CHARS } from '../lib/clipboardPaste';
import { mergeUniqueAssets, removeSentAssets } from '../lib/uploadWaiter';
import { buildSkillNameMap, resolveSkillBadges } from '../lib/skillBadges';
import { MAX_SKILLS, ModelModeButton, SkillPicker, billingOf, mentionAt, useModelList, useMySkills, type SkillRef } from '../components/ComposerPopovers';
import { ComposerCapabilityTray, EcosystemPickerModal, MessageEcosystemBadges, appendEcosystemContext, parseEcosystemContext, type EcosystemItem } from '../components/EcosystemPicker';
import { ErrorState, LoadingState } from '../components/EmptyState';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';
import { copyMessage, msgTime } from '../workbench/ChatPanel';
import { FileCard, ThinkingBlock, plainAnswer, splitFiles } from './ChatParts';
import { ChatFilesPanel, filesKey, type OpenFile } from './ChatFiles';
import { confirmDialog } from '../components/ConfirmDialog';
import { QuestionCard } from '../components/QuestionCard';
import { splitQuestions } from '../lib/questionCard';
import { loadDraft, saveDraft } from '../lib/drafts';
import {
  canEmitBuildDirective,
  countMaterialTurns,
  hasExplicitBuildAuthorization,
  isAdvisoryQuestion,
  isAssistantAwaitingConfirmation,
  isAssistantWaitingBeforeBuild,
  isDeferredBuildRequest,
  isMissedStartClaim,
  nextBuildWaitState,
  resolveComposerStatusBadge,
  shouldBlockAutoBuild,
  shouldForceStartBuild,
  shouldShowMissedStartRetry,
  stripAllBuildMarkers,
  type ComposerStatusTone,
  type ConversationBuildWaitState,
} from '../lib/workbenchHelpers';

type ConversationAskDoneMeta = {
  buildAuthorized?: boolean;
  buildWaitState?: ConversationBuildWaitState;
  buildBlockedReason?: string;
};

/** 独立流式读取 /api/conversations/:id/ask，完整透传 done 事件中的 buildAuthorized 与 buildWaitState */
async function streamConversationAsk(
  id: string,
  input: {
    content: string;
    skillAppIds?: string[];
    assetIds?: string[];
    type?: AppType;
    model?: string;
    billingType?: 'FREE' | 'PAID';
  },
  onDelta: (text: string) => void,
  signal?: AbortSignal,
  onThinking?: (text: string) => void,
  opts?: { onStatus?: (label: string) => void; onResetDelta?: () => void },
): Promise<ConversationAskDoneMeta> {
  let res: Response;
  try {
    res = await fetch(`/api/conversations/${encodeURIComponent(id)}/ask`, {
      method: 'POST',
      headers: { 'content-type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify(input),
      signal,
      credentials: 'include',
    });
  } catch (error) {
    if ((error as Error)?.name === 'AbortError') throw error;
    throw new ApiError('网络连接中断，请检查网络后重试。', 'NETWORK', 0);
  }
  if (!res.ok || !res.body) {
    let code = 'ASK_FAILED';
    let message = '暂时没能回答，请稍后再试。';
    try {
      const errData = await res.json();
      if (typeof errData?.message === 'string') message = errData.message;
      if (typeof errData?.code === 'string') code = errData.code;
    } catch {
      // 非 JSON 错误体使用默认说明
    }
    throw new ApiError(message, code, res.status);
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = '';
  let event = '';
  let finished = false;
  let doneMeta: ConversationAskDoneMeta = {};
  const consumeLine = (line: string) => {
    if (!line) {
      event = '';
      return;
    }
    if (line.startsWith('event:')) {
      event = line.slice(6).trim();
      return;
    }
    if (!line.startsWith('data:')) return;
    const raw = line.slice(5).trim();
    if (!raw) return;
    let payload: {
      text?: string;
      label?: string;
      message?: string;
      code?: string;
      buildAuthorized?: boolean;
      buildWaitState?: ConversationBuildWaitState;
      buildBlockedReason?: string;
    };
    try {
      payload = JSON.parse(raw);
    } catch {
      return;
    }
    if (event === 'delta' && payload.text) onDelta(payload.text);
    if (event === 'thinking' && payload.text) onThinking?.(payload.text);
    if (event === 'status' && payload.label) opts?.onStatus?.(payload.label);
    if (event === 'reset_delta') opts?.onResetDelta?.();
    if (event === 'done') {
      finished = true;
      doneMeta = {
        ...(typeof payload.buildAuthorized === 'boolean' ? { buildAuthorized: payload.buildAuthorized } : {}),
        ...(typeof payload.buildWaitState === 'string' ? { buildWaitState: payload.buildWaitState } : {}),
        ...(typeof payload.buildBlockedReason === 'string' ? { buildBlockedReason: payload.buildBlockedReason } : {}),
      };
    }
    if (event === 'error') throw new ApiError(payload.message ?? '回答中断，请稍后重试。', payload.code ?? 'ASK_FAILED', 502);
  };

  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let index: number;
    while ((index = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, index).replace(/\r$/, '');
      buffer = buffer.slice(index + 1);
      consumeLine(line);
    }
  }
  buffer += decoder.decode();
  if (buffer) consumeLine(buffer.replace(/\r$/, ''));
  if (!finished) throw new ApiError(ASK_INTERRUPTED, 'ASK_INTERRUPTED', 0);
  return doneMeta;
}

type ConversationWaitMeta = {
  buildWaitState?: ConversationBuildWaitState;
  buildWaitReason?: string;
};

export interface ChatNavigationState {
  initialMessage: string;
  type: AppType;
  model: string;
  mode: Mode;
  attachments: Asset[];
  skills: SkillRef[];
  sources?: SkillRef[];
  assistant?: { presetId: string; name: string };
}

interface ChatMessage extends ConversationMessage {
  pending?: boolean;
  error?: string;
  /** 本次思考用时（秒），只有当场回答的消息有 */
  thinkSeconds?: number;
  /** 这条回复触发了创建应用（[[build]] 标记），气泡下要显示应用入口卡 */
  builtApp?: boolean;
  /** 工具调用时的实时状态提示（如「正在查询数据源…」） */
  status?: string;
  /** 发送失败或回答中断：保留原始内容，点「重试」原样再发一次 */
  retry?: { content: string; skills: SkillRef[]; assets: Asset[]; userId: string };
  /** 用户点了「停止回答」 */
  stopped?: boolean;
}

/** 剥离完整 [[build:...]] 以及流式开头尚未闭合的 [[build... 前缀，确保界面绝不闪出原始控制标记 */
const stripBuildMarker = (text: string) =>
  text
    .replace(/^(\s*\[\[build(?::[^\]]*)?\]\]\s*)+/i, '')
    .replace(/^\s*\[(?:\[(?:b(?:u(?:i(?:l(?:d(?::[^\]\r\n]*)?)?)?)?)?)?)?\]?$/i, '');
const hasBuildMarker = (text: string) => /\[\[build(?::[^\]]*)?\]\]/i.test(text);
/** 用户明确表示暂缓构建/未发生条件/分步给料表达（供 deferBuildGuard 单测直读，与 workbenchHelpers 保持一致） */
export const DEFER_BUILD_REQUEST =
  /(先不(?:要)?(?:开始|动手|做|写|建|生成|开发|搭建|构建)|先别(?:开始|动手|做|写|建|生成|开发|搭建|构建)|(?:别|不要|不用|暂不|暂时不|先不|先不要|先别)(?:直接|急着|马上)?(?:开始|动手|构建|创建|生成|开发|搭框架|搭建|写代码|做应用)|(?:再|才)(?:开始|动手|生成|做|开发|写|建|搭建|执行)|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!再)(?:等|待)(?:我|下|一下|会儿|一会|后面|稍后|后续|给你|发你|发给|传给|上传|收到|提供).{0,20}(?:再|才|开始|动手|做|开发|生成|写)|(?<!不用)(?<!不要)(?<!不必)(?<!别)(?<!无需)(?<!不再)(?:等到|待到|等|待)[^\n。！!]{0,20}(?:审核|审批|会签|联签|确认|通过|同意|回复|拍板|定下来|敲定|评审|签完字?|签字|签批|盖章|定稿|批准|批过|齐|完)[，,\s]*(?:后|之后|以后|过后|再|才|就|便|可以|能|我们|咱们|请|帮我|直接|开始|动手|开工|做|开发|生成|创建|写)|(?:签完字?|签好字?|签字|签批|会签(?:完)?|盖章|审批(?:通过|完|完成)?|审核(?:通过|完|完成)?|评审(?:通过|完|完成)?|批准|批复|批过|批完|拍板|定稿|定下来|确认(?:过|完|完成)?)(?:了)?(?:之后|以后|过后|后(?![端台续果期备面]))[，,、\s]*(?:我(?:们)?|咱们|你|您)?[，,\s]*(?:就|便|也|再|才)?(?:可以|能|能够|会|将|要)?(?:请|麻烦|帮我|帮忙|给我)?(?:正式|直接|立刻|马上)?(?:开始|动手|开工|开发|搭建|构建|创建(?=[，,。！!？?\s]|$|吧|应用|页面|网站|系统|代码|项目|台账|看板)|生成(?=[，,。！!？?\s]|$|吧|应用|页面|网站|系统|代码|项目|台账|看板)|做(?=[，,。！!？?\s]|$|吧|应用|系统|页面|台账|看板))|(?<!已经)(?<!已)(?:签完字?|签字|会签完?|审批通过|审核通过|评审通过|批准|批过|拍板|定稿)[，,\s]*(?:我们|咱们|你|您|我)?(?:就|便)(?:可以|能|能够|会)?(?:请|直接)?(?:开始|动手|开工|开发|搭建|构建|创建|生成)|(?:还在|仍在|正在|尚在|还由|仍由|正由)[^\n。！!]{0,26}(?:会签|联签|签字|签批|签核|审批|审核|评审|复核|核准|批准|批示|盖章|拍板|定稿|过会|立项|报批|送审)|(?:还没|尚未|还未|暂未|仍未)(?:会签|签字|签完|签过|审批|审核|通过|批准|批过|确认|拍板|定稿|评审|准备好|收齐|补齐)|(?:还缺|还差|缺少|少了|缺了?|差了?)[^\n。！!]{0,14}(?:材料|资料|素材|文档|文件|数据|接口|字段|信息|截图|原型|附件|清单|内容|规则|权限)|(?:材料|资料|素材|文档|需求|数据|信息)?(?:还?没齐|没备齐|未齐|尚未齐|还?没准备好|还没收集完|还没整理完|还不全|不完整)|(?:还?没想好|还没决定|拿不定主意|再想想|先想想|再考虑(?:一下)?|先考虑(?:一下)?|暂缓|先等等|先放一放)|(?:后面|稍后|后续|一会|待会|回头|等会|接下来)(?:我)?(?:再|会|再把|把)?(?:给你?|发你?|传给你?|提供|上传)|分[两三四五六七八九十\d一二]+次(?:给你?|发你?|传给你?|提供|上传|给)|分批(?:给你?|发你?|传给你?|提供|上传|给)|先(?:把[^\n。！!]{0,16})?列(?:出来|一下)?(?:让我|给我)确认|到时(?:候)?(?:再|基于|按|照|根据)|(?:这|这个|上面|这份|当前|目前)(?:只|仅|仅仅|还只)是(?:需求|文档|参考|背景|资料|草稿|说明|原型|大纲|素材)|先(?:发你看看|给你看看|了解一下|消化|记住|记下来|聊|讨论|对齐))/;
export const START_REQUEST = /(?<![别不勿没非无再才后就])(?<!不要)(?<!不用)(?<!先不)(?<!先别)(?<!怎么)(?<!如何)(?<!从何)(?:开始做|开始生成|开始开发|开始创建|开始搭建|开始构建|开始执行|现在开始|开始吧|动手做|动手写|动手吧|开工|开干|直接做|直接生成|直接创建|直接开发|直接搭建|直接构建|立刻生成|立刻创建|立即执行|立即创建|马上生成|马上开始|马上创建|生成吧|写吧|(?:就)?按(?:照)?(?:你的|默认|这个|当前|以上|这份|上述|该)(?:默认)?(?:方案|计划)?(?:直接|立刻|马上|立即|正式)?(?:开始|做|生成|开发|创建|搭建|构建|动手|开工|执行)|材料齐了[^\n。！!]{0,16}开始)(?!之前|以前|前先|前(?![端后])|的时候|时(?![间长])|的话|之后|以后|后(?![端台续])|完(?![整善]))/;
const STARTED_CLAIM = /(系统(?:已经|正在)(?:开始)?(?:构建|创建|生成|编写)|已经(?:开始|在)(?:构建|创建|生成|编写|写)|正在(?:生成|编写|创建|写)(?:代码|文件|后端|前端|项目)|正在落盘|开始创建项目文件|开始写代码)/;

function statusPillPalette(tone: ComposerStatusTone) {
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

/** 模型偶尔会漏掉 [[build]] 却声称已经开工；若包含「等你确认」或未获明确授权一律返回 false。 */
function missedStart(messages: ChatMessage[], index: number, waitState: ConversationBuildWaitState = 'idle'): boolean {
  return isMissedStartClaim(messages, index, waitState);
}
function AnswerBody({
  text,
  openName,
  onPreview,
  answered,
  disabled,
  onAnswerQuestions,
}: {
  text: string;
  openName?: string;
  onPreview: (f: OpenFile) => void;
  answered?: boolean;
  disabled?: boolean;
  onAnswerQuestions?: (reply: string) => void;
}) {
  const { body } = useMemo(() => splitNext(text), [text]);
  const qParsed = useMemo(() => splitQuestions(body), [body]);
  const parts = useMemo(() => splitFiles(qParsed.body), [qParsed.body]);
  return (
    <>
      {parts.map((p, i) =>
        p.kind === 'file' ? (
          <FileCard key={i} name={p.name} body={p.body} done={p.done} active={openName === p.name} onPreview={() => onPreview({ name: p.name, body: p.body })} />
        ) : (
          <Markdown key={i} text={p.text} className="conversation-markdown" />
        ),
      )}
      {qParsed.questions.length ? (
        <QuestionCard
          questions={qParsed.questions}
          answered={answered}
          disabled={disabled}
          onSubmit={(reply) => onAnswerQuestions?.(reply)}
        />
      ) : null}
      {qParsed.pending ? (
        <p className="question-card-pending" role="status">
          <Icon name="refresh" className="spinning" />
          正在整理确认选项…
        </p>
      ) : null}
    </>
  );
}

export function ChatPage() {
  const { id = '' } = useParams();
  const location = useLocation();
  const navigate = useNavigate();
  const qc = useQueryClient();
  const initial = (location.state as ChatNavigationState | null)?.initialMessage
    ? (location.state as ChatNavigationState)
    : null;
  const { data: meta } = useMeta();
  const userName = meta?.auth?.user?.realName || '我';
  const active = useActiveTask(5000).data ?? null;
  const { data, isLoading, error, refetch } = useQuery({
    queryKey: ['conversation', id],
    queryFn: () => api.conversation(id),
    enabled: !!id,
  });

  const [title, setTitle] = useState('新会话');
  const [messages, setMessages] = useState<ChatMessage[]>([]);
  const [prompt, setPrompt] = useState(() => (id ? loadDraft<string>('chat:' + id) ?? '' : ''));
  const [type, setType] = useState<AppType>(() => initial?.type ?? (id ? loadDraft<AppType>('chat-type:' + id) : null) ?? '开发网站');
  const [model, setModel] = useState(initial?.model ?? 'auto');
  const [mode, setMode] = useState<Mode>(initial?.mode ?? '适中');
  const [attachments, setAttachments] = useState<Asset[]>(initial?.attachments ?? []);
  const [skills, setSkills] = useState<SkillRef[]>(initial?.skills ?? []);
  const [sources, setSources] = useState<SkillRef[]>(initial?.sources ?? []);
  const [asking, setAsking] = useState(false);
  const [waitingUpload, setWaitingUpload] = useState(false);
  const waitingUploadRef = useRef(false);
  const [building, setBuilding] = useState(false);
  const [buildFailed, setBuildFailed] = useState(false);
  const [waitState, setWaitState] = useState<ConversationBuildWaitState>('idle');
  const [waitReason, setWaitReason] = useState<string | undefined>(undefined);
  const waitStateRef = useRef<ConversationBuildWaitState>('idle');
  waitStateRef.current = waitState;
  const buildTriggeredRef = useRef(false);
  const [sourceSaving, setSourceSaving] = useState(false);
  const [removing, setRemoving] = useState(false);
  const [actionError, setActionError] = useState('');
  const [filesOpen, setFilesOpen] = useState(false);
  const [openFile, setOpenFile] = useState<OpenFile | null>(null);
  const files = useQuery({ queryKey: filesKey(id), queryFn: () => api.conversationFiles(id), enabled: !!id });
  const fileCount = files.data?.length ?? 0;
  const [picker, setPicker] = useState<null | { via: 'button' } | { via: 'mention'; start: number; query: string }>(null);
  const [ecoOpen, setEcoOpen] = useState(false);
  const [ecosystems, setEcosystems] = useState<EcosystemItem[]>([]);
  const [assistantPick, setAssistantPick] = useState<null | { presetId: string; name: string }>(
    initial?.type === '开发skill' ? null : (initial?.assistant ?? null),
  );
  const canUseAssistant = type !== '开发skill';
  useEffect(() => {
    if (!canUseAssistant && assistantPick) setAssistantPick(null);
  }, [canUseAssistant, assistantPick]);
  const toggleEco = (item: EcosystemItem) =>
    setEcosystems((prev) => (prev.some((x) => x.id === item.id) ? prev.filter((x) => x.id !== item.id) : [...prev, item]));
  const ecoBadgeCount = ecosystems.length + sources.length + (canUseAssistant && assistantPick ? 1 : 0);
  const textarea = useRef<HTMLTextAreaElement>(null);
  const promptRef = useRef(prompt);
  promptRef.current = prompt;
  const attachmentsRef = useRef(attachments);
  attachmentsRef.current = attachments;
  const skillsRef = useRef(skills);
  skillsRef.current = skills;
  const rememberedSkillsRef = useRef<Map<string, string>>(new Map());
  for (const s of skills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
  const mySkills = useMySkills(messages.some((m) => m.skillAppIds?.length) || skills.length > 0);
  const builtinSkillSources = (meta?.builtinSkills ?? []).map((b) => ({ id: `builtin:${b.name}`, title: b.title, name: b.name }));
  const skillNames = buildSkillNameMap(builtinSkillSources, meta?.hubSkills, mySkills.data, rememberedSkillsRef.current);
  const skillBtn = useRef<HTMLButtonElement>(null);
  const ecoBtn = useRef<HTMLButtonElement>(null);
  const scroll = useRef<HTMLDivElement>(null);
  const askAbort = useRef<AbortController | null>(null);
  /** 本轮发送的时间：停止按钮就在发送按钮原来的位置，刚发出 1 秒内的点击多半是连点，不当成停止 */
  const sentAt = useRef(0);
  // 刚发送的 1 秒内停止按钮不可点（它就在发送按钮的位置，连点会误停）；用禁用态而不是悄悄忽略点击
  const [stopArmed, setStopArmed] = useState(false);
  const action = useRef<'ask' | 'build' | null>(null);
  const initialStarted = useRef(false);

  const { models, defaultId } = useModelList();
  const modes: Mode[] = meta?.modes?.length ? meta.modes : ['快速', '适中', '深度'];
  const busy = asking || building || sourceSaving;
  const composer = useComposerAssets({
    getAttachments: () => attachmentsRef.current,
    addAttachment: (asset) => {
      const cur = attachmentsRef.current;
      if (cur.length < MAX_ATTACHMENTS && !cur.some((a) => a.id === asset.id)) {
        const next = [...cur, asset];
        attachmentsRef.current = next;
        setAttachments(next);
      }
    },
    removeAttachment: (assetId) => {
      const next = attachmentsRef.current.filter((a) => a.id !== assetId);
      attachmentsRef.current = next;
      setAttachments(next);
    },
    getText: () => promptRef.current,
    setText: (next) => {
      promptRef.current = next;
      setPrompt(next);
      setActionError('');
    },
    textareaRef: textarea,
    maxAttachments: MAX_ATTACHMENTS,
    maxChars: MAX_PROMPT_CHARS,
    disabled: building,
  });

  // 输入框随内容自动伸缩（粘贴多段文字时舒展可读，最多 200px 后内部滚动）
  useLayoutEffect(() => {
    const el = textarea.current;
    if (!el) return;
    el.style.height = 'auto';
    el.style.height = `${Math.min(200, Math.max(54, el.scrollHeight))}px`;
  }, [prompt, id]);
  // 新会话优先选免费模型：还没用户点选、也没有历史模型时用默认（免费）模型
  const modelTouched = useRef(!!initial?.model);
  useEffect(() => {
    if (!modelTouched.current && defaultId && defaultId !== 'auto' && (!model || model === 'auto')) setModel(defaultId);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [defaultId, id, model]);

  useEffect(() => {
    initialStarted.current = false;
    action.current = null;
    askAbort.current?.abort();
    setTitle('新会话');
    setMessages([]);
    setPrompt(id ? loadDraft<string>('chat:' + id) ?? '' : '');
    setActionError('');
    setAsking(false);
    setBuilding(false);
    setBuildFailed(false);
    setWaitState('idle');
    setWaitReason(undefined);
    waitStateRef.current = 'idle';
    buildTriggeredRef.current = false;
    setType(initial?.type ?? (id ? loadDraft<AppType>('chat-type:' + id) : null) ?? '开发网站');
    setModel(initial?.model ?? 'auto');
    modelTouched.current = !!initial?.model;
    setMode(initial?.mode ?? '适中');
    setAttachments(initial?.attachments ?? []);
    const initSkills = initial?.skills ?? [];
    skillsRef.current = initSkills;
    for (const s of initSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
    setSkills(initSkills);
    setSources(initial?.sources ?? []);
    setAssistantPick(initial?.assistant ?? null);
    setEcosystems([]);
    setEcoOpen(false);
    setFilesOpen(false);
    setOpenFile(null);
    composer.dismissPasteNotice();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [id]);

  // 拆分 messages/meta 与 sources 的水合依赖：避免中途增删 AGW 数据源或窗口失焦重拉覆盖掉本地正在流式输出的最新消息
  useEffect(() => {
    if (!data?.messages || action.current === 'ask') return;
    const wm = data as typeof data & ConversationWaitMeta;
    const visible = data.messages.filter((m) => m.role !== 'system');
    setMessages(visible.map((m, idx) => {
      let prevUserIdx = -1;
      let prevUserText = '';
      for (let j = idx - 1; j >= 0; j--) {
        if (visible[j].role === 'user') {
          prevUserIdx = j;
          prevUserText = parseEcosystemContext(visible[j].content).text || visible[j].content;
          break;
        }
      }
      let prevAssistantText: string | null = null;
      for (let j = prevUserIdx - 1; j >= 0; j--) {
        if (visible[j].role === 'assistant' && visible[j].content.trim()) {
          prevAssistantText = visible[j].content;
          break;
        }
      }
      let replayedWait: ConversationBuildWaitState = 'idle';
      for (let j = 0; j < prevUserIdx; j++) {
        if (visible[j].role === 'user') {
          const ut = parseEcosystemContext(visible[j].content).text || visible[j].content;
          if (ut.trim()) replayedWait = nextBuildWaitState(replayedWait, ut);
        }
      }
      const allowedMarker =
        wm.buildWaitState !== 'waiting_materials' &&
        Boolean(prevUserText) &&
        canEmitBuildDirective(prevUserText, replayedWait === 'waiting_materials', prevAssistantText) &&
        !isAssistantWaitingBeforeBuild(m.content);
      return {
        ...m,
        builtApp: m.role === 'assistant' && allowedMarker && hasBuildMarker(m.content),
        content: m.role === 'assistant' ? stripAllBuildMarkers(m.content) : m.content,
      };
    }));
  }, [data?.messages, id]);

  useEffect(() => {
    if (!data) return;
    const wm = data as typeof data & ConversationWaitMeta;
    if (wm.buildWaitState && action.current !== 'ask') {
      setWaitState(wm.buildWaitState);
      waitStateRef.current = wm.buildWaitState;
      setWaitReason(wm.buildWaitReason);
    }
    setTitle((cur) => {
      if (data.title && data.title !== '新会话' && data.title !== '新对话') return data.title;
      return cur === '新会话' || cur === '新对话' ? (data.title || '新会话') : cur;
    });
    if (!initial) {
      if (data.type) setType(data.type);
      if (data.model) {
        setModel(data.model);
        if (data.model !== 'auto') modelTouched.current = true;
      }
      if (data.mode) setMode(data.mode);
      if (data.assets) setAttachments(data.assets);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [data?.title, data?.type, data?.model, data?.mode, data?.assets, (data as (typeof data & ConversationWaitMeta) | undefined)?.buildWaitState, (data as (typeof data & ConversationWaitMeta) | undefined)?.buildWaitReason, initial, id]);

  useEffect(() => {
    if (data?.sources) setSources(data.sources);
  }, [data?.sources, id]);



  useEffect(() => {
    if (!id) return;
    saveDraft('chat:' + id, prompt.trim() ? prompt : null);
  }, [id, prompt]);

  useEffect(() => {
    if (!id) return;
    saveDraft('chat-type:' + id, type === '全栈应用' || initial?.type ? type : null);
  }, [id, type, initial?.type]);

  useEffect(() => () => askAbort.current?.abort(), []);

  useEffect(() => {
    const el = scroll.current;
    if (el) el.scrollTo({ top: el.scrollHeight, behavior: asking ? 'auto' : 'smooth' });
  }, [messages, asking]);

  const changeSources = async (next: SkillRef[]) => {
    if (sourceSaving) return;
    setSourceSaving(true);
    try {
      const result = await api.updateConversationSources(id, next.map((s) => s.id));
      const saved = result.sources;
      setSources(saved);
      qc.setQueryData(['conversation', id], (old: typeof data) => old ? { ...old, sources: saved } : old);
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setSourceSaving(false);
    }
  };

  const startBuild = async (selection?: { skills: SkillRef[] }, opts?: { manual?: boolean }) => {
    if (!id || action.current || buildTriggeredRef.current) return;
    if (!opts?.manual && waitStateRef.current === 'waiting_materials') return;
    if (waitStateRef.current === 'building' || data?.appId) return;
    const buildSkills = selection?.skills ?? skills;
    if (active) {
      setActionError(`「${active.appName}」正在生成中，完成后再开始新的生成。`);
      return;
    }
    const prevWait = waitStateRef.current;
    buildTriggeredRef.current = true;
    action.current = 'build';
    setBuilding(true);
    setBuildFailed(false);
    setWaitState('building');
    waitStateRef.current = 'building';
    setActionError('');
    try {
      const app = await api.buildConversation(id, {
        type,
        mode,
        model,
        triggerSource: opts?.manual ? 'manual_button' : 'auto',
        ...(billingOf(models, model) ? { billingType: billingOf(models, model)! } : {}),
        ...(attachments.length ? { assetIds: attachments.map((a) => a.id) } : {}),
        ...(buildSkills.length ? { skillAppIds: buildSkills.map((s) => s.id) } : {}),
        ...(canUseAssistant && assistantPick ? { assistantEnabled: true, assistantPresetId: assistantPick.presetId } : {}),
      } as Parameters<typeof api.buildConversation>[1]);
      qc.setQueryData(['app', app.id], app);
      qc.setQueryData(['conversation', id], (old: typeof data) =>
        old ? { ...old, buildWaitState: 'building', appId: app.id, appName: app.name, appPhase: app.phase } : old,
      );
      void qc.invalidateQueries({ queryKey: ['apps'] });
      void qc.invalidateQueries({ queryKey: ['history'] });
      navigate('/apps/' + app.id);
      toast(app.phase === 'generating' ? '需求很清晰，已跳过计划步骤，正在直接为你生成应用。' : '正在为你整理创造计划。');
    } catch (err) {
      buildTriggeredRef.current = false;
      setWaitState(prevWait);
      waitStateRef.current = prevWait;
      if (err instanceof ApiError && err.code === 'BUILD_NOT_AUTHORIZED') {
        setBuildFailed(false);
        setMessages((list) => list.map((m) => (m.builtApp ? { ...m, builtApp: false } : m)));
      } else {
        setBuildFailed(true);
      }
      setActionError(errorMessage(err));
    } finally {
      if (action.current === 'build') action.current = null;
      setBuilding(false);
    }
  };

  // 停止回答：保留已经收到的部分，输入框立刻可用；同时通知服务端停下（否则后台会继续答完并保存完整回答）
  const stopAsk = () => {
    if (Date.now() - sentAt.current < 1000) return;
    askAbort.current?.abort();
    setMessages((list) => list.map((m) => (m.pending ? { ...m, pending: false, stopped: true } : m)));
    if (action.current === 'ask') action.current = null;
    setAsking(false);
    if (id)
      api
        .stopAsk(id)
        .then((r) => {
          // 停止来晚了：服务端已经答完，重新加载显示完整回答
          if (r.finished) void refetch();
        })
        .catch(() => undefined);
  };

  const send = async (override?: string, again?: { skills: SkillRef[]; assets: Asset[]; replace: string[] }) => {
    if (!id || action.current || sourceSaving || waitingUploadRef.current) return;
    let sentAssets = again ? again.assets : [...attachmentsRef.current];
    if (!again && composer.isUploading()) {
      waitingUploadRef.current = true;
      setWaitingUpload(true);
      try {
        const waited = await composer.waitForUploads();
        sentAssets = mergeUniqueAssets(attachmentsRef.current, waited.uploaded);
        attachmentsRef.current = sentAssets;
        setAttachments(sentAssets);
        if (!waited.ok) {
          toast('部分附件上传未成功，已暂缓发送，请检查附件后重试。', 'error');
          return;
        }
      } finally {
        waitingUploadRef.current = false;
        setWaitingUpload(false);
      }
    }
    const rawContent = (override ?? promptRef.current).trim();
    const baseContent = rawContent || (sentAssets.length ? '请根据我附上的参考内容帮我处理' : '');
    if (!baseContent || action.current || sourceSaving) return;
    const content = again || override !== undefined ? baseContent : appendEcosystemContext(baseContent, ecosystems);
    // 重试：去掉失败的那一问一答，用原来的文字、技能、附件重新发
    if (again) setMessages((list) => list.filter((m) => !again.replace.includes(m.id)));
    action.current = 'ask';
    setAsking(true);
    setBuildFailed(false);
    setActionError('');
    setPicker(null);
    setEcoOpen(false);
    composer.dismissPasteNotice();
    const stamp = Date.now();
    sentAt.current = stamp;
    setStopArmed(false);
    window.setTimeout(() => { if (sentAt.current === stamp) setStopArmed(true); }, 1000);
    const assistantId = `local-a-${stamp}`;
    const selectedSkills = again ? again.skills : [...skillsRef.current];
    for (const s of selectedSkills) if (s.id && s.name) rememberedSkillsRef.current.set(s.id, s.name);
    const userId = `local-u-${stamp}`;
    setMessages((list) => [
      ...list,
      {
        id: userId,
        role: 'user',
        content,
        createdAt: new Date(stamp).toISOString(),
        ...(selectedSkills.length ? { skillAppIds: selectedSkills.map((s) => s.id) } : {}),
        ...(sentAssets.length ? { assets: sentAssets.map((a) => ({ id: a.id, name: a.name, mime: a.mime })) } : {}),
      },
      { id: assistantId, role: 'assistant', content: '', createdAt: new Date(stamp).toISOString(), pending: true },
    ]);
    if (!again) {
      promptRef.current = '';
      setPrompt('');
      if (id) saveDraft('chat:' + id, null);
      const remaining = removeSentAssets(attachmentsRef.current, sentAssets);
      attachmentsRef.current = remaining;
      setAttachments(remaining);
      skillsRef.current = [];
      setSkills([]);
      if (override === undefined) setEcosystems([]);
    }
    const ctrl = new AbortController();
    askAbort.current?.abort();
    askAbort.current = ctrl;
    const userPlain = parseEcosystemContext(content).text || content;
    const prevAssistantMsg = [...messages]
      .reverse()
      .find((m) => m.role === 'assistant' && !m.pending && m.content.trim())?.content ?? null;
    const prevWait = waitStateRef.current;
    const blockAutoBuild = shouldBlockAutoBuild({
      text: userPlain,
      buildWaitState: prevWait,
      lastAssistantMessage: prevAssistantMsg,
    });
    const expectedWait = nextBuildWaitState(prevWait, userPlain);
    setWaitState(expectedWait);
    waitStateRef.current = expectedWait;
    if (expectedWait === 'waiting_materials' && isDeferredBuildRequest(userPlain)) {
      setWaitReason(userPlain.replace(/\s+/g, ' ').slice(0, 120));
    } else if (expectedWait !== 'waiting_materials') {
      setWaitReason(undefined);
    }
    let answer = '';
    let thinking = '';
    let thinkSeconds: number | undefined;
    try {
      const doneMeta = await streamConversationAsk(
        id,
        { content, type, model, ...(billingOf(models, model) ? { billingType: billingOf(models, model)! } : {}),
          ...(selectedSkills.length ? { skillAppIds: selectedSkills.map((s) => s.id) } : {}),
          ...(sentAssets.length ? { assetIds: sentAssets.map((a) => a.id) } : {}) },
        (text) => {
          if (!answer && thinking && thinkSeconds === undefined) thinkSeconds = Math.max(1, Math.round((Date.now() - stamp) / 1000));
          answer += text;
          const detectedBuild = !blockAutoBuild && hasBuildMarker(answer) && !isAssistantWaitingBeforeBuild(answer);
          const displayAnswer = blockAutoBuild ? stripAllBuildMarkers(answer) : stripBuildMarker(answer);
          setMessages((list) =>
            list.map((m) =>
              m.id === assistantId
                ? { ...m, content: displayAnswer, thinkSeconds, ...(detectedBuild ? { builtApp: true } : {}) }
                : m,
            ),
          );
        },
        ctrl.signal,
        (text) => {
          thinking += text;
          setMessages((list) => list.map((m) => (m.id === assistantId ? { ...m, thinking } : m)));
        },
        {
          onStatus: (label) =>
            setMessages((list) => list.map((m) => (m.id === assistantId ? { ...m, status: label } : m))),
          onResetDelta: () => {
            answer = '';
            setMessages((list) => list.map((m) => (m.id === assistantId ? { ...m, content: '', builtApp: false } : m)));
          },
        },
      );
      if (doneMeta.buildWaitState && !buildTriggeredRef.current && waitStateRef.current !== 'building') {
        setWaitState(doneMeta.buildWaitState);
        waitStateRef.current = doneMeta.buildWaitState;
      }
      // 双重独立授权门禁：必须同时通过服务端 buildAuthorized !== false 与客户端独立构建授权门禁；
      // 即使 mock/异常模型在咨询问答、等待确认或 waiting_materials 期间吐出 [[build:react]]，也严格剥离标记且绝不发起建应用请求。
      const effectiveBlock =
        shouldBlockAutoBuild({
          text: userPlain,
          buildWaitState: prevWait,
          serverBuildAuthorized: doneMeta.buildAuthorized,
          lastAssistantMessage: prevAssistantMsg,
        }) ||
        doneMeta.buildAuthorized !== true ||
        doneMeta.buildWaitState === 'waiting_materials' ||
        isAdvisoryQuestion(userPlain) ||
        isAssistantWaitingBeforeBuild(answer) ||
        !hasExplicitBuildAuthorization(userPlain, prevWait === 'waiting_materials');
      const wantsBuild =
        !effectiveBlock &&
        !data?.appId &&
        (hasBuildMarker(answer) ||
          (shouldForceStartBuild(userPlain) &&
            hasExplicitBuildAuthorization(userPlain, prevWait === 'waiting_materials') &&
            !isAssistantAwaitingConfirmation(answer) &&
            STARTED_CLAIM.test(answer)));
      const finalDisplay = effectiveBlock ? stripAllBuildMarkers(answer) : stripBuildMarker(answer);
      setMessages((list) => list.map((m) => (m.id === assistantId ? { ...m, content: finalDisplay, pending: false, builtApp: wantsBuild } : m)));
      // 同步服务端持久化的 buildWaitState，保证刷新或跨轮状态一致（已准备启动构建时不覆盖 building 状态）
      if (!wantsBuild) {
        void api.conversation(id).then((fresh) => {
          if (buildTriggeredRef.current || waitStateRef.current === 'building') return;
          const fm = fresh as typeof fresh & ConversationWaitMeta;
          if (fm.buildWaitState) {
            setWaitState(fm.buildWaitState);
            waitStateRef.current = fm.buildWaitState;
            setWaitReason(fm.buildWaitReason);
          }
          qc.setQueryData(['conversation', id], (old: typeof data) =>
            old ? { ...old, buildWaitState: fm.buildWaitState, buildWaitReason: fm.buildWaitReason } : fresh,
          );
        }).catch(() => undefined);
      }
      // 后端在首个用户消息时自动命名；这里同步一下标题，避免停留在「新会话」
      const cleanTitleText = parseEcosystemContext(content).text || content;
      setTitle((t) => (t === '新会话' || t === '新对话' ? cleanTitleText.replace(/\s+/g, ' ').slice(0, 20) : t));
      void qc.invalidateQueries({ queryKey: filesKey(id) });
      // 这一轮写出了文件：和 meoo 一样在右侧直接打开最后一个
      const written = splitFiles(splitNext(stripBuildMarker(answer)).body).filter((p) => p.kind === 'file' && p.done);
      const last = written[written.length - 1];
      if (last?.kind === 'file') {
        setOpenFile({ name: last.name, body: last.body });
        setFilesOpen(true);
      }
      if (wantsBuild) {
        action.current = null;
        setAsking(false);
        await startBuild({ skills: selectedSkills });
      }
    } catch (err) {
      if ((err as Error).name !== 'AbortError') {
        if (!again && selectedSkills.length) setSkills((cur) => (cur.length ? cur : selectedSkills));
        const retry = { content, skills: selectedSkills, assets: sentAssets, userId };
        setMessages((list) => list.map((m) => (m.id === assistantId ? { ...m, pending: false, error: errorMessage(err), retry } : m)));
      }
    } finally {
      if (action.current === 'ask') action.current = null;
      setAsking(false);
      if (askAbort.current === ctrl) askAbort.current = null;
      void qc.invalidateQueries({ queryKey: ['llm-quota'] });
    }
  };

  useEffect(() => {
    if (!initial || !data || initialStarted.current) return;
    initialStarted.current = true;
    // 清掉路由 history.state，避免用户刷新页面时把首轮已发送的技能和附件重新带回输入框
    navigate(location.pathname + location.search, { replace: true, state: null });
    if (!data.messages.length) {
      void send(initial.initialMessage);
    } else {
      skillsRef.current = [];
      setSkills([]);
      attachmentsRef.current = [];
      setAttachments([]);
    }
  }, [data, initial]);

  const remove = async () => {
    if (!id || busy || removing) return;
    if (!(await confirmDialog({ title: '删除这段会话？', message: '此操作不可撤销。', confirmLabel: '删除', danger: true }))) return;
    setRemoving(true);
    setActionError('');
    try {
      await api.deleteConversation(id);
      qc.removeQueries({ queryKey: ['conversation', id] });
      navigate('/create');
      toast('会话已删除。');
    } catch (err) {
      setActionError(errorMessage(err));
      setRemoving(false);
    }
  };

  const hasBrief = messages.some((m) => m.role === 'user' && m.content.trim());
  const latestSettledMsg = [...messages].reverse().find((m) => !m.pending && m.content.trim());
  const chatAwaitingConfirm =
    latestSettledMsg?.role === 'assistant' && isAssistantAwaitingConfirmation(latestSettledMsg.content);
  const composerStatus = resolveComposerStatusBadge({
    surface: 'chat',
    waitState,
    building,
    asking,
    hasApp: Boolean(data?.appId),
    materialTurns: countMaterialTurns(messages),
    awaitingConfirm: chatAwaitingConfirm,
    waitReason,
  });

  return (
    <div className={`chat-page ${filesOpen ? 'with-files' : ''}`}>
      <div className="chat-column">
      <header className="conversation-head">
        <Link to="/create" className="chat-back" aria-label="返回创造" title="返回创造">
          <Icon name="back" />
        </Link>
        <div className="conversation-title" title={title}>{title}</div>
        {type === '全栈应用' ? (
          <span
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: 4,
              fontSize: 12,
              fontWeight: 600,
              color: '#0e42d2',
              background: '#eef4ff',
              border: '1px solid #c7daff',
              borderRadius: 999,
              padding: '2px 10px',
              whiteSpace: 'nowrap',
            }}
            title="已锁定全栈应用模式（支持 Vue + Java Spring Boot / React + Express / Python / Go 独立托管）"
          >
            <Icon name="cloud" />
            全栈应用模式
          </span>
        ) : null}
        {fileCount ? (
          <button type="button" className={`conversation-files ${filesOpen ? 'active' : ''}`} aria-pressed={filesOpen} onClick={() => setFilesOpen((v) => !v)}>
            <Icon name="clip" />
            文件 {fileCount}
          </button>
        ) : null}
        <button
          type="button"
          className="conversation-delete"
          aria-label="删除会话"
          title="删除会话"
          disabled={busy || removing}
          onClick={() => void remove()}
        >
          <Icon name={removing ? 'refresh' : 'trash'} className={removing ? 'spinning' : ''} />
        </button>
      </header>

      <div className="conversation-scroll" ref={scroll}>
        <div className="conversation-stream" aria-live="polite">
          {messages.length ? <p className="conversation-disclaimer">内容由 AI 生成，可能不准确，请注意核实</p> : null}
          {isLoading ? <LoadingState label="正在恢复会话…" /> : null}
          {error ? <ErrorState message={errorMessage(error)} onRetry={() => refetch()} /> : null}
          {!isLoading && !error && !messages.length ? (
            <div className="chat-empty">
              <span className="chat-avatar"><img src="/brand.svg" alt="" /></span>
              <p>说说你想做什么。不用先选类型，我会边聊边判断，聊清楚了直接开始做。</p>
            </div>
          ) : null}
          {messages.map((message, index) =>
            message.role === 'user' ? (() => {
              const parsed = parseEcosystemContext(message.content);
              return (
              <article className="chat-msg user msg-row" key={message.id}>
                <div className="chat-msg-meta">
                  <span className="chat-avatar user" aria-hidden="true">{userName.slice(0, 1)}</span>
                  <b>{userName}</b>
                </div>
                <div className="chat-bubble">
                  {(() => {
                    const msgSkills = resolveSkillBadges(message.skillAppIds, skillNames, { loading: mySkills.isLoading });
                    return msgSkills.length ? (
                      <span className="msg-skills">
                        {msgSkills.map((k) => (
                          <span key={k.id} className="skill-chip">
                            <Icon name="book" />
                            技能 · {k.name}
                          </span>
                        ))}
                      </span>
                    ) : null;
                  })()}
                  <MessageEcosystemBadges items={parsed.items} />
                  <AssetChips assets={message.assets ?? []} />
                  {parsed.text}
                </div>
                {message.pending ? null : (
                  <div className="msg-actions">
                    {message.createdAt ? <time dateTime={message.createdAt}>{msgTime(message.createdAt)}</time> : null}
                    <button type="button" aria-label="复制消息" title="复制" onClick={() => void copyMessage(parsed.text)}>
                      <Icon name="copy" />
                      复制
                    </button>
                    <button
                      type="button"
                      aria-label="编辑消息"
                      title="放回输入框，改完再发送"
                      disabled={busy}
                      onClick={() => {
                        setPrompt(parsed.text);
                        const restored = resolveSkillBadges(message.skillAppIds, skillNames)
                          .filter((k) => k.resolved)
                          .map((k) => ({ id: k.id, name: k.name }))
                          .slice(0, MAX_SKILLS);
                        if (restored.length) setSkills(restored);
                        if (parsed.items.length) setEcosystems(parsed.items);
                        requestAnimationFrame(() => textarea.current?.focus());
                      }}
                    >
                      <Icon name="edit" />
                      编辑
                    </button>
                  </div>
                )}
              </article>
              );
            })() : (
              <article className="chat-msg assistant msg-row" key={message.id}>
                <span className="chat-avatar"><img src="/brand.svg" alt="" /></span>
                <div className="chat-body">
                  <div className="chat-msg-meta"><b>Pallas</b><span>· Auto</span></div>
                  {message.thinking ? (
                    <ThinkingBlock
                      text={message.thinking}
                      live={!!message.pending && !message.content}
                      seconds={message.thinkSeconds}
                      status={message.status}
                    />
                  ) : null}
                  {message.content ? (
                    <AnswerBody
                      text={message.content}
                      openName={filesOpen ? openFile?.name : undefined}
                      answered={messages.slice(index + 1).some((x) => x.role === 'user')}
                      disabled={busy || !!message.pending}
                      onAnswerQuestions={(reply) => void send(reply)}
                      onPreview={(f) => {
                        setOpenFile(f);
                        setFilesOpen(true);
                      }}
                    />
                  ) : null}
                  {message.pending && !(message.thinking && !message.content) ? (
                    <div className="tl-live-bar" role="status" aria-live="polite" style={{ marginTop: 10 }}>
                      <span className="tl-live-orb" aria-hidden="true" />
                      <span className="tl-live-label">
                        {message.builtApp
                          ? '正在准备进入工作台并启动创造'
                          : message.status && !message.content
                            ? message.status
                            : message.content
                              ? '正在输出中'
                              : '正在思考中'}
                      </span>
                      <span className="tl-live-dots" aria-hidden="true">
                        <i />
                        <i />
                        <i />
                      </span>
                    </div>
                  ) : null}
                  {message.stopped ? <p className="conversation-status">已停止回答{message.content ? '，上面是停止前收到的内容' : ''}。</p> : null}
                  {message.error ? (
                    <div className="inline-error msg-retry" role="alert">
                      <span>{message.error}</span>
                      {message.retry ? (
                        <button
                          type="button"
                          className="text-button"
                          disabled={busy}
                          onClick={() => {
                            const r = message.retry!;
                            void send(r.content, { skills: r.skills, assets: r.assets, replace: [r.userId, message.id] });
                          }}
                        >
                          <Icon name="refresh" /> 重试
                        </button>
                      ) : null}
                    </div>
                  ) : null}
                  {message.content && !message.pending ? (
                    <div className="msg-actions assistant-actions">
                      <button type="button" aria-label="复制消息" title="复制" onClick={() => void copyMessage(plainAnswer(splitNext(stripBuildMarker(message.content)).body))}>
                        <Icon name="copy" />
                        复制
                      </button>
                      {message.createdAt ? <time dateTime={message.createdAt}>{msgTime(message.createdAt)}</time> : null}
                    </div>
                  ) : null}
                  {message.builtApp && data?.appId ? (
                    <Link to={'/apps/' + data.appId} className="conv-app-card">
                      <span className="conv-app-icon"><Icon name="grid" /></span>
                      <span className="conv-app-info">
                        <b>{data.appName ?? '已创建应用'}</b>
                        <small>{data.appPhase === 'generating' ? '正在生成，点击查看进度' : '已创建 · 点击打开工作台'}</small>
                      </span>
                      <Icon name="arrow" />
                    </Link>
                  ) : shouldShowMissedStartRetry({
                    messages,
                    index,
                    waitState,
                    hasAppId: Boolean(data?.appId),
                    buildFailed,
                    building,
                  }) || (missedStart(messages, index, waitState) && !data?.appId && !building) ? (
                    <button
                      type="button"
                      className="conv-app-card"
                      disabled={building || Boolean(active)}
                      onClick={() => void startBuild(undefined, { manual: true })}
                    >
                      <span className="conv-app-icon"><Icon name="refresh" className={building ? 'spinning' : ''} /></span>
                      <span className="conv-app-info">
                        <b>{building ? '正在创建应用并进入工作台…' : '创建应用未完成 · 点击重试'}</b>
                        <small>{active ? `等待「${active.appName}」生成完成后可重试` : '直接基于已确认的会话方案重新创建应用'}</small>
                      </span>
                      <Icon name="arrow" />
                    </button>
                  ) : null}
                </div>
              </article>
            ),
          )}
        </div>
      </div>

      <div className="conversation-composer-wrap">
        <div className="conversation-composer-inner">
          {active ? (
            <div className="conversation-buildbar">
              <span>「{active.appName}」正在生成</span>
              <Link to={'/apps/' + active.appId} className="text-button">去查看</Link>
            </div>
          ) : null}
          <section className={`composer conversation-composer${composer.dragOver ? ' is-drag-over' : ''}`} aria-label="继续会话" {...composer.dropHandlers}>
            <ComposerDropOverlay visible={composer.dragOver} />
            {composerStatus ? (() => {
              const pal = statusPillPalette(composerStatus.tone);
              const showManualStart = !data?.appId && !building && waitState === 'ready_to_build';
              return (
                <div
                  className="conversation-composer-status"
                  data-testid="composer-status-bar"
                  role="status"
                  aria-live="polite"
                  title={waitReason ? `暂缓说明：${waitReason}` : composerStatus.detail}
                >
                  <span
                    data-testid="composer-system-status"
                    data-status-tone={composerStatus.tone}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 5,
                      fontSize: 12,
                      fontWeight: 600,
                      padding: '2px 9px',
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
                    {composerStatus.label}
                  </span>
                  {composerStatus.detail ? (
                    <span className="conversation-composer-status-detail">{composerStatus.detail}</span>
                  ) : null}
                  {showManualStart ? (
                    <button
                      type="button"
                      className="text-button conversation-composer-status-action"
                      disabled={busy || Boolean(active)}
                      onClick={() => void startBuild(undefined, { manual: true })}
                    >
                      开始生成
                    </button>
                  ) : null}
                </div>
              );
            })() : null}
            <PasteNoticeBanner notice={composer.pasteNotice} onDismiss={composer.dismissPasteNotice} />
            <textarea
              ref={textarea}
              rows={2}
              maxLength={MAX_PROMPT_CHARS}
              aria-label="继续输入消息"
              placeholder={hasBrief ? '继续补充要求，支持粘贴 Word 内容/图片或拖入文件…' : '说说你想做什么，支持粘贴 Word 内容/图片或拖入文件…'}
              value={prompt}
              onChange={(e) => {
                setPrompt(e.target.value);
                setActionError('');
                const mention = mentionAt(e.target.value, e.target.selectionStart ?? e.target.value.length);
                if (mention) setPicker({ via: 'mention', ...mention });
                else if (picker?.via === 'mention') setPicker(null);
              }}
              onPaste={composer.handlePaste}
              onKeyDown={(e) => {
                // 回车发送，Shift+Enter 换行；输入法组合中不触发
                if (e.key === 'Enter' && !e.shiftKey && !e.nativeEvent.isComposing) {
                  e.preventDefault();
                  void send();
                }
              }}
            />
            {attachments.length || composer.pending.length || skills.length || ecosystems.length || sources.length || (canUseAssistant && assistantPick) ? (
              <div className="attachments">
                <ComposerCapabilityTray
                  assistant={canUseAssistant && assistantPick ? { name: assistantPick.name, onRemove: () => setAssistantPick(null) } : null}
                  sources={sources}
                  onRemoveSource={(sid) => void changeSources(sources.filter((s) => s.id !== sid))}
                  onClearSources={() => void changeSources([])}
                  ecosystems={ecosystems}
                  onRemoveEcosystem={(eid) => setEcosystems((prev) => prev.filter((x) => x.id !== eid))}
                  onClearEcosystems={() => setEcosystems([])}
                  skills={skills}
                  onRemoveSkill={(skillId) => setSkills((list) => list.filter((s) => s.id !== skillId))}
                  onClearSkills={() => setSkills([])}
                  maxCollapsed={3}
                />
                <ComposerAttachmentList
                  assets={attachments}
                  pending={composer.pending}
                  onRemove={(assetId) => setAttachments((list) => list.filter((a) => a.id !== assetId))}
                />
              </div>
            ) : null}
            {actionError ? <p className="inline-error conversation-error" role="alert">{actionError}</p> : null}
            <div className="composer-bottom">
              <div className="composer-tools">
                <AddMenuButton
                  variant="workbench"
                  placement="top"
                  attachedCount={attachments.length + composer.pending.length}
                  maxAttachments={MAX_ATTACHMENTS}
                  onUploadFiles={composer.uploadBatch}
                />
                <ModelModeButton models={models} modes={modes} model={model} mode={mode} onModel={(m) => { modelTouched.current = true; setModel(m); }} onMode={setMode} />
                <button ref={skillBtn} type="button" className="skill-button" aria-label="选择技能" aria-expanded={picker !== null} onClick={() => setPicker(picker ? null : { via: 'button' })}>
                  <Icon name="book" /> 技能
                </button>
                <button
                  ref={ecoBtn}
                  type="button"
                  className={`skill-button${ecoBadgeCount ? ' on' : ''}`}
                  aria-label="选择企业生态能力"
                  aria-expanded={ecoOpen}
                  title="一键开启应用 AI 助手，或勾选飞书多维表格、飞书机器人、知识库 MCP 与 AGW 数据源"
                  onClick={() => setEcoOpen((v) => !v)}
                >
                  <Icon name="globe" />
                  {ecoBadgeCount ? `生态 · ${ecoBadgeCount}` : '生态'}
                </button>
              </div>
              <div className="composer-actions">
                {prompt.length > 2000 ? (
                  <span className={`composer-char-count${prompt.length > MAX_PROMPT_CHARS - 800 ? ' is-near' : ''}`}>
                    {prompt.length.toLocaleString()} / {MAX_PROMPT_CHARS.toLocaleString()}
                  </span>
                ) : null}
                {asking ? (
                  <button type="button" className="send-button chat-send is-stop" aria-label="停止回答" title="停止回答" disabled={!stopArmed} onClick={stopAsk}>
                    <Icon name="stop" />
                  </button>
                ) : (
                  <button
                    type="button"
                    className="send-button chat-send"
                    aria-label="发送消息"
                    title={composer.uploading || waitingUpload ? '点击后将在附件上传完成时自动发送' : '发送消息'}
                    disabled={(!prompt.trim() && !attachments.length && !composer.pending.length) || busy || waitingUpload}
                    onClick={() => void send()}
                  >
                    <Icon name={building || composer.uploading || waitingUpload ? 'refresh' : 'send'} className={building || composer.uploading || waitingUpload ? 'spinning' : ''} />
                  </button>
                )}
              </div>
            </div>
          </section>
        </div>
      </div>
      </div>
      {filesOpen && id ? <ChatFilesPanel conversationId={id} open={openFile} onOpen={setOpenFile} onClose={() => setFilesOpen(false)} /> : null}

      <SkillPicker
        open={picker !== null}
        anchor={picker?.via === 'mention' ? textarea : skillBtn}
        picked={skills}
        mentionQuery={picker?.via === 'mention' ? picker.query : null}
        onClose={() => setPicker(null)}
        onPick={(skill) => {
          if (picker?.via === 'mention') {
            const end = picker.start + 1 + picker.query.length;
            setPrompt((text) => text.slice(0, picker.start) + text.slice(end));
            setTimeout(() => {
              textarea.current?.focus();
              textarea.current?.setSelectionRange(picker.start, picker.start);
            }, 0);
          }
          setSkills((list) => [...list, skill]);
          setPicker(null);
        }}
      />
      <EcosystemPickerModal
        open={ecoOpen}
        anchor={ecoBtn}
        onClose={() => setEcoOpen(false)}
        selected={ecosystems}
        onToggle={toggleEco}
        onClearEcosystems={() => setEcosystems([])}
        pickedSourceIds={sources.map((s) => s.id)}
        onPickSource={(s) => void changeSources(sources.some((x) => x.id === s.id) ? sources : [...sources, { id: s.id, name: s.name }])}
        onRemoveSource={(sid) => void changeSources(sources.filter((s) => s.id !== sid))}
        onClearSources={() => void changeSources([])}
        assistantEnabled={canUseAssistant && Boolean(assistantPick)}
        assistantPresetId={canUseAssistant ? assistantPick?.presetId : undefined}
        onToggleAssistant={
          canUseAssistant
            ? (enabled, preset) => {
                if (!enabled) setAssistantPick(null);
                else setAssistantPick({ presetId: preset?.id || 'builtin-default', name: preset?.name || 'Pallas 应用助手' });
              }
            : undefined
        }
      />
    </div>
  );
}
