import type { AppSummary } from '../api/types';

export type DualBadgeTone =
  | 'published'
  | 'live'
  | 'sleeping'
  | 'unhealthy'
  | 'draft'
  | 'pending'
  | 'running'
  | 'failed'
  | 'stopped'
  | 'muted';

export type LiveRuntimeHealthState = 'healthy' | 'sleeping' | 'unhealthy';

export interface StatusBadgeItem {
  tone: DualBadgeTone;
  label: string;
  title?: string;
}

export interface LiveHealthBadgeItem extends StatusBadgeItem {
  state: LiveRuntimeHealthState;
}

export interface AppDualStatus {
  /** 线上发布状态（仅已发布应用有值）：始终表达发布记录事实，例如「线上 V3 已发布」 */
  live: StatusBadgeItem | null;
  /** 线上真实运行健康状态（仅存在真实健康探测/托管服务状态时有值）：「可用」「休眠中」「异常」；仅有发布记录时为 null */
  liveHealth: LiveHealthBadgeItem | null;
  /** 草稿/待发布/构建状态：例如「草稿 V4 修改失败」「草稿 V4 待发布」「V4 待审批」 */
  draft: StatusBadgeItem | null;
  /** 是否存在可独立打开的线上站点 */
  hasLiveSite: boolean;
  /** 是否存在可独立进入编辑或预览的草稿 */
  hasSeparateDraft: boolean;
}

function isLatestTaskFailed(a: AppSummary): boolean {
  const lt = a.latestTask;
  if (!lt || lt.discarded) return false;
  if (lt.status !== 'FAILED') return false;
  // 若最近失败任务之后已经产出更新的版本，则视为旧失败
  if (a.currentVersion && lt.createdAt && a.currentVersion.createdAt && lt.createdAt < a.currentVersion.createdAt) {
    return false;
  }
  return true;
}

function isLatestTaskCancelled(a: AppSummary): boolean {
  const lt = a.latestTask;
  if (!lt || lt.discarded) return false;
  if (lt.status !== 'CANCELLED') return false;
  if (a.currentVersion && lt.createdAt && a.currentVersion.createdAt && lt.createdAt < a.currentVersion.createdAt) {
    return false;
  }
  return true;
}

/** 仅在存在真实运行时健康信号时返回运行态徽标；仅有发布记录时返回 null，避免把「已发布」误报为「可用」 */
function resolveRealLiveHealth(a: AppSummary): LiveHealthBadgeItem | null {
  if (a.liveHealth) {
    const st = a.liveHealth.status;
    if (st === 'healthy') {
      return {
        state: 'healthy',
        tone: 'live',
        label: '可用',
        title: a.liveHealth.message || '线上服务运行正常',
      };
    }
    if (st === 'sleeping') {
      return {
        state: 'sleeping',
        tone: 'sleeping',
        label: '休眠中',
        title: a.liveHealth.message || '线上服务休眠中，访问时自动唤醒',
      };
    }
    if (st === 'unhealthy') {
      return {
        state: 'unhealthy',
        tone: 'unhealthy',
        label: '异常',
        title: a.liveHealth.message || '线上服务运行异常',
      };
    }
    return null;
  }
  // 兼容仅传 service 摘要的调用方（单体托管服务具备真实运行态）
  if (a.service) {
    if (a.service.liveReady === true && a.service.status === 'running') {
      return { state: 'healthy', tone: 'live', label: '可用', title: '线上服务运行正常' };
    }
    if (a.service.status === 'sleeping' || (a.service.status === 'running' && a.service.liveReady === false)) {
      return { state: 'sleeping', tone: 'sleeping', label: '休眠中', title: '线上服务休眠中，访问时自动唤醒' };
    }
    if (a.service.status === 'failed' || a.service.status === 'stopped' || a.service.status === 'error') {
      return {
        state: 'unhealthy',
        tone: 'unhealthy',
        label: '异常',
        title: a.service.lastError || (a.service.status === 'stopped' ? '线上服务已停止' : '线上服务运行异常'),
      };
    }
  }
  return null;
}

/**
 * 统一解析桌面列表与工作台的「线上发布状态 + 真实运行状态 + 草稿状态」视图：
 * - 发布状态与运行状态严格分开：只有发布记录时显示「线上 V3 已发布」；存在真实健康状态时，再额外展示「可用」「休眠中」或「异常」；
 * - 草稿失败/进行中/待发布/待审批仍独立展示，不被线上态吞掉，也不覆盖线上入口。
 */
