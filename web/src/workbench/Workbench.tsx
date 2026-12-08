import { Suspense, useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate, useParams } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import { qk, useApp, useInvalidateApp, useVersions } from '../api/queries';
import { useTaskStream, waitForTask } from '../api/sse';
import { isScriptApp, isServiceApp, isSkillApp, isTerminal, type Message, type Task, type Version } from '../api/types';
import { getAppDualStatus } from '../lib/appStatus';
import { Icon, kindIcon } from '../lib/icons';
import { copyText, downloadUrl } from '../lib/format';
import { toast, useChat } from '../lib/store';
import { LoadingState, PageGuideState } from '../components/EmptyState';
import { Modal } from '../components/Modal';
import { Select } from '../components/Select';
import { RenameModal } from '../components/RenameModal';
import { LiveRollbackModal, RestoreModal, VersionSheet } from '../components/Versions';
import { ChatEditBar, ElementTagPill, ManualBottomBar, SavedCard, type BusyInfo } from '../editor/ModeOverlays';
import { CreatingStage } from './CreatingStage';
import { AppRail } from '../components/LightLayout';
import { HelpPanel } from '../components/HelpPanel';
import { ManualPanel } from '../editor/ManualPanel';
import { submitCodeEdits, useCode } from '../lib/codeStore';
import { useVisualEditor } from '../editor/useVisualEditor';
import { ChatPanel } from './ChatPanel';
import { ConfirmCard } from './ConfirmCard';
import { billingOf, useModelList } from '../components/ComposerPopovers';
import { CloudPane, FilesPane } from './Panes';
import { ServiceRuntimePane } from './ServiceRuntimePane';
import {
  appendQueryParam,
  buildPreviewErrorFixPrompt,
  executePreviewRefresh,
  hasPreviewAuthExpiredError,
  isMixedContentPreview,
  resolveMixedPreviewState,
  shouldAutoRefreshServicePreview,
  withCacheBust,
  type PreviewRuntimeError,
} from './previewHelpers';
import { ScriptRunnerPane } from './ScriptRunnerPane';
import { LiveWorkspaceDock } from './LiveWorkspaceDock';
import { SetupBanner } from './SetupBanner';
import { PublishModal } from './PublishModal';
import { HandoverVerifyModal } from './HandoverVerifyModal';
import { SkillhubModal } from './SkillhubModal';
import { Pet } from '../components/Pet';
import { ErrorBoundary, retryableLazy } from '../components/ErrorBoundary';
import { PREVIEW_RESOLUTION_OPTIONS, usePreviewViewport } from '../hooks/usePreviewViewport';

const CodePane = retryableLazy(() => import('./CodePane').then((m) => ({ default: m.CodePane })));

type Tab = 'code' | 'preview' | 'run' | 'files' | 'cloud' | 'service';

/** 预览地址能不能打开：同源或 /p/ 静态预览网关时看真实状态码（区分 401 令牌过期）；其他跨域仅确认网络可达 */
async function probePreviewDetail(src: string): Promise<'ok' | 'auth_expired' | 'error'> {
  try {
    const url = new URL(src, window.location.href);
    const sameOrigin = url.origin === window.location.origin;
    const isStaticPreview = url.pathname.startsWith('/p/');
    const res = isStaticPreview
      ? await fetch(url, { cache: 'no-store', credentials: 'omit' })
      : await fetch(url, { cache: 'no-store', credentials: 'include', ...(sameOrigin ? {} : { mode: 'no-cors' as const }) });
    if (!sameOrigin && !isStaticPreview) return 'ok';
    if (res.status === 401) return 'auth_expired';
    return res.ok ? 'ok' : 'error';
  } catch {
    return 'error';
  }
}
type ModalKind = null | 'skillhub' | 'rename' | 'versions' | 'publish' | 'download' | 'more' | 'routes' | 'handover';

const finishToast: Record<string, string> = {
  plan: '创造计划已就绪，确认后就可以开始。',
  generate: '应用已生成，好想法正在发生。',
  modify: '修改已完成，并保存为新版本。',
  visual_save: '编辑已保存为新版本。',
  import: '导入部署完成。',
  code_save: '代码修改已保存为新版本。',
};

export function WorkbenchRoute() {
  const { id } = useParams();
  return <Workbench key={id} id={id!} />;
}

