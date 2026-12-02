export interface MixedPreviewStateInput {
  serviceStatus?: string | null;
  previewStatus?: string | null;
  liveReady?: boolean;
  previewReady?: boolean;
  lastError?: string | null;
  isLoading?: boolean;
}

export interface MixedPreviewPresentation {
  ready: boolean;
  tone: 'ok' | 'warn' | 'info' | 'err' | 'muted';
  kicker: string;
  title: string;
  description: string;
  errorDetail: string | null;
  primaryAction: 'open' | 'refresh' | 'service-tab';
  primaryLabel: string;
  canOpenExternal: boolean;
  statusToast: string;
}

/** 检测主站 HTTPS + 预览地址 HTTP 混合内容场景（浏览器禁止直接内嵌 HTTP iframe）。 */
export function isMixedContentPreview(pageProtocol: string, frameSrc: string | null | undefined): boolean {
  return pageProtocol === 'https:' && !!frameSrc && /^http:\/\//i.test(frameSrc);
}

/**
 * 按真实服务/预览运行状态计算混合内容引导卡展示文案与按钮行为：
 * - 服务未 Ready 时绝不固定展示「服务已启动」；
 * - 区分运行就绪、休眠待唤醒、构建中、手动停止、异常失败五类状态。
 */
export function resolveMixedPreviewState(input: MixedPreviewStateInput): MixedPreviewPresentation {
  const st = (input.serviceStatus ?? '').toLowerCase();
  const pst = (input.previewStatus ?? '').toLowerCase();
  const err = input.lastError?.trim() || null;

  if (input.isLoading && !st && !pst) {
    return {
      ready: false,
      tone: 'info',
      kicker: '正在检查服务状态',
      title: '正在确认服务运行状态…',
      description: '正在向控制面获取当前预览实例的就绪状态，请稍候。',
      errorDetail: null,
      primaryAction: 'refresh',
      primaryLabel: '刷新状态',
      canOpenExternal: false,
      statusToast: '正在检查服务运行状态…',
    };
  }

  if (pst === 'building' || st === 'building') {
    return {
      ready: false,
      tone: 'info',
      kicker: '构建部署中',
      title: '服务正在构建启动，暂不可访问',
      description: '新版本镜像或预览实例仍在构建就绪中，请稍候片刻后点击顶部刷新确认状态。',
      errorDetail: null,
      primaryAction: 'refresh',
      primaryLabel: '刷新状态',
      canOpenExternal: false,
      statusToast: '服务仍在构建部署中，请稍候再试。',
    };
  }

  if (st === 'stopped') {
    return {
      ready: false,
      tone: 'muted',
      kicker: '服务已停止',
      title: '服务已手动停止，暂不可访问',
      description: '已手动停止的单体服务不会被预览流量自动唤醒；请先前往「云服务」启动服务后再打开预览。',
      errorDetail: null,
      primaryAction: 'service-tab',
      primaryLabel: '前往云服务启动',
      canOpenExternal: false,
      statusToast: '服务当前处于已停止状态，请先在「云服务」启动。',
    };
  }

  // 若显式知道 previewReady / liveReady，以真实就绪信号为准；否则结合 status / previewStatus 判断
  const hasExplicitReady = typeof input.previewReady === 'boolean' || typeof input.liveReady === 'boolean';
  const isActuallyReady = hasExplicitReady
    ? Boolean(input.previewReady || input.liveReady)
    : pst === 'running' || (pst === '' && st === 'running');

  if ((pst === 'failed' || st === 'failed') && !isActuallyReady) {
    return {
      ready: false,
      tone: 'err',
      kicker: '预览启动异常',
      title: '服务暂不可访问，请先排查启动异常',
      description: '最近一次预览构建或唤醒未成功。建议先到「云服务」查看完整日志与诊断原因。',
      errorDetail: err ? (err.length > 220 ? `${err.slice(0, 220)}…` : err) : null,
      primaryAction: 'service-tab',
      primaryLabel: '查看云服务日志',
      canOpenExternal: true,
      statusToast: '服务当前异常，暂不可访问，请查看「云服务」日志。',
    };
  }

  if (isActuallyReady) {
    return {
      ready: true,
      tone: 'ok',
      kicker: '独立 HTTP 服务 · 运行中',
      title: '服务已就绪，去新标签页预览',
      description: '工作台运行在 HTTPS，服务站点运行在 HTTP，浏览器不允许直接内嵌。点击下方按钮在新标签页打开即可调试。',
      errorDetail: null,
      primaryAction: 'open',
      primaryLabel: '打开实时预览',
      canOpenExternal: true,
      statusToast: '服务状态已刷新：当前运行就绪。',
    };
  }

  // sleeping 或未就绪但可按需唤醒（例如缩容到 0 的旧单体应用）
  return {
    ready: false,
    tone: 'warn',
    kicker: '独立 HTTP 服务 · 休眠待唤醒',
    title: '服务当前休眠中，打开预览将自动唤醒',
    description: '当前预览实例已缩容休眠（0 副本，数据与镜像完整保留）。点击「打开实时预览」将自动原地唤醒，无需重新构建。',
    errorDetail: null,
    primaryAction: 'open',
    primaryLabel: '打开实时预览（自动唤醒）',
    canOpenExternal: true,
    statusToast: '服务当前处于休眠状态，点击「打开实时预览」可自动唤醒。',
  };
}

export interface PreviewRefreshDeps {
  frameSrc: string | null;
  mixedContent: boolean;
  probe: (url: string) => Promise<boolean>;
  refreshMixedStatus: () => Promise<MixedPreviewPresentation>;
  bumpFrame: () => void;
  openExternal: () => void;
  notify: (msg: string, tone?: 'ok' | 'error') => void;
}

/**
 * 顶部「刷新预览」按钮语义：
 * - 混合内容模式下绝不无提示调用 window.open 打开新标签页，而是刷新真实服务状态并更新引导卡；
 * - 普通 HTTPS / 同协议预览保持原有 probe + iframe 刷新行为不回归。
 */
export async function executePreviewRefresh(deps: PreviewRefreshDeps): Promise<void> {
  if (!deps.frameSrc) return;
  if (deps.mixedContent) {
    const next = await deps.refreshMixedStatus();
    deps.notify(next.statusToast, next.tone === 'err' ? 'error' : 'ok');
    return;
  }
  const ok = await deps.probe(deps.frameSrc);
  if (!ok) {
    deps.notify('预览暂时打不开，可能是网络或预览服务的问题。当前画面先保留，稍后再点刷新试试。', 'error');
    return;
  }
  deps.bumpFrame();
  deps.notify('预览已刷新。');
}