export function getAppDualStatus(a: AppSummary): AppDualStatus {
  const isPublished = Boolean(a.publishedVersionId);
  const pubNum = a.publishedVersion?.number
    ?? (a.publishedVersionId && a.currentVersion?.id === a.publishedVersionId ? a.currentVersion.number : null);
  const curNum = a.currentVersion?.number ?? null;

  if (!isPublished) {
    let draft: StatusBadgeItem;
    if (a.phase === 'planning') draft = { tone: 'running', label: '计划生成中' };
    else if (a.phase === 'plan') draft = { tone: 'pending', label: '计划待确认' };
    else if (a.phase === 'generating' || a.activeTask) draft = { tone: 'running', label: curNum ? `草稿 V${curNum + 1} 修改中` : '生成中' };
    else if (a.pendingPublishRequest) draft = { tone: 'pending', label: `V${a.pendingPublishRequest.versionNumber} 待审批` };
    else if (a.phase === 'failed' || isLatestTaskFailed(a)) {
      const failNum = curNum ? curNum + 1 : null;
      draft = {
        tone: 'failed',
        label: failNum ? `草稿 V${failNum} 修改失败` : '生成失败',
        title: a.latestTask?.errorMessage || undefined,
      };
    } else if (a.phase === 'stopped' || isLatestTaskCancelled(a)) {
      draft = { tone: 'stopped', label: curNum ? `草稿 V${curNum + 1} 已停止` : '已停止' };
    } else if (a.latestPublishRequest?.status === 'rejected') {
      draft = { tone: 'failed', label: `V${a.latestPublishRequest.versionNumber} 审批驳回`, title: a.latestPublishRequest.reviewComment || undefined };
    } else {
      draft = { tone: 'muted', label: curNum ? `草稿 V${curNum} 未发布` : '未发布' };
    }
    return { live: null, liveHealth: null, draft, hasLiveSite: false, hasSeparateDraft: Boolean(a.currentVersion) };
  }

  const live: StatusBadgeItem = {
    tone: 'published',
    label: pubNum != null ? `线上 V${pubNum} 已发布` : '线上已发布',
    title: a.siteUrl ? `线上发布地址：${a.siteUrl}（点击打开线上站点）` : '已发布到线上',
  };
  const liveHealth = resolveRealLiveHealth(a);

  // 计算草稿目标版本号：若已有未发布新版本用 curNum，否则若刚尝试基于线上版修改失败/进行中，目标版本为 pubNum + 1
  const hasNewerDraft = Boolean(a.hasUnpublishedChanges || (a.currentVersion && a.currentVersion.id !== a.publishedVersionId));
  const draftNum = hasNewerDraft && curNum != null ? curNum : pubNum != null ? pubNum + 1 : curNum;

  let draft: StatusBadgeItem | null = null;
  if (a.activeTask || a.phase === 'generating') {
    const runningNum = curNum != null && hasNewerDraft ? curNum : pubNum != null ? pubNum + 1 : null;
    draft = {
      tone: 'running',
      label: runningNum != null ? `草稿 V${runningNum} 修改中` : '草稿修改中',
    };
  } else if (a.phase === 'failed' || isLatestTaskFailed(a)) {
    draft = {
      tone: 'failed',
      label: draftNum != null ? `草稿 V${draftNum} 修改失败` : '草稿修改失败',
      title: a.latestTask?.errorMessage || '新一轮草稿修改未成功，不影响线上已发布版本',
    };
  } else if (a.phase === 'stopped' || isLatestTaskCancelled(a)) {
    draft = {
      tone: 'stopped',
      label: draftNum != null ? `草稿 V${draftNum} 已停止` : '草稿已停止',
    };
  } else if (a.pendingPublishRequest) {
    draft = {
      tone: 'pending',
      label: `V${a.pendingPublishRequest.versionNumber} 待审批`,
      title: `发布申请单 ${a.pendingPublishRequest.id} 等待管理员审核`,
    };
  } else if (
    a.latestPublishRequest?.status === 'rejected'
    && (!a.currentVersion || a.latestPublishRequest.versionId === a.currentVersion.id)
    && a.latestPublishRequest.versionId !== a.publishedVersionId
  ) {
    draft = {
      tone: 'failed',
      label: `V${a.latestPublishRequest.versionNumber} 审批驳回`,
      title: a.latestPublishRequest.reviewComment || '发布申请已被驳回',
    };
  } else if (hasNewerDraft || a.hasDraft) {
    draft = {
      tone: 'draft',
      label: curNum != null ? `草稿 V${curNum} 待发布` : '有未发布草稿',
      title: '编辑区已有新改动，仅预览生效，尚未发布到线上',
    };
  }

  return {
    live,
    liveHealth,
    draft,
    hasLiveSite: Boolean(a.siteUrl),
    hasSeparateDraft: Boolean(draft || hasNewerDraft || a.previewUrl),
  };
}
