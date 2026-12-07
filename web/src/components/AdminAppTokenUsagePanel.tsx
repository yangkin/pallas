import { useEffect, useMemo, useState } from 'react';
import { keepPreviousData, useQuery } from '@tanstack/react-query';
import { errorMessage } from '../api/client';
import {
  fetchAdminAppTokenDetail,
  fetchAdminAppTokenUsage,
  type AppTokenUsageItem,
  type TokenUsageAppStatus,
  type TokenUsageRange,
  type TokenUsageSortBy,
} from '../api/tokenUsage';
import { Icon } from '../lib/icons';
import { fmtTime } from '../lib/format';
import { toast } from '../lib/store';
import { DashPanelHead, MultiTrendChart, fmtDurationMs, fmtNum, fmtTokens, type SeriesPoint } from './DashboardCharts';
import { DetailDrawer } from './DetailDrawer';
import { formatOwnerIdentity } from './OwnerPicker';
import { Pagination } from './Pagination';
import { Select } from './Select';
import '../styles/token-usage.css';

const RANGE_OPTIONS: { value: Exclude<TokenUsageRange, 'custom'>; label: string }[] = [
  { value: 'all', label: '全部时间（从头到尾）' },
  { value: 'today', label: '今天' },
  { value: '7d', label: '近 7 天' },
  { value: '30d', label: '近 30 天' },
  { value: '90d', label: '近 90 天' },
];

const STATUS_OPTIONS: { value: TokenUsageAppStatus; label: string }[] = [
  { value: 'active', label: '在用应用' },
  { value: 'all', label: '含已删除' },
  { value: 'deleted', label: '仅回收站' },
];

const STAGE_OPTIONS: { value: string; label: string }[] = [
  { value: 'all', label: '全部阶段' },
  { value: 'planning', label: '规划期（建前+计划）' },
  { value: 'building', label: '研发期（生成+修改+问答）' },
  { value: 'runtime', label: '运行期（应用AI+助手）' },
];

const LIFECYCLE_COLORS = {
  planning: '#7c3aed',
  generate: '#165dff',
  modify: '#0284c7',
  workbenchAsk: '#0d9488',
  runtime: '#d97706',
};

const GROUP_LABELS: Record<'planning' | 'building' | 'runtime', string> = {
  planning: '规划期',
  building: '研发期',
  runtime: '运行期',
};

const TASK_TYPE_LABELS: Record<string, string> = {
  plan: '需求规划',
  generate: '首次生成',
  modify: '对话修改',
  import: '代码导入',
  clone: '模板复刻',
  visual_save: '手动微调',
  code_save: '代码编辑',
};

