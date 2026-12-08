import { useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, api, errorMessage } from '../api/client';
import { qk } from '../api/queries';
import type { AdminPublishRequestItem, PublishConfigDrift } from '../api/types';

interface SchemaTypeIncompatibility {
  table: string;
  column: string;
  physicalType: string;
  declaredType: string;
  reason?: string;
}

type DriftWithSchemaCheck = PublishConfigDrift & {
  currentSchemaIncompatible?: boolean;
  currentSchemaIncompatibilities?: SchemaTypeIncompatibility[];
};

function readDriftWithSchema(drift?: PublishConfigDrift | null): DriftWithSchemaCheck | null {
  return (drift as DriftWithSchemaCheck | null | undefined) ?? null;
}

function isCurrentSchemaIncompatible(drift?: PublishConfigDrift | null): boolean {
  const d = readDriftWithSchema(drift);
  if (!d) return false;
  return Boolean(d.currentSchemaIncompatible)
    || d.canApplyCurrent === false
    || (d.currentSchemaIncompatibilities?.length ?? 0) > 0;
}
import { fmtTime } from '../lib/format';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';
import { DetailDrawer } from './DetailDrawer';
import { DashEmptyBox, DashPanelHead } from './DashboardCharts';
import {
  PublishAccessSummaryCard,
  ReleaseReviewSummaryCard,
  VibeRegistrationReadonlyTable,
  formatChineseDate,
} from '../workbench/PublishModal';

const STATUS_META: Record<string, { label: string; tone: string }> = {
  pending: { label: '待审核', tone: 'warn' },
  approved: { label: '已通过并上线', tone: 'ok' },
  rejected: { label: '已驳回', tone: 'err' },
  cancelled: { label: '已撤回', tone: 'muted' },
};

const ACCESS_LABELS: Record<string, string> = {
  public: '内网公开',
  login: '员工登录',
  members: '指定人员',
};

function formatMemberName(m: { loginName: string; realName?: string | null }) {
  return m.realName ? `${m.realName}(${m.loginName})` : m.loginName;
}

function membersPreview(item: AdminPublishRequestItem): { summary: string; title: string } | null {
  if (item.accessLevel !== 'members') return null;
  const list = item.accessMemberDetails?.length
    ? item.accessMemberDetails.map(formatMemberName)
    : (item.accessMembers ?? []);
  if (!list.length) return { summary: '未填写名单', title: '未填写指定访问人员名单' };
  const head = list.slice(0, 3).join('、');
  return {
    summary: list.length > 3 ? `${head} 等 ${list.length} 人` : head,
    title: `指定人员（${list.length} 人）：${list.join('、')}`,
  };
}

