import { useEffect, useRef, useState } from 'react';
import { useDialogFocus } from '../hooks/useDialogFocus';
import { createPortal } from 'react-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, api, errorMessage } from '../api/client';
import { useInvalidateApp } from '../api/queries';
import type { ReleaseHistoryItem, Version } from '../api/types';
import { Icon } from '../lib/icons';
import { fmtDate, fmtTime } from '../lib/format';
import { toast } from '../lib/store';
import { Modal, useEscape } from './Modal';

interface RowProps {
  appId: string;
  appName: string;
  version: Version;
  compact?: boolean;
  hasPublished?: boolean;
  onOpenApp?: () => void;
  onPreview: () => void;
  onRestore: () => void;
  onRollbackLive?: () => void;
}

export function VersionRow({
  appId,
  appName,
  version: v,
  compact,
  hasPublished,
  onOpenApp,
  onPreview,
  onRestore,
  onRollbackLive,
}: RowProps) {
  const qc = useQueryClient();
  const [fav, setFav] = useState(v.favorite);
  useEffect(() => setFav(v.favorite), [v.favorite]);
  const toggle = async () => {
    const next = !fav;
    setFav(next);
    try {
      await api.patchVersion(v.id, { favorite: next });
      void qc.invalidateQueries({ queryKey: ['history'] });
      void qc.invalidateQueries({ queryKey: ['versions', appId] });
    } catch (err) {
      setFav(!next);
      toast(errorMessage(err), 'error');
    }
  };
  const [noteOpen, setNoteOpen] = useState(false);
  return (
    <article className={`version-row ${compact ? 'compact' : ''} ${v.isCurrent ? 'is-current' : ''} ${v.isPublished ? 'is-published' : ''}`}>
      {compact ? (
        <span className="timeline-dot">
          <Icon name={v.isPublished ? 'cloud' : 'history'} />
        </span>
      ) : (
        <span className={`version-rail-badge ${v.isPublished ? 'online' : v.isCurrent ? 'current' : ''}`}>
          V{v.number}
        </span>
      )}
      <div className="version-main">
        {compact ? (
          <>
            <div className="version-top">
              <span className="version-number">V{v.number}</span>
              {v.note ? <span className="version-note">{v.note}</span> : null}
              {v.isCurrent ? <span className="tiny-badge current">当前草稿</span> : null}
              {v.isPublished ? <span className="tiny-badge online">线上运行中</span> : v.wasPublished ? <span className="tiny-badge">曾上线</span> : null}
            </div>
            <h3>
              {v.title}
              {v.restoredFromNumber ? <small className="restored-from"> · 恢复自 V{v.restoredFromNumber}</small> : null}
            </h3>
            <div className="version-author">
              <span className="mini-avatar">我</span>创作者<span>·</span>
              <span>{fmtDate(v.createdAt)} {fmtTime(v.createdAt)}</span>
            </div>
          </>
        ) : (
          <>
            <div className="version-headline">
              <h3 title={v.title}>
                {v.title}
                {v.restoredFromNumber ? <small className="restored-from"> · 恢复自 V{v.restoredFromNumber}</small> : null}
              </h3>
              {v.isCurrent ? <span className="tiny-badge current">当前草稿</span> : null}
              {v.isPublished ? <span className="tiny-badge online">线上运行中</span> : v.wasPublished ? <span className="tiny-badge">曾上线</span> : null}
              {v.note ? <span className="version-note">{v.note}</span> : null}
            </div>
            <div className="version-author">
              {onOpenApp ? (
                <>
                  <button type="button" className="version-app-chip" onClick={onOpenApp}>
                    <Icon name="grid" />
                    <span>{appName}</span>
                  </button>
                  <span className="version-meta-sep" aria-hidden="true">·</span>
                </>
              ) : null}
              <span>创作者</span>
              <span className="version-meta-sep" aria-hidden="true">·</span>
              <time>{fmtDate(v.createdAt)} {fmtTime(v.createdAt)}</time>
            </div>
          </>
        )}
      </div>
      <div className="version-actions">
        <button type="button" className="text-button" aria-label={`预览 ${appName} V${v.number}`} onClick={onPreview}>
          <Icon name="eye" />
          {compact ? null : <span>预览</span>}
        </button>
        <button
          type="button"
          className="text-button"
          disabled={v.isCurrent}
          title="仅将该版本代码与规则复制到编辑区草稿，不改线上站点与业务数据"
          aria-label={`恢复 ${appName} V${v.number} 到编辑区`}
          onClick={onRestore}
        >
          <Icon name="history" />
          <span>{compact ? '到编辑区' : '恢复到编辑区'}</span>
        </button>
        {onRollbackLive && hasPublished && !v.isPublished ? (
          <button
            type="button"
            className="text-button"
            title="将线上站点切回此版本（同步恢复该版本上线时的权限规则，保留已有业务记录）"
            aria-label={`将线上切回 ${appName} V${v.number}`}
            onClick={onRollbackLive}
            style={{ color: '#b45309' }}
          >
            <Icon name="globe" />
            <span>{compact ? '切回线上' : '将线上切回此版'}</span>
          </button>
        ) : null}
        <button
          type="button"
          className={`icon-button bookmark ${fav ? 'is-starred' : ''}`}
          aria-label={`${fav ? '取消收藏' : '收藏'}版本 V${v.number}`}
          aria-pressed={fav}
          onClick={() => void toggle()}
        >
          <Icon name="star" />
        </button>
        <button type="button" className="icon-button" aria-label={`给 V${v.number} 写备注`} title="备注" onClick={() => setNoteOpen(true)}>
          <Icon name="edit" />
        </button>
      </div>
      {noteOpen ? <VersionNoteModal appId={appId} version={v} onClose={() => setNoteOpen(false)} /> : null}
    </article>
  );
}