function downloadCsv(filename: string, header: string[], rows: (string | number)[][]) {
  const esc = (v: string | number) => {
    const s = String(v ?? '');
    return /[",\n\r]/.test(s) ? `"${s.replace(/"/g, '""')}"` : s;
  };
  const csv = '\uFEFF' + [header, ...rows].map((r) => r.map(esc).join(',')).join('\n');
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' });
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  a.click();
  URL.revokeObjectURL(url);
}

export function AdminAppTokenUsagePanel({ workspaceId }: { workspaceId?: string }) {
  const [range, setRange] = useState<Exclude<TokenUsageRange, 'custom'>>('all');
  const [status, setStatus] = useState<TokenUsageAppStatus>('active');
  const [stage, setStage] = useState<string>('all');
  const [queryInput, setQueryInput] = useState('');
  const [debouncedQuery, setDebouncedQuery] = useState('');
  const [sortBy, setSortBy] = useState<TokenUsageSortBy>('totalTokens');
  const [sortDir, setSortDir] = useState<'asc' | 'desc'>('desc');
  const [page, setPage] = useState(1);
  const [pageSize, setPageSize] = useState(20);
  const [selectedApp, setSelectedApp] = useState<{ appId: string; appName: string } | null>(null);
  const [drawerTab, setDrawerTab] = useState<'tasks' | 'calls'>('tasks');
  const [exporting, setExporting] = useState(false);

  useEffect(() => {
    const t = window.setTimeout(() => {
      setDebouncedQuery(queryInput.trim());
      setPage(1);
    }, 220);
    return () => window.clearTimeout(t);
  }, [queryInput]);

  useEffect(() => {
    setPage(1);
  }, [range, status, stage, workspaceId, sortBy, sortDir]);

  const listQ = useQuery({
    queryKey: ['admin', 'token-usage', 'apps', { range, status, stage, q: debouncedQuery, workspaceId, sortBy, sortDir, page, pageSize }],
    queryFn: () =>
      fetchAdminAppTokenUsage({
        range,
        status,
        stage,
        q: debouncedQuery || undefined,
        workspaceId: workspaceId || undefined,
        sortBy,
        sortDir,
        page,
        pageSize,
      }),
    placeholderData: keepPreviousData,
    staleTime: 20_000,
  });

  const detailQ = useQuery({
    queryKey: ['admin', 'token-usage', 'detail', selectedApp?.appId, range],
    queryFn: () => fetchAdminAppTokenDetail(selectedApp!.appId, { range }),
    enabled: Boolean(selectedApp?.appId),
    staleTime: 15_000,
  });

  const data = listQ.data;
  const summary = data?.summary;
  const items = data?.items ?? [];
  const pagination = data?.pagination;

  const toggleSort = (col: TokenUsageSortBy) => {
    if (sortBy === col) {
      setSortDir((d) => (d === 'desc' ? 'asc' : 'desc'));
    } else {
      setSortBy(col);
      setSortDir('desc');
    }
  };

  const sortArrow = (col: TokenUsageSortBy) => (sortBy === col ? (sortDir === 'desc' ? ' ↓' : ' ↑') : '');

  const handleExportCsv = async () => {
    setExporting(true);
    try {
      const full = await fetchAdminAppTokenUsage({
        range,
        status,
        stage,
        q: debouncedQuery || undefined,
        workspaceId: workspaceId || undefined,
        sortBy,
        sortDir,
        page: 1,
        pageSize: 200,
      });
      const header = [
        '排名',
        '应用名称',
        '应用ID',
        '归属人',
        '工作空间',
        '状态',
        '累计总Token',
        '格式化Token',
        '占比(%)',
        '输入Token',
        '输出Token',
        '缓存Token',
        '推理Token',
        '规划期(建前+计划)',
        '首次生成',
        '对话修改',
        '工作台问答',
        '其他研发',
        '应用内AI',
        '应用悬浮助手',
        '调用次数',
        '关联任务数',
        '估算成本($)',
        '首次消耗',
        '最近消耗',
      ];
      const rows = full.items.map((it) => [
        it.rank,
        it.appName,
        it.appId,
        it.ownerName,
        it.workspaceId ?? '',
        it.purged ? '已彻底清除' : it.deleted ? '回收站' : it.published ? '已发布' : '未发布',
        it.totalTokens,
        fmtTokens(it.totalTokens),
        it.sharePct,
        it.inputTokens,
        it.outputTokens,
        it.cachedTokens,
        it.reasoningTokens,
        it.planningTotal,
        it.stages.generate,
        it.stages.modify,
        it.stages.workbenchAsk,
        it.stages.otherBuild,
        it.stages.appAi,
        it.stages.appAssistant,
        it.calls,
        it.taskCount,
        it.cost,
        it.firstUsedAt ?? '',
        it.lastUsedAt ?? '',
      ]);
      downloadCsv(`zhiye-app-token-usage-${range}-${new Date().toISOString().slice(0, 10)}.csv`, header, rows);
      toast(`已导出 ${rows.length} 个应用的 Token 消耗统计 CSV`, 'ok');
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setExporting(false);
    }
  };

  const detail = detailQ.data;
  const detailTrendPoints = useMemo<SeriesPoint[]>(
    () =>
      (detail?.daily ?? []).map((d) => ({
        date: d.date,
        primary: d.planningTokens + d.buildingTokens,
        secondary: d.runtimeTokens,
      })),
    [detail?.daily],
  );

  const engTotal = (summary?.planningTotal ?? 0) + (summary?.buildingTotal ?? 0);

  return (
    <div className="dash-panel tok-panel">
      <DashPanelHead
        icon="spark"
        tone="violet"
        title={`应用全生命周期 Token 消耗统计（${summary?.appCountWithUsage ?? 0}）`}
        sub="覆盖每个应用从头到尾的全部模型消耗：建前澄清对话 → 创造计划 → 代码生成/修改 → 工作台问答 → 运行期应用内 AI 与悬浮助手"
        right={
          <div className="dash-toolbar-group">
            <Select
              ariaLabel="统计时间范围"
              value={range}
              onChange={(v) => setRange(v as Exclude<TokenUsageRange, 'custom'>)}
              options={RANGE_OPTIONS}
            />
            <Select
              ariaLabel="应用状态筛选"
              value={status}
              onChange={(v) => setStatus(v as TokenUsageAppStatus)}
              options={STATUS_OPTIONS}
            />
            <Select
              ariaLabel="生命周期阶段筛选"
              value={stage}
              onChange={setStage}
              options={STAGE_OPTIONS}
            />
            <label className="dash-search">
              <Icon name="search" />
              <input
                aria-label="搜索应用名称、ID 或归属人"
                placeholder="搜应用 / 归属人 / 空间…"
                value={queryInput}
                onChange={(e) => setQueryInput(e.target.value)}
              />
            </label>
            <button
              type="button"
              className="subtle-button dash-compact-btn"
              disabled={listQ.isFetching}
              onClick={() => void listQ.refetch()}
            >
              <Icon name="refresh" className={listQ.isFetching ? 'spinning' : ''} />
              刷新
            </button>
            <button
              type="button"
              className="subtle-button dash-compact-btn"
              disabled={exporting || items.length === 0}
              onClick={() => void handleExportCsv()}
            >
              <Icon name="download" />
              {exporting ? '导出中…' : '导出 CSV'}
            </button>
          </div>
        }
      />

      {summary ? (
        <div className="dbq-summary-strip">
          <div
            className="dbq-kpi"
            title={`精确累计：${fmtNum(summary.totalTokens)} tokens（输入 ${fmtNum(summary.inputTokens)} / 输出 ${fmtNum(summary.outputTokens)} / 缓存 ${fmtNum(summary.cachedTokens)}）`}
          >
            <span>全平台应用累计 Token</span>
            <b>{fmtTokens(summary.totalTokens)}</b>
            <small>
              输入 {fmtTokens(summary.inputTokens)} · 输出 {fmtTokens(summary.outputTokens)} · 缓存命中 {summary.cacheHitRate}%
              {summary.nonAppTokens > 0 ? ` · 另含非应用 ${fmtTokens(summary.nonAppTokens)}` : ''}
            </small>
          </div>

          <div
            className="dbq-kpi"
            title={summary.topAppId ? `${summary.topAppName}：${fmtNum(summary.topAppTokens)} tokens` : undefined}
          >
            <span>最高消耗应用</span>
            <b>{summary.topAppName ? fmtTokens(summary.topAppTokens) : '—'}</b>
            {summary.topAppId && summary.topAppName ? (
              <button
                type="button"
                className="tok-kpi-top-btn"
                onClick={() => setSelectedApp({ appId: summary.topAppId!, appName: summary.topAppName! })}
              >
                <span>{summary.topAppName} · {fmtTokens(summary.topAppTokens)}</span>
                <Icon name="chevron" />
              </button>
            ) : (
              <small>暂无应用 Token 消耗记录</small>
            )}
          </div>

          <div className="dbq-kpi" title={`规划 ${fmtNum(summary.planningTotal)} + 研发 ${fmtNum(summary.buildingTotal)}`}>
            <span>研发期累计 Token</span>
            <b>{fmtTokens(engTotal)}</b>
            <small>
              规划 {fmtTokens(summary.planningTotal)} · 生成 {fmtTokens(summary.stageTotals.generate)} · 修改 {fmtTokens(summary.stageTotals.modify)} · 问答 {fmtTokens(summary.stageTotals.workbenchAsk)}
            </small>
          </div>

          <div className="dbq-kpi" title={`运行期精确累计：${fmtNum(summary.runtimeTotal)} tokens`}>
            <span>运行期累计 Token</span>
            <b>{fmtTokens(summary.runtimeTotal)}</b>
            <small>
              应用内 AI {fmtTokens(summary.stageTotals.appAi)} · 悬浮助手 {fmtTokens(summary.stageTotals.appAssistant)} · 总调用 {fmtNum(summary.totalCalls)} 次
            </small>
          </div>
        </div>
      ) : null}

      {summary && summary.totalTokens > 0 ? (
        <div className="tok-legend-bar" aria-label="全生命周期阶段图例">
          <span className="tok-legend-item">
            <i style={{ background: LIFECYCLE_COLORS.planning }} />
            规划期（建前+计划）<b>{fmtTokens(summary.planningTotal)}</b>
          </span>
          <span className="tok-legend-item">
            <i style={{ background: LIFECYCLE_COLORS.generate }} />
            首次生成 <b>{fmtTokens(summary.stageTotals.generate)}</b>
          </span>
          <span className="tok-legend-item">
            <i style={{ background: LIFECYCLE_COLORS.modify }} />
            修改与其他构建 <b>{fmtTokens(summary.stageTotals.modify + summary.stageTotals.otherBuild)}</b>
          </span>
          <span className="tok-legend-item">
            <i style={{ background: LIFECYCLE_COLORS.workbenchAsk }} />
            工作台问答 <b>{fmtTokens(summary.stageTotals.workbenchAsk)}</b>
          </span>
          <span className="tok-legend-item">
            <i style={{ background: LIFECYCLE_COLORS.runtime }} />
            运行期（应用 AI + 助手）<b>{fmtTokens(summary.runtimeTotal)}</b>
          </span>
        </div>
      ) : null}

      {listQ.isLoading && !data ? (
        <div className="gov-healthy-banner muted">
          <span className="gov-healthy-icon"><Icon name="refresh" className="spinning" /></span>
          <div className="gov-healthy-copy"><b>正在聚合全平台单应用 Token 消耗…</b></div>
        </div>
      ) : listQ.error && !data ? (
        <div className="gov-healthy-banner muted">
          <span className="gov-healthy-icon"><Icon name="alert" /></span>
          <div className="gov-healthy-copy">
            <b>Token 消耗统计加载失败：{errorMessage(listQ.error)}</b>
          </div>
        </div>
      ) : items.length === 0 ? (
        <div className="gov-healthy-banner muted">
          <span className="gov-healthy-icon"><Icon name="spark" /></span>
          <div className="gov-healthy-copy">
            <b>当前筛选条件下暂无应用 Token 消耗记录</b>
            <span>应用产生建前对话、规划、代码生成/修改、工作台问答或运行期 AI/助手调用后会自动纳入统计。</span>
          </div>
        </div>
      ) : (
        <>
          <div className="dash-table-wrap">
            <table className="dash-table">
              <thead>
                <tr>
                  <th scope="col">排名</th>
                  <th scope="col">应用名称</th>
                  <th scope="col">归属人</th>
                  <th scope="col">
                    <button
                      type="button"
                      className={`tok-sort-btn ${sortBy === 'totalTokens' ? 'is-active' : ''}`}
                      onClick={() => toggleSort('totalTokens')}
                    >
                      累计总 Token{sortArrow('totalTokens')}
                    </button>
                  </th>
                  <th scope="col">全生命周期构成</th>
                  <th scope="col">
                    <button
                      type="button"
                      className={`tok-sort-btn ${sortBy === 'runtimeTotal' ? 'is-active' : ''}`}
                      onClick={() => toggleSort('runtimeTotal')}
                    >
                      研发 / 运行{sortArrow('runtimeTotal')}
                    </button>
                  </th>
                  <th scope="col">
                    <button
                      type="button"
                      className={`tok-sort-btn ${sortBy === 'calls' ? 'is-active' : ''}`}
                      onClick={() => toggleSort('calls')}
                    >
                      调用次数{sortArrow('calls')}
                    </button>
                  </th>
                  <th scope="col">
                    <button
                      type="button"
                      className={`tok-sort-btn ${sortBy === 'lastUsedAt' ? 'is-active' : ''}`}
                      onClick={() => toggleSort('lastUsedAt')}
                    >
                      最近消耗{sortArrow('lastUsedAt')}
                    </button>
                  </th>
                  <th scope="col">操作</th>
                </tr>
              </thead>
              <tbody>
                {items.map((item: AppTokenUsageItem) => {
                  const owner = formatOwnerIdentity({
                    ownerRealName: item.ownerRealName,
                    ownerLogin: item.ownerLogin,
                    ownerName: item.ownerName,
                    workspaceId: item.workspaceId ?? '',
                  });
                  const devTok = item.planningTotal + item.buildingTotal;
                  const segments = [
                    { key: 'planning', label: '规划期', value: item.planningTotal, color: LIFECYCLE_COLORS.planning },
                    { key: 'generate', label: '首次生成', value: item.stages.generate, color: LIFECYCLE_COLORS.generate },
                    { key: 'modify', label: '修改/构建', value: item.stages.modify + item.stages.otherBuild, color: LIFECYCLE_COLORS.modify },
                    { key: 'workbenchAsk', label: '工作台问答', value: item.stages.workbenchAsk, color: LIFECYCLE_COLORS.workbenchAsk },
                    { key: 'runtime', label: '运行期 AI/助手', value: item.runtimeTotal, color: LIFECYCLE_COLORS.runtime },
                  ].filter((s) => s.value > 0);
                  const stageTooltip = segments.map((s) => `${s.label}: ${fmtTokens(s.value)} (${fmtNum(s.value)})`).join(' | ');
                  const rankCls = item.rank <= 3 ? `rank-${item.rank}` : '';

                  return (
                    <tr
                      key={item.appId}
                      className="tok-row-clickable"
                      onClick={() => {
                        setDrawerTab('tasks');
                        setSelectedApp({ appId: item.appId, appName: item.appName });
                      }}
                    >
                      <td className="dash-nowrap">
                        <span className={`tok-rank-badge ${rankCls}`}>#{item.rank}</span>
                      </td>
                      <td>
                        <div className="dbq-app-cell">
                          <div className="dbq-app-title">
                            <b>{item.appName}</b>
                            {item.type ? <span className="dash-tag">{item.type}</span> : null}
                            {item.purged ? (
                              <span className="tok-deleted-pill">已彻底清除</span>
                            ) : item.deleted ? (
                              <span className="tok-deleted-pill">回收站</span>
                            ) : null}
                          </div>
                          <code>{item.slug || item.appId}</code>
                        </div>
                      </td>
                      <td>
                        <div className="owner-cell">
                          <div className="owner-cell-main">
                            {owner.bound ? (
                              <>
                                <span className="owner-cell-name">{owner.primary}</span>
                                {owner.account ? <code className="owner-cell-acct">{owner.account}</code> : null}
                              </>
                            ) : (
                              <span className="owner-cell-anon">未绑定账号</span>
                            )}
                          </div>
                          {item.workspaceId ? (
                            <div className="owner-cell-ws"><code>{item.workspaceId}</code></div>
                          ) : null}
                        </div>
                      </td>
                      <td>
                        <div
                          className="tok-total-cell"
                          title={`${fmtNum(item.totalTokens)} tokens（输入 ${fmtNum(item.inputTokens)} / 输出 ${fmtNum(item.outputTokens)} / 缓存 ${fmtNum(item.cachedTokens)}）`}
                        >
                          <div className="tok-total-head">
                            <strong>{fmtTokens(item.totalTokens)}</strong>
                            <span>{item.sharePct}%</span>
                          </div>
                          <div className="tok-share-track">
                            <i style={{ width: `${Math.min(100, Math.max(item.totalTokens > 0 ? 3 : 0, item.sharePct))}%` }} />
                          </div>
                        </div>
                      </td>
                      <td>
                        <div className="tok-stage-cell" title={stageTooltip}>
                          <div className="tok-stage-bar" role="img" aria-label={stageTooltip || '无分段'}>
                            {segments.map((s) => (
                              <i
                                key={s.key}
                                style={{
                                  width: `${item.totalTokens > 0 ? (s.value / item.totalTokens) * 100 : 0}%`,
                                  background: s.color,
                                }}
                                title={`${s.label}：${fmtTokens(s.value)}（${fmtNum(s.value)} tokens）`}
                              />
                            ))}
                          </div>
                          <div className="tok-stage-mini">
                            {item.planningTotal > 0 ? <span>规 <b>{fmtTokens(item.planningTotal)}</b></span> : null}
                            {item.stages.generate > 0 ? <span>生 <b>{fmtTokens(item.stages.generate)}</b></span> : null}
                            {item.stages.modify > 0 ? <span>改 <b>{fmtTokens(item.stages.modify)}</b></span> : null}
                            {item.stages.workbenchAsk > 0 ? <span>问 <b>{fmtTokens(item.stages.workbenchAsk)}</b></span> : null}
                            {item.runtimeTotal > 0 ? <span>运 <b>{fmtTokens(item.runtimeTotal)}</b></span> : null}
                          </div>
                        </div>
                      </td>
                      <td>
                        <div className="tok-split-cell">
                          <span>研发 <b>{fmtTokens(devTok)}</b></span>
                          <span>运行 <b>{fmtTokens(item.runtimeTotal)}</b></span>
                        </div>
                      </td>
                      <td className="dash-nowrap">
                        <div className="tok-split-cell">
                          <b>{fmtNum(item.calls)} 次</b>
                          <span>{fmtNum(item.taskCount)} 任务</span>
                        </div>
                      </td>
                      <td className="dash-nowrap">{item.lastUsedAt ? fmtTime(item.lastUsedAt) : '—'}</td>
                      <td className="dash-nowrap">
                        <button
                          type="button"
                          className="dash-link"
                          onClick={(e) => {
                            e.stopPropagation();
                            setDrawerTab('tasks');
                            setSelectedApp({ appId: item.appId, appName: item.appName });
                          }}
                        >
                          分项明细
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>

          <Pagination
            page={pagination?.page ?? page}
            pageSize={pagination?.pageSize ?? pageSize}
            total={pagination?.total ?? items.length}
            onPageChange={setPage}
            onPageSizeChange={(sz) => {
              setPageSize(sz);
              setPage(1);
            }}
            pageSizeOptions={[10, 20, 50, 100]}
            alwaysShowSummary
          />
        </>
      )}

      {selectedApp ? (
        <DetailDrawer
          open
          width={720}
          title={detail?.app.name ?? selectedApp.appName}
          badge={<code className="owner-cell-acct">{detail?.app.slug || selectedApp.appId}</code>}
          sub={
            detail
              ? `${detail.app.ownerName}${detail.app.workspaceId ? ` · ${detail.app.workspaceId}` : ''} · 统计窗口：${RANGE_OPTIONS.find((r) => r.value === range)?.label ?? range}`
              : '正在加载应用全生命周期 Token 明细…'
          }
          onClose={() => setSelectedApp(null)}
          footerHint={
            detail?.summary.firstUsedAt
              ? `首次消耗 ${fmtTime(detail.summary.firstUsedAt)} · 最近消耗 ${detail.summary.lastUsedAt ? fmtTime(detail.summary.lastUsedAt) : '—'}`
              : undefined
          }
          footer={
            <button type="button" className="subtle-button" onClick={() => setSelectedApp(null)}>
              关闭
            </button>
          }
        >
          {detailQ.isLoading && !detail ? (
            <div className="gov-healthy-banner muted">
              <span className="gov-healthy-icon"><Icon name="refresh" className="spinning" /></span>
              <div className="gov-healthy-copy"><b>正在读取分阶段、分模型及最近调用明细…</b></div>
            </div>
          ) : detailQ.error && !detail ? (
            <div className="gov-healthy-banner muted">
              <span className="gov-healthy-icon"><Icon name="alert" /></span>
              <div className="gov-healthy-copy"><b>明细加载失败：{errorMessage(detailQ.error)}</b></div>
            </div>
          ) : detail ? (
            <div className="tok-drawer-stack">
              <div className="tok-drawer-kpis">
                <div className="dbq-kpi" title={`精确总量：${fmtNum(detail.summary.totalTokens)} tokens`}>
                  <span>累计总 Token</span>
                  <b>{fmtTokens(detail.summary.totalTokens)}</b>
                  <small>精确 {fmtNum(detail.summary.totalTokens)} tokens</small>
                </div>
                <div className="dbq-kpi">
                  <span>输入 / 输出与缓存</span>
                  <b>{fmtTokens(detail.summary.inputTokens)} / {fmtTokens(detail.summary.outputTokens)}</b>
                  <small>缓存命中 {detail.summary.cacheHitRate}% · 推理 {fmtTokens(detail.summary.reasoningTokens)}</small>
                </div>
                <div className="dbq-kpi">
                  <span>规划 / 研发 / 运行分布</span>
                  <b>
                    {fmtTokens(detail.summary.planningTotal)} / {fmtTokens(detail.summary.buildingTotal)} / {fmtTokens(detail.summary.runtimeTotal)}
                  </b>
                  <small>覆盖建前澄清、生成修改到线上运行期</small>
                </div>
                <div className="dbq-kpi">
                  <span>调用次数与估算成本</span>
                  <b>{fmtNum(detail.summary.calls)} 次</b>
                  <small>关联 {fmtNum(detail.summary.taskCount)} 个任务 · 估算 ${detail.summary.cost.toFixed(4)}</small>
                </div>
              </div>

              <div className="tok-drawer-section">
                <div className="tok-drawer-section-head">
                  <h4>全生命周期分阶段明细（{detail.byStage.length}）</h4>
                </div>
                <div className="dash-table-wrap">
                  <table className="dash-table">
                    <thead>
                      <tr>
                        <th scope="col">阶段</th>
                        <th scope="col">归属期</th>
                        <th scope="col">调用</th>
                        <th scope="col">输入</th>
                        <th scope="col">输出</th>
                        <th scope="col">缓存 / 推理</th>
                        <th scope="col">小计</th>
                        <th scope="col">占比</th>
                      </tr>
                    </thead>
                    <tbody>
                      {detail.byStage.map((st) => (
                        <tr key={st.stage}>
                          <td>
                            <b>{st.label}</b>
                            <div><code>{st.stage}</code></div>
                          </td>
                          <td>
                            <span className={`tok-group-pill is-${st.group}`}>{GROUP_LABELS[st.group] ?? st.group}</span>
                          </td>
                          <td className="dash-nowrap">{fmtNum(st.calls)}</td>
                          <td className="dash-nowrap" title={fmtNum(st.inputTokens)}>{fmtTokens(st.inputTokens)}</td>
                          <td className="dash-nowrap" title={fmtNum(st.outputTokens)}>{fmtTokens(st.outputTokens)}</td>
                          <td className="dash-nowrap">
                            {fmtTokens(st.cachedTokens)} / {fmtTokens(st.reasoningTokens)}
                          </td>
                          <td className="dash-nowrap" title={`${fmtNum(st.totalTokens)} tokens`}>
                            <b>{fmtTokens(st.totalTokens)}</b>
                          </td>
                          <td className="dash-nowrap">{st.sharePct}%</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              </div>

              {detail.byModel.length > 0 ? (
                <div className="tok-drawer-section">
                  <div className="tok-drawer-section-head">
                    <h4>分模型消耗（{detail.byModel.length}）</h4>
                  </div>
                  <div className="dash-table-wrap">
                    <table className="dash-table">
                      <thead>
                        <tr>
                          <th scope="col">供应商 / 模型</th>
                          <th scope="col">调用</th>
                          <th scope="col">次均 Token</th>
                          <th scope="col">总 Token</th>
                          <th scope="col">占比</th>
                        </tr>
                      </thead>
                      <tbody>
                        {detail.byModel.map((m) => (
                          <tr key={`${m.provider}:${m.model}`}>
                            <td>
                              <b>{m.model}</b>
                              <div><code>{m.provider}</code></div>
                            </td>
                            <td className="dash-nowrap">{fmtNum(m.calls)}</td>
                            <td className="dash-nowrap">{fmtTokens(m.avgTokensPerCall)}</td>
                            <td className="dash-nowrap" title={`${fmtNum(m.totalTokens)} tokens`}>
                              <b>{fmtTokens(m.totalTokens)}</b>
                            </td>
                            <td className="dash-nowrap">{m.sharePct}%</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              ) : null}

              {detailTrendPoints.length > 0 ? (
                <div className="tok-drawer-section">
                  <div className="tok-drawer-section-head">
                    <h4>按日消耗趋势（{detailTrendPoints.length} 天）</h4>
                  </div>
                  <MultiTrendChart
                    data={detailTrendPoints}
                    kind={detailTrendPoints.length <= 14 ? 'bar' : 'line'}
                    primaryLabel="规划与研发期 Token"
                    secondaryLabel="运行期 AI/助手 Token"
                    primaryColor="#165dff"
                    secondaryColor="#d97706"
                  />
                </div>
              ) : null}

              <div className="tok-drawer-section">
                <div className="tok-drawer-section-head">
                  <h4>近期记录</h4>
                  <div className="tok-drawer-tabs" role="tablist">
                    <button
                      type="button"
                      role="tab"
                      aria-selected={drawerTab === 'tasks'}
                      className={drawerTab === 'tasks' ? 'active' : ''}
                      onClick={() => setDrawerTab('tasks')}
                    >
                      关联任务 ({detail.recentTasks.length})
                    </button>
                    <button
                      type="button"
                      role="tab"
                      aria-selected={drawerTab === 'calls'}
                      className={drawerTab === 'calls' ? 'active' : ''}
                      onClick={() => setDrawerTab('calls')}
                    >
                      最近调用 ({detail.recentCalls.length})
                    </button>
                  </div>
                </div>

                {drawerTab === 'tasks' ? (
                  detail.recentTasks.length === 0 ? (
                    <div className="dash-muted">当前时间范围内无关联构建任务。</div>
                  ) : (
                    <div className="dash-table-wrap">
                      <table className="dash-table">
                        <thead>
                          <tr>
                            <th scope="col">任务类型 / ID</th>
                            <th scope="col">状态</th>
                            <th scope="col">消耗 Token</th>
                            <th scope="col">调用 / 耗时</th>
                            <th scope="col">创建时间</th>
                          </tr>
                        </thead>
                        <tbody>
                          {detail.recentTasks.map((t) => (
                            <tr key={t.id}>
                              <td>
                                <b>{TASK_TYPE_LABELS[t.type] ?? t.type}</b>
                                <div><code>{t.id}</code></div>
                              </td>
                              <td className="dash-nowrap">
                                <span className={`dash-pill ${t.status === 'SUCCEEDED' ? 'ok' : t.status === 'FAILED' ? 'danger' : ''}`}>
                                  {t.status}
                                </span>
                              </td>
                              <td className="dash-nowrap" title={`${fmtNum(t.tokens)} tokens`}>
                                <b>{fmtTokens(t.tokens)}</b>
                              </td>
                              <td className="dash-nowrap">
                                {fmtNum(t.calls)} 次 · {fmtDurationMs(t.durationMs)}
                              </td>
                              <td className="dash-nowrap">{fmtTime(t.createdAt)}</td>
                            </tr>
                          ))}
                        </tbody>
                      </table>
                    </div>
                  )
                ) : detail.recentCalls.length === 0 ? (
                  <div className="dash-muted">当前时间范围内无模型调用记录。</div>
                ) : (
                  <div className="dash-table-wrap">
                    <table className="dash-table">
                      <thead>
                        <tr>
                          <th scope="col">阶段</th>
                          <th scope="col">模型</th>
                          <th scope="col">输入 / 输出</th>
                          <th scope="col">合计</th>
                          <th scope="col">时间</th>
                        </tr>
                      </thead>
                      <tbody>
                        {detail.recentCalls.map((c) => (
                          <tr key={c.id}>
                            <td className="dash-nowrap">
                              <span className={`tok-group-pill is-${c.group}`}>{c.stageLabel}</span>
                            </td>
                            <td>
                              <code>{c.model}</code>
                            </td>
                            <td className="dash-nowrap">
                              {fmtTokens(c.inputTokens)} / {fmtTokens(c.outputTokens)}
                            </td>
                            <td className="dash-nowrap" title={`${fmtNum(c.totalTokens)} tokens`}>
                              <b>{fmtTokens(c.totalTokens)}</b>
                            </td>
                            <td className="dash-nowrap">{fmtTime(c.createdAt)}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                )}
              </div>
            </div>
          ) : null}
        </DetailDrawer>
      ) : null}
    </div>
  );
}