export function AdminPublishReviewPanel({ onReviewed }: { onReviewed?: () => void }) {
  const qc = useQueryClient();
  const [statusFilter, setStatusFilter] = useState<'all' | 'pending' | 'approved' | 'rejected' | 'cancelled'>('pending');
  const [query, setQuery] = useState('');
  const [selected, setSelected] = useState<AdminPublishRequestItem | null>(null);
  const [comment, setComment] = useState('');
  const [driftMode, setDriftMode] = useState<'submitted' | 'current' | ''>('');
  const [busy, setBusy] = useState<'approve' | 'reject' | null>(null);

  const listQ = useQuery({
    queryKey: ['admin-publish-requests', statusFilter, query],
    queryFn: () => api.adminPublishRequests({ status: statusFilter, q: query.trim() || undefined }),
  });

  const data = listQ.data;
  const items = data?.items ?? [];

  const [driftRefreshedHint, setDriftRefreshedHint] = useState('');

  const openDetail = (item: AdminPublishRequestItem) => {
    setSelected(item);
    setComment(item.reviewComment ?? '');
    setDriftMode('');
    setDriftRefreshedHint('');
    void api.adminPublishRequest(item.id)
      .then((fresh) => setSelected((cur) => (cur && cur.id === item.id ? fresh : cur)))
      .catch(() => {});
  };

  const refresh = async () => {
    await Promise.all([
      qc.invalidateQueries({ queryKey: ['admin-publish-requests'] }),
      qc.invalidateQueries({ queryKey: qk.adminOverview }),
    ]);
    onReviewed?.();
  };

  const formatBackupToast = (bk?: import('../api/types').AutoBackupOutcome | null) => {
    if (!bk || bk.status === 'not_applicable') return '';
    if (bk.status === 'succeeded') return ` · 备份成功（${bk.snapshotId}，${bk.totalRows ?? 0} 条）`;
    if (bk.status === 'skipped_oversize') return ` · ⚠ 备份超限跳过（${bk.reason || '超上限'}，${bk.nextAction || '请导出 CSV'}）`;
    return ` · ⚠ 备份失败（${bk.reason || '异常'}，${bk.nextAction || '请手动备份'}）`;
  };

  const reloadSingle = async (id: string) => {
    try {
      const fresh = await api.adminPublishRequest(id);
      setSelected(fresh);
      return fresh;
    } catch {
      const refreshed = await listQ.refetch();
      const latest = refreshed.data?.items.find((x) => x.id === id) ?? null;
      if (latest) setSelected(latest);
      return latest;
    }
  };

  const approve = async () => {
    if (!selected || busy) return;
    const drift = readDriftWithSchema(selected.configDrift);
    const hasDrift = Boolean(drift?.hasDrift);
    const submittedUnavailable = Boolean(drift?.submittedCloudUnavailable)
      || drift?.canApplySubmitted === false;
    const currentSchemaBlocked = isCurrentSchemaIncompatible(drift);
    if (hasDrift && !driftMode) {
      toast('审批期间配置发生了变化，请先在下方确认要按「提审时快照」还是「最新草稿配置」发布。', 'error');
      return;
    }
    if (driftMode === 'submitted' && submittedUnavailable) {
      toast('提审时的云数据库配置当前不可用，请刷新差异核对后重新选择发布方式。', 'error');
      return;
    }
    if ((driftMode === 'current' || !hasDrift) && currentSchemaBlocked) {
      toast('目标版本的 cloud/schema.sql 与现有物理数据表存在不兼容的字段类型，请先修正表结构或迁移物理列后再审批。', 'error');
      return;
    }
    setBusy('approve');
    setDriftRefreshedHint('');
    try {
      const fp = drift?.currentFingerprint ?? selected.submittedSnapshot?.configFingerprint ?? undefined;
      const res = await api.adminApprovePublishRequest(
        selected.id,
        comment,
        hasDrift
          ? { applyMode: driftMode as 'submitted' | 'current', expectedFingerprint: fp }
          : fp ? { expectedFingerprint: fp } : undefined,
      );
      toast(`已审核通过并正式发布上线：${res.siteUrl || selected.appName}${formatBackupToast(res.autoBackup)}`, 'ok');
      setSelected(null);
      setComment('');
      setDriftMode('');
      await refresh();
    } catch (err) {
      if (err instanceof ApiError && err.code === 'SCHEMA_TYPE_INCOMPATIBLE') {
        toast(err.message, 'error');
        setDriftMode('');
        await reloadSingle(selected.id);
        setDriftRefreshedHint(err.message);
        void listQ.refetch();
      } else if (err instanceof ApiError && err.code === 'SUBMITTED_CLOUD_CONFIG_UNAVAILABLE') {
        toast(err.message, 'error');
        setDriftMode('');
        await reloadSingle(selected.id);
        setDriftRefreshedHint(err.message);
        void listQ.refetch();
      } else if (err instanceof ApiError && err.code === 'PUBLISH_IN_PROGRESS') {
        toast(err.message, 'error');
        setDriftRefreshedHint(err.message);
        await reloadSingle(selected.id);
        void listQ.refetch();
      } else if (err instanceof ApiError && err.code === 'REVIEW_CONFIG_DRIFT') {
        toast(err.message, 'error');
        setDriftMode('');
        await reloadSingle(selected.id);
        setDriftRefreshedHint('你打开审批抽屉后配置再次发生了变化，已自动刷新最新差异，请核对后重新选择并确认发布。');
        void listQ.refetch();
      } else if (err instanceof ApiError && (err.code === 'ALREADY_REVIEWED' || err.code === 'INVALID_STATE')) {
        toast(err.message, 'error');
        setDriftMode('');
        await reloadSingle(selected.id);
        await refresh();
      } else {
        toast(errorMessage(err), 'error');
      }
    } finally {
      setBusy(null);
    }
  };

  const reject = async () => {
    if (!selected || busy) return;
    if (!comment.trim()) {
      toast('请先填写驳回原因，再点击驳回申请。', 'error');
      return;
    }
    setBusy('reject');
    try {
      await api.adminRejectPublishRequest(selected.id, comment.trim());
      toast('已驳回该发布申请，申请人可在工作台查看驳回意见并修改重提。', 'ok');
      setSelected(null);
      setComment('');
      await refresh();
    } catch (err) {
      if (err instanceof ApiError && (err.code === 'ALREADY_REVIEWED' || err.code === 'INVALID_STATE')) {
        toast(err.message, 'error');
        await reloadSingle(selected.id);
        await refresh();
      } else {
        toast(errorMessage(err), 'error');
      }
    } finally {
      setBusy(null);
    }
  };

  return (
    <div className="gov-stack">
      <div className="dash-panel">
        <DashPanelHead
          icon="check"
          tone="violet"
          title="应用发布审核（Vibe Coding 应用登记表）"
          sub="所有应用正式发布上线前均需提交登记表，管理员核验业务背景、数据范围与预期收益并审批通过后自动正式上线"
          right={
            <button
              type="button"
              className="subtle-button dash-compact-btn"
              disabled={listQ.isFetching}
              onClick={() => void listQ.refetch()}
            >
              <Icon name="refresh" className={listQ.isFetching ? 'spinning' : ''} /> 刷新列表
            </button>
          }
        />

        <div className="gov-filter-bar" style={{ marginBottom: 14, display: 'flex', gap: 10, flexWrap: 'wrap', alignItems: 'center', justifyContent: 'space-between' }}>
          <div className="review-filter-pills" role="tablist" aria-label="审核状态筛选">
            {(
              [
                ['pending', `待审核 (${data?.pendingCount ?? 0})`],
                ['approved', `已通过 (${data?.approvedCount ?? 0})`],
                ['rejected', `已驳回 (${data?.rejectedCount ?? 0})`],
                ['cancelled', `已撤回 (${data?.cancelledCount ?? 0})`],
                ['all', `全部 (${data?.total ?? 0})`],
              ] as const
            ).map(([k, label]) => (
              <button
                key={k}
                type="button"
                role="tab"
                aria-selected={statusFilter === k}
                className={`review-filter-pill ${statusFilter === k ? 'active' : ''}`}
                onClick={() => setStatusFilter(k)}
              >
                {label}
              </button>
            ))}
          </div>
          <input
            type="search"
            className="review-search-input"
            aria-label="检索发布审核单"
            placeholder="搜索应用名称 / 所属部门 / 联系人 / 指定人员 / 单号…"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          />
        </div>

        {listQ.isLoading && !data ? (
          <div className="muted-note" style={{ padding: '20px 0', textAlign: 'center' }}>
            正在加载发布审核列表…
          </div>
        ) : items.length === 0 ? (
          <DashEmptyBox
            icon="check"
            title={statusFilter === 'pending' ? '当前没有待审核的发布申请' : '没有匹配的发布审核记录'}
            hint={statusFilter === 'pending' ? '所有待审应用均已处理完毕。' : '尝试切换状态筛选或清空搜索关键词。'}
          />
        ) : (
          <div className="dash-table-wrap">
            <table className="dash-table">
              <thead>
                <tr>
                  <th>应用名称 / 版本</th>
                  <th>应用所属部门</th>
                  <th>预期用户与范围</th>
                  <th>部署方式 / 权限</th>
                  <th>主备联系人</th>
                  <th>预计使用周期</th>
                  <th>提交时间</th>
                  <th>状态</th>
                  <th>操作</th>
                </tr>
              </thead>
              <tbody>
                {items.map((it) => {
                  const st = STATUS_META[it.status] ?? { label: it.status, tone: 'muted' };
                  return (
                    <tr key={it.id}>
                      <td>
                        <div className="review-app-cell">
                          <b>{it.appName}</b>
                          <small>
                            <code>V{it.versionNumber}</code>
                            {it.framework ? ` · ${it.framework}` : ''}
                            {it.appType ? ` · ${it.appType}` : ''}
                          </small>
                        </div>
                      </td>
                      <td>{it.department}</td>
                      <td>{it.targetUsers}</td>
                      <td>
                        {(() => {
                          const mp = membersPreview(it);
                          const cnt = it.accessMemberDetails?.length ?? it.accessMembers?.length ?? 0;
                          return (
                            <div className="review-app-cell">
                              <span>{it.deployMode}</span>
                              <small>
                                {ACCESS_LABELS[it.accessLevel] ?? it.accessLevel}
                                {it.accessLevel === 'members' ? `（${cnt} 人）` : ''}
                              </small>
                              {mp ? (
                                <span className="review-members-preview" title={mp.title}>
                                  {mp.summary}
                                </span>
                              ) : null}
                            </div>
                          );
                        })()}
                      </td>
                      <td>
                        <div className="review-app-cell">
                          <span>{it.contacts}</span>
                          {it.submitterName && it.submitterName !== it.contacts ? (
                            <small>提交人：{it.submitterName}</small>
                          ) : null}
                        </div>
                      </td>
                      <td style={{ whiteSpace: 'nowrap' }}>{formatChineseDate(it.expectedUntil)}</td>
                      <td style={{ whiteSpace: 'nowrap' }}>{fmtTime(it.createdAt)}</td>
                      <td>
                        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, alignItems: 'flex-start' }}>
                          <span className={`review-status-pill ${st.tone}`}>{st.label}</span>
                          {it.status === 'pending' && isCurrentSchemaIncompatible(it.configDrift) ? (
                            <span
                              className="review-status-pill err"
                              title="目标版本的 cloud/schema.sql 与物理数据表列类型不兼容，需修正表结构或迁移后再审批"
                              style={{ fontSize: 10.5 }}
                            >
                              字段类型冲突
                            </span>
                          ) : it.status === 'pending' && it.configDrift?.hasDrift ? (
                            <span
                              className="review-status-pill err"
                              title="提审后访问范围或权限配置已变化，审批时需二次确认生效内容"
                              style={{ fontSize: 10.5 }}
                            >
                              配置有变化
                            </span>
                          ) : null}
                        </div>
                      </td>
                      <td style={{ whiteSpace: 'nowrap' }}>
                        <button
                          type="button"
                          className={it.status === 'pending' ? 'primary-button dash-compact-btn' : 'subtle-button dash-compact-btn'}
                          onClick={() => openDetail(it)}
                        >
                          {it.status === 'pending' ? '审阅与审批' : '查看登记表'}
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {selected ? (
        <DetailDrawer
          open
          width={740}
          title={selected.status === 'pending' ? '发布审核 · 查看登记表与审批' : '发布审核记录详情'}
          badge={
            <span className={`review-status-pill ${(STATUS_META[selected.status] ?? { tone: 'muted' }).tone}`}>
              {(STATUS_META[selected.status] ?? { label: selected.status }).label}
            </span>
          }
          sub={`申请单 ${selected.id} · 版本 V${selected.versionNumber} · 提交于 ${fmtTime(selected.createdAt)}`}
          onClose={() => !busy && setSelected(null)}
          footerHint={
            selected.status === 'pending'
              ? '审核通过将立即正式发布该版本上线，并写入平台审计日志'
              : selected.reviewedAt
                ? `审核人 ${selected.reviewerActor || '—'} · ${fmtTime(selected.reviewedAt)}`
                : undefined
          }
          footer={
            selected.status === 'pending' ? (
              <>
                <button type="button" className="subtle-button" disabled={!!busy} onClick={() => setSelected(null)}>
                  取消
                </button>
                <button
                  type="button"
                  className="danger-button"
                  disabled={!!busy}
                  onClick={() => void reject()}
                >
                  {busy === 'reject' ? '驳回中…' : '驳回申请'}
                </button>
                <button
                  type="button"
                  className="primary-button"
                  disabled={
                    !!busy
                    || (Boolean(selected.configDrift?.hasDrift) && !driftMode)
                    || (driftMode === 'submitted' && (Boolean(selected.configDrift?.submittedCloudUnavailable) || selected.configDrift?.canApplySubmitted === false))
                    || (driftMode === 'current' && isCurrentSchemaIncompatible(selected.configDrift))
                    || (!selected.configDrift?.hasDrift && isCurrentSchemaIncompatible(selected.configDrift))
                  }
                  onClick={() => void approve()}
                >
                  {busy === 'approve'
                    ? '发布上线中…'
                    : selected.configDrift?.hasDrift
                      ? driftMode === 'submitted'
                        ? '按提审快照通过并发布'
                        : driftMode === 'current'
                          ? '确认按最新配置通过并发布'
                          : '请先确认生效配置'
                      : '审核通过并正式发布'}
                </button>
              </>
            ) : (
              <>
                {selected.publishedSiteUrl ? (
                  <button
                    type="button"
                    className="subtle-button"
                    onClick={() => window.open(selected.publishedSiteUrl!, '_blank', 'noopener')}
                  >
                    打开线上站点 <Icon name="external" />
                  </button>
                ) : null}
                <button type="button" className="primary-button" onClick={() => setSelected(null)}>
                  关闭
                </button>
              </>
            )
          }
        >
          <div className="review-drawer-body">
            <div className="review-drawer-meta">
              <div>
                <span>应用 ID</span>
                <code>{selected.appId}</code>
              </div>
              <div>
                <span>形态 / 框架</span>
                <b>
                  {selected.appType || '—'} · {selected.framework || selected.projectKind || '—'}
                </b>
              </div>
              <div>
                <span>上线访问权限</span>
                <b>
                  {ACCESS_LABELS[selected.accessLevel] ?? selected.accessLevel}
                  {selected.accessLevel === 'members'
                    ? `（${selected.accessMemberDetails?.length ?? selected.accessMembers?.length ?? 0} 人）`
                    : ''}
                </b>
              </div>
              <div className="review-drawer-links">
                {selected.previewUrl ? (
                  <button
                    type="button"
                    className="subtle-button dash-compact-btn"
                    onClick={() => window.open(selected.previewUrl!, '_blank', 'noopener')}
                  >
                    <Icon name="eye" /> 预览待发版本
                  </button>
                ) : null}
                <button
                  type="button"
                  className="subtle-button dash-compact-btn"
                  onClick={() => window.open(`/apps/${selected.appId}`, '_blank', 'noopener')}
                >
                  <Icon name="external" /> 打开工作台
                </button>
              </div>
            </div>

            {selected.status === 'pending' && selected.configDrift?.hasDrift ? (
              <div
                role="alert"
                aria-label="审批期间配置变更警告"
                style={{
                  border: '1.5px solid #f59e0b',
                  background: '#fffbeb',
                  borderRadius: 10,
                  padding: 12,
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 8,
                  fontSize: 12,
                }}
              >
                <div style={{ display: 'flex', alignItems: 'center', gap: 6, color: '#92400e' }}>
                  <Icon name="alert" />
                  <b style={{ fontSize: 13 }}>审批期间影响上线的配置已发生变化，请确认实际生效内容</b>
                </div>
                <ul style={{ margin: 0, paddingLeft: 18, color: '#78350f', display: 'flex', flexDirection: 'column', gap: 4 }}>
                  {(selected.configDrift.changes ?? []).map((c, idx) => (
                    <li key={idx}>
                      <b>{c.label}</b>：提审时「{c.before}」 → 当前草稿「<b>{c.after}</b>」
                    </li>
                  ))}
                </ul>
                {selected.configDrift.newerDraftVersion ? (
                  <p style={{ margin: 0, color: '#92400e' }}>
                    注：作者草稿已推进至 <b>V{selected.configDrift.newerDraftVersion.number}</b>，本次审批仍发布申请单绑定的 <b>V{selected.versionNumber}</b> 代码版本。
                  </p>
                ) : null}
                {selected.configDrift.submittedCloudUnavailable ? (
                  <div
                    role="alert"
                    style={{
                      border: '1px solid #ef4444',
                      background: '#fef2f2',
                      color: '#991b1b',
                      borderRadius: 8,
                      padding: '8px 10px',
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 4,
                    }}
                  >
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                      <b>提审时的云数据库配置已不可用（无法原样按提审快照发布）</b>
                      <button
                        type="button"
                        className="subtle-button dash-compact-btn"
                        disabled={!!busy}
                        onClick={() => {
                          setDriftMode('');
                          void reloadSingle(selected.id);
                        }}
                      >
                        <Icon name="refresh" /> 刷新差异
                      </button>
                    </div>
                    <span>
                      {selected.configDrift.cloudDriftReason ||
                        '云数据库在提审后被关闭或必需物理表发生不兼容变更。'}
                    </span>
                    <span style={{ fontSize: 11.5 }}>
                      云库状态：提审时 <b>{selected.configDrift.submittedCloudEnabled ? '已启用' : '未启用'}</b> → 当前{' '}
                      <b>{selected.configDrift.currentCloudEnabled ? '已启用' : '未启用'}</b>
                      {(selected.configDrift.missingTables?.length ?? 0) > 0
                        ? ` · 缺失表：${selected.configDrift.missingTables!.join('、')}`
                        : ''}
                      {(selected.configDrift.incompatibleColumns?.length ?? 0) > 0
                        ? ` · 冲突字段：${selected.configDrift.incompatibleColumns!.join('、')}`
                        : ''}
                    </span>
                  </div>
                ) : null}
                {isCurrentSchemaIncompatible(selected.configDrift) ? (
                  <div
                    role="alert"
                    aria-label="物理表字段类型不兼容警告"
                    style={{
                      border: '1px solid #ef4444',
                      background: '#fef2f2',
                      color: '#991b1b',
                      borderRadius: 8,
                      padding: '8px 10px',
                      display: 'flex',
                      flexDirection: 'column',
                      gap: 4,
                    }}
                  >
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
                      <b>目标版本云表字段类型与物理表不兼容（SCHEMA_TYPE_INCOMPATIBLE，禁止按最新配置发布）</b>
                      <button
                        type="button"
                        className="subtle-button dash-compact-btn"
                        disabled={!!busy}
                        onClick={() => {
                          setDriftMode('');
                          void reloadSingle(selected.id);
                        }}
                      >
                        <Icon name="refresh" /> 刷新差异
                      </button>
                    </div>
                    {(readDriftWithSchema(selected.configDrift)?.currentSchemaIncompatibilities?.length ?? 0) > 0 ? (
                      <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2 }}>
                        {readDriftWithSchema(selected.configDrift)!.currentSchemaIncompatibilities!.map((inc, idx) => (
                          <li key={idx}>
                            <code>{inc.table}.{inc.column}</code>：物理类型 <b>{inc.physicalType}</b> ≠ 声明类型{' '}
                            <b>{inc.declaredType}</b>
                          </li>
                        ))}
                      </ul>
                    ) : (
                      <span>
                        {(selected.configDrift.incompatibleColumns?.length ?? 0) > 0
                          ? `冲突字段：${selected.configDrift.incompatibleColumns!.join('、')}`
                          : '存在物理表列类型与 cloud/schema.sql 声明不一致。'}
                      </span>
                    )}
                    <span style={{ fontSize: 11.5 }}>
                      请先修正 <code>cloud/schema.sql</code> 中的字段类型，或完成物理表列类型兼容迁移后刷新再审批。
                    </span>
                  </div>
                ) : null}
                <div style={{ display: 'flex', flexDirection: 'column', gap: 6, paddingTop: 6, borderTop: '1px dashed #fcd34d' }}>
                  <label
                    style={{
                      display: 'flex',
                      alignItems: 'flex-start',
                      gap: 8,
                      cursor: selected.configDrift.submittedCloudUnavailable ? 'not-allowed' : 'pointer',
                      color: selected.configDrift.submittedCloudUnavailable ? '#94a3b8' : '#78350f',
                    }}
                  >
                    <input
                      type="radio"
                      name="drift-apply-mode"
                      disabled={Boolean(selected.configDrift.submittedCloudUnavailable) || selected.configDrift.canApplySubmitted === false}
                      checked={driftMode === 'submitted'}
                      onChange={() => setDriftMode('submitted')}
                    />
                    <span>
                      <b>按提审时快照发布</b>
                      {selected.configDrift.submittedCloudUnavailable
                        ? '（当前不可用：提审云库已关闭、物理表缺失或字段类型冲突，请先修复或改选最新配置）'
                        : '（严格以提审时的访问范围与权限生效，忽略提审后的草稿改动）'}
                    </span>
                  </label>
                  <label
                    style={{
                      display: 'flex',
                      alignItems: 'flex-start',
                      gap: 8,
                      cursor: isCurrentSchemaIncompatible(selected.configDrift) ? 'not-allowed' : 'pointer',
                      color: isCurrentSchemaIncompatible(selected.configDrift) ? '#94a3b8' : '#78350f',
                    }}
                  >
                    <input
                      type="radio"
                      name="drift-apply-mode"
                      disabled={isCurrentSchemaIncompatible(selected.configDrift)}
                      checked={driftMode === 'current'}
                      onChange={() => setDriftMode('current')}
                    />
                    <span>
                      <b>确认并按最新配置发布</b>
                      {isCurrentSchemaIncompatible(selected.configDrift)
                        ? '（当前不可用：目标版本 cloud/schema.sql 与现有物理表存在不兼容字段类型，请先修正表结构或迁移物理列）'
                        : '（我已核对以上变更，同意以当前最新草稿的访问与权限配置上线）'}
                    </span>
                  </label>
                </div>
              </div>
            ) : selected.status === 'pending' && selected.configDrift?.newerDraftVersion ? (
              <div
                style={{
                  border: '1px solid #cbd5e1',
                  background: '#f8fafc',
                  borderRadius: 8,
                  padding: '8px 12px',
                  fontSize: 12,
                  color: '#475569',
                }}
              >
                提示：作者草稿已更新至 <b>V{selected.configDrift.newerDraftVersion.number}</b>，本申请单绑定发布的仍是 <b>V{selected.versionNumber}</b>。
              </div>
            ) : null}

            {driftRefreshedHint ? (
              <div
                role="alert"
                style={{
                  padding: '8px 11px',
                  borderRadius: 8,
                  border: '1px solid #ef4444',
                  background: '#fef2f2',
                  color: '#991b1b',
                  fontSize: 12,
                  fontWeight: 500,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                }}
              >
                <span>{driftRefreshedHint}</span>
                <button
                  type="button"
                  className="subtle-button dash-compact-btn"
                  disabled={!!busy}
                  onClick={() => {
                    setDriftMode('');
                    setDriftRefreshedHint('');
                    void reloadSingle(selected.id);
                    void listQ.refetch();
                  }}
                >
                  <Icon name="refresh" /> 刷新
                </button>
              </div>
            ) : null}

            <ReleaseReviewSummaryCard
              versionNumber={selected.versionNumber}
              fromVersionNumber={selected.diffVsLive?.fromVersionNumber ?? selected.submittedSnapshot?.previousPublishedVersionNumber}
              diff={selected.diffVsLive ?? selected.submittedSnapshot?.diffVsLive}
              verify={selected.verifySummary ?? selected.submittedSnapshot?.verifySummary}
              legacyAudit={selected.submittedSnapshot?.legacyReconcileAudit}
            />

            <PublishAccessSummaryCard item={selected} />

            <VibeRegistrationReadonlyTable item={selected} />

            {selected.status === 'pending' ? (
              <div className="review-decision-box">
                <label className="field-label" htmlFor="admin-review-comment">
                  审核意见 / 驳回原因（通过时选填，驳回时必填）
                </label>
                <textarea
                  id="admin-review-comment"
                  rows={3}
                  maxLength={1000}
                  placeholder="填写审核备注；如驳回请写清需要补充的业务背景、数据合规说明或整改项…"
                  value={comment}
                  onChange={(e) => setComment(e.target.value)}
                />
              </div>
            ) : selected.reviewComment ? (
              <div className={`publish-review-banner ${selected.status === 'rejected' ? 'rejected' : 'approved'}`}>
                <Icon name={selected.status === 'rejected' ? 'alert' : 'check'} />
                <div>
                  <b>{selected.status === 'rejected' ? '驳回原因' : '审批意见'}</b>
                  <p>{selected.reviewComment}</p>
                </div>
              </div>
            ) : null}
          </div>
        </DetailDrawer>
      ) : null}
    </div>
  );
}