/** 版本备注：给某个版本起个别名（如「可上线版」），V 号不变、备注重复也没关系 */
function VersionNoteModal({ appId, version: v, onClose }: { appId: string; version: Version; onClose: () => void }) {
  const qc = useQueryClient();
  const [text, setText] = useState(v.note ?? '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const save = async () => {
    setBusy(true);
    setError('');
    try {
      await api.patchVersion(v.id, { note: text.trim() || null });
      void qc.invalidateQueries({ queryKey: ['history'] });
      void qc.invalidateQueries({ queryKey: ['versions', appId] });
      toast(text.trim() ? `已给 V${v.number} 加上备注。` : `已清除 V${v.number} 的备注。`);
      onClose();
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title={`V${v.number} 备注`}
      onClose={onClose}
      footer={
        <>
          <button className="subtle-button" onClick={onClose}>
            取消
          </button>
          <button className="primary-button" disabled={busy} onClick={() => void save()}>
            {busy ? '正在保存…' : '保存备注'}
          </button>
        </>
      }
    >
      <label className="field-label">备注</label>
      <input
        className="text-input"
        autoFocus
        maxLength={60}
        placeholder="比如「可上线版」「初稿」"
        value={text}
        onChange={(e) => setText(e.target.value)}
        onKeyDown={(e) => e.key === 'Enter' && void save()}
      />
      <p className="muted-note">备注只是别名，方便在历史里认出版本；留空则清除备注。</p>
      {error ? (
        <p className="inline-error" role="alert">
          {error}
        </p>
      ) : null}
    </Modal>
  );
}

export function VersionPreviewModal({
  appName,
  version: v,
  onClose,
  onRestore,
}: {
  appName: string;
  version: Version;
  onClose: () => void;
  onRestore: () => void;
}) {
  return (
    <Modal
      title={`${appName} · V${v.number}`}
      wide
      onClose={onClose}
      footer={
        <>
          <button className="subtle-button" onClick={onClose}>
            关闭预览
          </button>
          <button className="primary-button" disabled={v.isCurrent} onClick={onRestore}>
            <Icon name="history" />
            恢复到编辑区
          </button>
        </>
      }
    >
      <div className="version-modal-meta">
        <span>{v.title}</span>
        <small>
          {fmtDate(v.createdAt)} {fmtTime(v.createdAt)}
        </small>
      </div>
      {v.previewUrl ? (
        <iframe className="version-modal-frame" src={v.previewUrl} sandbox="allow-scripts allow-forms" title="历史版本预览" />
      ) : (
        <p className="muted-note">技能包没有页面预览，可以在工作台的「代码」中查看这个版本的文件。</p>
      )}
    </Modal>
  );
}

export function RestoreModal({
  appId,
  appName,
  version: v,
  onClose,
  onDone,
}: {
  appId: string;
  appName: string;
  version: Version;
  onClose: () => void;
  onDone?: (v: Version) => void;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const invalidate = useInvalidateApp();
  const confirm = async () => {
    setBusy(true);
    setError('');
    try {
      const nv = await api.restoreVersion(v.id);
      invalidate(appId);
      toast(`已恢复为新版本 V${nv.number}，线上版本保持原样。`);
      onDone?.(nv);
      onClose();
    } catch (err) {
      if (err instanceof ApiError && err.code === 'DRAFT_PENDING')
        setError(`${err.message}（请先在工作台保存或完成可视化编辑，再恢复版本。）`);
      else setError(errorMessage(err));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title={`将 V${v.number} 恢复到编辑区？`}
      onClose={onClose}
      footer={
        <>
          <button className="subtle-button" onClick={onClose}>
            再想想
          </button>
          <button className="primary-button" disabled={busy} onClick={() => void confirm()}>
            {busy ? '正在恢复到编辑区…' : '确认恢复到编辑区'}
          </button>
        </>
      }
    >
      <div className="restore-preview">
        <span className="restore-icon">
          <Icon name="history" />
        </span>
        <h3>{v.title}</h3>
        <p>
          {appName} · V{v.number} · {fmtDate(v.createdAt)} {fmtTime(v.createdAt)}
        </p>
      </div>
      <div className="notice-box" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
        <div>
          <b>操作类型：恢复到编辑区（仅影响草稿与预览）</b>
        </div>
        <div>• <b>将会恢复：</b>把 V{v.number} 的页面代码、云表字段声明与权限规则复制为新草稿版本。</div>
        <div>• <b>线上站点与已有业务记录：</b>线上当前运行的版本<b>不会改变</b>，云数据库中的已有业务记录<b>全部保留、不会被删除</b>。</div>
        <div style={{ color: '#64748b', fontSize: 11.5 }}>
          如需直接切换线上用户看到的版本，请使用「将线上切回旧版」；如需回退表内数据，请前往「云服务 → 数据库 → 数据快照」。
        </div>
      </div>
      {error ? (
        <p className="inline-error" role="alert">
          {error}
        </p>
      ) : null}
    </Modal>
  );
}

export function renderBackupBadge(r: Pick<ReleaseHistoryItem, 'backupStatus' | 'backupSnapshotId' | 'backupDetail'>) {
  const st = r.backupStatus || r.backupDetail?.status || 'not_applicable';
  const rows = r.backupDetail?.totalRows;
  if (st === 'succeeded') {
    return (
      <span
        style={{
          display: 'inline-flex',
          alignItems: 'center',
          gap: 4,
          fontSize: 11,
          padding: '2px 7px',
          borderRadius: 6,
          background: '#ecfdf5',
          color: '#065f46',
          border: '1px solid #a7f3d0',
          fontWeight: 500,
        }}
      >
        ✓ 备份成功 · 快照 <code>{r.backupSnapshotId || r.backupDetail?.snapshotId || '—'}</code>
        {rows != null ? `（${rows} 条）` : ''}
      </span>
    );
  }
  if (st === 'skipped_oversize') {
    return (
      <span
        style={{
          display: 'inline-flex',
          alignItems: 'center',
          gap: 4,
          fontSize: 11,
          padding: '2px 7px',
          borderRadius: 6,
          background: '#fffbeb',
          color: '#92400e',
          border: '1px solid #fcd34d',
          fontWeight: 500,
        }}
      >
        ⚠ 超限跳过
      </span>
    );
  }
  if (st === 'failed') {
    return (
      <span
        style={{
          display: 'inline-flex',
          alignItems: 'center',
          gap: 4,
          fontSize: 11,
          padding: '2px 7px',
          borderRadius: 6,
          background: '#fef2f2',
          color: '#991b1b',
          border: '1px solid #fca5a5',
          fontWeight: 500,
        }}
      >
        ✕ 备份失败
      </span>
    );
  }
  return (
    <span
      style={{
        display: 'inline-flex',
        alignItems: 'center',
        gap: 4,
        fontSize: 11,
        padding: '2px 7px',
        borderRadius: 6,
        background: '#f1f5f9',
        color: '#475569',
        border: '1px solid #cbd5e1',
      }}
    >
      无云表无需备份
    </span>
  );
}

const RELEASE_SOURCE_LABEL: Record<string, string> = {
  publish: '正式发布',
  approve: '审批上线',
  promote: '零重建晋升',
  rollback: '线上回退',
};

const RELEASE_ACCESS_LABEL: Record<string, string> = {
  public: '内网公开',
  login: '员工登录',
  members: '指定人员',
};

/** 「将线上切回旧版」确认弹窗：展示将恢复的线上版本/权限快照以及已有业务记录处理说明 */
export function LiveRollbackModal({
  appId,
  appName,
  version: v,
  onClose,
  onDone,
}: {
  appId: string;
  appName: string;
  version: Version;
  onClose: () => void;
  onDone?: () => void;
}) {
  const qc = useQueryClient();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [inProgressConflict, setInProgressConflict] = useState(false);
  const invalidate = useInvalidateApp();
  const previewQ = useQuery({
    queryKey: ['rollback-preview', appId, v.id],
    queryFn: () => api.rollbackLivePreview(appId, v.id),
  });
  const pv = previewQ.data;
  const confirm = async () => {
    setBusy(true);
    setError('');
    setInProgressConflict(false);
    try {
      const res = await api.rollbackLive(appId, v.id);
      invalidate(appId);
      void qc.invalidateQueries({ queryKey: ['releases', appId] });
      void qc.invalidateQueries({ queryKey: ['service-status', appId] });
      const bk = res.autoBackup;
      const bkNote = !bk || bk.status === 'not_applicable'
        ? ''
        : bk.status === 'succeeded'
          ? ` 自动备份成功（快照 ${bk.snapshotId}，${bk.totalRows ?? 0} 条）。`
          : bk.status === 'skipped_oversize'
            ? ` ⚠️ 自动备份已超限跳过（${bk.reason || '数据超限'}；${bk.nextAction || '建议导出 CSV'}）。`
            : ` ⚠️ 自动备份失败（${bk.reason || '异常'}；${bk.nextAction || '请手动备份'}）。`;
      toast(
        `线上站点已从 V${res.previousPublishedVersionNumber} 切回 V${res.publishedVersionNumber}，已有业务记录完整保留。${bkNote}`,
        bk && (bk.status === 'skipped_oversize' || bk.status === 'failed') ? 'error' : undefined,
      );
      onDone?.();
      onClose();
    } catch (err) {
      if (err instanceof ApiError && err.code === 'PUBLISH_IN_PROGRESS') {
        setInProgressConflict(true);
        setError(err.message);
        invalidate(appId);
        void previewQ.refetch();
      } else {
        setError(errorMessage(err));
      }
    } finally {
      setBusy(false);
    }
  };
  const permChanges = [
    ...(pv?.diff?.accessChanges ?? []),
    ...(pv?.diff?.permissionChanges ?? []),
  ];
  return (
    <Modal
      title={`将线上站点切回 V${v.number}？`}
      onClose={() => !busy && onClose()}
      footer={
        <>
          <button className="subtle-button" disabled={busy} onClick={onClose}>
            取消
          </button>
          <button
            className="primary-button"
            disabled={busy || previewQ.isLoading || Boolean(previewQ.error) || (pv ? !pv.canRollbackDirect : true)}
            onClick={() => void confirm()}
          >
            {busy ? '正在切回线上…' : `确认将线上切回 V${v.number}`}
          </button>
        </>
      }
    >
      <div className="restore-preview">
        <span className="restore-icon" style={{ background: '#fef3c7', color: '#b45309' }}>
          <Icon name="globe" />
        </span>
        <h3>
          {appName} · 切回至 V{v.number}（{v.title}）
        </h3>
        <p>
          {pv
            ? `当前线上：V${pv.currentPublishedVersion.number} → 切回目标：V${pv.targetVersion.number}`
            : `V${v.number} · ${fmtDate(v.createdAt)} ${fmtTime(v.createdAt)}`}
        </p>
      </div>
      {previewQ.isLoading ? (
        <p className="muted-note">正在核对版本快照与业务数据影响…</p>
      ) : previewQ.error ? (
        <p className="inline-error" role="alert">
          {errorMessage(previewQ.error)}
        </p>
      ) : pv ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 10, fontSize: 12 }}>
          {!pv.canRollbackDirect && pv.blockedReason ? (
            <div className="inline-error" role="alert">
              {pv.blockedReason}
            </div>
          ) : null}
          <div className="notice-box" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <div>
              <b>操作类型：将线上切回旧版（立即对线上同事生效）</b>
            </div>
            <div>• <b>将会恢复：</b>{pv.whatWillRestore}</div>
            <div>• <b>已有业务记录：</b>{pv.dataHandling}</div>
            <div>• <b>编辑区草稿：</b>工作台当前草稿不受影响，可继续修改调试。</div>
          </div>
          {permChanges.length > 0 ? (
            <div
              style={{
                border: '1px solid #e2e8f0',
                borderRadius: 8,
                padding: 10,
                background: '#f8fafc',
                display: 'flex',
                flexDirection: 'column',
                gap: 4,
              }}
            >
              <b style={{ color: '#334155' }}>切回后线上权限将同步恢复为 V{v.number} 的规则：</b>
              <ul style={{ margin: 0, paddingLeft: 16, color: '#475569' }}>
                {permChanges.map((c, idx) => (
                  <li key={idx}>
                    <b>{c.label}</b>：{c.before} → {c.after}
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
        </div>
      ) : null}
      {error ? (
        <div className="inline-error" role="alert" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
          <span>{error}</span>
          {inProgressConflict ? (
            <button
              type="button"
              className="subtle-button"
              style={{ alignSelf: 'flex-start', fontSize: 11.5, padding: '3px 9px' }}
              onClick={() => {
                setError('');
                setInProgressConflict(false);
                invalidate(appId);
                void previewQ.refetch();
              }}
            >
              <Icon name="refresh" /> 刷新最新线上状态
            </button>
          ) : null}
        </div>
      ) : null}
    </Modal>
  );
}

/** 工作台里的版本历史与检查点时间旅行抽屉（原型 history-sheet）。 */
export function VersionSheet({
  appName,
  versions,
  loading,
  hasPublished,
  initialTab = 'versions',
  onClose,
  onPreview,
  onRestore,
  onRollbackLive,
  onOpenDataSnapshots,
  appId,
}: {
  appId: string;
  appName: string;
  versions: Version[];
  loading: boolean;
  hasPublished?: boolean;
  initialTab?: 'versions' | 'releases' | 'checkpoints';
  onClose: () => void;
  onPreview: (v: Version) => void;
  onRestore: (v: Version) => void;
  onRollbackLive?: (v: Version) => void;
  onOpenDataSnapshots?: () => void;
}) {
  const [sheetTab, setSheetTab] = useState<'versions' | 'releases' | 'checkpoints'>(initialTab);
  useEffect(() => {
    setSheetTab(initialTab);
  }, [initialTab]);
  const [q, setQ] = useState('');
  const [restoringCp, setRestoringCp] = useState<string | null>(null);
  const [confirmCpId, setConfirmCpId] = useState<string | null>(null);
  const [checkpointErr, setCheckpointErr] = useState('');
  const [expandedCp, setExpandedCp] = useState<string | null>(null);
  const invalidate = useInvalidateApp();
  const qc = useQueryClient();
  const cpQ = useQuery({
    queryKey: ['checkpoints', appId],
    queryFn: () => api.listCheckpoints(appId),
    staleTime: 10_000,
  });
  const releasesQ = useQuery({
    queryKey: ['releases', appId],
    queryFn: () => api.releases(appId),
    staleTime: 10_000,
  });
  const checkpoints = cpQ.data ?? [];
  const releases = releasesQ.data ?? [];
  useEscape(onClose);
  const sheet = useRef<HTMLElement>(null);
  useDialogFocus(sheet);
  const rows = versions.filter((v) => !q.trim() || v.title.toLowerCase().includes(q.trim().toLowerCase()) || `v${v.number}` === q.trim().toLowerCase() || (v.note ?? '').toLowerCase().includes(q.trim().toLowerCase()));
  const stageLabel = (stage: string) =>
    stage === 'pre_task' ? '任务前快照' : stage === 'restore' ? '回退快照' : '任务完成快照';

  const handleRestoreCheckpoint = async (cpId: string, title: string) => {
    setRestoringCp(cpId);
    setCheckpointErr('');
    try {
      const r = await api.restoreCheckpoint(appId, cpId);
      setConfirmCpId(null);
      setCheckpointErr('');
      invalidate(appId);
      void qc.invalidateQueries({ queryKey: ['checkpoints', appId] });
      toast(`已时间旅行回退到「${title}」（保存为 V${r.versionNumber}）。`);
      onClose();
    } catch (err) {
      if (err instanceof ApiError && err.code === 'DRAFT_PENDING') {
        setCheckpointErr(`${err.message}（请先在工作台保存或完成可视化编辑，再回退检查点。）`);
      } else if (err instanceof ApiError && err.code === 'APP_BUSY') {
        setCheckpointErr(`${err.message}（请等待当前任务完成或先停止任务，再回退检查点。）`);
      } else {
        setCheckpointErr(errorMessage(err));
      }
    } finally {
      setRestoringCp(null);
    }
  };

  return createPortal(
    <div className="sheet-backdrop" onClick={(e) => e.target === e.currentTarget && onClose()}>
      <section ref={sheet} className="history-sheet" role="dialog" aria-modal="true" aria-label="版本历史与检查点">
        <header>
          <div>
            <h2>版本与检查点</h2>
            <p>
              {appName} · {versions.length} 个版本 · {releases.length} 条发布记录 · {checkpoints.length} 个检查点
            </p>
          </div>
          <button className="icon-button" aria-label="关闭版本历史" onClick={onClose}>
            <Icon name="close" />
          </button>
        </header>
        <div className="sheet-mode-tabs" role="tablist">
          <button
            type="button"
            role="tab"
            aria-selected={sheetTab === 'versions'}
            className={sheetTab === 'versions' ? 'active' : ''}
            onClick={() => {
              setSheetTab('versions');
              setCheckpointErr('');
            }}
          >
            历史版本 ({versions.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={sheetTab === 'releases'}
            className={sheetTab === 'releases' ? 'active' : ''}
            onClick={() => {
              setSheetTab('releases');
              setCheckpointErr('');
            }}
          >
            发布与回退记录 ({releases.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={sheetTab === 'checkpoints'}
            className={sheetTab === 'checkpoints' ? 'active' : ''}
            onClick={() => {
              setSheetTab('checkpoints');
              setCheckpointErr('');
            }}
          >
            检查点 &amp; QA ({checkpoints.length})
          </button>
        </div>
        {sheetTab === 'versions' ? (
          <>
            <div
              style={{
                margin: '0 0 10px',
                padding: '9px 11px',
                borderRadius: 8,
                background: '#f8fafc',
                border: '1px solid #e2e8f0',
                fontSize: 11.5,
                color: '#475569',
                lineHeight: 1.55,
                display: 'flex',
                flexDirection: 'column',
                gap: 3,
              }}
            >
              <div>
                <b>三种恢复操作互不混淆：</b>
              </div>
              <div>
                1. <b>恢复到编辑区</b>：仅复制历史代码与规则为草稿，不动线上与业务数据；
              </div>
              <div>
                2. <b>将线上切回旧版</b>：把线上站点与规则切回曾上线的版本，保留全部业务记录；
              </div>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6, flexWrap: 'wrap' }}>
                <span>
                  3. <b>恢复业务数据</b>：仅回退云数据库记录，不改代码版本。
                </span>
                {onOpenDataSnapshots ? (
                  <button
                    type="button"
                    className="text-button"
                    style={{ fontSize: 11.5, padding: '1px 6px', color: '#2563eb' }}
                    onClick={() => {
                      onClose();
                      onOpenDataSnapshots();
                    }}
                  >
                    前往数据快照 →
                  </button>
                ) : null}
              </div>
            </div>
            <label className="search-field">
              <Icon name="search" />
              <input placeholder="输入标题搜索" aria-label="搜索当前应用版本" value={q} onChange={(e) => setQ(e.target.value)} />
            </label>
            <div className="sheet-versions">
              {loading ? <p className="muted-note">正在读取版本…</p> : null}
              {rows.map((v) => (
                <VersionRow
                  key={v.id}
                  appId={appId}
                  appName={appName}
                  version={v}
                  compact
                  hasPublished={hasPublished}
                  onPreview={() => onPreview(v)}
                  onRestore={() => onRestore(v)}
                  onRollbackLive={onRollbackLive ? () => onRollbackLive(v) : undefined}
                />
              ))}
              {!loading && !rows.length ? (
                <div className="empty-state">
                  <h3>没有匹配的版本</h3>
                  <p>{versions.length ? '换一个关键词试试。' : '应用生成后，每一次修改都会留下版本。'}</p>
                </div>
              ) : null}
            </div>
          </>
        ) : sheetTab === 'releases' ? (
          <div className="sheet-versions" aria-label="发布与回退记录">
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                gap: 8,
                marginBottom: 8,
                fontSize: 11.5,
                color: '#64748b',
              }}
            >
              <span>持久化保存每次上线、审批发布与线上回退的自动备份结果（刷新页面不丢失）。</span>
              <div style={{ display: 'flex', gap: 6, alignItems: 'center' }}>
                {onOpenDataSnapshots ? (
                  <button
                    type="button"
                    className="text-button"
                    style={{ fontSize: 11.5, color: '#2563eb' }}
                    onClick={() => {
                      onClose();
                      onOpenDataSnapshots();
                    }}
                  >
                    数据快照 →
                  </button>
                ) : null}
                <button
                  type="button"
                  className="text-button"
                  style={{ fontSize: 11.5 }}
                  disabled={releasesQ.isFetching}
                  onClick={() => void releasesQ.refetch()}
                >
                  <Icon name="refresh" className={releasesQ.isFetching ? 'spinning' : ''} /> 刷新
                </button>
              </div>
            </div>
            {releasesQ.isLoading ? <p className="muted-note">正在读取发布与回退记录…</p> : null}
            {releasesQ.error ? (
              <p className="inline-error" role="alert">{errorMessage(releasesQ.error)}</p>
            ) : null}
            {releases.map((r) => {
              const isRb = (r.actionKind || r.source) === 'rollback';
              const srcText = RELEASE_SOURCE_LABEL[r.actionKind || r.source] ?? r.source;
              const accText = RELEASE_ACCESS_LABEL[r.accessLevel] ?? r.accessLevel;
              const st = r.backupStatus || r.backupDetail?.status || 'not_applicable';
              return (
                <article key={r.id} className="version-row compact" style={{ alignItems: 'flex-start' }}>
                  <span className="timeline-dot">
                    <Icon name={isRb ? 'history' : 'globe'} />
                  </span>
                  <div className="version-main" style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
                    <div className="version-top" style={{ flexWrap: 'wrap', gap: 5 }}>
                      <span className="version-number">{isRb ? `回退至 V${r.versionNumber}` : `V${r.versionNumber}`}</span>
                      <span className={`tiny-badge ${isRb ? 'qa-warn' : 'online'}`}>{srcText}</span>
                      <span className="tiny-badge">{accText}</span>
                    </div>
                    {r.note ? <div style={{ fontSize: 12, color: '#334155' }}>{r.note}</div> : null}
                    <div className="version-author">
                      <span>操作人：{r.actor || '创作者'}</span>
                      <span>·</span>
                      <span>{fmtDate(r.createdAt)} {fmtTime(r.createdAt)}</span>
                    </div>
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 3, marginTop: 2 }}>
                      <div>{renderBackupBadge(r)}</div>
                      {(st === 'skipped_oversize' || st === 'failed') && (r.backupDetail?.reason || r.backupDetail?.nextAction) ? (
                        <div style={{ fontSize: 11, color: st === 'failed' ? '#991b1b' : '#92400e', lineHeight: 1.45 }}>
                          {r.backupDetail?.reason ? <span>原因：{r.backupDetail.reason}</span> : null}
                          {r.backupDetail?.nextAction ? (
                            <span>{r.backupDetail?.reason ? ' · ' : ''}建议：{r.backupDetail.nextAction}</span>
                          ) : null}
                        </div>
                      ) : st === 'not_applicable' && r.backupDetail?.reason ? (
                        <div style={{ fontSize: 11, color: '#64748b' }}>{r.backupDetail.reason}</div>
                      ) : null}
                    </div>
                  </div>
                </article>
              );
            })}
            {!releasesQ.isLoading && !releases.length ? (
              <div className="empty-state">
                <h3>暂无发布与回退记录</h3>
                <p>应用正式发布、审批上线或切回旧版后，记录与自动备份状态会永久保留在此。</p>
              </div>
            ) : null}
          </div>
        ) : (
          <div className="sheet-versions">
            {cpQ.isLoading ? <p className="muted-note">正在读取检查点…</p> : null}
            {checkpoints.map((cp) => {
              const open = expandedCp === cp.id;
              const confirming = confirmCpId === cp.id;
              return (
                <article key={cp.id} className="version-row compact cp-card">
                  <div className="version-main">
                    <div className="version-top">
                      <span className="tiny-badge current">{stageLabel(cp.stage)}</span>
                      {cp.hasSchema ? <span className="tiny-badge">含 Schema</span> : null}
                      {cp.qaScore !== null ? (
                        <span className={`tiny-badge ${cp.qaPassed ? 'online' : 'qa-warn'}`}>
                          QA {cp.qaScore}分 · {cp.qaPassed ? '通过' : '有缺陷'}
                        </span>
                      ) : null}
                    </div>
                    <h3>{cp.title}</h3>
                    <div className="version-author">
                      <code>{cp.gitCommit.slice(0, 7)}</code>
                      <span>·</span>
                      <span>{fmtDate(cp.createdAt)} {fmtTime(cp.createdAt)}</span>
                    </div>
                    {cp.qaReport?.summary ? (
                      <div className="cp-qa-summary">
                        <p>{cp.qaReport.summary}</p>
                        {(cp.qaReport.checklist?.length || cp.qaReport.defects?.length) ? (
                          <button type="button" className="text-button" onClick={() => setExpandedCp(open ? null : cp.id)}>
                            {open ? '收起 QA 详情' : '查看 QA 实测清单'}
                          </button>
                        ) : null}
                        {open ? (
                          <div className="cp-qa-detail">
                            {cp.qaReport.checklist?.map((it, idx) => (
                              <div key={idx} className="cp-qa-item">
                                <span>{it.passed ? '✓' : '✗'} {it.item}</span>
                                {it.evidence ? <small>{it.evidence}</small> : null}
                              </div>
                            ))}
                            {cp.qaReport.defects?.map((d, idx) => (
                              <div key={'d' + idx} className="cp-qa-defect">
                                <b>[{d.severity}] {d.area}</b>：{d.actual || d.repro}
                              </div>
                            ))}
                          </div>
                        ) : null}
                      </div>
                    ) : null}
                    {confirming ? (
                      <div className="cp-restore-confirm" role="alertdialog" aria-label={`确认回退检查点 ${cp.title}`}>
                        <p>
                          确认回退到「{cp.title}」？将恢复代码{cp.hasSchema ? '与数据库 Schema ' : ''}并生成新版本（线上版本不会自动变更）。
                        </p>
                        {checkpointErr ? (
                          <p className="inline-error" role="alert">
                            {checkpointErr}
                          </p>
                        ) : null}
                        <div className="cp-restore-confirm-actions">
                          <button
                            type="button"
                            className="task-pill ghost"
                            disabled={restoringCp === cp.id}
                            onClick={() => {
                              setConfirmCpId(null);
                              setCheckpointErr('');
                            }}
                          >
                            取消
                          </button>
                          <button
                            type="button"
                            className="task-pill danger"
                            disabled={restoringCp === cp.id}
                            onClick={() => void handleRestoreCheckpoint(cp.id, cp.title)}
                          >
                            {restoringCp === cp.id ? '回退中…' : '确认回退'}
                          </button>
                        </div>
                      </div>
                    ) : null}
                  </div>
                  <div className="version-actions">
                    <button
                      type="button"
                      className="text-button"
                      disabled={restoringCp !== null}
                      onClick={() => {
                        setConfirmCpId(confirming ? null : cp.id);
                        setCheckpointErr('');
                      }}
                    >
                      <Icon name="history" />
                      <span>{restoringCp === cp.id ? '回退中…' : '回退'}</span>
                    </button>
                  </div>
                </article>
              );
            })}
            {!cpQ.isLoading && !checkpoints.length ? (
              <div className="empty-state">
                <h3>暂无检查点</h3>
                <p>每次生成与修改前后都会自动保存代码与数据表检查点及质量检查报告。</p>
              </div>
            ) : null}
          </div>
        )}
        <div className="sheet-note">
          <Icon name="history" />
          检查点支持代码与 Schema 一键时间旅行回退，绝不丢失历史记录。
        </div>
      </section>
    </div>,
    document.body,
  );
}