function Workbench({ id }: { id: string }) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const invalidate = useInvalidateApp();
  const appQ = useApp(id);
  const app = appQ.data;
  const { models: modelList } = useModelList();
  const versionsQ = useVersions(id, !!app?.currentVersion);
  const versions = useMemo(() => versionsQ.data ?? [], [versionsQ.data]);

  const [tab, setTab] = useState<Tab>('preview');
  const [serviceEnvTick, setServiceEnvTick] = useState(0);
  const skill = app ? isSkillApp(app) : false;
  const script = app ? isScriptApp(app) : false;
  const service = app ? isServiceApp(app) : false;
  const mainTab: Tab = skill ? 'code' : script ? 'run' : 'preview';
  // 技能包默认打开「代码」，无页面脚本默认打开「在线运行」
  useEffect(() => {
    if (skill) setTab('code');
    else if (script) setTab('run');
  }, [skill, script, app?.id]);
  useEffect(() => {
    if (skill && (tab === 'cloud' || tab === 'run' || tab === 'service' || tab === 'preview')) setTab('code');
    else if (script && (tab === 'cloud' || tab === 'preview' || tab === 'service')) setTab('run');
    else if (service && tab === 'cloud') setTab('service');
    else if (!service && tab === 'service') setTab('preview');
  }, [skill, script, service, tab]);
  // 时间线 / 消息里的「在代码中打开」「查看改动」：切到代码页
  useEffect(() => {
    const openCode = () => setTab('code');
    const openChanges = (e: Event) => {
      const vid = (e as CustomEvent<{ versionId?: string | null }>).detail?.versionId;
      setTab('code');
      useCode.getState().openChanges(vid ?? null);
    };
    const openVersions = () => {
      setVersionSheetTab('versions');
      setModal('versions');
    };
    window.addEventListener('zhiye:open-code', openCode);
    window.addEventListener('zhiye:open-changes', openChanges as EventListener);
    window.addEventListener('zhiye:open-versions', openVersions);
    return () => {
      window.removeEventListener('zhiye:open-code', openCode);
      window.removeEventListener('zhiye:open-changes', openChanges as EventListener);
      window.removeEventListener('zhiye:open-versions', openVersions);
    };
  }, []);
  const [maximized, setMaximized] = useState(false);
  // 右侧面板可以整块收起，把宽度让给对话（对照 meoo 的预览收缩）
  const [previewCollapsed, setPreviewCollapsed] = useState(false);
  const [liveDockOpen, setLiveDockOpen] = useState(false);
  const [chatWidth, setChatWidth] = useState<number | null>(() => {
    try {
      const saved = Number(localStorage.getItem('zhiye.wb.chatWidth'));
      return Number.isFinite(saved) && saved >= 260 && saved <= 640 ? saved : null;
    } catch {
      return null;
    }
  });
  const startChatResize = (e: React.MouseEvent) => {
    e.preventDefault();
    const startX = e.clientX;
    const bodyEl = (e.currentTarget as HTMLElement).parentElement;
    const leftEl = bodyEl?.firstElementChild as HTMLElement | null;
    const startW = chatWidth ?? (leftEl ? Math.round(leftEl.getBoundingClientRect().width) : 380);
    document.body.classList.add('is-resizing-h');
    const onMove = (ev: MouseEvent) => {
      const maxW = Math.min(640, Math.round(window.innerWidth * 0.52));
      const next = Math.max(260, Math.min(maxW, startW + (ev.clientX - startX)));
      setChatWidth(next);
    };
    const onUp = () => {
      document.body.classList.remove('is-resizing-h');
      window.removeEventListener('mousemove', onMove);
      window.removeEventListener('mouseup', onUp);
      setChatWidth((cur) => {
        try {
          if (cur != null) localStorage.setItem('zhiye.wb.chatWidth', String(cur));
        } catch {}
        return cur;
      });
    };
    window.addEventListener('mousemove', onMove);
    window.addEventListener('mouseup', onUp);
  };
  const [editMode, setEditMode] = useState<null | 'chat' | 'manual'>(null);
  const [previewVersionId, setPreviewVersionId] = useState<string | null>(null);
  const previewVersion = useMemo(
    () => (previewVersionId ? versions.find((v) => v.id === previewVersionId) ?? null : null),
    [previewVersionId, versions],
  );
  const [refreshKey, setRefreshKey] = useState(0);
  const [refreshNonce, setRefreshNonce] = useState(0);
  const [previewAuthExpired, setPreviewAuthExpired] = useState(false);
  const bumpPreviewFrame = useCallback(() => {
    setRefreshNonce(Date.now());
    setRefreshKey((k) => k + 1);
  }, []);
  /** 预览身份：作者（管理员）/ 普通员工 / 未登录 / 指定成员（member:<loginName>），用来试菜单与数据权限 */
  const [previewAs, setPreviewAs] = useState<string>('admin');
  const [modal, setModal] = useState<ModalKind>(null);
  const [versionSheetTab, setVersionSheetTab] = useState<'versions' | 'releases' | 'checkpoints'>('versions');
  const [restoreTarget, setRestoreTarget] = useState<Version | null>(null);
  const [rollbackTarget, setRollbackTarget] = useState<Version | null>(null);
  const handoverPreviewQ = useQuery({
    queryKey: ['handover-preview', id],
    queryFn: () => api.appHandoverPreview(id),
    enabled: Boolean(app?.currentVersion && !skill && !script),
    staleTime: 60_000,
    retry: false,
  });
  const handoverNeedsReauth = Boolean(handoverPreviewQ.data?.requiresReauth);
  const [cloudTarget, setCloudTarget] = useState<{ section?: 'db' | 'files' | 'functions' | 'access'; dbTab?: 'data' | 'policy' | 'snapshots'; tick: number }>({ tick: 0 });
  const [trackedId, setTrackedId] = useState<string | null>(null);
  const dismissedIdsRef = useRef<Set<string>>(new Set());
  // 手动微调「应用」产生的 visual_save 任务：成功弹出「修改已保存」，失败把 runner 的说明显示在底部条
  const [visualTaskId, setVisualTaskId] = useState<string | null>(null);
  const visualTaskRef = useRef<{ id: string; resolve: (t: Task) => void } | null>(null);
  const [savedCard, setSavedCard] = useState(false);
  const frameRef = useRef<HTMLIFrameElement>(null);

  // 深色工作台 + 切换应用时清掉上一个应用的元素上下文
  useEffect(() => {
    document.body.classList.add('studio-mode');
    dismissedIdsRef.current.clear();
    useChat.getState().resetFor(id);
    useCode.getState().resetFor(id);
    const restored = useCode.getState().restored;
    if (restored) {
      useCode.setState({ restored: 0 });
      toast(`上次有 ${restored} 个文件没保存，已为你保留，可以在「代码」里继续保存或重置。`);
    }
    return () => document.body.classList.remove('studio-mode');
  }, [id]);

  // 任务跟踪：优先进行中的任务；否则展示最近一次仍可继续/可重试且未被放弃的停止/失败任务
  const activeId = app?.activeTask?.id ?? null;
  const [historicalId, setHistoricalId] = useState<string | null>(null);
  useEffect(() => {
    if (activeId) {
      setTrackedId(activeId);
      setHistoricalId(null);
    }
  }, [activeId]);
  const tasksQ = useQuery({
    queryKey: qk.appTasks(id),
    queryFn: () => api.appTasks(id),
    enabled: !!app && !activeId && trackedId === null,
    staleTime: 30_000,
  });
  useEffect(() => {
    if (trackedId || activeId || !tasksQ.data?.length || !app) return;
    const latest = [...tasksQ.data].sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0];
    const newerThanVersion = !app.currentVersion || latest.createdAt > app.currentVersion.createdAt;
    const actionable =
      !latest.discarded &&
      !dismissedIdsRef.current.has(latest.id) &&
      (latest.status === 'PAUSED' ||
        (latest.status === 'CANCELLED' && (latest.resumable || latest.retryable)) ||
        (latest.status === 'FAILED' && (latest.retryable || latest.resumable || latest.error?.code === 'PAUSED')));
    if (actionable && newerThanVersion) {
      setTrackedId(latest.id);
      setHistoricalId(latest.id);
    }
  }, [tasksQ.data, trackedId, activeId, app]);
  const taskId = activeId ?? trackedId;
  const isHistoricalTask = !!taskId && taskId === historicalId && !activeId;

  const cloudQ = useQuery({ queryKey: ['cloud', id], queryFn: () => api.cloudStatus(id!), enabled: !!id && !!app && !isSkillApp(app) });
  const cloudOn = cloudQ.data?.enabled ?? false;
  const storageOn = cloudQ.data?.storageEnabled ?? cloudOn;
  const accessQ = useQuery({
    queryKey: ['access', id],
    queryFn: () => api.access(id!),
    enabled: !!id && !!app && !isSkillApp(app) && !isScriptApp(app),
    staleTime: 30_000,
  });
  const hasRbacMenus = (accessQ.data?.declaredMenus?.length ?? 0) + (accessQ.data?.rbac?.menus?.length ?? 0) > 0;
  const showIdentityPicker = cloudOn || hasRbacMenus;
  const previewIdentityOptions = useMemo(() => {
    const base: { value: string; label: string; hint: string }[] = [
      { value: 'admin', label: '作者', hint: '以管理员身份预览（全部菜单与数据）' },
      { value: 'member', label: '员工', hint: '以普通员工视角预览数据权限效果' },
      { value: 'anon', label: '未登录', hint: '以未登录访客视角预览' },
    ];
    const acc = accessQ.data;
    if (!acc) return base;
    const grants = acc.rbac?.memberGrants ?? {};
    const menuLabelMap = new Map<string, string>();
    for (const m of acc.declaredMenus ?? []) menuLabelMap.set(m.key, m.label);
    for (const m of acc.rbac?.menus ?? []) menuLabelMap.set(m.key, m.label);
    const logins = [...new Set([...(acc.members ?? []), ...Object.keys(grants)])];
    for (const login of logins) {
      const g = grants[login];
      const ms = (g?.menus ?? []).map((k) => menuLabelMap.get(k) ?? k);
      const rs = g?.roles ?? [];
      const summary = [...ms, ...rs.map((r) => `角色:${r}`)].join('、');
      base.push({
        value: `member:${login}`,
        label: `以成员预览：${login}`,
        hint: summary ? `权限：${summary}` : '未分配菜单权限（仅基础访问）',
      });
    }
    return base;
  }, [accessQ.data]);
  const serviceStatusQ = useQuery({
    queryKey: ['service-status', id],
    queryFn: () => api.serviceStatus(id!),
    enabled: !!id && !!app && isServiceApp(app),
    refetchInterval: (q) => (q.state.data?.status === 'building' || q.state.data?.previewStatus === 'building' ? 4000 : 15000),
  });
  const baseFrameSrc = previewVersion ? previewVersion.previewUrl : (app?.previewUrl ?? null);
  const frameSrc = baseFrameSrc && showIdentityPicker && previewAs !== 'admin' ? appendQueryParam(baseFrameSrc, '__as', previewAs) : baseFrameSrc;
  // 单体服务从 building 切换为 running / previewReady 时自动刷新右侧预览 iframe（并刷新应用预览令牌）
  const prevServiceStateRef = useRef<{ status?: string | null; previewStatus?: string | null } | null>(null);
  useEffect(() => {
    if (!service || !serviceStatusQ.data) return;
    const cur = {
      status: serviceStatusQ.data.status,
      previewStatus: serviceStatusQ.data.previewStatus,
      previewReady: serviceStatusQ.data.previewReady,
    };
    const prev = prevServiceStateRef.current;
    prevServiceStateRef.current = { status: cur.status, previewStatus: cur.previewStatus };
    if (shouldAutoRefreshServicePreview(prev, cur)) {
      void qc.invalidateQueries({ queryKey: qk.app(id) });
      bumpPreviewFrame();
      toast('服务已构建就绪，已自动刷新预览。');
    }
  }, [service, serviceStatusQ.data?.status, serviceStatusQ.data?.previewStatus, serviceStatusQ.data?.previewReady, id, qc, bumpPreviewFrame]);
  // 主站为 HTTPS 而应用站点运行在 HTTP（例如公司仅有一张 *.csot.tcl.com 证书、二级站点走 HTTP）时，
  // 浏览器会拦截 HTTPS 页面内嵌 HTTP iframe（Mixed Content），改为展示带真实服务状态的新标签页引导卡
  const mixedContentPreview = isMixedContentPreview(typeof window !== 'undefined' ? window.location.protocol : 'http:', frameSrc);
  const mixedPreviewView = useMemo(
    () =>
      resolveMixedPreviewState({
        serviceStatus: serviceStatusQ.data?.status ?? app?.service?.status,
        previewStatus: serviceStatusQ.data?.previewStatus ?? app?.service?.previewStatus,
        liveReady: serviceStatusQ.data?.liveReady ?? app?.service?.liveReady,
        previewReady: serviceStatusQ.data?.previewReady ?? app?.service?.previewReady,
        lastError: serviceStatusQ.data?.lastError ?? app?.service?.lastError,
        isLoading: service && serviceStatusQ.isLoading && !app?.service,
      }),
    [service, serviceStatusQ.data, serviceStatusQ.isLoading, app?.service],
  );
  // 支持同一工作空间跨应用并行任务（默认上限由服务端 QuotaService 兜底），单应用仍串行防冲突
  const lockedEarly = !!app?.activeTask && !isTerminal(app.activeTask.status);
  const vp = usePreviewViewport('auto');
  const openTab = (value: Tab) => {
    setTab(value);
  };
  // 页签的键盘操作：左右方向键切到相邻页签，Home / End 到首尾（焦点和选中一起走）
  const onTabKey = (e: React.KeyboardEvent<HTMLDivElement>) => {
    if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(e.key)) return;
    const tabs = [...e.currentTarget.querySelectorAll<HTMLButtonElement>('[role="tab"]')];
    const i = tabs.indexOf(document.activeElement as HTMLButtonElement);
    if (i < 0) return;
    e.preventDefault();
    const next = e.key === 'Home' ? 0 : e.key === 'End' ? tabs.length - 1 : (i + (e.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length;
    tabs[next].focus();
    tabs[next].click();
  };
  // 刷新预览：混合内容模式仅刷新控制面真实服务状态（绝不无提示弹窗）；普通预览先探测再刷 iframe
  const [refreshing, setRefreshing] = useState(false);
  const [frameLoading, setFrameLoading] = useState(false);
  const frameKey = frameSrc ? `${frameSrc}#${refreshKey}` : null;
  useEffect(() => {
    if (frameKey && !mixedContentPreview) setFrameLoading(true);
    else setFrameLoading(false);
  }, [frameKey, mixedContentPreview]);
  const refreshPreview = async () => {
    if (!frameSrc || refreshing) return;
    setRefreshing(true);
    try {
      let authExpiredHit = false;
      await executePreviewRefresh({
        frameSrc,
        mixedContent: mixedContentPreview,
        probe: async (src) => {
          const probeRes = await probePreviewDetail(withCacheBust(src, Date.now()) ?? src);
          if (probeRes === 'auth_expired') {
            authExpiredHit = true;
            setPreviewAuthExpired(true);
            await Promise.all([
              qc.refetchQueries({ queryKey: qk.app(id) }),
              qc.refetchQueries({ queryKey: qk.versions(id) }),
            ]);
            setPreviewAuthExpired(false);
            bumpPreviewFrame();
            toast('预览访问令牌已过期（HTTP 401，有效期 30 分钟），已自动重新签发并刷新预览。');
            return false;
          }
          if (probeRes === 'ok') setPreviewAuthExpired(false);
          return probeRes === 'ok';
        },
        openExternal,
        bumpFrame: bumpPreviewFrame,
        refreshMixedStatus: async () => {
          const [, svcRes] = await Promise.all([
            qc.invalidateQueries({ queryKey: qk.app(id) }),
            service ? serviceStatusQ.refetch() : Promise.resolve(null),
          ]);
          const latest = svcRes?.data ?? serviceStatusQ.data;
          return resolveMixedPreviewState({
            serviceStatus: latest?.status ?? app?.service?.status,
            previewStatus: latest?.previewStatus ?? app?.service?.previewStatus,
            liveReady: latest?.liveReady ?? app?.service?.liveReady,
            previewReady: latest?.previewReady ?? app?.service?.previewReady,
            lastError: latest?.lastError ?? app?.service?.lastError,
            isLoading: false,
          });
        },
        notify: (msg, tone) => {
          if (authExpiredHit) return;
          toast(msg, tone === 'error' ? 'error' : undefined);
        },
      });
    } finally {
      setRefreshing(false);
    }
  };
  // 预览运行异常捕获（由 editor-bridge 通过 postMessage 上报：JS/Promise/资源/console.error/接口 4xx/5xx）
  const [previewErrors, setPreviewErrors] = useState<PreviewRuntimeError[]>([]);
  const [previewErrExpanded, setPreviewErrExpanded] = useState(false);
  const [fixingPreviewErr, setFixingPreviewErr] = useState(false);
  const resetBridgeErrors = useCallback(() => {
    const win = frameRef.current?.contentWindow;
    if (win) win.postMessage({ channel: 'zhiye-editor', type: 'reset-errors' }, '*');
  }, []);
  const dismissPreviewErrors = useCallback(() => {
    setPreviewErrors([]);
    setPreviewErrExpanded(false);
    setPreviewAuthExpired(false);
    resetBridgeErrors();
  }, [resetBridgeErrors]);
  useEffect(() => {
    const onMsg = (e: MessageEvent) => {
      if (!frameRef.current?.contentWindow || e.source !== frameRef.current.contentWindow) return;
      const d = e.data;
      if (!d || d.channel !== 'zhiye-editor' || d.type !== 'runtime-error' || !d.message) return;
      setPreviewErrors((prev) => {
        if (prev.length >= 10 || prev.some((x) => x.kind === d.kind && x.message === d.message)) return prev;
        return [
          ...prev,
          {
            kind: String(d.kind || 'js'),
            message: String(d.message),
            source: d.source ? String(d.source) : undefined,
            line: Number(d.line) || undefined,
            detail: d.detail ? String(d.detail) : undefined,
            url: d.url ? String(d.url) : undefined,
            method: d.method ? String(d.method) : undefined,
            status: typeof d.status === 'number' ? d.status : undefined,
            responseSnippet: d.responseSnippet ? String(d.responseSnippet) : undefined,
            route: d.route ? String(d.route) : undefined,
          },
        ];
      });
    };
    window.addEventListener('message', onMsg);
    return () => window.removeEventListener('message', onMsg);
  }, []);

  const sendPreviewErrorsToAi = async () => {
    if (!app || !previewErrors.length || fixingPreviewErr) return;
    const prompt = buildPreviewErrorFixPrompt(previewErrors, { previewAs, cloudOn });
    if (busyHere || blocked.otherApp) {
      if (useChat.getState().draft.trim()) {
        const copied = await copyText(prompt);
        toast(
          copied
            ? '当前有任务运行中且输入框有未发送草稿，未覆盖你的草稿；报错详情已复制到剪贴板。'
            : '当前有任务运行中且输入框有未发送草稿，未覆盖你的草稿；请先处理草稿后再发送报错修复。',
        );
      } else {
        useChat.getState().setDraft(prompt);
        toast('当前有任务运行中，已把报错详情填入左侧输入框。');
      }
      return;
    }
    setFixingPreviewErr(true);
    try {
      const ok = await beforeTask();
      if (!ok) return;
      const selectedModel = app.model ?? 'auto';
      const billing = billingOf(modelList, selectedModel);
      const res = await api.sendMessage(app.id, {
        content: prompt,
        model: selectedModel,
        ...(billing ? { billingType: billing } : {}),
      });
      dismissPreviewErrors();
      onTaskStarted(res.task);
      toast('已把预览报错交给 AI 定位修复。');
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setFixingPreviewErr(false);
    }
  };

  const editor = useVisualEditor(app, frameRef, frameSrc ? `${frameSrc}#${refreshKey}` : null, editMode === 'manual', lockedEarly);
  const [codeChoice, setCodeChoice] = useState<null | { resolve: (go: boolean) => void; saving: boolean; error: string }>(null);
  const editorRef = useRef(editor);
  editorRef.current = editor;

  // 对话修改模式下，将预览画布选中的蓝色高亮元素实时同步到左侧主输入框（elementContext），避免用户打在左栏时丢失元素上下文
  const syncedVisualKeyRef = useRef<string | null>(null);
  useEffect(() => {
    if (editMode === 'chat' && editor.selection) {
      const nextCtx = editor.toContext(editor.selection);
      if (nextCtx) {
        syncedVisualKeyRef.current = `${nextCtx.loc}#${nextCtx.instanceIndex ?? ''}`;
        useChat.getState().setElementContext(nextCtx);
      }
    } else if (syncedVisualKeyRef.current !== null) {
      syncedVisualKeyRef.current = null;
      useChat.getState().setElementContext(null);
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [editMode, editor.selection, app?.id, app?.currentVersion?.id]);

  // 新版本到达（任务成功、恢复、其他标签页）：刷新预览，清掉选中和元素上下文，草稿由编辑器重新读取
  const versionKey = app?.currentVersion?.id ?? null;
  const lastVersion = useRef<string | null>(null);
  useEffect(() => {
    if (!versionKey) return;
    if (lastVersion.current && lastVersion.current !== versionKey) {
      bumpPreviewFrame();
      const chat = useChat.getState();
      if (chat.elementContext) {
        chat.setElementContext(null);
        if (chat.draft.trim()) chat.setHint('页面已更新，请重新选择元素');
      }
    }
    lastVersion.current = versionKey;
  }, [versionKey, bumpPreviewFrame]);

  const onFinished = useCallback(
    async (task: Task) => {
      invalidate(id);
      void qc.invalidateQueries({ queryKey: ['files'] });
      void qc.invalidateQueries({ queryKey: qk.activeTask });
      void qc.invalidateQueries({ queryKey: ['llm-quota'] });
      if (visualTaskRef.current?.id === task.id) {
        visualTaskRef.current.resolve(task);
        visualTaskRef.current = null;
        setVisualTaskId(null);
      }
      if (task.type === 'code_save') {
        const code = useCode.getState();
        if (code.savingTaskId === task.id || !code.savingTaskId) {
          code.setSaving(null);
          if (task.status === 'SUCCEEDED') code.discard();
          else code.setError(task.error?.message || (task.status === 'CANCELLED' ? '代码保存已停止，修改仍保留。' : '代码修改没有保存成功，修改仍保留。'));
        }
        void qc.invalidateQueries({ queryKey: ['file'] });
      }
      if (task.status === 'SUCCEEDED') {
        if (task.type === 'visual_save') setSavedCard(true);
        else toast(finishToast[task.type] ?? '任务已完成。');
        if (task.type === 'modify' || task.type === 'visual_save' || task.type === 'code_save' || task.type === 'generate') {
          await qc.refetchQueries({ queryKey: qk.app(id) });
          void editorRef.current.reloadDraft({ silent: true });
        }
        setPreviewVersionId(null);
      } else if (task.status === 'FAILED') {
        toast(task.error?.message || '任务没有完成，可以重试。', 'error');
      } else if (task.status === 'CANCELLED') {
        toast(
          task.type === 'clone' && task.retryable
            ? '模板复刻已停止，应用已保留。可点击「重新复刻」继续完成。'
            : task.resumable
              ? '已停止，进度已保存。可点「继续」接着做、点「放弃」清除，或直接发新需求。'
              : '已停止。',
        );
      }
    },
    [id, invalidate, qc],
  );
  const stream = useTaskStream(taskId, onFinished, { historical: isHistoricalTask });
  // 方案 A 实时草稿预览：任务执行中一旦产出可渲染预览（静态页写入 / 前端轻量增量构建），右侧立即呈现并随进度自动刷新
  const liveDraft =
    !previewVersion &&
    !isHistoricalTask &&
    !skill &&
    !script &&
    !service &&
    !!stream.draftPreview &&
    (!stream.status || !isTerminal(stream.status));
  const rawDisplayFrameSrc = liveDraft
    ? appendQueryParam(stream.draftPreview!.url, '_rev', String(stream.draftPreview!.rev))
    : frameSrc;
  const displayFrameSrc = withCacheBust(rawDisplayFrameSrc, refreshNonce);
  const displayFrameKey = liveDraft
    ? `draft:${stream.draftPreview!.url}:${stream.draftPreview!.rev}#${refreshKey}`
    : frameKey;
  useEffect(() => {
    setPreviewErrors([]);
    setPreviewErrExpanded(false);
    setPreviewAuthExpired(false);
  }, [displayFrameKey]);

  // 写文件 / 改文件的工具调用结束时刷新文件树（只读已有版本的文件；没有版本时显示生成中）
  const writesDone = stream.tools.filter((t) => t.state === 'end' && /write|edit|create|patch|写|改|创建|修改|新建/i.test(t.name + ' ' + t.summary)).length;
  useEffect(() => {
    if (!writesDone) return;
    void qc.invalidateQueries({ queryKey: ['files'] });
  }, [writesDone, qc]);

  const onTaskStarted = useCallback(
    (t: Task) => {
      setHistoricalId(null);
      setTrackedId(t.id);
      qc.setQueryData(qk.app(id), (old: typeof app) => {
        if (!old) return old;
        const nextPhase =
          !isTerminal(t.status) && (t.type === 'generate' || t.type === 'clone')
            ? 'generating'
            : !isTerminal(t.status) && t.type === 'plan'
              ? 'planning'
              : old.phase;
        return {
          ...old,
          phase: nextPhase,
          activeTask: isTerminal(t.status) ? null : { id: t.id, type: t.type, status: t.status },
        };
      });
      invalidate(id);
    },
    [id, invalidate, qc],
  );

  const onDismissTask = useCallback(
    (tid: string) => {
      dismissedIdsRef.current.add(tid);
      setTrackedId((cur) => (cur === tid ? null : cur));
      setHistoricalId((cur) => (cur === tid ? null : cur));
      qc.setQueryData<Task[]>(qk.appTasks(id), (old) =>
        old ? old.map((t) => (t.id === tid ? { ...t, discarded: true, resumable: false, retryable: false } : t)) : old,
      );
      invalidate(id);
    },
    [id, invalidate, qc],
  );

  const onCancelRequested = useCallback(
    (tid: string, nextStatus: Task['status'] = 'CANCELLING') => {
      qc.setQueryData(qk.app(id), (old: typeof app) =>
        old && old.activeTask?.id === tid ? { ...old, activeTask: isTerminal(nextStatus) ? null : { ...old.activeTask, status: nextStatus } } : old,
      );
    },
    [id, qc],
  );

  // 生成中但暂时拿不到 activeTask 时，低频刷新应用状态（不用于进度展示）
  const phase = app?.phase;
  useEffect(() => {
    if (!(phase === 'planning' || phase === 'generating') || activeId) return;
    const t = setInterval(() => void qc.invalidateQueries({ queryKey: qk.app(id) }), 4000);
    return () => clearInterval(t);
  }, [phase, activeId, id, qc]);

  // 离开预览页签或查看历史版本时退出选择模式（草稿保留）
  useEffect(() => {
    if ((tab !== 'preview' || previewVersion) && editorRef.current.enabled) editorRef.current.setEnabled(false);
  }, [tab, previewVersion]);
  // 编辑桥关闭（如页面不可编辑）时同步退出模式
  useEffect(() => {
    if (!editor.enabled && editMode) setEditMode(null);
  }, [editor.enabled, editMode]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (e.key !== 'Escape' || modal) return;
      if (editorRef.current.selection) editorRef.current.clearSelection();
      else setMaximized(false);
    };
    window.addEventListener('keydown', onKey);
    return () => window.removeEventListener('keydown', onKey);
  }, [modal]);

  if (appQ.isLoading)
    return (
      <Shell>
        <LoadingState label="正在打开应用…" />
      </Shell>
    );
  const appStatus = (appQ.error as { status?: number } | null)?.status;
  if ((!app && appQ.error && appStatus !== 404))
    return (
      <Shell>
        <PageGuideState
          tone="error"
          badge="加载异常"
          icon="alert"
          title="暂时没能打开这个应用"
          desc={errorMessage(appQ.error)}
          primaryAction={{ label: '重新加载', icon: 'refresh', onClick: () => void appQ.refetch() }}
          secondaryAction={{ label: '返回应用列表', icon: 'grid', onClick: () => navigate('/apps') }}
        />
      </Shell>
    );
  if (!app || appStatus === 404)
    return (
      <Shell>
        <PageGuideState
          tone="notfound"
          badge="404 · 应用不可访问"
          icon="grid"
          title="这个应用暂时找不到了"
          desc="它可能已被移入回收站、永久清理，或当前账号暂无访问权限。你可以回到应用列表继续工作，或直接新建一个应用。"
          primaryAction={{ label: '返回应用列表', icon: 'grid', onClick: () => navigate('/apps') }}
          secondaryAction={{ label: '去创造新应用', icon: 'plus', onClick: () => navigate('/create') }}
          footerHint="误删了应用？"
          footerAction={{ label: '去「历史 · 回收站」找回 →', onClick: () => navigate('/history') }}
        />
      </Shell>
    );

  const ready = app.phase === 'ready' && !!app.currentVersion;
  // 支持跨应用并行（工作空间并发上限由服务端控制），仅锁定本应用的进行中任务
  const busyHere = !!app.activeTask && !isTerminal(app.activeTask.status);
  const blocked: BusyInfo = { busy: busyHere, otherApp: null };
  const goApp = (appId: string) => navigate('/apps/' + appId);
  const draftCount = editor.patches.length;

  /**
   * 所有会启动任务的操作之前调用：
   * 1. 代码页有未保存修改 → 让用户选择「先保存代码再继续」或「放弃代码修改并继续」；
   * 2. 等待手动微调草稿的防抖写入完成，保证最后一次修改不丢。
   */
  const beforeTask = async (opts: { checkCode?: boolean } = {}): Promise<boolean> => {
    const checkCode = opts.checkCode ?? true;
    if (checkCode && Object.keys(useCode.getState().edits).length) {
      const go = await new Promise<boolean>((resolve) => setCodeChoice({ resolve, saving: false, error: '' }));
      if (!go) return false;
    }
    try {
      await editor.flush();
    } catch {
      return false;
    }
    return true;
  };

  const saveCodeThenContinue = async () => {
    if (!codeChoice || !app.currentVersion) return;
    setCodeChoice({ ...codeChoice, saving: true, error: '' });
    try {
      const task = await submitCodeEdits(app.id, app.currentVersion.id);
      if (!task) {
        codeChoice.resolve(true);
        setCodeChoice(null);
        return;
      }
      onTaskStarted(task);
      const final = await waitForTask(task.id);
      if (final.status !== 'SUCCEEDED') throw new Error(final.error?.message || '代码修改没有保存成功。');
      useCode.getState().setSaving(null);
      useCode.getState().discard();
      await qc.refetchQueries({ queryKey: qk.app(app.id) });
      codeChoice.resolve(true);
      setCodeChoice(null);
    } catch (err) {
      useCode.getState().setSaving(null);
      setCodeChoice({ ...codeChoice, saving: false, error: errorMessage(err) });
    }
  };
  const viewedVersionId = previewVersion?.id ?? app.currentVersion?.id ?? null;
  const currentVersion = versions.find((v) => v.isCurrent) ?? versions.find((v) => v.id === app.currentVersion?.id);
  const unsaved = app.hasDraft || editor.dirty;

  const toggleMode = (mode: 'chat' | 'manual') => {
    if (editMode === mode) {
      // 再次点击退出；手动微调的未保存修改保留为草稿
      editor.setEnabled(false);
      setEditMode(null);
      return;
    }
    if (skill || !app.visualEditable || editor.editable === false) return toast('该应用暂不支持可视化编辑，可以使用对话修改');
    if (previewVersion) return toast('历史版本仅供预览，返回当前版本后再修改。');
    if (!ready) return toast('应用生成完成后即可选择元素修改。');
    setEditMode(mode);
    if (!editor.enabled) editor.setEnabled(true);
    if (mode === 'manual') setPreviewCollapsed(false);
  };

  /** 带元素上下文直接发送修改（对话修改浮条 / 手动微调的一句话描述）。成功返回 true，失败抛出服务端说明。 */
  const sendElementMessage = async (content: string, withSelection = true): Promise<boolean> => {
    const sel = withSelection ? editor.selection : null;
    const elementContext = sel ? editor.toContext(sel) : null;
    const n = draftCount;
    if (!(await beforeTask())) return false;
    const selectedModel = app.model ?? 'auto';
    const billing = billingOf(modelList, selectedModel);
    const res = await api.sendMessage(app.id, {
      content,
      ...(elementContext ? { elementContext } : {}),
      model: selectedModel,
      ...(billing ? { billingType: billing } : {}),
    });
    if (res.message) qc.setQueryData<Message[]>(qk.messages(app.id), (old) => [...(old ?? []), res.message!]);
    if (n > 0 && res.message) useChat.getState().addDraftNote([res.message.id, res.task.id], n);
    onTaskStarted(res.task);
    setPreviewCollapsed(false);
    return true;
  };

  const viewSource = () => {
    const sel = editor.selection;
    if (!sel) return;
    const m = /^(.*?):(\d+)(?::\d+)?$/.exec(sel.loc);
    const path = (m ? m[1] : sel.loc).replace(/^\.?\//, '');
    const line = m ? Number(m[2]) : 1;
    setPreviewVersionId(null);
    useCode.getState().openFile(path, line);
    setTab('code');
  };

  /** 手动微调「应用」：提交草稿 → 跟随 visual_save 任务；失败时抛出 runner 的说明（草稿保留）。 */
  const manualApply = async (): Promise<void> => {
    if (!(await beforeTask())) return;
    const task = await editor.commit('手动微调');
    if (!task) {
      toast('没有需要保存的修改。');
      return;
    }
    const done = new Promise<Task>((resolve) => {
      visualTaskRef.current = { id: task.id, resolve };
    });
    setVisualTaskId(task.id);
    onTaskStarted(task);
    const final = await done;
    if (final.status === 'SUCCEEDED') {
      editor.clearSelection();
      return;
    }
    await editor.reloadDraft({ silent: true });
    throw new Error(final.error?.message || (final.status === 'CANCELLED' ? '保存已停止，修改仍保留。' : '修改没有保存成功，修改仍保留。'));
  };

  const download = (kind: 'page' | 'export') => {
    if (!viewedVersionId) return toast('应用生成完成后即可下载。');
    downloadUrl(kind === 'page' ? api.pageUrl(viewedVersionId) : api.exportUrl(viewedVersionId));
    setModal(null);
    toast(kind === 'page' ? '正在下载页面。' : '正在导出源码。');
  };

  const openExternal = () => {
    if (!frameSrc) return toast('应用生成完成后即可打开。');
    window.open(frameSrc, '_blank', 'noopener');
  };

  const openRestore = async (v: Version) => {
    await editor.flush().catch(() => undefined);
    setModal(null);
    setRestoreTarget(v);
  };

  return (
    <Shell>
      <header className={`studio-header ${maximized ? 'is-fullscreen' : ''}`}>
        <div className="studio-identity">
          <button className="studio-back" aria-label="返回应用列表" onClick={() => navigate('/apps')}>
            <Icon name="chevron" />
          </button>
          <Icon name={kindIcon[app.type]} />
          <button className="studio-app-name" title={`${app.name}（点击重命名）`} onClick={() => setModal('rename')}>
            {app.name}
          </button>
          <button
            className={`studio-version ${previewCollapsed ? 'is-hidden' : ''}`}
            aria-label={`版本历史 V${app.currentVersion?.number ?? 0}`}
            disabled={!app.currentVersion}
            onClick={() => setModal('versions')}
          >
            {app.publishedVersionId && app.currentVersion && app.publishedVersionId !== app.currentVersion.id
              ? `草稿 V${previewVersion?.number ?? app.currentVersion.number}`
              : `V${previewVersion?.number ?? app.currentVersion?.number ?? 0}`}{' '}
            <Icon name="down" />
          </button>
          {app.publishedVersionId && !previewCollapsed ? (() => {
            const pubVer = app.publishedVersion ?? versions.find((v) => v.id === app.publishedVersionId);
            const dual = getAppDualStatus(app);
            const pubLabel = pubVer ? `线上 V${pubVer.number} 已发布` : (dual.live?.label ?? '线上已发布');
            return (
              <>
                <button
                  type="button"
                  className="studio-live-pill is-published"
                  title={app.siteUrl ? `点击打开线上站点：${app.siteUrl}` : '当前已发布版本'}
                  onClick={() => app.siteUrl && window.open(app.siteUrl, '_blank', 'noopener')}
                >
                  <i />
                  <span>{pubLabel}</span>
                </button>
                {dual.liveHealth ? (
                  <span
                    className={`studio-health-pill is-${dual.liveHealth.state}`}
                    title={dual.liveHealth.title}
                  >
                    <i />
                    <span>{dual.liveHealth.label}</span>
                  </span>
                ) : null}
              </>
            );
          })() : null}
          {app.pendingPublishRequest && !previewCollapsed ? (
            <button
              type="button"
              className="studio-pending-pill"
              title={`V${app.pendingPublishRequest.versionNumber} 发布申请等待审批，点击查看`}
              onClick={() => setModal('publish')}
            >
              待发 V{app.pendingPublishRequest.versionNumber} 审批中
            </button>
          ) : null}
          <span className="studio-dirty studio-dirty-visible" hidden={!unsaved}>
            未保存
          </span>
        </div>
        <div className={`studio-tabs ${previewCollapsed ? 'is-hidden' : ''}`} role="tablist" aria-label="工作台功能" onKeyDown={onTabKey}>
          {(
            script
              ? ([
                  ['run', '在线运行', 'play'],
                  ['code', '代码', 'code'],
                  ['files', '文件', 'clip'],
                ] as const)
              : ([
                  ['code', '代码', 'code'],
                  ['preview', '预览', 'preview'],
                  ['files', '文件', 'clip'],
                  ...(service ? ([['service', '服务托管', 'cloud']] as const) : ([['cloud', '云服务', 'cloud']] as const)),
                ] as const).filter(([value]) => !(skill && (value === 'cloud' || value === 'preview' || value === 'service')))
          ).map(([value, label, symbol]) => (
            <button
              key={value}
              className={tab === value ? 'active' : ''}
              role="tab"
              aria-label={label}
              title={label}
              aria-selected={tab === value}
              tabIndex={tab === value ? 0 : -1}
              onClick={() => openTab(value)}
            >
              <Icon name={symbol} />
              <span>{label}</span>
              {((value === 'cloud' && (cloudOn || storageOn)) || (value === 'service' && (app.service?.status === 'running' || storageOn))) && (
                <i
                  className="studio-tab-on"
                  title={
                    value === 'service'
                      ? app.service?.status === 'running'
                        ? storageOn ? '服务运行中 · 文件存储已开' : '运行中'
                        : '文件存储已启用'
                      : cloudOn && storageOn
                        ? '云数据库与文件存储已启用'
                        : storageOn
                          ? '文件存储已启用'
                          : '云数据库已启用'
                  }
                  aria-label="已启用"
                />
              )}
            </button>
          ))}
          <span className="studio-nav-divider" />
          <button className="studio-more" aria-label="更多工作台功能" onClick={() => setModal('more')}>
            <Icon name="plus" />
          </button>
        </div>
        <div className="studio-header-actions">
          <button
            type="button"
            className={`studio-square ${liveDockOpen ? 'active' : ''}`}
            aria-label="活体开发环境与终端"
            title="活体开发环境、安全终端与实时 Dev 日志"
            disabled={!ready}
            onClick={() => setLiveDockOpen((v) => !v)}
          >
            <Icon name="terminal" />
          </button>
          {!skill && !script ? (
            <button
              type="button"
              className="studio-square"
              style={{ position: 'relative' }}
              aria-label="交接体检"
              title={
                handoverNeedsReauth
                  ? '交接体检：存在待重新授权或绑定的依赖项，点击查看并运行体检'
                  : '交接体检（核验归属、线上配置、云表读写探针与待重新授权项）'
              }
              disabled={!ready}
              onClick={() => setModal('handover')}
            >
              <Icon name="check" />
              {handoverNeedsReauth ? (
                <i
                  className="studio-publish-dot is-amber"
                  aria-label="存在待重新授权项"
                  style={{ position: 'absolute', top: 4, right: 4 }}
                />
              ) : null}
            </button>
          ) : null}
          <button className="studio-square" aria-label="下载应用" disabled={!ready} onClick={() => setModal('download')}>
            <Icon name="download" />
          </button>
          {skill || script ? (
            <button
              className="studio-publish"
              aria-label={script ? '导出源码' : '发布到 SkillHub'}
              disabled={!ready}
              onClick={() => (script ? download('export') : setModal('skillhub'))}
            >
              <Icon name="globe" />
              <span>{script ? '导出源码' : '发布到 SkillHub'}</span>
            </button>
          ) : (() => {
            const publishedVer = app.publishedVersionId ? versions.find((x) => x.id === app.publishedVersionId) : null;
            const hasUnpublished = Boolean(app.publishedVersionId && currentVersion && app.publishedVersionId !== currentVersion.id);
            const pendingReview = app.pendingPublishRequest;
            const rejectedReview = !pendingReview && app.latestPublishRequest?.status === 'rejected';
            return (
              <button
                className={`studio-publish ${pendingReview ? 'is-review-pending' : hasUnpublished || rejectedReview ? 'has-unpublished' : ''}`}
                disabled={!ready}
                title={
                  pendingReview
                    ? `V${pendingReview.versionNumber} 发布申请审核中，点击查看登记表或撤回`
                    : rejectedReview
                      ? `上次发布申请被驳回：${app.latestPublishRequest?.reviewComment || '点击查看并重新提交'}`
                      : hasUnpublished
                        ? `当前预览已是 V${currentVersion?.number}，线上仍是 ${publishedVer ? `V${publishedVer.number}` : '旧版本'}；点击提交发布审核`
                        : app.publishedVersionId
                          ? '线上已是当前版本，点击管理访问范围、分享链接或提交新版本审核'
                          : '填写 Vibe Coding 应用登记表并提交发布审核'
                }
                onClick={() => setModal('publish')}
              >
                <Icon name="globe" />
                <span>
                  {pendingReview
                    ? `审核中 (V${pendingReview.versionNumber})`
                    : rejectedReview
                      ? '重新提交审核'
                      : hasUnpublished
                        ? `更新线上${publishedVer && currentVersion ? ` (V${publishedVer.number}→V${currentVersion.number})` : ''}`
                        : '发布'}
                </span>
                {pendingReview || hasUnpublished || rejectedReview ? (
                  <i className={`studio-publish-dot ${pendingReview ? 'is-amber' : ''}`} aria-label={pendingReview ? '发布审核中' : '有待处理状态'} />
                ) : null}
              </button>
            );
          })()}
          <span className="studio-action-divider" />
          <button
            className={`studio-square ${previewCollapsed ? 'active' : ''}`}
            aria-label={previewCollapsed ? '展开工作区' : '收起工作区'}
            title={previewCollapsed ? '展开工作区（显示预览）' : '收起工作区（对话全屏）'}
            aria-pressed={previewCollapsed}
            disabled={maximized}
            onClick={() => setPreviewCollapsed((v) => !v)}
          >
            <Icon name="collapse-left" />
          </button>
        </div>
      </header>
      <div
        className={`workspace-body studio-body ${previewCollapsed ? 'preview-collapsed' : ''} ${maximized ? 'is-maximized' : ''}`}
        style={!previewCollapsed && chatWidth != null ? { gridTemplateColumns: `${chatWidth}px 6px minmax(0, 1fr)` } : undefined}
      >
        {editMode === 'manual' && editor.selection && tab === 'preview' ? (
          <div className="manual-panel-host">
            {busyHere && stream.taskId === app.activeTask?.id && stream.confirm?.state === 'pending' ? (
              <div className="manual-confirm-dock">
                <ConfirmCard
                  taskId={app.activeTask!.id}
                  appId={app.id}
                  confirm={stream.confirm}
                  receivedAt={stream.confirmReceivedAt}
                />
              </div>
            ) : null}
            <ManualPanel key={`${editor.selection.loc}#${editor.selection.instanceIndex ?? ''}`} editor={editor} selection={editor.selection} onClose={editor.clearSelection} />
          </div>
        ) : (
        <ChatPanel
          app={app}
          stream={stream}
          currentVersion={currentVersion}
          versions={versions}
          onTaskStarted={onTaskStarted}
          onDismissTask={onDismissTask}
          onCancelRequested={onCancelRequested}
          onEnableCloud={service || script ? undefined : () => useChat.getState().setCloudAsk(true)}
          onOpenCloud={() => setTab(service ? 'service' : 'cloud')}
          onRestoreVersion={(v) => setRestoreTarget(v)}
          onPublish={() => (script ? download('export') : setModal(skill ? 'skillhub' : 'publish'))}
          skill={skill}
          runningTaskId={busyHere ? app.activeTask!.id : null}
          beforeSend={() => beforeTask()}
          pendingManual={draftCount}
          otherBusy={blocked.otherApp ?? null}
          previewVisible={!previewCollapsed}
          onFocusPreview={() => {
            setPreviewCollapsed(false);
            setTab(mainTab);
            setPreviewVersionId(null);
          }}
          onAssistantChanged={bumpPreviewFrame}
          onClearElementSelection={editor.clearSelection}
        />
        )}
        {!previewCollapsed ? (
          <div
            className="studio-split-resizer"
            role="separator"
            aria-orientation="vertical"
            aria-label="左右拖拽调整工作区宽度"
            title="左右拖拽调整宽度（双击还原默认比例）"
            onMouseDown={startChatResize}
            onDoubleClick={() => {
              setChatWidth(null);
              try { localStorage.removeItem('zhiye.wb.chatWidth'); } catch {}
            }}
          />
        ) : null}
        {!previewCollapsed ? (
        <section className={`preview-panel studio-panel ${maximized ? 'preview-maximized' : ''}`}>
          {ready && !maximized ? (
            <SetupBanner
              app={app}
              busy={busyHere}
              onOpenService={() => {
                setTab(service ? 'service' : 'code');
                if (service) setServiceEnvTick((n) => n + 1);
              }}
              onSendPrompt={async (prompt) => {
                if (!(await beforeTask())) return;
                const selectedModel = app.model ?? 'auto';
                const billing = billingOf(modelList, selectedModel);
                const res = await api.sendMessage(app.id, {
                  content: prompt,
                  model: selectedModel,
                  ...(billing ? { billingType: billing } : {}),
                });
                if (res.message) qc.setQueryData<Message[]>(qk.messages(app.id), (old) => [...(old ?? []), res.message!]);
                onTaskStarted(res.task);
                toast('已交给 AI 替换连接器配置。');
              }}
            />
          ) : null}
          {tab === 'run' && script ? (
            <ScriptRunnerPane app={app} versionId={viewedVersionId} onOpenCode={() => setTab('code')} />
          ) : tab === 'preview' && (skill || script) ? (
            <div className="no-preview">
              <Pet size={150} sleeping bubble={script ? '脚本项目只有文件，没有页面哦' : '技能包只有文件，没有页面哦'} />
              <b>暂无预览</b>
              <p>{script ? '这是命令行脚本项目，交付的是可以直接运行的代码，没有页面。' : '技能包由 SKILL.md、参考资料和脚本组成，可以在「代码」中查看，下载后放进技能目录即可使用。'}</p>
              <button className="subtle-button" onClick={() => setTab('code')}>
                <Icon name="code" /> 查看文件
              </button>
            </div>
          ) : tab === 'preview' ? (
            <>
              <div className="studio-preview-tools">
                <div className="studio-device-tools">
                  <button
                    className="studio-tool-button"
                    aria-label={maximized ? '退出全屏预览' : '全屏预览'}
                    title={maximized ? '退出全屏' : '预览全屏（不显示顶部工具栏）'}
                    onClick={() => {
                      setPreviewCollapsed(false);
                      setMaximized((v) => !v);
                    }}
                  >
                    <Icon name={maximized ? 'contract' : 'expand'} />
                  </button>
                  <Select
                    className="studio-res-picker"
                    ariaLabel="预览电脑分辨率"
                    value={vp.mode}
                    options={PREVIEW_RESOLUTION_OPTIONS}
                    onChange={vp.setMode}
                  />
                  {vp.isScaled ? (
                    <button
                      type="button"
                      className="studio-scale-pill"
                      title={`当前按 ${vp.logicalWidth}px 等比缩放（${Math.round(vp.scale * 100)}%），点击切换回 1:1 原生宽度`}
                      onClick={() => vp.setMode('native')}
                    >
                      {Math.round(vp.scale * 100)}%
                    </button>
                  ) : null}
                </div>
                <div className="studio-route-bar">
                  <button
                    className="studio-tool-button"
                    aria-label={mixedContentPreview ? '刷新服务状态' : '刷新预览'}
                    title={mixedContentPreview ? '刷新服务与预览状态' : '刷新预览'}
                    disabled={!frameSrc || refreshing}
                    onClick={() => void refreshPreview()}
                  >
                    <Icon name="refresh" className={refreshing ? 'spinning' : ''} />
                  </button>
                  {service ? (
                    <button
                      type="button"
                      className="studio-route-picker is-service"
                      title="点击复制单体服务访问地址"
                      onClick={async () => {
                        const url = app.siteUrl || frameSrc;
                        if (url) toast((await copyText(url.replace(/\?_zhiye_preview=.*$/, ''))) ? '服务地址已复制。' : '请手动复制地址。');
                      }}
                    >
                      {(app.siteUrl || frameSrc || '单体服务').replace(/^https?:\/\//, '').replace(/\/?\?_zhiye_preview=.*$/, '').replace(/\/$/, '')}
                    </button>
                  ) : (
                    <button className="studio-route-picker" aria-label="选择预览页面" onClick={() => setModal('routes')}>
                      Home
                      <Icon name="down" />
                    </button>
                  )}
                  {showIdentityPicker ? (
                    <Select
                      className="studio-identity-picker"
                      ariaLabel="预览身份"
                      value={previewAs}
                      options={previewIdentityOptions}
                      onChange={setPreviewAs}
                    />
                  ) : null}
                  <button className="studio-tool-button studio-route-open" aria-label="在新窗口打开预览" title="在新标签页打开" disabled={!frameSrc} onClick={openExternal}>
                    <Icon name="external" />
                    <span>打开</span>
                  </button>
                </div>
                {app.visualEditable ? (
                  <div className="studio-edit-tools">
                    <button
                      type="button"
                      className={`studio-dialog-modify ${editMode === 'chat' ? 'active' : ''}`}
                      aria-label="对话修改"
                      aria-pressed={editMode === 'chat'}
                      title="选中元素后，直接描述想怎么改"
                      disabled={editor.saving}
                      onClick={() => toggleMode('chat')}
                    >
                      <Icon name="cursor" />
                      <span>对话修改</span>
                    </button>
                    <button
                      type="button"
                      className={`studio-edit-toggle ${editMode === 'manual' ? 'active' : ''}`}
                      aria-label="手动微调"
                      aria-pressed={editMode === 'manual'}
                      title="选中元素后，在左侧调整文字与样式"
                      disabled={editor.saving}
                      onClick={() => toggleMode('manual')}
                    >
                      <Icon name="edit" />
                      <span>手动微调</span>
                    </button>
                  </div>
                ) : null}
              </div>
              {editor.staleDraft && !previewVersion ? (
                <div className="stale-draft-banner" role="alert">
                  有一份基于 V{versions.find((v) => v.id === editor.staleDraft!.baseVersionId)?.number ?? '?'} 的手动修改未保存，当前已是 V{app.currentVersion?.number}
                  <button type="button" onClick={() => void editor.discardStaleDraft().then(() => qc.invalidateQueries({ queryKey: qk.app(id) }))}>
                    放弃这份修改
                  </button>
                </div>
              ) : null}
              {previewVersion ? (
                <div className="old-version-banner">
                  正在预览历史版本 V{previewVersion.number}
                  <button onClick={() => setPreviewVersionId(null)}>返回当前版本</button>
                </div>
              ) : null}
              {(previewErrors.length > 0 || previewAuthExpired) && !previewVersion ? (() => {
                const has401 = previewAuthExpired || hasPreviewAuthExpiredError(previewErrors);
                return (
                <div className="preview-error-banner" role="alert">
                  <div className="preview-error-head">
                    <span className="preview-error-msg">
                      <Icon name="alert" />
                      <b>{previewErrors.length ? `检测到 ${previewErrors.length} 处预览运行异常` : '预览访问令牌可能已过期（HTTP 401）'}</b>
                      {previewErrors[0] ? <span className="preview-error-sample">{previewErrors[0].message}</span> : null}
                    </span>
                    <div className="preview-error-actions">
                      {previewErrors.length ? (
                        <button type="button" className="preview-error-link" onClick={() => setPreviewErrExpanded((v) => !v)}>
                          {previewErrExpanded ? '收起' : '详情'}
                        </button>
                      ) : null}
                      <button type="button" className="preview-error-link" onClick={dismissPreviewErrors}>
                        忽略
                      </button>
                      {has401 ? (
                        <button
                          type="button"
                          className="preview-error-refresh"
                          disabled={refreshing}
                          onClick={async () => {
                            await Promise.all([
                              qc.refetchQueries({ queryKey: qk.app(id) }),
                              qc.refetchQueries({ queryKey: qk.versions(id) }),
                            ]);
                            dismissPreviewErrors();
                            bumpPreviewFrame();
                            toast('已重新获取预览令牌并刷新预览。');
                          }}
                        >
                          {refreshing ? '刷新中…' : '刷新预览令牌'}
                        </button>
                      ) : null}
                      {previewErrors.length ? (
                        <button
                          type="button"
                          className="preview-error-fix"
                          disabled={fixingPreviewErr}
                          onClick={() => void sendPreviewErrorsToAi()}
                        >
                          {fixingPreviewErr ? '正在发送…' : '一键交给 AI 修复'}
                        </button>
                      ) : null}
                    </div>
                  </div>
                  {has401 ? (
                    <p className="preview-error-auth-hint">
                      提示：检测到 HTTP 401 鉴权失败（预览令牌有效期 30 分钟，或当前预览身份无权限访问该接口），建议先点右侧「刷新预览令牌」或顶部刷新按钮重试。
                    </p>
                  ) : null}
                  {previewErrExpanded && previewErrors.length ? (
                    <ul className="preview-error-list">
                      {previewErrors.map((err, i) => (
                        <li key={i}>
                          <code>{err.kind.toUpperCase()}</code> {err.message}
                          {err.source ? <small>（{err.source}{err.line ? `:${err.line}` : ''}）</small> : null}
                          {err.route ? <small> · 路由：{err.route}</small> : null}
                          {err.responseSnippet ? <div className="preview-error-snippet">响应：{err.responseSnippet}</div> : null}
                        </li>
                      ))}
                    </ul>
                  ) : null}
                </div>
                );
              })() : null}
              <div
                ref={vp.stageRef}
                className={`preview-stage ${editMode ? 'is-selecting' : ''} ${vp.isConstrained ? 'is-constrained-desktop' : ''} ${vp.isScaled ? 'is-scaled' : ''}`}
              >
                {frameSrc && mixedContentPreview ? (
                  <div className={`preview-empty mixed-preview-card is-${mixedPreviewView.tone}`}>
                    <div className="mixed-preview-visual" aria-hidden="true">
                      <span className="mixed-preview-window">
                        <i /><i /><i />
                        <b />
                        <em />
                        <span className="mixed-preview-window-badge"><Icon name="external" /></span>
                      </span>
                    </div>
                    <span className="mixed-preview-kicker">{mixedPreviewView.kicker}</span>
                    <h3>{mixedPreviewView.title}</h3>
                    <p>{mixedPreviewView.description}</p>
                    {mixedPreviewView.errorDetail ? (
                      <div className="svc-error-banner" role="alert" style={{ maxWidth: 460, textAlign: 'left', margin: '0 auto 12px' }}>
                        <pre style={{ margin: 0, whiteSpace: 'pre-wrap', wordBreak: 'break-word', fontSize: 12 }}>{mixedPreviewView.errorDetail}</pre>
                      </div>
                    ) : null}
                    <div className="mixed-preview-address">
                      <Icon name="globe" />
                      <code title={frameSrc.replace(/\?_zhiye_preview=.*$/, '')}>{frameSrc.replace(/\?_zhiye_preview=.*$/, '')}</code>
                      <button
                        type="button"
                        aria-label="复制访问地址"
                        title="复制访问地址"
                        onClick={async () => {
                          const clean = frameSrc.replace(/\?_zhiye_preview=.*$/, '');
                          toast((await copyText(clean)) ? '服务地址已复制。' : '请手动复制地址。');
                        }}
                      >
                        <Icon name="copy" />
                      </button>
                    </div>
                    <div className="mixed-preview-actions" style={{ display: 'flex', gap: 10, justifyContent: 'center', flexWrap: 'wrap' }}>
                      {mixedPreviewView.primaryAction === 'open' ? (
                        <button type="button" className="primary-button" onClick={openExternal}>
                          <Icon name="external" />
                          {mixedPreviewView.primaryLabel}
                        </button>
                      ) : mixedPreviewView.primaryAction === 'service-tab' ? (
                        <>
                          <button type="button" className="primary-button" onClick={() => openTab('service')}>
                            <Icon name="cloud" />
                            {mixedPreviewView.primaryLabel}
                          </button>
                          {mixedPreviewView.canOpenExternal ? (
                            <button type="button" className="subtle-button" onClick={openExternal}>
                              <Icon name="external" />
                              打开实时预览
                            </button>
                          ) : null}
                        </>
                      ) : (
                        <button type="button" className="primary-button" disabled={refreshing} onClick={() => void refreshPreview()}>
                          <Icon name="refresh" className={refreshing ? 'spinning' : ''} />
                          {refreshing ? '刷新中…' : mixedPreviewView.primaryLabel}
                        </button>
                      )}
                    </div>
                    <small className="mixed-preview-hint">HTTP 站点可能被浏览器标记为“不安全”，不影响内部调试。</small>
                  </div>
                ) : displayFrameSrc ? (
                  <>
                    {liveDraft ? (
                      <div className="preview-live-pill" role="status" aria-live="polite">
                        <span className="preview-live-dot" aria-hidden="true" />
                        实时预览中 · 随编写进度自动刷新
                      </div>
                    ) : frameLoading ? (
                      <div className="ze-mode-tip" role="status" aria-live="polite" style={{ top: 10, bottom: 'auto', opacity: 0.9 }}>
                        正在加载最新预览…
                      </div>
                    ) : null}
                    <div className="preview-viewport-shell" style={vp.shellStyle}>
                      <iframe
                        key={displayFrameKey!}
                        ref={frameRef}
                        src={displayFrameSrc}
                        data-preview
                        className={vp.isScaled ? 'preview-frame-scaled' : undefined}
                        style={vp.frameStyle}
                        onLoad={() => setFrameLoading(false)}
                        sandbox={
                          app.projectKind === 'service'
                            ? 'allow-scripts allow-forms allow-same-origin allow-popups allow-downloads allow-modals'
                            : 'allow-scripts allow-forms allow-popups allow-downloads allow-modals'
                        }
                        title={`${app.name}应用预览`}
                      />
                    </div>
                  </>
                ) : null}
                {frameSrc && editMode && editor.selection ? <ElementTagPill selection={editor.selection} frameRef={frameRef} /> : null}
                {frameSrc && editMode === 'chat' && editor.selection ? (
                  <ChatEditBar
                    key={`${editor.selection.loc}#${editor.selection.instanceIndex ?? ''}`}
                    selection={editor.selection}
                    frameRef={frameRef}
                    onParent={editor.selectParent}
                    onViewSource={viewSource}
                    onClose={editor.clearSelection}
                    blocked={blocked}
                    onGo={goApp}
                    pendingManual={draftCount}
                    onSend={async (text) => {
                      const ok = await sendElementMessage(text, true);
                      if (ok) editor.clearSelection();
                      return ok;
                    }}
                  />
                ) : null}
                {frameSrc && editMode === 'chat' && !editor.selection ? (
                  <div className="ze-mode-tip" role="status">
                    {blocked.busy ? '正在修改中，完成后可继续选择元素' : draftCount ? `点击元素描述修改 · 发送时会先保存你的 ${draftCount} 处手动修改` : '点击预览中的元素，直接描述想怎么改'}
                  </div>
                ) : null}
                {frameSrc && editMode === 'manual' && blocked.busy && !visualTaskId ? (
                  <div className="ze-mode-tip" role="status">正在修改中，完成后可继续微调</div>
                ) : null}
                {frameSrc && editMode === 'manual' ? (
                  <ManualBottomBar
                    canApply={unsaved}
                    busy={editor.saving || !!visualTaskId}
                    blocked={visualTaskId ? { busy: false } : blocked}
                    onGo={goApp}
                    onSwitchToChat={() => {
                      setEditMode('chat');
                      if (!editor.enabled) editor.setEnabled(true);
                    }}
                    onReset={async () => {
                      await editor.reset();
                      editor.clearSelection();
                      void qc.invalidateQueries({ queryKey: qk.app(id) });
                      toast('已放弃未保存的手动修改。');
                    }}
                    onApply={manualApply}
                  />
                ) : null}
                {displayFrameSrc ? null : app.phase === 'planning' || app.phase === 'plan' ? (
                  <div className="preview-empty preview-empty-pet">
                    <Pet size={150} sleeping bubble={app.phase === 'planning' ? '计划写好就叫醒我～' : '确认计划我就开工～'} />
                    <h3>下一步，让想法成真。</h3>
                    <p>{app.phase === 'planning' ? '正在生成创造计划，稍后在左侧确认。' : '确认左侧计划后，你的应用将在这里出现。'}</p>
                    <span className="preview-empty-note">一点想象，无限可能。</span>
                  </div>
                ) : app.phase === 'stopped' ? (
                  <div className="preview-empty preview-empty-pet">
                    <Pet size={150} sleeping bubble="想继续就叫醒我～" />
                    <h3>{app.source === 'import' ? '模板复刻已停止' : '生成已停止'}</h3>
                    <p>{app.source === 'import' ? '应用已保留，在左侧点「重新复刻」即可继续完成部署。' : '进度已保存，在左侧点「继续」就能接着做。'}</p>
                  </div>
                ) : app.phase === 'failed' ? (
                  <div className="preview-empty">
                    <span>
                      <Icon name="alert" />
                    </span>
                    <h3>{app.source === 'import' ? '模板复刻没有完成' : '这次没能生成出来'}</h3>
                    <p>可以在左侧查看原因并重试。</p>
                  </div>
                ) : (
                  <CreatingStage label={stream.phaseLabel} skill={skill} cloning={app.activeTask?.type === 'clone' || stream.task?.type === 'clone'} />
                )}
              </div>
            </>
          ) : tab === 'code' ? (
            <>
              <div className="studio-pane-title">
                <Icon name="code" />
                <span>代码</span>
                <small>
                  {viewedVersionId
                    ? `V${previewVersion?.number ?? app.currentVersion?.number} · ${previewVersion ? '历史版本，只读' : app.phase !== 'ready' ? '生成中，只读' : blocked.busy ? '修改中，暂不能编辑' : '可编辑'}${app.framework ? ' · ' + app.framework : ''}`
                    : '暂无版本'}
                </small>
              </div>
              <ErrorBoundary area="代码面板" onReset={CodePane.reload}>
              <Suspense fallback={<LoadingState label="正在打开代码…" />}>
              <CodePane
                appId={app.id}
                appName={app.name}
                versionId={viewedVersionId}
                currentVersionId={app.currentVersion?.id ?? null}
                versions={versions}
                readOnly={!!previewVersion || app.phase !== 'ready'}
                skill={skill}
                onTaskStarted={onTaskStarted}
                generating={app.phase === 'generating' || app.phase === 'planning'}
                liveTaskId={busyHere ? app.activeTask!.id : null}
                pendingDraft={
                  draftCount && !previewVersion
                    ? {
                        onApply: () => {
                          setTab('preview');
                          setEditMode('manual');
                          if (!editor.enabled) editor.setEnabled(true);
                          void manualApply().catch((err) => toast(errorMessage(err), 'error'));
                        },
                        onReset: () => {
                          void editor.reset().then(() => qc.invalidateQueries({ queryKey: qk.app(id) }));
                        },
                      }
                    : null
                }
                blocked={blocked}
                onGo={goApp}
              />
              </Suspense>
              </ErrorBoundary>
            </>
          ) : tab === 'files' ? (
            <FilesPane
              appId={app.id}
              versionId={viewedVersionId}
            />
          ) : tab === 'service' && service ? (
            <ServiceRuntimePane app={app} focusSub={serviceEnvTick ? 'env' : undefined} focusTick={serviceEnvTick} />
          ) : tab === 'cloud' && !service && !skill && !script ? (
            <CloudPane
              appId={app.id}
              initialSection={cloudTarget.section}
              initialDbTab={cloudTarget.dbTab}
              aiBusy={busyHere}
              onAiConfigureRbac={(goal) => {
                if (busyHere) return toast('当前已有 AI 任务正在执行，请稍后再试。');
                const promptText = goal
                  ? `请帮我自动配置本应用的菜单权限、角色组和数据表行级数据权限（不破坏已有功能和业务数据）。\n业务分工要求：${goal}\n请自动在 cloud/policies.json 中声明 menus、roles 以及各数据表的 allowMenus / allowRoles / preset / ownerField，并在前端导航菜单与操作按钮接入 window.zhiye.auth.hasMenu / hasRole 控制。`
                  : '请自动分析当前应用的所有页面导航模块和数据表，为本应用自动配置合理的菜单权限、角色组和数据表行级隔离规则：在 cloud/policies.json 中自动声明 menus、roles 和各表的 allowMenus / preset / ownerField，并在页面导航与操作入口接入 window.zhiye.auth.hasMenu 鉴权，保持现有全部业务功能与已有数据不受影响。';
                void (async () => {
                  try {
                    const res = await api.sendMessage(app.id, { content: promptText });
                    onTaskStarted(res.task);
                    toast('已交由 Pallas AI 自动梳理并配置菜单、角色与数据权限。');
                  } catch (err) {
                    toast(errorMessage(err), 'error');
                  }
                })();
              }}
            />
          ) : null}
          {liveDockOpen && ready ? <LiveWorkspaceDock appId={app.id} onClose={() => setLiveDockOpen(false)} /> : null}
        </section>
        ) : null}
      </div>
      {codeChoice ? (
        <div className="code-choice" role="alertdialog" aria-label="代码页有未保存的修改">
          <b>代码页有未保存的修改</b>
          <p>先处理代码修改，再继续这次操作，避免两边的修改互相覆盖。</p>
          {codeChoice.error ? (
            <p className="inline-error" role="alert">
              {codeChoice.error}
            </p>
          ) : null}
          <div>
            <button
              type="button"
              className="subtle-button"
              disabled={codeChoice.saving}
              onClick={() => {
                codeChoice.resolve(false);
                setCodeChoice(null);
              }}
            >
              取消
            </button>
            <button
              type="button"
              className="subtle-button"
              disabled={codeChoice.saving}
              onClick={() => {
                useCode.getState().discard();
                codeChoice.resolve(true);
                setCodeChoice(null);
              }}
            >
              放弃代码修改并继续
            </button>
            <button type="button" className="primary-button" disabled={codeChoice.saving} onClick={() => void saveCodeThenContinue()}>
              {codeChoice.saving ? '正在保存代码…' : '先保存代码再继续'}
            </button>
          </div>
        </div>
      ) : null}
      {savedCard ? <SavedCard onClose={() => setSavedCard(false)} /> : null}
      {modal === 'rename' ? <RenameModal appId={app.id} name={app.name} onClose={() => setModal(null)} /> : null}
      {modal === 'versions' ? (
        <VersionSheet
          appId={app.id}
          appName={app.name}
          versions={versions}
          loading={versionsQ.isLoading}
          hasPublished={Boolean(app.publishedVersionId)}
          initialTab={versionSheetTab}
          onClose={() => {
            setModal(null);
            setVersionSheetTab('versions');
          }}
          onPreview={(v) => {
            setPreviewVersionId(v.isCurrent ? null : v.id);
            setTab(mainTab);
            setModal(null);
          }}
          onRestore={(v) => void openRestore(v)}
          onRollbackLive={(v) => {
            setModal(null);
            setRollbackTarget(v);
          }}
          onOpenDataSnapshots={
            cloudOn && !service && !skill && !script
              ? () => {
                  setCloudTarget((prev) => ({ section: 'db', dbTab: 'snapshots', tick: prev.tick + 1 }));
                  setTab('cloud');
                }
              : undefined
          }
        />
      ) : null}
      {restoreTarget ? (
        <RestoreModal
          appId={app.id}
          appName={app.name}
          version={restoreTarget}
          onClose={() => setRestoreTarget(null)}
          onDone={() => setPreviewVersionId(null)}
        />
      ) : null}
      {rollbackTarget ? (
        <LiveRollbackModal
          appId={app.id}
          appName={app.name}
          version={rollbackTarget}
          onClose={() => setRollbackTarget(null)}
        />
      ) : null}
      {modal === 'skillhub' ? (
        <SkillhubModal
          app={app}
          versions={versions}
          onClose={() => setModal(null)}
          onDownload={(vid) => {
            downloadUrl(api.exportUrl(vid));
            toast('正在下载技能包。');
          }}
        />
      ) : null}
      {modal === 'publish' ? (
        <PublishModal
          app={app}
          hasLocalDraft={editor.dirty}
          commitDraft={() => editor.commit('发布前保存编辑')}
          onTaskStarted={onTaskStarted}
          onOpenReleaseHistory={() => {
            setVersionSheetTab('releases');
            setModal('versions');
          }}
          onClose={() => setModal(null)}
        />
      ) : null}
      {modal === 'handover' ? (
        <HandoverVerifyModal appId={app.id} appName={app.name} onClose={() => setModal(null)} />
      ) : null}
      {modal === 'download' ? (
        <Modal title="下载应用" onClose={() => setModal(null)}>
          <div className="menu-list">
            {skill ? null : app.projectKind === 'service' ? (
              <button disabled title="服务托管应用没有单文件页面，请导出源码">
                <Icon name="web" />
                下载页面<small className="menu-hint">服务应用不支持，请导出源码</small>
              </button>
            ) : (
              <button onClick={() => download('page')}>
                <Icon name="web" />
                下载页面<small className="menu-hint">单文件 HTML，可直接打开</small>
              </button>
            )}
            <button onClick={() => download('export')}>
              <Icon name="code" />
              {skill ? '下载技能包' : '导出源码'}<small className="menu-hint">{skill ? '解压即可放进技能目录使用' : '完整项目 zip'}</small>
            </button>
          </div>
          <p className="muted-note">
            下载的是 V{previewVersion?.number ?? app.currentVersion?.number}
            {unsaved ? '；未保存的可视化编辑不包含在内。' : '。'}
          </p>
        </Modal>
      ) : null}
      {modal === 'more' ? (
        <Modal title="更多功能" onClose={() => setModal(null)}>
          <div className="menu-list">
            <button disabled={!app.currentVersion} onClick={() => { setVersionSheetTab('versions'); setModal('versions'); }}>
              <Icon name="history" />
              版本历史
            </button>
            <button disabled={!app.currentVersion} onClick={() => { setVersionSheetTab('releases'); setModal('versions'); }}>
              <Icon name="globe" />
              发布与回退记录<small className="menu-hint">查看历次上线/切回及自动备份结果</small>
            </button>
            {!skill && !script ? (
              <button disabled={!ready} onClick={() => setModal('handover')}>
                <Icon name="check" />
                交接体检
                <small className="menu-hint" style={handoverNeedsReauth ? { color: '#b45309', fontWeight: 600 } : undefined}>
                  {handoverNeedsReauth ? '存在待重新授权项 · 点击体检' : '核验归属、云表读写与依赖状态'}
                </small>
              </button>
            ) : null}
            <button onClick={() => setModal('rename')}>
              <Icon name="edit" />
              重命名应用
            </button>
            <button onClick={() => navigate('/history?appId=' + encodeURIComponent(app.id))}>
              <Icon name="book" />
              在历史页查看
            </button>
          </div>
        </Modal>
      ) : null}
      {modal === 'routes' ? (
        <Modal title="预览页面" onClose={() => setModal(null)}>
          <div className="menu-list">
            <button onClick={() => setModal(null)}>
              <Icon name="preview" />
              Home /
            </button>
          </div>
          <p className="muted-note">可以在预览中直接点击导航切换页面。</p>
        </Modal>
      ) : null}
    </Shell>
  );
}

function Shell({ children }: { children: React.ReactNode }) {
  return (
    <div className="shell studio-shell">
      <AppRail page="workspace" />
      <main className="main main-workspace studio-main">{children}</main>
      <HelpPanel />
    </div>
  );
}
