import { useEffect, useMemo, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import { qk } from '../api/queries';
import { hasNoPreview, type DataSourceInfo } from '../api/types';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';
import {
  bitableAuthBadge,
  FEISHU_FLOW_STORAGE_KEY,
  formatBitableTestSummary,
  formatFeishuScopeBadges,
  groupFeishuScopes,
  parseFeishuBitableUrl,
  replaceBitableUrlTableId,
  validateBitableDraft,
  type BitableAuthMode,
  type FeishuDeviceStartResponse,
  type FeishuOAuthStatus,
  type FeishuProbeResult,
} from '../lib/feishuHelpers';
import { Modal } from '../components/Modal';
import { Select } from '../components/Select';
import { confirmDialog } from '../components/ConfirmDialog';
import { AgwCatalog } from '../components/AgwCatalog';
import { SourceForm, SourceTest, useSources } from '../components/DataSourceDialog';
import type { EcosystemPrefillState } from '../components/EcosystemPicker';
import { styleFor } from '../components/Thumbnail';
import { AppAssistantModal } from '../workbench/AppAssistantModal';

type EcoTab = 'feishu' | 'agw' | 'mcp' | 'assistant';
type AgwModal = null | { kind: 'catalog' } | { kind: 'edit'; source: DataSourceInfo | null } | { kind: 'test'; source: DataSourceInfo };
type FeishuModalState = null | {
  existing: Record<string, unknown> | null;
  initialTab?: 'feishu_bot' | 'feishu_auth';
  initialAuthMode?: BitableAuthMode;
};

/** 独立一级页面：生态管理（统一维护飞书连接器、AGW 企业接口、企业知识 MCP 与应用 AI 助手热开关；聊天栏只管一键勾选使用）。 */
export function EcosystemPage() {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const goUse = (state: EcosystemPrefillState) => navigate('/create', { state });
  const [tab, setTab] = useState<EcoTab>('feishu');
  const [query, setQuery] = useState('');
  const [feishuModal, setFeishuModal] = useState<FeishuModalState>(null);
  const [feishuTestModal, setFeishuTestModal] = useState<null | { id: string; name: string; keyword?: string }>(null);
  const [mcpModal, setMcpModal] = useState<null | { existing: Record<string, unknown> | null }>(null);
  const [agwModal, setAgwModal] = useState<AgwModal>(null);
  const [editingAppAst, setEditingAppAst] = useState<null | { id: string; name: string }>(null);
  const [togglingAppId, setTogglingAppId] = useState<string | null>(null);
  const [appFilter, setAppFilter] = useState<'all' | 'on' | 'off'>('all');

  const [testingId, setTestingId] = useState<string | null>(null);
  const [testResults, setTestResults] = useState<Record<string, { ok: boolean; text: string }>>({});
  const [mcpTestingKey, setMcpTestingKey] = useState<string | null>(null);
  const [mcpTestResults, setMcpTestResults] = useState<Record<string, { ok: boolean; text: string }>>({});

  const connQ = useQuery({ queryKey: ['workspace-connectors'], queryFn: api.connectorsList, staleTime: 15_000 });
  const feishuOAuthQ = useQuery({ queryKey: ['workspace-feishu-oauth'], queryFn: api.feishuOAuthStatus, staleTime: 15_000 });
  const sourcesQ = useSources(true);
  const mcpQ = useQuery({ queryKey: ['workspace-mcp-servers'], queryFn: api.mcpServersList, staleTime: 30_000 });
  const appsQ = useQuery({ queryKey: ['apps'], queryFn: () => api.listApps(), staleTime: 15_000 });
  const appAstStatesQ = useQuery({ queryKey: ['workspace-assistant-apps'], queryFn: api.assistantAppStates, staleTime: 10_000 });

  useEffect(() => {
    // 从飞书授权页返回时，自动恢复授权弹窗并继续轮询当前流程；pageshow 覆盖浏览器后退缓存恢复
    const resumePendingFlow = () => {
      if (window.sessionStorage.getItem(FEISHU_FLOW_STORAGE_KEY)) {
        setFeishuModal({ existing: null, initialTab: 'feishu_auth', initialAuthMode: 'user_oauth' });
      }
    };
    resumePendingFlow();
    window.addEventListener('pageshow', resumePendingFlow);
    document.addEventListener('visibilitychange', resumePendingFlow);
    return () => {
      window.removeEventListener('pageshow', resumePendingFlow);
      document.removeEventListener('visibilitychange', resumePendingFlow);
    };
  }, []);

  const kw = query.trim().toLowerCase();
  const connectors = useMemo(
    () => (connQ.data ?? []).filter((c) => !kw || `${String(c.name ?? '')} ${String(c.id ?? '')} ${String(c.kind ?? '')}`.toLowerCase().includes(kw)),
    [connQ.data, kw],
  );
  const sources = useMemo(
    () => (sourcesQ.data ?? []).filter((s) => !kw || `${s.name} ${s.description ?? ''} ${s.url ?? ''}`.toLowerCase().includes(kw)),
    [sourcesQ.data, kw],
  );
  const mcpServers = useMemo(
    () => (mcpQ.data ?? []).filter((m) => !kw || `${String(m.name ?? '')} ${String(m.serverKey ?? '')} ${String(m.description ?? '')}`.toLowerCase().includes(kw)),
    [mcpQ.data, kw],
  );
  const eligibleApps = useMemo(
    () => (appsQ.data ?? []).filter((a) => !hasNoPreview(a)),
    [appsQ.data],
  );
  const appAstStates = appAstStatesQ.data ?? {};
  const enabledAppCount = useMemo(
    () => eligibleApps.filter((a) => Boolean(appAstStates[a.id]?.enabled)).length,
    [eligibleApps, appAstStates],
  );
  const filteredApps = useMemo(
    () =>
      eligibleApps.filter((a) => {
        const on = Boolean(appAstStates[a.id]?.enabled);
        if (appFilter === 'on' && !on) return false;
        if (appFilter === 'off' && on) return false;
        return !kw || `${a.name} ${a.type} ${a.id}`.toLowerCase().includes(kw);
      }),
    [eligibleApps, appAstStates, appFilter, kw],
  );

  const handleToggleAppAssistant = async (appId: string, appName: string, nextEnabled: boolean) => {
    setTogglingAppId(appId);
    try {
      const saved = await api.saveAppAssistant(appId, { enabled: nextEnabled });
      qc.setQueryData(['app-assistant', appId], saved);
      qc.setQueryData(
        ['workspace-assistant-apps'],
        (old: Record<string, { enabled: boolean; name: string; updatedAt: string | null }> | undefined) => ({
          ...(old ?? {}),
          [appId]: { enabled: saved.enabled, name: saved.name, updatedAt: saved.updatedAt },
        }),
      );
      toast(
        saved.enabled
          ? `已为「${appName}」开启 AI 助手，预览与发布站点秒级生效`
          : `已关闭「${appName}」的 AI 助手`,
      );
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setTogglingAppId(null);
    }
  };

  const handleTestConnector = async (id: string, isBitable = false) => {
    setTestingId(id);
    try {
      const res = await api.connectorTest(id);
      const text = isBitable ? formatBitableTestSummary(res) : '连通正常，已连接飞书开放平台';
      setTestResults((prev) => ({ ...prev, [id]: { ok: true, text } }));
      toast(isBitable ? text : `连接器${text}`);
    } catch (e) {
      const msg = errorMessage(e);
      setTestResults((prev) => ({ ...prev, [id]: { ok: false, text: msg } }));
      toast(msg, 'error');
    } finally {
      setTestingId(null);
    }
  };

  const handleDisconnectFeishuOAuth = async (clearApp: boolean) => {
    const ok = await confirmDialog({
      title: clearApp ? '清除工作区飞书应用配置与授权？' : '解除当前个人飞书授权？',
      message: clearApp
        ? '将同时清除已保存的个人令牌和星Claw/自建应用 App ID / App Secret；已关联的多维表格需重新配置或授权后方可继续访问。'
        : '将立即撤销当前工作区托管的个人飞书令牌（保留已保存的 App ID / App Secret 供应用身份或下次一键重授）。',
      confirmLabel: clearApp ? '确认清除' : '解除授权',
      danger: true,
    });
    if (!ok) return;
    try {
      await api.feishuOAuthDisconnect(clearApp);
      await Promise.all([
        qc.invalidateQueries({ queryKey: ['workspace-feishu-oauth'] }),
        qc.invalidateQueries({ queryKey: ['workspace-connectors'] }),
      ]);
      toast(clearApp ? '已清除工作区飞书应用与个人授权' : '已解除个人飞书授权');
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  const handleDeleteConnector = async (id: string, name: string) => {
    if (!(await confirmDialog({ title: `删除飞书连接器「${name}」？`, message: '删除后需要重新配置才能在应用中使用。', confirmLabel: '删除', danger: true }))) return;
    try {
      await api.connectorDelete(id);
      await qc.invalidateQueries({ queryKey: ['workspace-connectors'] });
      toast(`已删除「${name}」`);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  const handleDeleteSource = async (s: DataSourceInfo) => {
    if (!(await confirmDialog({ title: `删除数据源「${s.name}」？`, message: '已绑定的应用将不能再调用该接口。', confirmLabel: '删除', danger: true }))) return;
    try {
      await api.deleteSource(s.id);
      await qc.invalidateQueries({ queryKey: qk.sources });
      void qc.invalidateQueries({ queryKey: ['appSources'] });
      toast(`已删除「${s.name}」`);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  const handleTestMcp = async (key: string, isHttp: boolean, toolName: string) => {
    setMcpTestingKey(key);
    try {
      const r = isHttp
        ? await api.mcpServerTest(key, '__ping__')
        : await api.mcpServerTest(key, toolName, { query: '' });
      const raw = String(r.content ?? '').replace(/\s+/g, ' ').trim();
      const preview = raw.length > 130 ? `${raw.slice(0, 130)}…` : raw || '调用成功';
      setMcpTestResults((prev) => ({ ...prev, [key]: { ok: true, text: `${preview} (${String(r.durationMs ?? 0)}ms)` } }));
      if (isHttp) void qc.invalidateQueries({ queryKey: ['workspace-mcp-servers'] });
      toast('知识库 / MCP 试调用通过');
    } catch (e) {
      const msg = errorMessage(e);
      setMcpTestResults((prev) => ({ ...prev, [key]: { ok: false, text: msg } }));
      toast(msg, 'error');
    } finally {
      setMcpTestingKey(null);
    }
  };

  const handleDeleteMcp = async (id: string, name: string) => {
    if (!(await confirmDialog({ title: `删除知识库 / MCP「${name}」？`, message: '删除后无法在对话栏继续引用该知识库或 MCP 工具。', confirmLabel: '删除', danger: true }))) return;
    try {
      await api.mcpServerDelete(id);
      await qc.invalidateQueries({ queryKey: ['workspace-mcp-servers'] });
      toast(`已删除「${name}」`);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  return (
    <div className="content-page eco-page">
      <div className="page-heading">
        <div>
          <h1>生态管理</h1>
          <p>统一维护飞书生态、AGW 企业接口、知识库 MCP 与内置应用 AI 助手；任意新旧应用一键热开启。</p>
        </div>
        {tab === 'feishu' ? (
          <button type="button" className="primary-button" onClick={() => setFeishuModal({ existing: null })}>
            <Icon name="plus" />
            添加飞书连接器
          </button>
        ) : tab === 'agw' ? (
          <button type="button" className="primary-button" onClick={() => setAgwModal({ kind: 'catalog' })}>
            <Icon name="plus" />
            从 AGW 目录添加接口
          </button>
        ) : tab === 'mcp' ? (
          <button type="button" className="primary-button" onClick={() => setMcpModal({ existing: null })}>
            <Icon name="plus" />
            添加知识库 / MCP
          </button>
        ) : null}
      </div>

      {/* 四大生态概览卡片（唯一分类切换入口，同时展示能力说明与实时数量） */}
      <div className="eco-stats" role="tablist" aria-label="生态类型">
        <button
          type="button"
          role="tab"
          aria-selected={tab === 'feishu'}
          className={`eco-stat-card ${tab === 'feishu' ? 'active' : ''}`}
          onClick={() => { setTab('feishu'); setQuery(''); }}
        >
          <span className="eco-stat-orb is-green"><Icon name="globe" /></span>
          <span className="eco-stat-meta">
            <b>飞书生态</b>
            <small>群机器人 · 个人授权 · 应用授权</small>
          </span>
          <span className="eco-stat-num">
            {(connQ.data?.length ?? 0) + (feishuOAuthQ.data?.connected || feishuOAuthQ.data?.hasApp ? 1 : 0)}
          </span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={tab === 'agw'}
          className={`eco-stat-card ${tab === 'agw' ? 'active' : ''}`}
          onClick={() => { setTab('agw'); setQuery(''); }}
        >
          <span className="eco-stat-orb"><Icon name="database" /></span>
          <span className="eco-stat-meta">
            <b>AGW 企业接口</b>
            <small>对话实时查数 · 一键生成数据看板</small>
          </span>
          <span className="eco-stat-num">{sourcesQ.data?.length ?? 0}</span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={tab === 'mcp'}
          className={`eco-stat-card ${tab === 'mcp' ? 'active' : ''}`}
          onClick={() => { setTab('mcp'); setQuery(''); }}
        >
          <span className="eco-stat-orb is-indigo"><Icon name="spark" /></span>
          <span className="eco-stat-meta">
            <b>企业知识与工具 (MCP)</b>
            <small>对话与编码全程实时检索与调用</small>
          </span>
          <span className="eco-stat-num">{mcpQ.data?.length ?? 0}</span>
        </button>

        <button
          type="button"
          role="tab"
          aria-selected={tab === 'assistant'}
          className={`eco-stat-card ${tab === 'assistant' ? 'active' : ''}`}
          onClick={() => { setTab('assistant'); setQuery(''); }}
        >
          <span className="eco-stat-orb is-ai"><Icon name="spark" /></span>
          <span className="eco-stat-meta">
            <b>AI 助手</b>
            <small>内置热开关 · 任意新旧应用一键启用</small>
          </span>
          <span className="eco-stat-num" title="当前已开启 AI 助手的应用数">{enabledAppCount}</span>
        </button>
      </div>

      {/* AI 助手页的搜索已集成到下方应用网格工具栏内，避免与卡片区割裂 */}
      {tab !== 'assistant' ? (
        <div className="eco-list-toolbar">
          <div className="collection-controls">
            <label className="search-field">
              <Icon name="search" />
              <input
                placeholder={
                  tab === 'feishu'
                    ? '搜索飞书连接器…'
                    : tab === 'agw'
                      ? '搜索接口名称或地址…'
                      : '搜索 MCP 名称或工具…'
                }
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
              {query ? (
                <button type="button" aria-label="清除搜索" onClick={() => setQuery('')}>
                  <Icon name="close" />
                </button>
              ) : null}
            </label>
          </div>
        </div>
      ) : null}

      {/* Tab 1: 飞书连接器与个人飞书授权（统一卡片网格，无额外顶部横幅） */}
      {tab === 'feishu' ? (() => {
        const oauthSt = feishuOAuthQ.data;
        const hasOAuthCard = Boolean(oauthSt?.connected || oauthSt?.hasApp);
        const oauthMatchesSearch =
          !kw ||
          `个人飞书授权 ${oauthSt?.name ?? ''} ${oauthSt?.appId ?? ''} 星claw 文档 多维表格 知识库`
            .toLowerCase()
            .includes(kw);
        const showOAuthCard = hasOAuthCard && oauthMatchesSearch;
        const scopeBadges = formatFeishuScopeBadges(oauthSt);
        const oauthConnected = Boolean(oauthSt?.connected);
        const oauthWarn = !oauthConnected && (oauthSt?.status === 'expired' || oauthSt?.status === 'error');

        if (!showOAuthCard && connectors.length === 0 && !connQ.isLoading) {
          return (
            <div className="eco-empty-card">
              <Icon name="globe" />
              <h3>{query ? '没有匹配的飞书连接器' : '还没有飞书连接器'}</h3>
              <p>点击「添加飞书连接器」可添加飞书群机器人，或通过「飞书授权」完成个人身份授权（推荐复用星Claw，直读多维表格/云文档/知识库）与应用身份授权。</p>
              <button type="button" className="primary-button" onClick={() => setFeishuModal({ existing: null })}>
                <Icon name="plus" /> 添加飞书连接器
              </button>
            </div>
          );
        }

        return (
          <div className="eco-grid">
            {showOAuthCard ? (
              <article key="workspace-feishu-oauth" className="eco-card has-corner">
                <span className={`eco-card-corner ${oauthWarn ? 'is-amber' : 'is-personal'}`}>
                  {oauthWarn ? '个人授权 · 需重授' : '个人身份授权'}
                </span>
                <div className="eco-card-head">
                  <span className={`eco-card-icon ${oauthConnected ? 'is-green' : ''}`}>
                    <Icon name={oauthConnected ? 'check' : 'globe'} />
                  </span>
                  <div className="eco-card-title">
                    <h3>{oauthConnected ? `个人飞书 · ${oauthSt?.name || '飞书账号'}` : '个人飞书（待完成授权）'}</h3>
                    <div className="eco-badges">
                      <span className={`eco-pill ${oauthConnected ? 'is-live' : oauthWarn ? 'is-amber' : 'is-blue'}`}>
                        {oauthConnected ? '已授权 · 自动续期' : oauthWarn ? '授权已失效 · 需重授' : '已保存应用 · 待授权'}
                      </span>
                      {scopeBadges.map((b) => (
                        <span
                          key={b.label}
                          className={`eco-pill ${b.tone === 'green' ? 'is-live' : b.tone === 'blue' ? 'is-blue' : ''}`}
                        >
                          {b.label}
                        </span>
                      ))}
                    </div>
                    <p className="eco-card-sub">
                      {oauthConnected
                        ? '在创造页「生态」开启或直接粘贴飞书链接即可检索读取文档与多维表格；做成应用自动锁定单表白名单防越权。'
                        : oauthWarn && oauthSt?.lastError
                          ? `异常：${oauthSt.lastError}`
                          : '已保存飞书应用，点击下方完成个人身份授权后即可在对话中直读飞书文档与多维表格。'}
                    </p>
                  </div>
                </div>
                <div className="eco-card-use-bar">
                  {oauthConnected ? (
                    <button
                      type="button"
                      className="eco-use-btn is-primary"
                      onClick={() =>
                        goUse({
                          prefillEcosystem: {
                            id: 'feishu_oauth',
                            category: 'feishu_oauth',
                            name: `个人飞书 · ${oauthSt?.name || '已授权账号'}`,
                            subtitle: '个人身份授权 · 按需检索并读取多维表格/云文档/知识库',
                          },
                          prefillPrompt: '帮我检索一下我飞书里最近的多维表格和云文档，列出前 10 个标题和链接',
                        })
                      }
                    >
                      <Icon name="spark" /> 去对话直接用
                    </button>
                  ) : (
                    <button
                      type="button"
                      className="eco-use-btn is-primary"
                      onClick={() =>
                        setFeishuModal({ existing: null, initialTab: 'feishu_auth', initialAuthMode: 'user_oauth' })
                      }
                    >
                      <Icon name="spark" /> 立即完成授权
                    </button>
                  )}
                </div>
                <div className="eco-card-foot">
                  <span className="eco-card-id" title={oauthSt?.appId || ''}>{oauthSt?.appId || 'feishu-oauth'}</span>
                  <div className="eco-card-actions">
                    <button
                      type="button"
                      className="subtle-button"
                      onClick={() =>
                        setFeishuModal({ existing: null, initialTab: 'feishu_auth', initialAuthMode: 'user_oauth' })
                      }
                    >
                      {oauthConnected ? '重新授权' : '去授权'}
                    </button>
                    {oauthConnected ? (
                      <button type="button" className="subtle-button" onClick={() => void handleDisconnectFeishuOAuth(false)}>
                        解除授权
                      </button>
                    ) : null}
                    <button
                      type="button"
                      className="subtle-button"
                      style={{ color: '#dc2626' }}
                      onClick={() => void handleDisconnectFeishuOAuth(true)}
                    >
                      删除
                    </button>
                  </div>
                </div>
              </article>
            ) : null}

            {connectors.map((c) => {
              const id = String(c.id ?? '');
              const name = String(c.name ?? id);
              const isBitable = String(c.kind ?? '') === 'feishu_bitable';
              const cfg = (c.config && typeof c.config === 'object' ? c.config : {}) as Record<string, unknown>;
              const keyword = String(cfg.keyword ?? '').trim();
              const owned = Boolean(c.owned);
              const tr = testResults[id];
              const badge = isBitable ? bitableAuthBadge(c) : null;
              const cornerClass = !isBitable
                ? 'is-bot'
                : badge?.tone === 'green'
                  ? 'is-personal'
                  : badge?.tone === 'amber'
                    ? 'is-amber'
                    : 'is-app';
              const cornerLabel = !isBitable ? '群机器人' : badge?.label || '应用身份授权';
              return (
                <article key={id} className="eco-card has-corner">
                  <span className={`eco-card-corner ${cornerClass}`} title={badge?.title}>
                    {cornerLabel}
                  </span>
                  <div className="eco-card-head">
                    <span className={`eco-card-icon ${isBitable ? (badge?.tone === 'green' ? 'is-green' : '') : 'is-green'}`}>
                      <Icon name={isBitable ? 'database' : 'globe'} />
                    </span>
                    <div className="eco-card-title">
                      <h3>{name}</h3>
                      <div className="eco-badges">
                        <span className="eco-pill">{isBitable ? '飞书多维表格' : 'Webhook 机器人'}</span>
                        {!isBitable ? <span className="eco-pill is-live">已绑定目标群 · 免配群 ID</span> : null}
                        {!isBitable && keyword ? <span className="eco-pill">关键词：{keyword}</span> : null}
                        <span className={`eco-pill ${owned ? 'is-owned' : ''}`}>
                          {owned ? '我添加的' : '平台托管'}
                        </span>
                        <span className="eco-pill">限流 {String(c.rateLimitPerMin ?? 60)}/min</span>
                      </div>
                      <p className="eco-card-sub">
                        {isBitable
                          ? '锁定单张多维表格白名单，支持对话查询、实时看板与安全读写。'
                          : '免配群 ID 直推交互卡片，支持表单上报、异常告警与工作汇报。'}
                      </p>
                    </div>
                  </div>
                  {tr ? (
                    <div className={`eco-test-banner ${tr.ok ? 'ok' : 'err'}`}>
                      {tr.ok ? '✓ ' : '✗ '}{tr.text}
                    </div>
                  ) : null}
                  <div className="eco-card-use-bar">
                    {isBitable ? (
                      <>
                        <button
                          type="button"
                          className="eco-use-btn is-primary"
                          onClick={() =>
                            goUse({
                              prefillEcosystem: { id, category: 'feishu_bitable', name },
                              prefillPrompt: `帮我调用飞书多维表格「${name}」，读取真实字段名和最新记录并整理成表格展示`,
                            })
                          }
                        >
                          <Icon name="spark" /> 去对话调用
                        </button>
                        <button
                          type="button"
                          className="eco-use-btn"
                          onClick={() =>
                            goUse({
                              prefillEcosystem: { id, category: 'feishu_bitable', name },
                              prefillPrompt: `先实时调用飞书多维表格「${name}」获取真实字段与样本数据，再基于真实结构帮我把返回内容做成交互式数据看板应用（普通网页使用 window.zhiye.bitable.list 免后端读取）`,
                            })
                          }
                        >
                          <Icon name="grid" /> 做成看板
                        </button>
                      </>
                    ) : (
                      <>
                        <button
                          type="button"
                          className="eco-use-btn is-primary"
                          onClick={() =>
                            goUse({
                              prefillEcosystem: { id, category: 'feishu_bot', name },
                              prefillPrompt: `帮我做一个轻量的异常上报与值班通知网页应用（免后端，直接调用 window.zhiye.feishu.sendCard 推送飞书卡片），包含上报表单（事件标题、级别、所属模块、详细说明）和本地发送历史；提交时立即通过飞书机器人「${name}」推送对应颜色卡片到目标群`,
                            })
                          }
                        >
                          <Icon name="grid" /> 做上报/告警页
                        </button>
                        <button
                          type="button"
                          className="eco-use-btn"
                          onClick={() =>
                            goUse({
                              prefillEcosystem: { id, category: 'feishu_bot', name },
                              prefillPrompt: `帮我用飞书机器人「${name}」整理并发送一条工作汇报卡片`,
                            })
                          }
                        >
                          <Icon name="spark" /> 去对话发卡
                        </button>
                        <button
                          type="button"
                          className="eco-use-btn"
                          onClick={() => setFeishuTestModal({ id, name, keyword })}
                        >
                          <Icon name="send" /> 自定义试发
                        </button>
                      </>
                    )}
                  </div>
                  <div className="eco-card-foot">
                    <span className="eco-card-id" title={id}>{id}</span>
                    <div className="eco-card-actions">
                      <button
                        type="button"
                        className="subtle-button"
                        disabled={testingId === id}
                        onClick={() => void handleTestConnector(id, isBitable)}
                      >
                        {testingId === id ? '测试中…' : '测试连通'}
                      </button>
                      {owned ? (
                        <>
                          <button type="button" className="subtle-button" onClick={() => setFeishuModal({ existing: c })}>
                            编辑
                          </button>
                          <button type="button" className="subtle-button" style={{ color: '#dc2626' }} onClick={() => void handleDeleteConnector(id, name)}>
                            删除
                          </button>
                        </>
                      ) : null}
                    </div>
                  </div>
                </article>
              );
            })}
          </div>
        );
      })() : null}

      {/* Tab 2: AGW 企业接口数据源 */}
      {tab === 'agw' ? (
        sources.length === 0 && !sourcesQ.isLoading ? (
          <div className="eco-empty-card">
            <Icon name="database" />
            <h3>{query ? '没有匹配的 AGW 接口' : '还没有添加 AGW 企业接口'}</h3>
            <p>从企业 API 网关选择当前账号有权限调用的接口，配好后在首页「创造」和工作台聊天栏可直接一键勾选使用，凭证全程不落前端代码。</p>
            <button type="button" className="primary-button" onClick={() => setAgwModal({ kind: 'catalog' })}>
              <Icon name="plus" /> 从 AGW 目录添加接口
            </button>
          </div>
        ) : (
          <div className="eco-grid">
            {sources.map((s) => (
              <article key={s.id} className="eco-card">
                <div className="eco-card-head">
                  <span className="eco-card-icon">
                    <Icon name="database" />
                  </span>
                  <div className="eco-card-title">
                    <h3>{s.name}</h3>
                    <div className="eco-badges">
                      <span className="eco-pill is-live">{s.provider === 'agw' ? 'API 网关' : 'HTTP 接口'}</span>
                      {s.platform ? <span className="eco-pill">平台托管</span> : <span className="eco-pill is-owned">工作空间</span>}
                      <span className="eco-pill">{s.method}</span>
                    </div>
                    {s.description || s.url ? <p className="eco-card-sub">{s.description || s.url}</p> : null}
                  </div>
                </div>
                <div className="eco-card-use-bar">
                  <button
                    type="button"
                    className="eco-use-btn is-primary"
                    onClick={() =>
                      goUse({
                        prefillSource: { id: s.id, name: s.name },
                        prefillPrompt: `帮我实时调用数据源「${s.name}」，展示返回的主要字段和最新数据摘要`,
                      })
                    }
                  >
                    <Icon name="spark" /> 去对话调用
                  </button>
                  <button
                    type="button"
                    className="eco-use-btn"
                    onClick={() =>
                      goUse({
                        prefillSource: { id: s.id, name: s.name },
                        prefillPrompt: `先实时调用数据源「${s.name}」查看真实返回字段与数据，再基于真实结构帮我把返回内容做成交互式数据看板`,
                      })
                    }
                  >
                    <Icon name="grid" /> 做成看板
                  </button>
                </div>
                <div className="eco-card-foot">
                  <span className="eco-card-id" title={s.url}>{s.url || s.id}</span>
                  <div className="eco-card-actions">
                    <button type="button" className="subtle-button" onClick={() => setAgwModal({ kind: 'test', source: s })}>
                      试调用
                    </button>
                    {!s.platform ? (
                      <>
                        <button type="button" className="subtle-button" onClick={() => setAgwModal({ kind: 'edit', source: s })}>
                          编辑
                        </button>
                        <button type="button" className="subtle-button" style={{ color: '#dc2626' }} onClick={() => void handleDeleteSource(s)}>
                          删除
                        </button>
                      </>
                    ) : null}
                  </div>
                </div>
              </article>
            ))}
          </div>
        )
      ) : null}

      {/* Tab 3: 企业知识与工具 MCP */}
      {tab === 'mcp' ? (
        mcpServers.length === 0 && !mcpQ.isLoading ? (
          <div className="eco-empty-card">
            <Icon name="spark" />
            <h3>{query ? '没有匹配的企业知识库或 MCP 服务' : '还没有企业知识库或 MCP 服务'}</h3>
            <p>你可以直接粘贴业务规范、字段字典或 SOP 文档创建本地知识库，也可以接入公司已有的 HTTP MCP 服务，配好后在对话栏「生态」直接勾选给 AI 检索使用。</p>
            <button type="button" className="primary-button" onClick={() => setMcpModal({ existing: null })}>
              <Icon name="plus" /> 添加知识库 / MCP
            </button>
          </div>
        ) : (
          <div className="eco-grid">
            {mcpServers.map((m) => {
              const id = String(m.id ?? '');
              const key = String(m.serverKey ?? id);
              const name = String(m.name ?? key);
              const desc = String(m.description ?? '');
              const owned = Boolean(m.owned);
              const isKb = Boolean(m.isKnowledgeBase);
              const tools = Array.isArray(m.tools) ? (m.tools as Array<Record<string, unknown>>) : [];
              const firstTool = tools.length > 0 ? String(tools[0].name ?? 'search_knowledge') : 'search_knowledge';
              const tr = mcpTestResults[key];
              return (
                <article key={key} className="eco-card">
                  <div className="eco-card-head">
                    <span className="eco-card-icon">
                      <Icon name={isKb ? 'book' : 'spark'} />
                    </span>
                    <div className="eco-card-title">
                      <h3>{name}</h3>
                      <div className="eco-badges">
                        <span className="eco-pill is-live">{isKb ? '团队知识库' : 'MCP 工具服务'}</span>
                        <span className={`eco-pill ${owned ? 'is-owned' : ''}`}>{owned ? '我添加的' : '平台托管'}</span>
                        {tools.length ? <span className="eco-pill">{tools.length} 个工具</span> : null}
                      </div>
                      {desc ? <p className="eco-card-sub">{desc}</p> : null}
                    </div>
                  </div>
                  {tools.length > 0 ? (
                    <div className="eco-tool-pills">
                      {tools.map((t, idx) => (
                        <span key={idx} className="eco-tool-pill" title={String(t.description ?? '')}>
                          {String(t.name ?? 'tool')}
                        </span>
                      ))}
                    </div>
                  ) : null}
                  {tr ? (
                    <div className={`eco-test-banner ${tr.ok ? 'ok' : 'err'}`}>
                      {tr.ok ? '✓ ' : '✗ '}{tr.text}
                    </div>
                  ) : null}
                  <div className="eco-card-use-bar">
                    <button
                      type="button"
                      className="eco-use-btn is-primary"
                      onClick={() =>
                        goUse({
                          prefillEcosystem: { id: key, category: 'mcp', name, subtitle: desc },
                          prefillPrompt: isKb
                            ? `帮我查询知识库「${name}」里的核心规范与关键要点`
                            : `帮我调用 MCP「${name}」查询相关内容并整理展示`,
                        })
                      }
                    >
                      <Icon name="spark" /> 去对话调用
                    </button>
                    <button
                      type="button"
                      className="eco-use-btn"
                      onClick={() =>
                        goUse({
                          prefillEcosystem: { id: key, category: 'mcp', name, subtitle: desc },
                          prefillPrompt: `先调用「${name}」获取真实内容与结构，再帮我把返回内容整理并搭建成一个可视化展示看板应用`,
                        })
                      }
                    >
                      <Icon name="grid" /> 做成看板
                    </button>
                  </div>
                  <div className="eco-card-foot">
                    <span className="eco-card-id" title={key}>{key}</span>
                    <div className="eco-card-actions">
                      <button
                        type="button"
                        className="subtle-button"
                        disabled={mcpTestingKey === key}
                        onClick={() => void handleTestMcp(key, String(m.transport ?? '') === 'http', firstTool)}
                      >
                        {mcpTestingKey === key ? '测试中…' : '试调用'}
                      </button>
                      {owned ? (
                        <>
                          <button type="button" className="subtle-button" onClick={() => setMcpModal({ existing: m })}>
                            编辑
                          </button>
                          <button type="button" className="subtle-button" style={{ color: '#dc2626' }} onClick={() => void handleDeleteMcp(id, name)}>
                            删除
                          </button>
                        </>
                      ) : null}
                    </div>
                  </div>
                </article>
              );
            })}
          </div>
        )
      ) : null}

      {/* Tab 4: 内置应用 AI 助手（精简能力横幅 + 融合筛选/搜索工具栏 + 3 列质感应用卡片网格） */}
      {tab === 'assistant' ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 16 }}>
          <section className="ast-banner">
            <div className="ast-banner-left">
              <span className="ast-hero-orb"><Icon name="spark" /></span>
              <div className="ast-banner-copy">
                <h2>
                  应用 AI 助手
                  <span className="eco-pill is-live">内置能力 · 无需重复创建</span>
                </h2>
                <p>
                  打开任意应用的开关即刻生效，自动感知页面结构、云数据库与全部已绑定 AGW / 多维表格数据源，按访客本人权限精准统计画图并导出 Word / PDF 研报。
                </p>
              </div>
            </div>
            <div className="ast-banner-tags">
              <span className="ast-hero-pill">零侵入秒级生效</span>
              <span className="ast-hero-pill">多源 BigDecimal 精确聚合</span>
              <span className="ast-hero-pill">KPI / 交互图 / 表格</span>
              <span className="ast-hero-pill">Word / PDF / 飞书研报</span>
            </div>
          </section>

          <div className="ast-apps-toolbar">
            <div className="ast-apps-toolbar-left">
              <h3>
                已有应用热开关
                <span className="ast-count-pill">{enabledAppCount} / {eligibleApps.length}</span>
              </h3>
              <div className="ast-filter-pills" role="tablist" aria-label="应用开启状态筛选">
                <button
                  type="button"
                  role="tab"
                  aria-selected={appFilter === 'all'}
                  className={appFilter === 'all' ? 'active' : ''}
                  onClick={() => setAppFilter('all')}
                >
                  全部 ({eligibleApps.length})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={appFilter === 'on'}
                  className={appFilter === 'on' ? 'active' : ''}
                  onClick={() => setAppFilter('on')}
                >
                  已开启 ({enabledAppCount})
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={appFilter === 'off'}
                  className={appFilter === 'off' ? 'active' : ''}
                  onClick={() => setAppFilter('off')}
                >
                  未开启 ({eligibleApps.length - enabledAppCount})
                </button>
              </div>
            </div>

            <label className="search-field">
              <Icon name="search" />
              <input
                placeholder="搜索应用名称…"
                value={query}
                onChange={(e) => setQuery(e.target.value)}
              />
              {query ? (
                <button type="button" aria-label="清除搜索" onClick={() => setQuery('')}>
                  <Icon name="close" />
                </button>
              ) : null}
            </label>
          </div>

          {filteredApps.length === 0 && !appsQ.isLoading ? (
            <div className="eco-empty-card">
              <Icon name="spark" />
              <h3>
                {query
                  ? '没有匹配的应用'
                  : appFilter === 'on'
                    ? '还没有已开启 AI 助手的应用'
                    : appFilter === 'off'
                      ? '全部应用均已开启 AI 助手'
                      : '还没有可挂载 AI 助手的应用'}
              </h3>
              <p>
                {query || appFilter !== 'all'
                  ? '尝试清空搜索关键词或切换到「全部」查看所有已有应用。'
                  : '仅支持带网页界面的应用（静态页、React、Vue、全栈）；技能包与无页面脚本不支持挂载悬浮助手。'}
              </p>
              {query || appFilter !== 'all' ? (
                <button
                  type="button"
                  className="subtle-button"
                  onClick={() => {
                    setQuery('');
                    setAppFilter('all');
                  }}
                >
                  查看全部应用
                </button>
              ) : null}
            </div>
          ) : (
            <div className="ast-app-grid">
              {filteredApps.map((app) => {
                const st = appAstStates[app.id];
                const on = Boolean(st?.enabled);
                const busy = togglingAppId === app.id;
                const tone = styleFor(app.id);
                const typeIcon =
                  app.type === '全栈应用'
                    ? 'cloud'
                    : app.type === '日常开发'
                      ? 'grid'
                      : app.type === '技术文档'
                        ? 'book'
                        : 'globe';
                const customName = st?.name && st.name !== 'Pallas 应用助手' ? st.name : null;
                const phaseLabel = app.publishedVersionId
                  ? '已发布'
                  : app.phase === 'ready' || Boolean(app.currentVersion)
                    ? '预览中'
                    : app.phase === 'generating'
                      ? '生成中'
                      : app.phase === 'plan' || app.phase === 'planning'
                        ? '计划中'
                        : '未就绪';
                return (
                  <article key={app.id} className={`ast-app-card${on ? ' is-on' : ''}`}>
                    <div className="ast-app-card-top">
                      <div className="ast-app-card-id">
                        <span className={`ast-app-avatar t-${tone}`} aria-hidden="true">
                          <Icon name={typeIcon} />
                        </span>
                        <div className="ast-app-meta">
                          <b className="ast-app-name" title={app.name}>{app.name}</b>
                          <div className="ast-app-subline">
                            <i className={`ast-live-dot${app.publishedVersionId ? '' : ' is-idle'}`} aria-hidden="true" />
                            <span>{phaseLabel}</span>
                            <span>·</span>
                            <span>{app.type}</span>
                          </div>
                        </div>
                      </div>
                      <button
                        type="button"
                        role="switch"
                        aria-checked={on}
                        aria-label={`为 ${app.name} ${on ? '关闭' : '开启'} AI 助手`}
                        className={`eco-switch${on ? ' on' : ''}`}
                        disabled={busy}
                        onClick={() => void handleToggleAppAssistant(app.id, app.name, !on)}
                      />
                    </div>

                    <div className="ast-app-card-foot">
                      <span
                        className={`ast-status-tag${on ? ' is-on' : ''}`}
                        title={on ? (customName ? `已启用 · ${customName}` : '已启用悬浮 AI 助手') : '未启用'}
                      >
                        {on ? <Icon name="spark" /> : null}
                        {on ? (customName ? `已启用 · ${customName}` : '已启用') : '未启用'}
                      </span>
                      <div className="ast-card-links">
                        {on ? (
                          <button
                            type="button"
                            className="ast-card-link is-primary"
                            onClick={() => setEditingAppAst({ id: app.id, name: app.name })}
                          >
                            配置
                          </button>
                        ) : null}
                        <button
                          type="button"
                          className="ast-card-link"
                          onClick={() => navigate(`/apps/${app.id}`)}
                        >
                          工作台 ↗
                        </button>
                      </div>
                    </div>
                  </article>
                );
              })}
            </div>
          )}
        </div>
      ) : null}

      {/* 已有应用独立 AI 助手配置弹窗 */}
      {editingAppAst ? (
        <AppAssistantModal
          appId={editingAppAst.id}
          appName={editingAppAst.name}
          initial={undefined}
          onClose={() => setEditingAppAst(null)}
          onSaved={() => {
            void qc.invalidateQueries({ queryKey: ['workspace-assistant-apps'] });
          }}
        />
      ) : null}

      {/* 添加 / 编辑飞书连接器弹窗（两类：飞书群机器人 / 飞书授权，授权含个人身份授权与应用身份授权，零三级嵌套弹窗） */}
      {feishuModal ? (
        <FeishuConnectorModal
          existing={feishuModal.existing}
          initialTab={feishuModal.initialTab}
          initialAuthMode={feishuModal.initialAuthMode}
          oauthStatus={feishuOAuthQ.data}
          onClose={() => setFeishuModal(null)}
          onSaved={async () => {
            setFeishuModal(null);
            await Promise.all([
              qc.invalidateQueries({ queryKey: ['workspace-connectors'] }),
              qc.invalidateQueries({ queryKey: ['workspace-feishu-oauth'] }),
            ]);
          }}
        />
      ) : null}

      {/* 自定义试发飞书交互卡片弹窗 */}
      {feishuTestModal ? (
        <FeishuTestCardModal
          connector={feishuTestModal}
          onClose={() => setFeishuTestModal(null)}
          onSent={(id, ok, msg) => {
            setTestResults((prev) => ({ ...prev, [id]: { ok, text: msg } }));
          }}
        />
      ) : null}

      {/* 添加 / 编辑企业知识库 / MCP 服务弹窗 */}
      {mcpModal ? (
        <McpServerModal
          existing={mcpModal.existing}
          onClose={() => setMcpModal(null)}
          onSaved={async () => {
            setMcpModal(null);
            await qc.invalidateQueries({ queryKey: ['workspace-mcp-servers'] });
          }}
        />
      ) : null}

      {/* AGW 接口目录 / 编辑 / 试调用弹窗 */}
      {agwModal ? (
        <Modal
          title={
            agwModal.kind === 'catalog'
              ? '从 AGW 目录添加可调用 API'
              : agwModal.kind === 'edit'
                ? '编辑企业数据源'
                : `试调用 · ${agwModal.source.name}`
          }
          onClose={() => setAgwModal(null)}
          className="source-modal"
        >
          {agwModal.kind === 'catalog' ? (
            <AgwCatalog onDone={() => setAgwModal(null)} />
          ) : agwModal.kind === 'edit' ? (
            <SourceForm source={agwModal.source} onDone={(s) => setAgwModal(s ? { kind: 'test', source: s } : null)} />
          ) : (
            <SourceTest source={agwModal.source} onBack={() => setAgwModal(null)} />
          )}
        </Modal>
      ) : null}
    </div>
  );
}

function FeishuConnectorModal({
  existing,
  initialTab,
  initialAuthMode,
  oauthStatus,
  onClose,
  onSaved,
}: {
  existing: Record<string, unknown> | null;
  initialTab?: 'feishu_bot' | 'feishu_auth';
  initialAuthMode?: BitableAuthMode;
  oauthStatus?: FeishuOAuthStatus;
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const isEdit = Boolean(existing);
  const existingCfg = (existing?.config && typeof existing.config === 'object' ? existing.config : {}) as Record<string, unknown>;
  const existingBitableHint =
    typeof existingCfg.bitableUrl === 'string' && existingCfg.bitableUrl.trim()
      ? existingCfg.bitableUrl.trim()
      : existingCfg.appToken && existingCfg.tableId
        ? `https://feishu.cn/base/${String(existingCfg.appToken)}?table=${String(existingCfg.tableId)}`
        : existingCfg.wikiToken && existingCfg.tableId
          ? `https://feishu.cn/wiki/${String(existingCfg.wikiToken)}?table=${String(existingCfg.tableId)}`
          : '';
  const oauthConnected = Boolean(oauthStatus?.connected);
  const existingAuthMode: BitableAuthMode =
    String(existing?.authMode ?? existingCfg.authMode ?? '') === 'user_oauth' ? 'user_oauth' : 'tenant_app';

  const [tab, setTab] = useState<'feishu_bot' | 'feishu_auth'>(
    isEdit
      ? String(existing?.kind ?? 'feishu_bot') === 'feishu_bitable'
        ? 'feishu_auth'
        : 'feishu_bot'
      : initialTab ?? 'feishu_bot',
  );
  const [authMode, setAuthMode] = useState<BitableAuthMode>(
    isEdit ? existingAuthMode : initialAuthMode ?? 'user_oauth',
  );
  const deviceAuth = useFeishuDeviceAuth(oauthStatus, onSaved);

  const [name, setName] = useState(String(existing?.name ?? ''));
  const [webhookUrl, setWebhookUrl] = useState('');
  const [webhookSecret, setWebhookSecret] = useState('');
  const [keyword, setKeyword] = useState(String(existingCfg.keyword ?? ''));

  const [bitableUrl, setBitableUrl] = useState(existingBitableHint);
  const [selectedTableId, setSelectedTableId] = useState(
    String(existingCfg.bitableTableId ?? existingCfg.tableId ?? ''),
  );
  const [appId, setAppId] = useState(String(existingCfg.appId ?? ''));
  const [appSecret, setAppSecret] = useState('');
  const [probing, setProbing] = useState(false);
  const [probeResult, setProbeResult] = useState<FeishuProbeResult | null>(null);
  const [probeError, setProbeError] = useState('');
  const [saving, setSaving] = useState(false);
  const probeBoxRef = useRef<HTMLDivElement>(null);

  const parsedUrl = useMemo(() => parseFeishuBitableUrl(bitableUrl), [bitableUrl]);
  const isPersonalDeviceFlow = !isEdit && tab === 'feishu_auth' && authMode === 'user_oauth';
  const isBitableForm = tab === 'feishu_auth' && (isEdit || authMode === 'tenant_app');
  const isLegacyUserOAuthEdit = isEdit && existingAuthMode === 'user_oauth';

  useEffect(() => {
    if (probeResult) {
      requestAnimationFrame(() => {
        probeBoxRef.current?.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
      });
    }
  }, [probeResult]);

  useEffect(() => {
    if (parsedUrl.tableId) {
      setSelectedTableId(parsedUrl.tableId);
    }
  }, [parsedUrl.tableId]);

  const handleProbe = async (overrideTableId?: string) => {
    if (!parsedUrl.valid) {
      return toast('请先粘贴包含 /base/ 或 /wiki/ 的完整飞书多维表格链接', 'error');
    }
    setProbing(true);
    setProbeError('');
    try {
      const targetTable = overrideTableId ?? (selectedTableId || parsedUrl.tableId || '');
      const effectiveMode: BitableAuthMode = isLegacyUserOAuthEdit ? 'user_oauth' : 'tenant_app';
      const res = await api.feishuProbeBitable({
        ...(isEdit && existing?.id ? { connectorId: String(existing.id) } : {}),
        bitableUrl: bitableUrl.trim(),
        authMode: effectiveMode,
        useWorkspaceApp: false,
        fallbackToUserOAuth: false,
        ...(effectiveMode === 'tenant_app' && appId.trim() ? { appId: appId.trim() } : {}),
        ...(effectiveMode === 'tenant_app' && appSecret.trim() ? { appSecret: appSecret.trim() } : {}),
        ...(targetTable ? { tableId: targetTable } : {}),
      });
      setProbeResult(res);
      if (res.selectedTableId) {
        setSelectedTableId(res.selectedTableId);
        if (!parsedUrl.tableId || overrideTableId) {
          setBitableUrl((prev) => replaceBitableUrlTableId(prev, res.selectedTableId));
        }
      }
      if (!name.trim() && res.tables.length > 0) {
        const picked = res.tables.find((t) => t.tableId === res.selectedTableId) ?? res.tables[0];
        if (picked?.name) setName(picked.name);
      }
      toast(
        `探测成功：发现 ${res.tables.length} 张数据表${res.fieldNames.length ? `，当前表含 ${res.fieldNames.length} 列` : ''}`,
      );
    } catch (e) {
      const msg = errorMessage(e);
      setProbeError(msg);
      toast(msg, 'error');
    } finally {
      setProbing(false);
    }
  };

  const handleSave = async () => {
    if (!name.trim()) return toast('请填写连接器名称', 'error');
    if (tab === 'feishu_bot' && !webhookUrl.trim() && !(isEdit && existing?.hasSecrets)) {
      return toast('请填写飞书群机器人 Webhook 地址', 'error');
    }
    const effectiveMode: BitableAuthMode = isLegacyUserOAuthEdit ? 'user_oauth' : 'tenant_app';
    if (isBitableForm) {
      const err = validateBitableDraft({
        name,
        bitableUrl,
        authMode: effectiveMode,
        oauthConnected,
        useWorkspaceApp: false,
        hasWorkspaceApp: false,
        appId,
        appSecret,
        isEdit,
        hasExistingSecrets: Boolean(existing?.hasSecrets),
      });
      if (err) return toast(err, 'error');
    }
    setSaving(true);
    try {
      const finalUrl =
        isBitableForm && selectedTableId
          ? replaceBitableUrlTableId(bitableUrl.trim(), selectedTableId)
          : bitableUrl.trim();
      const bitableConfig: Record<string, unknown> = {
        authMode: effectiveMode,
        useWorkspaceApp: false,
        fallbackToUserOAuth: false,
        ...(effectiveMode === 'tenant_app' && appId.trim() ? { appId: appId.trim() } : {}),
        ...(selectedTableId ? { tableId: selectedTableId, bitableTableId: selectedTableId } : {}),
        ...(probeResult?.appToken ? { appToken: probeResult.appToken, bitableAppToken: probeResult.appToken } : {}),
      };
      const payload: Record<string, unknown> = {
        name: name.trim(),
        kind: isBitableForm ? 'feishu_bitable' : 'feishu_bot',
        mode: 'live',
        enabled: true,
        ...(isBitableForm
          ? {
              ...(finalUrl ? { bitableUrl: finalUrl } : {}),
              config: bitableConfig,
            }
          : {
              config: { ...(keyword.trim() ? { keyword: keyword.trim() } : {}) },
            }),
        secrets:
          tab === 'feishu_bot'
            ? {
                ...(webhookUrl.trim() ? { webhookUrl: webhookUrl.trim() } : {}),
                ...(webhookSecret.trim() ? { webhookSecret: webhookSecret.trim() } : {}),
              }
            : effectiveMode === 'tenant_app'
              ? {
                  ...(appId.trim() ? { appId: appId.trim() } : {}),
                  ...(appSecret.trim() ? { appSecret: appSecret.trim() } : {}),
                }
              : {},
      };
      if (isEdit && existing?.id) {
        await api.connectorUpdate(String(existing.id), payload);
        toast('飞书连接器已更新！');
      } else {
        await api.connectorSave(payload);
        toast('飞书连接器已保存，可在卡片上点击「测试连通」验证！');
      }
      await onSaved();
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      overline={isPersonalDeviceFlow ? '飞书个人身份授权 · OAuth 2.0 Device Flow' : '飞书生态连接器'}
      title={isEdit ? '编辑飞书连接器' : '添加飞书连接器'}
      className="eco-modal"
      onClose={onClose}
      footer={
        isPersonalDeviceFlow ? (
          <>
            <button type="button" className="subtle-button" onClick={onClose}>取消</button>
            {deviceAuth.flow ? (
              <button
                type="button"
                className="primary-button"
                disabled={deviceAuth.checkingNow || deviceAuth.pollStatus === 'expired' || deviceAuth.pollStatus === 'denied'}
                onClick={() => void deviceAuth.checkNow()}
              >
                {deviceAuth.checkingNow ? '检查中…' : '我已同意，立即检查'}
              </button>
            ) : (
              <button
                type="button"
                className="primary-button"
                disabled={deviceAuth.starting || (!deviceAuth.appId.trim() && !deviceAuth.hasSavedApp)}
                onClick={() => void deviceAuth.start()}
              >
                {deviceAuth.starting ? '正在获取授权链接…' : '获取飞书授权链接'}
              </button>
            )}
          </>
        ) : (
          <>
            <button type="button" className="subtle-button" onClick={onClose}>取消</button>
            <button type="button" className="primary-button" disabled={saving || !name.trim()} onClick={() => void handleSave()}>
              {saving ? '保存中…' : isEdit ? '保存修改' : '保存连接器'}
            </button>
          </>
        )
      }
    >
      <div className="eco-form">
        {!isEdit && !deviceAuth.flow ? (
          <div className="eco-seg" role="tablist" aria-label="飞书连接器类型">
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'feishu_bot'}
              className={tab === 'feishu_bot' ? 'active' : ''}
              onClick={() => setTab('feishu_bot')}
            >
              飞书群机器人
            </button>
            <button
              type="button"
              role="tab"
              aria-selected={tab === 'feishu_auth'}
              className={tab === 'feishu_auth' ? 'active' : ''}
              onClick={() => setTab('feishu_auth')}
            >
              飞书授权
            </button>
          </div>
        ) : null}

        {tab === 'feishu_bot' ? (
          <>
            <div className="eco-field">
              <div className="eco-label-row">
                <label>连接器名称</label>
              </div>
              <input
                type="text"
                placeholder="例如：研发产线告警群机器人"
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </div>

            <div className="eco-fieldset">
              <div className="eco-guide-box">
                <b>已直接绑定目标飞书群，无需填写群 ID（chat_id）</b>：在目标群「设置 → 群机器人 → 添加自定义机器人」复制 Webhook 地址即可。配好后支持<b>对话发卡</b>、<b>普通网页免后端发卡</b>（表单上报/异常告警/日报一键推群）、<b>云函数</b>与<b>全栈服务</b>零密钥直连。
              </div>
              <span className="eco-fieldset-title">机器人连接与安全校验</span>
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>Webhook 地址</label>
                  <span className="eco-label-badge">AES-256 加密托管</span>
                </div>
                <input
                  type="text"
                  className="is-mono"
                  placeholder={
                    isEdit && existing?.hasSecrets
                      ? '已加密保存，留空保持不变，粘贴新地址可替换'
                      : 'https://open.feishu.cn/open-apis/bot/v2/hook/...'
                  }
                  value={webhookUrl}
                  onChange={(e) => setWebhookUrl(e.target.value)}
                />
              </div>
              <div className="eco-grid-2">
                <div className="eco-field">
                  <div className="eco-label-row">
                    <label>安全关键词</label>
                    <span className="eco-label-badge is-muted">可选</span>
                  </div>
                  <input
                    type="text"
                    placeholder="例如：告警（如机器人开启了自定义关键词）"
                    value={keyword}
                    onChange={(e) => setKeyword(e.target.value)}
                  />
                  <small>开启「自定义关键词」时填入其一，发卡自动附带。</small>
                </div>
                <div className="eco-field">
                  <div className="eco-label-row">
                    <label>签名校验 Secret</label>
                    <span className="eco-label-badge is-muted">可选</span>
                  </div>
                  <input
                    type="password"
                    className="is-mono"
                    placeholder={isEdit && existing?.hasSecrets ? '留空保持原有签名密钥不变' : '开启签名校验时填入密钥'}
                    value={webhookSecret}
                    onChange={(e) => setWebhookSecret(e.target.value)}
                  />
                  <small>开启「签名校验」时填入，由平台服务端动态签名。</small>
                </div>
              </div>
            </div>
          </>
        ) : (
          <>
            {!isEdit && !deviceAuth.flow ? (
              <div className="eco-auth-seg" role="radiogroup" aria-label="飞书授权类型">
                <button
                  type="button"
                  role="radio"
                  aria-checked={authMode === 'user_oauth'}
                  className={`eco-auth-opt${authMode === 'user_oauth' ? ' active' : ''}`}
                  onClick={() => setAuthMode('user_oauth')}
                >
                  <b>
                    个人身份授权
                    <span className="eco-pill is-personal">推荐</span>
                  </b>
                  <small>复用星Claw一次授权，按本人权限读取多维表格、云文档与知识库（需打开授权链接）</small>
                </button>
                <button
                  type="button"
                  role="radio"
                  aria-checked={authMode === 'tenant_app'}
                  className={`eco-auth-opt${authMode === 'tenant_app' ? ' active' : ''}`}
                  onClick={() => setAuthMode('tenant_app')}
                >
                  <b>
                    应用身份授权
                    <span className="eco-pill is-app">免个人授权</span>
                  </b>
                  <small>填入应用凭证与多维表格链接，无需授权链接，适合固定公开或团队台账</small>
                </button>
              </div>
            ) : null}

            {isPersonalDeviceFlow ? (
              <FeishuDeviceAuthBody state={deviceAuth} />
            ) : (
              <div className="eco-fieldset">
                <div className="eco-field">
                  <div className="eco-label-row">
                    <label>连接器名称</label>
                  </div>
                  <input
                    type="text"
                    placeholder="例如：设备点检台账多维表格"
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                  />
                </div>

                {!isLegacyUserOAuthEdit ? (
                  <div className="eco-grid-2">
                    <div className="eco-field">
                      <div className="eco-label-row">
                        <label>飞书 App ID</label>
                      </div>
                      <input
                        type="text"
                        className="is-mono"
                        placeholder="cli_xxxxxxxx"
                        value={appId}
                        onChange={(e) => setAppId(e.target.value)}
                      />
                    </div>
                    <div className="eco-field">
                      <div className="eco-label-row">
                        <label>飞书 App Secret</label>
                        <span className="eco-label-badge">AES-256 加密托管</span>
                      </div>
                      <input
                        type="password"
                        className="is-mono"
                        placeholder={isEdit && existing?.hasSecrets ? '留空保持原有密钥不变' : '填入 App Secret'}
                        value={appSecret}
                        onChange={(e) => setAppSecret(e.target.value)}
                      />
                    </div>
                  </div>
                ) : null}

                <div className="eco-field">
                  <div className="eco-label-row">
                    <label>飞书多维表格链接</label>
                    <span className="eco-label-badge">支持 /base/ 与 /wiki/</span>
                  </div>
                  <div className="eco-input-row">
                    <input
                      type="text"
                      className="is-mono"
                      placeholder="https://xxx.feishu.cn/base/... 或 https://xxx.feishu.cn/wiki/..."
                      value={bitableUrl}
                      onChange={(e) => {
                        setBitableUrl(e.target.value);
                        setProbeError('');
                      }}
                    />
                    <button
                      type="button"
                      className="subtle-button"
                      disabled={probing || !parsedUrl.valid}
                      onClick={() => void handleProbe()}
                    >
                      {probing ? '探测中…' : '探测数据表'}
                    </button>
                  </div>
                  {bitableUrl.trim() ? (
                    <div className="eco-url-badges">
                      {parsedUrl.kind === 'base' ? (
                        <span className="eco-pill is-live">已识别 Base: {parsedUrl.appToken}</span>
                      ) : parsedUrl.kind === 'wiki' ? (
                        <span className="eco-pill is-blue">已识别 Wiki 节点: {parsedUrl.wikiToken}</span>
                      ) : (
                        <span className="eco-pill is-amber">未识别到 /base/ 或 /wiki/ 路径</span>
                      )}
                      {selectedTableId ? (
                        <span className="eco-pill">数据表: {selectedTableId}</span>
                      ) : parsedUrl.valid ? (
                        <span className="eco-pill">未指定子表 · 点右侧「探测数据表」自动发现</span>
                      ) : null}
                    </div>
                  ) : (
                    <small>粘贴浏览器地址栏链接即可（不带 ?table= 也能点击「探测数据表」选择具体子表）。</small>
                  )}
                </div>

                {probeError ? <div className="eco-test-banner err">✗ {probeError}</div> : null}

                {probeResult ? (
                  <div ref={probeBoxRef} className="eco-probe-box">
                    <div className="eco-probe-head">
                      <span>
                        已发现 {probeResult.tables.length} 张数据表 · {probeResult.authLabel}
                      </span>
                      <span className={`eco-pill ${probeResult.writable ? 'is-live' : 'is-amber'}`}>
                        {probeResult.writable ? '可读写' : '仅只读'}
                      </span>
                    </div>
                    {probeResult.tables.length > 0 ? (
                      <div className="eco-field">
                        <div className="eco-label-row">
                          <label>选择目标数据表</label>
                        </div>
                        <Select
                          ariaLabel="选择目标飞书数据表"
                          value={selectedTableId || probeResult.selectedTableId}
                          options={probeResult.tables.map((t) => ({
                            value: t.tableId,
                            label: t.name,
                            hint: t.tableId,
                          }))}
                          onChange={(nextTid) => {
                            setSelectedTableId(nextTid);
                            setBitableUrl((prev) => replaceBitableUrlTableId(prev, nextTid));
                            void handleProbe(nextTid);
                          }}
                        />
                      </div>
                    ) : null}
                    {probeResult.fieldNames.length > 0 ? (
                      <div className="eco-field">
                        <div className="eco-label-row">
                          <label>探测到的真实表头（{probeResult.fieldNames.length} 列）</label>
                        </div>
                        <div className="eco-field-chips">
                          {probeResult.fieldNames.slice(0, 14).map((fn) => (
                            <span key={fn} className="eco-field-chip">{fn}</span>
                          ))}
                          {probeResult.fieldNames.length > 14 ? (
                            <span className="eco-field-chip">+{probeResult.fieldNames.length - 14} 列</span>
                          ) : null}
                        </div>
                      </div>
                    ) : null}
                  </div>
                ) : null}

                <div className="eco-lock-note">
                  安全边界：使用应用身份凭证直连，无需个人授权链接；保存后仅锁定访问上述单张多维表格，生成的应用运行态无法越权访问其他文档。
                </div>
              </div>
            )}
          </>
        )}
      </div>
    </Modal>
  );
}

function useFeishuDeviceAuth(
  oauthStatus: FeishuOAuthStatus | undefined,
  onAuthorized: () => Promise<void>,
) {
  const [appId, setAppId] = useState(oauthStatus?.appId ?? '');
  const [appSecret, setAppSecret] = useState('');
  const [starting, setStarting] = useState(false);
  const [flow, setFlow] = useState<FeishuDeviceStartResponse | null>(() => {
    try {
      const raw = window.sessionStorage.getItem(FEISHU_FLOW_STORAGE_KEY);
      if (!raw) return null;
      const saved = JSON.parse(raw) as FeishuDeviceStartResponse;
      if (saved.flowId && new Date(saved.expiresAt).getTime() > Date.now()) return saved;
      window.sessionStorage.removeItem(FEISHU_FLOW_STORAGE_KEY);
    } catch {
      window.sessionStorage.removeItem(FEISHU_FLOW_STORAGE_KEY);
    }
    return null;
  });
  const [pollStatus, setPollStatus] = useState<'idle' | 'pending' | 'error' | 'expired' | 'denied'>('idle');
  const [pollMessage, setPollMessage] = useState('');
  const [checkingNow, setCheckingNow] = useState(false);
  const [remainingSec, setRemainingSec] = useState(0);
  const intervalRef = useRef<number>(3);
  const timerRef = useRef<number | null>(null);

  const hasSavedApp = Boolean(oauthStatus?.hasApp);
  const starclawUrl = oauthStatus?.starclawUrl || 'http://metis.csot.tcl.com/fivestar-front/x-claw';

  useEffect(() => {
    if (!appId && oauthStatus?.appId) setAppId(oauthStatus.appId);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [oauthStatus?.appId]);

  useEffect(() => {
    if (!flow) return;
    const calc = () => {
      const ms = new Date(flow.expiresAt).getTime() - Date.now();
      setRemainingSec(Math.max(0, Math.floor(ms / 1000)));
    };
    calc();
    const id = window.setInterval(calc, 1000);
    return () => window.clearInterval(id);
  }, [flow]);

  const pollOnce = async (flowId: string, manual = false) => {
    if (manual) setCheckingNow(true);
    try {
      const res = await api.feishuOAuthDevicePoll(flowId);
      if (res.status === 'authorized') {
        window.sessionStorage.removeItem(FEISHU_FLOW_STORAGE_KEY);
        if (res.oauth?.canReadBitable) {
          toast(`个人飞书授权成功！已连接「${res.oauth.name || '飞书账号'}」，多维表格读取权限已确认`);
        } else {
          toast('个人授权已完成，但未获得多维表格记录读取权限。请在飞书应用开通 base:record:retrieve，发布新版本后重新授权。', 'error');
        }
        await onAuthorized();
        return 'done';
      }
      if (res.status === 'pending') {
        if (typeof res.interval === 'number' && res.interval > 0) {
          intervalRef.current = res.interval;
        }
        setPollStatus('pending');
        setPollMessage(res.message || '等待你在飞书授权卡片中勾选并点击「同意授权」…');
        return 'pending';
      }
      window.sessionStorage.removeItem(FEISHU_FLOW_STORAGE_KEY);
      setPollStatus(res.status === 'denied' ? 'denied' : res.status === 'expired' ? 'expired' : 'error');
      setPollMessage(res.message || '授权未完成，请重新获取授权链接');
      return 'stop';
    } catch (e) {
      setPollStatus('error');
      setPollMessage(errorMessage(e));
      return 'stop';
    } finally {
      if (manual) setCheckingNow(false);
    }
  };

  useEffect(() => {
    if (!flow) return;
    let cancelled = false;
    intervalRef.current = Math.max(2, flow.interval || 3);

    const scheduleNext = () => {
      if (cancelled) return;
      timerRef.current = window.setTimeout(async () => {
        if (cancelled) return;
        const outcome = await pollOnce(flow.flowId, false);
        if (!cancelled && outcome === 'pending') {
          scheduleNext();
        }
      }, intervalRef.current * 1000);
    };
    scheduleNext();

    return () => {
      cancelled = true;
      if (timerRef.current !== null) {
        window.clearTimeout(timerRef.current);
        timerRef.current = null;
      }
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [flow?.flowId]);

  const start = async () => {
    if (!appId.trim() && !hasSavedApp) return toast('请填写飞书应用的 App ID（如 cli_xxx）', 'error');
    if (!appSecret.trim() && !hasSavedApp) return toast('请填写飞书应用的 App Secret', 'error');
    const authWindow = window.open('about:blank', '_blank');
    if (authWindow) authWindow.opener = null;
    setStarting(true);
    try {
      const res = await api.feishuOAuthDeviceStart({
        brand: 'feishu',
        ...(appId.trim() ? { appId: appId.trim() } : {}),
        ...(appSecret.trim() ? { appSecret: appSecret.trim() } : {}),
        scopeMode: 'auto',
      });
      window.sessionStorage.setItem(FEISHU_FLOW_STORAGE_KEY, JSON.stringify(res));
      setFlow(res);
      setPollStatus('pending');
      if (authWindow && !authWindow.closed) {
        authWindow.location.replace(res.verificationUrl);
        setPollMessage('已在新标签页打开飞书授权，请勾选所需权限并同意；此页面会自动完成连接。');
      } else {
        setPollMessage('授权链接已生成。浏览器拦截了自动打开，请点击下方「打开飞书授权页面」。');
      }
    } catch (e) {
      if (authWindow && !authWindow.closed) authWindow.close();
      toast(errorMessage(e), 'error');
    } finally {
      setStarting(false);
    }
  };

  const openVerificationPage = () => {
    const usable = flow
      && new Date(flow.expiresAt).getTime() > Date.now()
      && pollStatus !== 'expired'
      && pollStatus !== 'denied'
      && pollStatus !== 'error';
    if (!flow || !usable) {
      void start();
      return;
    }
    const authWindow = window.open(flow.verificationUrl, '_blank');
    if (authWindow) authWindow.opener = null;
    else toast('浏览器拦截了新标签页，请允许弹出窗口或复制授权链接打开', 'error');
  };

  const copyUrl = async () => {
    if (!flow?.verificationUrl) return;
    try {
      await navigator.clipboard.writeText(flow.verificationUrl);
      toast('授权链接已复制');
    } catch {
      toast('复制失败，请直接点击「打开飞书授权页面」', 'error');
    }
  };

  const checkNow = async () => {
    if (!flow) return;
    await pollOnce(flow.flowId, true);
  };

  return {
    appId,
    setAppId,
    appSecret,
    setAppSecret,
    hasSavedApp,
    starclawUrl,
    starting,
    flow,
    pollStatus,
    pollMessage,
    checkingNow,
    remainingSec,
    start,
    openVerificationPage,
    copyUrl,
    checkNow,
  };
}

function FeishuDeviceAuthBody({ state }: { state: ReturnType<typeof useFeishuDeviceAuth> }) {
  const mm = Math.floor(state.remainingSec / 60);
  const ss = String(state.remainingSec % 60).padStart(2, '0');
  const scopeGroups = groupFeishuScopes(state.flow?.requestedScope);
  const needsNewFlow = state.remainingSec === 0
    || state.pollStatus === 'expired'
    || state.pollStatus === 'denied'
    || state.pollStatus === 'error';

  return (
    <>
      <div className="eco-starclaw-box">
        <div className="eco-starclaw-head">
          <b>推荐：复用五星AI岛 · 星Claw 已有飞书应用（免建应用、免配回调）</b>
          <a
            href={state.starclawUrl}
            target="_blank"
            rel="noopener noreferrer"
            className="eco-starclaw-link"
          >
            打开星Claw页面 ↗
          </a>
        </div>
        <ol className="eco-starclaw-steps">
          <li>点击右上角打开 <b>五星AI岛星Claw页面</b>，进入你的飞书通道配置；</li>
          <li>复制已配置好的飞书应用 <code>App ID</code>（<code>cli_...</code>）和 <code>App Secret</code> 粘贴到下方；</li>
          <li>点击「获取飞书授权链接」，在新标签页的飞书授权卡片上勾选权限并同意——<b>不会顶掉星Claw登录态</b>！</li>
        </ol>
      </div>

      <div className="eco-grid-2">
        <div className="eco-field">
          <div className="eco-label-row">
            <label>飞书 App ID</label>
          </div>
          <input
            type="text"
            className="is-mono"
            placeholder="cli_xxxxxxxx"
            value={state.appId}
            onChange={(e) => state.setAppId(e.target.value)}
          />
        </div>
        <div className="eco-field">
          <div className="eco-label-row">
            <label>飞书 App Secret</label>
            <span className="eco-label-badge">AES-256 加密托管</span>
          </div>
          <input
            type="password"
            className="is-mono"
            placeholder={state.hasSavedApp ? '已加密保存，留空继续复用' : '粘贴星Claw/自建应用的 App Secret'}
            value={state.appSecret}
            onChange={(e) => state.setAppSecret(e.target.value)}
          />
        </div>
      </div>

      <div className="eco-lock-note">
        权限范围与星Claw保持一致：系统会自动读取该应用已开通的全部用户级权限，打开飞书授权卡片后你可以按需自由勾选；令牌经 AES-256-GCM 加密保存在服务端并自动续期，绝不进入前端代码或社区作品。
      </div>

      {state.flow ? (
        <div className="eco-device-box">
          {state.flow.scopeFallbackNote ? (
            <div className="eco-ok-box">{state.flow.scopeFallbackNote}</div>
          ) : null}
          {scopeGroups.length > 0 ? (
            <div className="eco-lock-note" style={{ maxHeight: 180, overflowY: 'auto' }}>
              <b>本次申请权限明细（{scopeGroups.reduce((sum, g) => sum + g.scopes.length, 0)} 项）</b>
              {scopeGroups.map((group) => (
                <div key={group.domain} style={{ marginTop: 8 }}>
                  <div style={{ fontSize: 12, fontWeight: 600, color: '#1e293b', marginBottom: 4 }}>{group.label}</div>
                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: 4 }}>
                    {group.scopes.map((scope) => (
                      <code key={scope} style={{ fontSize: 11, padding: '2px 6px', borderRadius: 4, background: '#f1f5f9' }}>{scope}</code>
                    ))}
                  </div>
                </div>
              ))}
            </div>
          ) : null}
          <div style={{ fontSize: 13, color: '#1e293b', lineHeight: 1.6 }}>
            飞书授权页已在新标签页打开。若默认只勾选「此前已授予的权限」，请展开并勾选本次需要的业务权限，再点击 <b>「同意授权」</b>；此页面会自动完成连接，未同意时可再次打开。
          </div>
          <div className="eco-device-actions">
            <a
              href={state.flow.verificationUrl}
              target="_blank"
              rel="noopener noreferrer"
              className="primary-button"
              style={{ textDecoration: 'none' }}
              onClick={(e) => {
                e.preventDefault();
                state.openVerificationPage();
              }}
            >
              {state.starting ? '正在获取授权链接…' : needsNewFlow ? '重新获取并打开授权页面 ↗' : '再次打开飞书授权页面 ↗'}
            </a>
            <button type="button" className="subtle-button" onClick={() => void state.copyUrl()} disabled={state.starting}>
              复制授权链接
            </button>
          </div>
          {state.flow.userCode ? (
            <div className="eco-device-code-row">
              <span>授权确认码（核对用）</span>
              <span className="eco-device-code">{state.flow.userCode}</span>
            </div>
          ) : null}
          <div className="eco-device-poll">
            <span className="eco-device-poll-left">
              {state.pollStatus === 'pending' ? <span className="eco-pulse-dot" aria-hidden="true" /> : null}
              <span
                style={{
                  color:
                    state.pollStatus === 'error' || state.pollStatus === 'denied' || state.pollStatus === 'expired'
                      ? '#b91c1c'
                      : '#334155',
                }}
              >
                {state.pollMessage || '正在等待你在飞书授权卡片中同意授权…'}
              </span>
            </span>
            {state.remainingSec > 0 ? (
              <span style={{ fontSize: 12, color: '#64748b', fontVariantNumeric: 'tabular-nums' }}>
                有效剩余 {mm}:{ss}
              </span>
            ) : (
              <span style={{ fontSize: 12, color: '#b91c1c' }}>已过期，可重新获取链接</span>
            )}
          </div>
        </div>
      ) : null}
    </>
  );
}

function McpServerModal({
  existing,
  onClose,
  onSaved,
}: {
  existing: Record<string, unknown> | null;
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const isEdit = Boolean(existing);
  const existingTools = Array.isArray(existing?.tools)
    ? (existing!.tools as Array<Record<string, unknown>>).map((t) => String(t.name ?? '')).filter(Boolean).join(', ')
    : '';
  const [mode, setMode] = useState<'knowledge' | 'http'>(
    existing ? (Boolean(existing.isKnowledgeBase) ? 'knowledge' : 'http') : 'knowledge',
  );
  const [name, setName] = useState(String(existing?.name ?? ''));
  const [description, setDescription] = useState(String(existing?.description ?? ''));
  const [knowledgeContent, setKnowledgeContent] = useState(String(existing?.knowledgeContent ?? ''));
  const [serverKey, setServerKey] = useState(String(existing?.serverKey ?? ''));
  const [endpointUrl, setEndpointUrl] = useState(String(existing?.endpointUrl ?? ''));
  const [secret, setSecret] = useState('');
  const [toolNames, setToolNames] = useState(existingTools);
  const [discovering, setDiscovering] = useState(false);
  const [saving, setSaving] = useState(false);

  const handleDiscover = async () => {
    if (!endpointUrl.trim()) return toast('请先填入 HTTP MCP 地址（如 https://mcp.context7.com/mcp）', 'error');
    setDiscovering(true);
    try {
      const r = await api.mcpServerDiscover({
        endpointUrl: endpointUrl.trim(),
        ...(secret.trim() ? { secret: secret.trim() } : {}),
      });
      const names = (r.tools ?? []).map((t) => String(t.name ?? '')).filter(Boolean);
      if (names.length > 0) {
        setToolNames(names.join(', '));
        toast(`自动发现 ${names.length} 个真实 MCP 工具！`);
      } else {
        toast('连接成功，但该 MCP 未返回工具列表，可手动填写工具名。');
      }
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setDiscovering(false);
    }
  };

  const handleSave = async () => {
    if (!name.trim()) return toast('请填写名称', 'error');
    if (mode === 'knowledge' && !knowledgeContent.trim()) return toast('请粘贴知识库文档或规范内容', 'error');
    if (mode === 'http' && !endpointUrl.trim()) return toast('请填写 HTTP MCP 服务地址', 'error');
    setSaving(true);
    try {
      const payload =
        mode === 'knowledge'
          ? {
              mode: 'knowledge',
              name: name.trim(),
              description: description.trim() || '团队私有知识库（支持 AI 编码时按关键词实时检索）',
              knowledgeContent: knowledgeContent.trim(),
            }
          : {
              mode: 'http',
              name: name.trim(),
              description: description.trim(),
              ...(!isEdit && serverKey.trim() ? { serverKey: serverKey.trim() } : {}),
              endpointUrl: endpointUrl.trim(),
              ...(secret.trim() ? { secret: secret.trim() } : {}),
              ...(toolNames.trim() ? { toolNames: toolNames.trim() } : {}),
            };
      if (isEdit && existing?.id) {
        await api.mcpServerUpdate(String(existing.id), payload);
        toast('已保存修改！');
      } else {
        await api.mcpServerCreate(payload);
        toast(mode === 'knowledge' ? '团队知识库已创建，现在就可以在对话栏「生态」中勾选使用！' : 'MCP 服务已添加，点击「试调用」即可验证连通性。');
      }
      await onSaved();
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      overline="企业知识与工具扩展"
      title={isEdit ? '编辑知识库 / MCP 服务' : '添加知识库 / MCP 服务'}
      className="eco-modal"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="subtle-button" onClick={onClose}>取消</button>
          <button
            type="button"
            className="primary-button"
            disabled={saving || !name.trim() || (mode === 'knowledge' ? !knowledgeContent.trim() : !endpointUrl.trim())}
            onClick={() => void handleSave()}
          >
            {saving ? '保存中…' : isEdit ? '保存修改' : mode === 'knowledge' ? '保存知识库' : '保存 MCP 服务'}
          </button>
        </>
      }
    >
      <div className="eco-form">
        {!isEdit ? (
          <div className="eco-seg" role="tablist" aria-label="知识库或 MCP 类型">
            <button type="button" role="tab" aria-selected={mode === 'knowledge'} className={mode === 'knowledge' ? 'active' : ''} onClick={() => setMode('knowledge')}>
              团队知识库 · 规范 / 文档
            </button>
            <button type="button" role="tab" aria-selected={mode === 'http'} className={mode === 'http' ? 'active' : ''} onClick={() => setMode('http')}>
              远端 HTTP MCP 服务
            </button>
          </div>
        ) : null}

        <div className="eco-field">
          <div className="eco-label-row">
            <label>名称</label>
          </div>
          <input
            type="text"
            placeholder={mode === 'knowledge' ? '例如：产线良率指标口径与 8D 审批规范' : '例如：Context7 官方文档 MCP / DeepWiki MCP'}
            value={name}
            onChange={(e) => setName(e.target.value)}
          />
        </div>

        <div className="eco-field">
          <div className="eco-label-row">
            <label>一句话说明</label>
            <span className="eco-label-badge is-muted">可选 · 帮助 AI 判断查阅时机</span>
          </div>
          <input
            type="text"
            placeholder={mode === 'knowledge' ? '例如：包含良率公式、告警阈值、审批角色与字段命名规范' : '例如：实时检索最新开源库文档与 GitHub 仓库源码解析'}
            value={description}
            onChange={(e) => setDescription(e.target.value)}
          />
        </div>

        {mode === 'knowledge' ? (
          <div className="eco-field">
            <div className="eco-label-row">
              <label>知识库内容</label>
              <span className="eco-label-badge">Markdown / 按空行分段检索</span>
            </div>
            <textarea
              rows={8}
              placeholder="直接粘贴业务规则、接口字段字典、审批流转规则或设计规范，保存后会自动生成 search_knowledge 检索工具供 AI 编码时实时调用…"
              value={knowledgeContent}
              onChange={(e) => setKnowledgeContent(e.target.value)}
            />
          </div>
        ) : (
          <div className="eco-fieldset">
            <span className="eco-fieldset-title">远端连接与工具发现</span>
            <div className="eco-field">
              <div className="eco-label-row">
                <label>MCP Endpoint 地址</label>
                <span className="eco-label-badge">Streamable HTTP / JSON-RPC 2.0</span>
              </div>
              <div className="eco-input-row">
                <input
                  type="text"
                  className="is-mono"
                  placeholder="https://mcp.context7.com/mcp"
                  value={endpointUrl}
                  onChange={(e) => setEndpointUrl(e.target.value)}
                />
                <button type="button" className="subtle-button" disabled={discovering || !endpointUrl.trim()} onClick={() => void handleDiscover()}>
                  {discovering ? '探测中…' : '自动拉取工具'}
                </button>
              </div>
              <small>兼容 application/json 与 text/event-stream，点「自动拉取工具」可直连探测全部可用工具。</small>
            </div>
            <div className="eco-grid-2">
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>服务标识</label>
                  <span className="eco-label-badge is-muted">{isEdit ? '不可修改' : '可选'}</span>
                </div>
                <input
                  type="text"
                  className="is-mono"
                  disabled={isEdit}
                  placeholder="留空自动生成，如 context7-mcp"
                  value={serverKey}
                  onChange={(e) => setServerKey(e.target.value)}
                />
              </div>
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>鉴权 Token</label>
                  <span className="eco-label-badge">加密保存</span>
                </div>
                <input
                  type="password"
                  className="is-mono"
                  placeholder={isEdit && existing?.hasSecret ? '留空保持原有密钥不变' : 'Bearer xxx（公开 MCP 留空）'}
                  value={secret}
                  onChange={(e) => setSecret(e.target.value)}
                />
              </div>
            </div>
            <div className="eco-field">
              <div className="eco-label-row">
                <label>暴露工具名</label>
                <span className="eco-label-badge is-muted">逗号分隔 · 留空保存时自动探测</span>
              </div>
              <input
                type="text"
                className="is-mono"
                placeholder="例如：resolve-library-id, query-docs"
                value={toolNames}
                onChange={(e) => setToolNames(e.target.value)}
              />
            </div>
          </div>
        )}
      </div>
    </Modal>
  );
}

const CARD_COLORS: Array<{ id: 'blue' | 'green' | 'orange' | 'red'; label: string; hex: string }> = [
  { id: 'blue', label: '通知蓝', hex: '#3370ff' },
  { id: 'green', label: '完成绿', hex: '#00b365' },
  { id: 'orange', label: '预警橙', hex: '#ff8800' },
  { id: 'red', label: '告警红', hex: '#f54a45' },
];

function FeishuTestCardModal({
  connector,
  onClose,
  onSent,
}: {
  connector: { id: string; name: string; keyword?: string };
  onClose: () => void;
  onSent: (id: string, ok: boolean, text: string) => void;
}) {
  const [templateColor, setTemplateColor] = useState<'blue' | 'green' | 'orange' | 'red'>('blue');
  const [title, setTitle] = useState('产线巡检日报提醒');
  const [content, setContent] = useState('当前设备与指标巡检正常，这是一条来自 Pallas 生态中心的自定义测试卡片。');
  const [sending, setSending] = useState(false);

  const kw = (connector.keyword ?? '').trim();
  const previewTitle = kw && !title.includes(kw) && !content.includes(kw) ? `[${kw}] ${title || 'Pallas 试发卡片'}` : title || 'Pallas 试发卡片';

  const handleSend = async () => {
    if (!title.trim()) return toast('请填写卡片标题', 'error');
    setSending(true);
    try {
      await api.connectorTest(connector.id, {
        title: title.trim(),
        content: content.trim(),
        templateColor,
      });
      const msg = `自定义卡片「${title.trim()}」已发送到目标飞书群`;
      onSent(connector.id, true, msg);
      toast(msg);
      onClose();
    } catch (e) {
      const msg = errorMessage(e);
      onSent(connector.id, false, msg);
      toast(msg, 'error');
    } finally {
      setSending(false);
    }
  };

  return (
    <Modal
      overline={`飞书群机器人 · ${connector.name}`}
      title="自定义试发飞书交互卡片"
      className="eco-modal"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="subtle-button" onClick={onClose}>取消</button>
          <button type="button" className="primary-button" disabled={sending || !title.trim()} onClick={() => void handleSend()}>
            {sending ? '发送中…' : '立即发送到飞书群'}
          </button>
        </>
      }
    >
      <div className="eco-form">
        <div className="eco-field">
          <div className="eco-label-row">
            <label>卡片样式主题</label>
          </div>
          <div className="eco-color-pills">
            {CARD_COLORS.map((c) => (
              <button
                key={c.id}
                type="button"
                className={`eco-color-pill ${templateColor === c.id ? 'active' : ''}`}
                onClick={() => setTemplateColor(c.id)}
              >
                <span className="dot" style={{ background: c.hex }} />
                {c.label}
              </button>
            ))}
          </div>
        </div>
        <div className="eco-field">
          <div className="eco-label-row">
            <label>卡片标题</label>
          </div>
          <input type="text" value={title} onChange={(e) => setTitle(e.target.value)} placeholder="例如：T11 产线良率异常告警" />
        </div>
        <div className="eco-field">
          <div className="eco-label-row">
            <label>卡片正文</label>
            <span className="eco-label-badge is-muted">支持 Markdown</span>
          </div>
          <textarea rows={3} value={content} onChange={(e) => setContent(e.target.value)} placeholder="输入通知详情，支持 **加粗**、列表等 Markdown 语法" />
        </div>
        <div className="eco-field">
          <div className="eco-label-row">
            <label>飞书群内卡片效果预览</label>
          </div>
          <div className="eco-feishu-preview">
            <div className={`eco-feishu-preview-head is-${templateColor}`}>{previewTitle}</div>
            <div className="eco-feishu-preview-body">{content || '（无正文内容）'}</div>
          </div>
        </div>
      </div>
    </Modal>
  );
}
