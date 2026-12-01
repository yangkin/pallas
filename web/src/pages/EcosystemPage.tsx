import { useMemo, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import { qk } from '../api/queries';
import type { AssistantCapabilities, AssistantPreset, DataSourceInfo } from '../api/types';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';
import { Modal } from '../components/Modal';
import { confirmDialog } from '../components/ConfirmDialog';
import { AgwCatalog } from '../components/AgwCatalog';
import { SourceForm, SourceTest, useSources } from '../components/DataSourceDialog';
import type { EcosystemPrefillState } from '../components/EcosystemPicker';

type EcoTab = 'feishu' | 'agw' | 'mcp' | 'assistant';
type AgwModal = null | { kind: 'catalog' } | { kind: 'edit'; source: DataSourceInfo | null } | { kind: 'test'; source: DataSourceInfo };

/** 独立一级页面：生态管理（统一维护飞书连接器、AGW 企业接口、企业知识 MCP 与应用 AI 助手预设；聊天栏只管一键勾选使用）。 */
export function EcosystemPage() {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const goUse = (state: EcosystemPrefillState) => navigate('/create', { state });
  const [tab, setTab] = useState<EcoTab>('feishu');
  const [query, setQuery] = useState('');
  const [feishuModal, setFeishuModal] = useState<null | { existing: Record<string, unknown> | null }>(null);
  const [feishuTestModal, setFeishuTestModal] = useState<null | { id: string; name: string; keyword?: string }>(null);
  const [mcpModal, setMcpModal] = useState<null | { existing: Record<string, unknown> | null }>(null);
  const [agwModal, setAgwModal] = useState<AgwModal>(null);
  const [assistantModal, setAssistantModal] = useState<null | { existing: AssistantPreset | null }>(null);

  const [testingId, setTestingId] = useState<string | null>(null);
  const [testResults, setTestResults] = useState<Record<string, { ok: boolean; text: string }>>({});
  const [mcpTestingKey, setMcpTestingKey] = useState<string | null>(null);
  const [mcpTestResults, setMcpTestResults] = useState<Record<string, { ok: boolean; text: string }>>({});

  const connQ = useQuery({ queryKey: ['workspace-connectors'], queryFn: api.connectorsList, staleTime: 15_000 });
  const sourcesQ = useSources(true);
  const mcpQ = useQuery({ queryKey: ['workspace-mcp-servers'], queryFn: api.mcpServersList, staleTime: 30_000 });
  const presetsQ = useQuery({ queryKey: ['workspace-assistant-presets'], queryFn: api.assistantPresets, staleTime: 20_000 });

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
  const assistantPresets = useMemo(
    () => (presetsQ.data ?? []).filter((p) => !kw || `${p.name} ${p.description} ${p.systemPersona} ${p.knowledgeText}`.toLowerCase().includes(kw)),
    [presetsQ.data, kw],
  );

  const handleTestConnector = async (id: string) => {
    setTestingId(id);
    try {
      await api.connectorTest(id);
      const text = '连通正常，已连接飞书开放平台';
      setTestResults((prev) => ({ ...prev, [id]: { ok: true, text } }));
      toast(`连接器${text}`);
    } catch (e) {
      const msg = errorMessage(e);
      setTestResults((prev) => ({ ...prev, [id]: { ok: false, text: msg } }));
      toast(msg, 'error');
    } finally {
      setTestingId(null);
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

  const handleDeletePreset = async (p: AssistantPreset) => {
    if (!(await confirmDialog({ title: `删除助手预设「${p.name}」？`, message: '已绑定该预设的应用不受影响，仍保留当前生效配置。', confirmLabel: '删除', danger: true }))) return;
    try {
      await api.assistantPresetDelete(p.id);
      await qc.invalidateQueries({ queryKey: ['workspace-assistant-presets'] });
      toast(`已删除预设「${p.name}」`);
    } catch (e) {
      toast(errorMessage(e), 'error');
    }
  };

  return (
    <div className="content-page eco-page">
      <div className="page-heading">
        <div>
          <h1>生态管理</h1>
          <p>统一维护飞书机器人、多维表格、AGW 企业接口、知识库 MCP 与应用 AI 助手预设；配好后可在任意应用一键热开启。</p>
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
        ) : (
          <button type="button" className="primary-button" onClick={() => setAssistantModal({ existing: null })}>
            <Icon name="plus" />
            新建助手预设
          </button>
        )}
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
            <b>飞书与多维表格</b>
            <small>对话直查表格/发卡 · 应用双向同步</small>
          </span>
          <span className="eco-stat-num">{connQ.data?.length ?? 0}</span>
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
            <small>应用右下角悬浮副驾驶 · 图表与研报</small>
          </span>
          <span className="eco-stat-num">{presetsQ.data?.length ?? 1}</span>
        </button>
      </div>

      {/* 只保留搜索；分类由顶部卡片切换，不再单独放小标题/计数 */}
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
                    : tab === 'mcp'
                      ? '搜索 MCP 名称或工具…'
                      : '搜索 AI 助手预设名称或口径…'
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

      {/* Tab 1: 飞书机器人与多维表格 */}
      {tab === 'feishu' ? (
        connectors.length === 0 && !connQ.isLoading ? (
          <div className="eco-empty-card">
            <Icon name="globe" />
            <h3>{query ? '没有匹配的飞书连接器' : '还没有飞书连接器'}</h3>
            <p>添加你的飞书群机器人 Webhook 或粘贴飞书多维表格链接，密钥加密托管在当前工作空间，随时可测试连通并在对话中勾选使用。</p>
            <button type="button" className="primary-button" onClick={() => setFeishuModal({ existing: null })}>
              <Icon name="plus" /> 添加飞书连接器
            </button>
          </div>
        ) : (
          <div className="eco-grid">
            {connectors.map((c) => {
              const id = String(c.id ?? '');
              const name = String(c.name ?? id);
              const isBitable = String(c.kind ?? '') === 'feishu_bitable';
              const cfg = (c.config && typeof c.config === 'object' ? c.config : {}) as Record<string, unknown>;
              const keyword = String(cfg.keyword ?? '').trim();
              const owned = Boolean(c.owned);
              const tr = testResults[id];
              return (
                <article key={id} className="eco-card">
                  <div className="eco-card-head">
                    <span className={`eco-card-icon ${isBitable ? '' : 'is-green'}`}>
                      <Icon name={isBitable ? 'database' : 'globe'} />
                    </span>
                    <div className="eco-card-title">
                      <h3>{name}</h3>
                      <div className="eco-badges">
                        <span className="eco-pill">{isBitable ? '飞书多维表格' : '飞书群机器人'}</span>
                        <span className="eco-pill is-live">{isBitable ? '飞书直连' : '已绑定目标群 · 免配群 ID'}</span>
                        {!isBitable && keyword ? <span className="eco-pill">关键词：{keyword}</span> : null}
                        <span className={`eco-pill ${owned ? 'is-owned' : ''}`}>
                          {owned ? '我添加的' : '平台托管'}
                        </span>
                        <span className="eco-pill">限流 {String(c.rateLimitPerMin ?? 60)}/min</span>
                      </div>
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
                              prefillPrompt: `先实时调用飞书多维表格「${name}」获取真实字段与样本数据，再基于真实结构帮我把返回内容做成交互式数据看板应用`,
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
                      <button type="button" className="subtle-button" disabled={testingId === id} onClick={() => void handleTestConnector(id)}>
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
        )
      ) : null}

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

      {/* Tab 4: 应用 AI 助手预设 */}
      {tab === 'assistant' ? (
        assistantPresets.length === 0 && !presetsQ.isLoading ? (
          <div className="eco-empty-card">
            <Icon name="spark" />
            <h3>没有匹配的 AI 助手预设</h3>
            <p>内置标准版开箱即用，你也可以按业务线定制专属分析人设、指标口径、推荐问题与知识库组合，随时在任意应用里热开启。</p>
            <button type="button" className="primary-button" onClick={() => setAssistantModal({ existing: null })}>
              <Icon name="plus" /> 新建助手预设
            </button>
          </div>
        ) : (
          <div className="eco-grid">
            {assistantPresets.map((p) => (
              <article key={p.id} className="eco-card">
                <div className="eco-card-head">
                  <span className="eco-card-icon" style={{ background: 'linear-gradient(135deg,#165dff,#3b82f6)', color: '#fff' }}>
                    <Icon name="spark" />
                  </span>
                  <div className="eco-card-title">
                    <h3>{p.name}</h3>
                    <div className="eco-badges">
                      <span className={`eco-pill ${p.builtin ? 'is-live' : 'is-owned'}`}>
                        {p.builtin ? '内置标准 · 零配置可用' : '自定义预设'}
                      </span>
                      {p.capabilities?.dataSources || p.capabilities?.cloudDb ? (
                        <span className="eco-pill">多源精确聚合</span>
                      ) : null}
                      {p.capabilities?.reportExport ? (
                        <span className="eco-pill">Word / PDF 研报</span>
                      ) : null}
                      {p.mcpServerKeys?.length ? (
                        <span className="eco-pill">MCP · {p.mcpServerKeys.length} 个</span>
                      ) : null}
                      {p.feishuConnectorId ? (
                        <span className="eco-pill is-live">已绑飞书群推送</span>
                      ) : null}
                    </div>
                  </div>
                </div>
                <p className="eco-card-desc">
                  {p.description || p.welcomeMessage || '零侵入嵌入任意应用右下角，按访客本人权限只读查数、绘制交互图表并导出结构化报告。'}
                </p>
                {p.quickPrompts?.length ? (
                  <div className="eco-tool-pills">
                    {p.quickPrompts.slice(0, 3).map((qp, idx) => (
                      <span key={idx} className="eco-tool-pill" title={qp}>
                        {qp.length > 22 ? `${qp.slice(0, 22)}…` : qp}
                      </span>
                    ))}
                  </div>
                ) : null}
                <div className="eco-card-use-bar">
                  <button
                    type="button"
                    className="eco-use-btn is-primary"
                    onClick={() =>
                      goUse({
                        prefillAssistant: { presetId: p.id, name: p.builtin ? 'Pallas 应用助手' : p.name },
                      })
                    }
                  >
                    <Icon name="spark" /> 带助手去创造应用
                  </button>
                </div>
                <div className="eco-card-foot">
                  <span className="eco-card-id" title={p.id}>{p.builtin ? 'builtin-default' : p.id}</span>
                  <div className="eco-card-actions">
                    {!p.builtin ? (
                      <>
                        <button type="button" className="subtle-button" onClick={() => setAssistantModal({ existing: p })}>
                          编辑
                        </button>
                        <button type="button" className="subtle-button" style={{ color: '#dc2626' }} onClick={() => void handleDeletePreset(p)}>
                          删除
                        </button>
                      </>
                    ) : (
                      <button type="button" className="subtle-button" onClick={() => setAssistantModal({ existing: null })}>
                        基于此新建预设
                      </button>
                    )}
                  </div>
                </div>
              </article>
            ))}
          </div>
        )
      ) : null}

      {/* 新建 / 编辑 AI 助手预设弹窗 */}
      {assistantModal ? (
        <AssistantPresetModal
          existing={assistantModal.existing}
          mcpServers={mcpQ.data ?? []}
          feishuBots={(connQ.data ?? []).filter((c) => String(c.kind ?? 'feishu_bot') === 'feishu_bot')}
          onClose={() => setAssistantModal(null)}
          onSaved={async () => {
            setAssistantModal(null);
            await qc.invalidateQueries({ queryKey: ['workspace-assistant-presets'] });
          }}
        />
      ) : null}

      {/* 添加 / 编辑飞书连接器弹窗 */}
      {feishuModal ? (
        <FeishuConnectorModal
          existing={feishuModal.existing}
          onClose={() => setFeishuModal(null)}
          onSaved={async () => {
            setFeishuModal(null);
            await qc.invalidateQueries({ queryKey: ['workspace-connectors'] });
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
  onClose,
  onSaved,
}: {
  existing: Record<string, unknown> | null;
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
  const [kind, setKind] = useState<'feishu_bot' | 'feishu_bitable'>(
    String(existing?.kind ?? 'feishu_bot') === 'feishu_bitable' ? 'feishu_bitable' : 'feishu_bot',
  );
  const [name, setName] = useState(String(existing?.name ?? ''));
  const [webhookUrl, setWebhookUrl] = useState('');
  const [webhookSecret, setWebhookSecret] = useState('');
  const [keyword, setKeyword] = useState(String(existingCfg.keyword ?? ''));
  const [bitableUrl, setBitableUrl] = useState(existingBitableHint);
  const [appId, setAppId] = useState(String(existingCfg.appId ?? ''));
  const [appSecret, setAppSecret] = useState('');
  const [saving, setSaving] = useState(false);

  const handleSave = async () => {
    if (!name.trim()) return toast('请填写连接器名称', 'error');
    if (kind === 'feishu_bot' && !webhookUrl.trim() && !(isEdit && existing?.hasSecrets)) {
      return toast('请填写飞书群机器人 Webhook 地址', 'error');
    }
    if (kind === 'feishu_bitable') {
      if (!bitableUrl.trim()) return toast('请粘贴飞书多维表格链接', 'error');
      if (!appId.trim() && !existingCfg.appId) return toast('请填写飞书自建应用 App ID', 'error');
      if (!appSecret.trim() && !(isEdit && existing?.hasSecrets)) return toast('请填写飞书应用 App Secret', 'error');
    }
    setSaving(true);
    try {
      const payload: Record<string, unknown> = {
        name: name.trim(),
        kind,
        mode: 'live',
        enabled: true,
        ...(kind === 'feishu_bitable'
          ? {
              ...(bitableUrl.trim() ? { bitableUrl: bitableUrl.trim() } : {}),
              config: { ...(appId.trim() ? { appId: appId.trim() } : {}) },
            }
          : {
              config: { ...(keyword.trim() ? { keyword: keyword.trim() } : {}) },
            }),
        secrets:
          kind === 'feishu_bot'
            ? {
                ...(webhookUrl.trim() ? { webhookUrl: webhookUrl.trim() } : {}),
                ...(webhookSecret.trim() ? { webhookSecret: webhookSecret.trim() } : {}),
              }
            : {
                ...(appId.trim() ? { appId: appId.trim() } : {}),
                ...(appSecret.trim() ? { appSecret: appSecret.trim() } : {}),
              },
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
      overline="飞书生态连接器"
      title={isEdit ? '编辑飞书连接器' : '添加飞书连接器'}
      className="eco-modal"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="subtle-button" onClick={onClose}>取消</button>
          <button type="button" className="primary-button" disabled={saving || !name.trim()} onClick={() => void handleSave()}>
            {saving ? '保存中…' : isEdit ? '保存修改' : '保存连接器'}
          </button>
        </>
      }
    >
      <div className="eco-form">
        <div className="eco-seg" role="tablist" aria-label="飞书连接器类型">
          <button type="button" role="tab" aria-selected={kind === 'feishu_bot'} className={kind === 'feishu_bot' ? 'active' : ''} onClick={() => setKind('feishu_bot')}>
            飞书群机器人 · 发卡片 / 告警
          </button>
          <button type="button" role="tab" aria-selected={kind === 'feishu_bitable'} className={kind === 'feishu_bitable' ? 'active' : ''} onClick={() => setKind('feishu_bitable')}>
            飞书多维表格 · 同步读写
          </button>
        </div>

        <div className="eco-field">
          <div className="eco-label-row">
            <label>连接器名称</label>
          </div>
          <input
            type="text"
            placeholder={kind === 'feishu_bot' ? '例如：研发产线告警群机器人' : '例如：设备点检台账多维表格'}
            value={name}
            onChange={(e) => setName(e.target.value)}
          />
        </div>

        {kind === 'feishu_bot' ? (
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
        ) : (
          <div className="eco-fieldset">
            <span className="eco-fieldset-title">多维表格地址与自建应用凭证</span>
            <div className="eco-field">
              <div className="eco-label-row">
                <label>飞书多维表格链接</label>
                <span className="eco-label-badge">自动解析参数</span>
              </div>
              <input
                type="text"
                className="is-mono"
                placeholder="https://xxx.feishu.cn/base/...?table=..."
                value={bitableUrl}
                onChange={(e) => setBitableUrl(e.target.value)}
              />
              <small>直接粘贴浏览器地址栏链接，系统会自动解析 appToken 与 tableId。</small>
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
                  value={appId}
                  onChange={(e) => setAppId(e.target.value)}
                />
              </div>
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>飞书 App Secret</label>
                  <span className="eco-label-badge">加密托管</span>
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
          </div>
        )}
      </div>
    </Modal>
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

const DEFAULT_PRESET_CAPS: AssistantCapabilities = {
  pageContext: true,
  cloudDb: true,
  dataSources: true,
  bitable: true,
  mcp: true,
  reportExport: true,
  feishuPush: true,
};

const PRESET_CAP_ITEMS: Array<{ key: keyof AssistantCapabilities; label: string }> = [
  { key: 'pageContext', label: '页面上下文感知' },
  { key: 'cloudDb', label: '云数据库查数' },
  { key: 'dataSources', label: 'AGW 数据源聚合' },
  { key: 'bitable', label: '飞书多维表格' },
  { key: 'mcp', label: '知识库 / MCP' },
  { key: 'reportExport', label: 'Word / PDF / CSV 导出' },
  { key: 'feishuPush', label: '推送飞书群卡片' },
];

function AssistantPresetModal({
  existing,
  mcpServers,
  feishuBots,
  onClose,
  onSaved,
}: {
  existing: AssistantPreset | null;
  mcpServers: Record<string, unknown>[];
  feishuBots: Record<string, unknown>[];
  onClose: () => void;
  onSaved: () => Promise<void>;
}) {
  const [name, setName] = useState(existing?.name ?? '');
  const [description, setDescription] = useState(existing?.description ?? '');
  const [welcomeMessage, setWelcomeMessage] = useState(
    existing?.welcomeMessage ??
      '你好！我是这个应用的 AI 分析助手，可以帮你查询应用数据、做聚合对比分析、解答页面口径，或一键生成结构化分析报告。',
  );
  const [quickText, setQuickText] = useState(
    (existing?.quickPrompts ?? ['帮我汇总今年的核心指标与总效益', '对比各部门表现并绘制柱状图', '帮我生成一份结构化分析报告']).join('\n'),
  );
  const [systemPersona, setSystemPersona] = useState(existing?.systemPersona ?? '');
  const [knowledgeText, setKnowledgeText] = useState(existing?.knowledgeText ?? '');
  const [mcpKeys, setMcpKeys] = useState<string[]>(existing?.mcpServerKeys ?? []);
  const [feishuId, setFeishuId] = useState(existing?.feishuConnectorId ?? '');
  const [caps, setCaps] = useState<AssistantCapabilities>(existing?.capabilities ?? DEFAULT_PRESET_CAPS);
  const [saving, setSaving] = useState(false);

  const toggleMcp = (key: string) =>
    setMcpKeys((prev) => (prev.includes(key) ? prev.filter((x) => x !== key) : [...prev, key]));

  const handleSave = async () => {
    if (!name.trim()) {
      toast('请填写助手预设名称', 'error');
      return;
    }
    setSaving(true);
    try {
      const quickPrompts = quickText
        .split('\n')
        .map((s) => s.trim())
        .filter(Boolean)
        .slice(0, 6);
      const body = {
        name: name.trim(),
        description: description.trim(),
        welcomeMessage: welcomeMessage.trim(),
        systemPersona: systemPersona.trim(),
        knowledgeText: knowledgeText.trim(),
        quickPrompts,
        mcpServerKeys: mcpKeys,
        feishuConnectorId: feishuId || null,
        capabilities: caps,
      };
      if (existing) {
        await api.assistantPresetUpdate(existing.id, body);
        toast(`已更新助手预设「${name.trim()}」`);
      } else {
        await api.assistantPresetCreate(body);
        toast(`已创建助手预设「${name.trim()}」`);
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
      overline="生态能力 · 应用 AI 助手预设"
      title={existing ? `编辑预设 · ${existing.name}` : '新建 AI 助手预设'}
      wide
      className="eco-modal"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="subtle-button" onClick={onClose}>取消</button>
          <button type="button" className="primary-button" disabled={saving || !name.trim()} onClick={() => void handleSave()}>
            {saving ? '保存中…' : existing ? '保存修改' : '创建预设'}
          </button>
        </>
      }
    >
      <div className="eco-form" style={{ maxHeight: '66vh', overflowY: 'auto', paddingRight: 4 }}>
        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 12 }}>
          <div className="eco-field">
            <div className="eco-label-row"><label>预设名称</label></div>
            <input type="text" maxLength={40} value={name} onChange={(e) => setName(e.target.value)} placeholder="例如：经营效益分析助手" />
          </div>
          <div className="eco-field">
            <div className="eco-label-row"><label>默认报告推送飞书群（可选）</label></div>
            <select value={feishuId} onChange={(e) => setFeishuId(e.target.value)}>
              <option value="">不指定</option>
              {feishuBots.map((c) => (
                <option key={String(c.id)} value={String(c.id)}>{String(c.name || c.id)}</option>
              ))}
            </select>
          </div>
        </div>

        <div className="eco-field">
          <div className="eco-label-row"><label>简要描述</label></div>
          <input type="text" maxLength={200} value={description} onChange={(e) => setDescription(e.target.value)} placeholder="适用于经营看板、产线效益统计类应用，自动聚合数据源并输出管理层简报" />
        </div>

        <div className="eco-field">
          <div className="eco-label-row"><label>开场欢迎语</label></div>
          <textarea rows={2} maxLength={400} value={welcomeMessage} onChange={(e) => setWelcomeMessage(e.target.value)} />
        </div>

        <div className="eco-field">
          <div className="eco-label-row"><label>快捷推荐问题（每行一条，最多 6 条）</label></div>
          <textarea rows={3} value={quickText} onChange={(e) => setQuickText(e.target.value)} />
        </div>

        <div className="eco-field">
          <div className="eco-label-row"><label>角色人设与回答风格（可选）</label></div>
          <textarea rows={2} maxLength={2000} value={systemPersona} onChange={(e) => setSystemPersona(e.target.value)} placeholder="例如：资深经营分析顾问，先给总览 KPI 结论，再用图表展示各厂区对比与异常波动。" />
        </div>

        <div className="eco-field">
          <div className="eco-label-row"><label>固定业务口径 / 指标说明（可选）</label></div>
          <textarea rows={3} maxLength={8000} value={knowledgeText} onChange={(e) => setKnowledgeText(e.target.value)} placeholder="例如：总效益 = 降本金额 + 提效折算收益；单位统一为万元。" />
        </div>

        {mcpServers.length > 0 ? (
          <div className="eco-field">
            <div className="eco-label-row"><label>默认授权检索的企业知识库 / MCP</label></div>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
              {mcpServers.map((s) => {
                const key = String(s.serverKey ?? s.id ?? '');
                const on = mcpKeys.includes(key);
                return (
                  <label
                    key={key}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 6,
                      padding: '5px 10px',
                      borderRadius: 999,
                      border: `1px solid ${on ? '#165dff' : '#e2e8f0'}`,
                      background: on ? '#eff4ff' : '#fff',
                      color: on ? '#165dff' : '#334155',
                      fontSize: 12,
                      cursor: 'pointer',
                    }}
                  >
                    <input type="checkbox" checked={on} onChange={() => toggleMcp(key)} style={{ accentColor: '#165dff' }} />
                    {String(s.name ?? key)}
                  </label>
                );
              })}
            </div>
          </div>
        ) : null}

        <div className="eco-field">
          <div className="eco-label-row"><label>默认开放能力（全部只读安全）</label></div>
          <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8 }}>
            {PRESET_CAP_ITEMS.map((item) => (
              <label
                key={item.key}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: 6,
                  padding: '5px 10px',
                  borderRadius: 10,
                  border: '1px solid #eef0f4',
                  background: '#fafbfc',
                  fontSize: 12,
                  color: '#1e293b',
                  cursor: 'pointer',
                }}
              >
                <input
                  type="checkbox"
                  checked={caps[item.key]}
                  onChange={(e) => setCaps((prev) => ({ ...prev, [item.key]: e.target.checked }))}
                  style={{ accentColor: '#165dff' }}
                />
                {item.label}
              </label>
            ))}
          </div>
        </div>
      </div>
    </Modal>
  );
}
