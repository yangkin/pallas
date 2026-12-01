import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import type { AppAssistantConfig, AssistantCapabilities } from '../api/types';
import { Modal } from '../components/Modal';
import { Select, type SelectOption } from '../components/Select';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';

const DEFAULT_CAPS: AssistantCapabilities = {
  pageContext: true,
  cloudDb: true,
  dataSources: true,
  bitable: true,
  mcp: true,
  reportExport: true,
  feishuPush: true,
};

const CAP_LABELS: Array<{ key: keyof AssistantCapabilities; label: string; desc: string }> = [
  { key: 'pageContext', label: '当前页面感知', desc: '自动读取当前视图标题、筛选态与表格汇总' },
  { key: 'cloudDb', label: '云数据库查数', desc: '按访客本人权限只读查询与精确聚合云表' },
  { key: 'dataSources', label: '已绑定数据源', desc: '只读调用本应用绑定的 AGW 企业接口并聚合' },
  { key: 'bitable', label: '飞书多维表格', desc: '查询工作空间授权的多维表格记录与字段' },
  { key: 'mcp', label: '知识库 / MCP', desc: '检索下方勾选的企业知识库与只读 MCP 工具' },
  { key: 'reportExport', label: '研报导出', desc: '支持一键导出 Word (.docx) / 打印 PDF / CSV / PNG' },
  { key: 'feishuPush', label: '推飞书群卡片', desc: '访客主动点击时可将报告摘要推送到指定飞书群' },
];

export function AppAssistantModal({
  appId,
  appName,
  initial,
  onClose,
  onSaved,
}: {
  appId: string;
  appName: string;
  initial: AppAssistantConfig | undefined;
  onClose: () => void;
  onSaved: (next: AppAssistantConfig) => void;
}) {
  const qc = useQueryClient();
  const presetsQ = useQuery({ queryKey: ['workspace-assistant-presets'], queryFn: api.assistantPresets, staleTime: 20_000 });
  const mcpQ = useQuery({ queryKey: ['workspace-mcp-servers'], queryFn: api.mcpServersList, staleTime: 30_000 });
  const connQ = useQuery({ queryKey: ['workspace-connectors'], queryFn: api.connectorsList, staleTime: 15_000 });
  const appCfgQ = useQuery({
    queryKey: ['app-assistant', appId],
    queryFn: () => api.appAssistant(appId),
    enabled: !initial,
    staleTime: 10_000,
  });

  const resolved = initial ?? appCfgQ.data;
  const [section, setSection] = useState<'basic' | 'advanced'>('basic');
  const [enabled, setEnabled] = useState(resolved?.enabled ?? false);
  const [presetId, setPresetId] = useState<string>(resolved?.presetId || 'builtin-default');
  const [name, setName] = useState(resolved?.name || 'Pallas 应用助手');
  const [welcomeMessage, setWelcomeMessage] = useState(resolved?.welcomeMessage || '');
  const [quickText, setQuickText] = useState((resolved?.quickPrompts ?? []).join('\n'));
  const [systemPersona, setSystemPersona] = useState(resolved?.systemPersona || '');
  const [knowledgeText, setKnowledgeText] = useState(resolved?.knowledgeText || '');
  const [mcpKeys, setMcpKeys] = useState<string[]>(resolved?.mcpServerKeys ?? []);
  const [feishuId, setFeishuId] = useState(resolved?.feishuConnectorId || '');
  const [caps, setCaps] = useState<AssistantCapabilities>(resolved?.capabilities ?? DEFAULT_CAPS);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!resolved) return;
    setEnabled(resolved.enabled);
    setPresetId(resolved.presetId || 'builtin-default');
    setName(resolved.name || 'Pallas 应用助手');
    setWelcomeMessage(resolved.welcomeMessage || '');
    setQuickText((resolved.quickPrompts ?? []).join('\n'));
    setSystemPersona(resolved.systemPersona || '');
    setKnowledgeText(resolved.knowledgeText || '');
    setMcpKeys(resolved.mcpServerKeys ?? []);
    setFeishuId(resolved.feishuConnectorId || '');
    setCaps(resolved.capabilities ?? DEFAULT_CAPS);
  }, [resolved]);

  const feishuBots = (connQ.data ?? []).filter((c) => String(c.kind ?? 'feishu_bot') === 'feishu_bot');
  const mcpServers = mcpQ.data ?? [];
  const customPresets = (presetsQ.data ?? []).filter((p) => !p.builtin);

  const feishuOptions: SelectOption<string>[] = [
    { value: '', label: '不指定飞书群', hint: '暂不开放推飞书卡' },
    ...feishuBots.map((c) => ({
      value: String(c.id),
      label: String(c.name || c.id),
      hint: '飞书群机器人',
    })),
  ];

  const presetOptions: SelectOption<string>[] = (presetsQ.data ?? []).map((p) => ({
    value: p.id,
    label: p.name,
    hint: p.builtin ? '内置默认' : '自定义模板',
  }));

  const applyPreset = (pid: string) => {
    setPresetId(pid);
    const p = (presetsQ.data ?? []).find((x) => x.id === pid);
    if (!p) return;
    setName(p.builtin ? 'Pallas 应用助手' : p.name);
    setWelcomeMessage(p.welcomeMessage || '');
    setQuickText((p.quickPrompts ?? []).join('\n'));
    setSystemPersona(p.systemPersona || '');
    setKnowledgeText(p.knowledgeText || '');
    setMcpKeys(p.mcpServerKeys ?? []);
    setFeishuId(p.feishuConnectorId || '');
    setCaps(p.capabilities ?? DEFAULT_CAPS);
    toast(`已套用模板「${p.name}」`);
  };

  const toggleMcp = (key: string) => {
    setMcpKeys((prev) => (prev.includes(key) ? prev.filter((x) => x !== key) : [...prev, key]));
  };

  const handleSave = async () => {
    setSaving(true);
    try {
      const quickPrompts = quickText
        .split('\n')
        .map((s) => s.trim())
        .filter(Boolean)
        .slice(0, 6);
      const saved = await api.saveAppAssistant(appId, {
        enabled,
        presetId: presetId || 'builtin-default',
        name: name.trim() || 'Pallas 应用助手',
        welcomeMessage: welcomeMessage.trim(),
        quickPrompts,
        systemPersona: systemPersona.trim(),
        knowledgeText: knowledgeText.trim(),
        mcpServerKeys: mcpKeys,
        feishuConnectorId: feishuId || null,
        capabilities: caps,
      });
      qc.setQueryData(['app-assistant', appId], saved);
      void qc.invalidateQueries({ queryKey: ['workspace-assistant-apps'] });
      onSaved(saved);
      toast(saved.enabled ? '应用 AI 助手已保存，预览与发布站点即时生效' : '已关闭应用 AI 助手');
      onClose();
    } catch (e) {
      toast(errorMessage(e), 'error');
    } finally {
      setSaving(false);
    }
  };

  return (
    <Modal
      overline={`应用内悬浮 AI 助手 · ${appName}`}
      title="自定义应用 AI 助手"
      className="eco-modal ast-modal"
      onClose={onClose}
      footer={
        <>
          <button type="button" className="subtle-button" onClick={onClose}>
            取消
          </button>
          <button type="button" className="primary-button" disabled={saving} onClick={() => void handleSave()}>
            {saving ? '保存中…' : '保存并立即生效'}
          </button>
        </>
      }
    >
      <div className="eco-form">
        <div className={`ast-switch-banner${enabled ? ' is-on' : ''}`}>
          <div>
            <b>启用应用内悬浮 AI 助手</b>
            <small>零侵入注入预览与发布站点（无需改动源码），自动适配本应用云表与已绑定数据源。</small>
          </div>
          <button
            type="button"
            role="switch"
            aria-checked={enabled}
            aria-label="启用应用内悬浮 AI 助手"
            className={`eco-switch${enabled ? ' on' : ''}`}
            onClick={() => setEnabled((v) => !v)}
          />
        </div>

        <div className="eco-seg" role="tablist" aria-label="助手配置分组">
          <button
            type="button"
            role="tab"
            aria-selected={section === 'basic'}
            className={section === 'basic' ? 'active' : ''}
            onClick={() => setSection('basic')}
          >
            基础外观与引导
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={section === 'advanced'}
            className={section === 'advanced' ? 'active' : ''}
            onClick={() => setSection('advanced')}
          >
            业务口径、知识库与权限
          </button>
        </div>

        {section === 'basic' ? (
          <div className="eco-fieldset">
            {customPresets.length > 0 ? (
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>快速套用行业口径模板</label>
                  <span className="eco-label-badge is-muted">可选</span>
                </div>
                <Select
                  className="field"
                  ariaLabel="快速套用行业口径模板"
                  value={presetId}
                  options={presetOptions}
                  onChange={applyPreset}
                />
              </div>
            ) : null}

            <div className="ast-modal-grid">
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>助手显示名称</label>
                </div>
                <input
                  type="text"
                  value={name}
                  maxLength={40}
                  onChange={(e) => setName(e.target.value)}
                  placeholder="Pallas 应用助手"
                />
              </div>
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>报告推送飞书群</label>
                  <span className="eco-label-badge is-muted">可选</span>
                </div>
                <Select
                  className="field"
                  ariaLabel="报告推送飞书群"
                  value={feishuId}
                  options={feishuOptions}
                  onChange={setFeishuId}
                  placeholder="不指定飞书群"
                />
              </div>
            </div>

            <div className="eco-field">
              <div className="eco-label-row">
                <label>开场欢迎语</label>
              </div>
              <textarea
                rows={2}
                maxLength={400}
                value={welcomeMessage}
                onChange={(e) => setWelcomeMessage(e.target.value)}
                placeholder="你好！我是这个应用的 AI 分析助手，可以帮你查询应用数据、做聚合对比分析或一键生成报告。"
              />
            </div>

            <div className="eco-field">
              <div className="eco-label-row">
                <label>快捷推荐问题</label>
                <span className="eco-label-badge is-muted">每行一条，最多 6 条</span>
              </div>
              <textarea
                rows={3}
                value={quickText}
                onChange={(e) => setQuickText(e.target.value)}
                placeholder={'帮我汇总当前应用的核心数据指标\n对比各分类表现并绘制柱状图\n帮我生成一份结构化分析报告'}
              />
            </div>
          </div>
        ) : (
          <div className="eco-fieldset">
            <div className="eco-field">
              <div className="eco-label-row">
                <label>角色人设与分析偏好</label>
                <span className="eco-label-badge is-muted">可选</span>
              </div>
              <textarea
                rows={2}
                maxLength={2000}
                value={systemPersona}
                onChange={(e) => setSystemPersona(e.target.value)}
                placeholder="例如：你是资深经营分析专家，回答优先给出核心结论与环比变化，金额统一保留两位小数。"
              />
            </div>

            <div className="eco-field">
              <div className="eco-label-row">
                <label>专属业务口径 / 指标公式说明</label>
                <span className="eco-label-badge is-muted">AI 严格遵循</span>
              </div>
              <textarea
                rows={3}
                maxLength={8000}
                value={knowledgeText}
                onChange={(e) => setKnowledgeText(e.target.value)}
                placeholder="例如：总效益 = 降本收益 + 良率提升折算收益；目标达成率 ≥ 95% 为达标，< 90% 标记为预警。"
              />
            </div>

            {mcpServers.length > 0 ? (
              <div className="eco-field">
                <div className="eco-label-row">
                  <label>授权检索的企业知识库 / MCP</label>
                  <span className="eco-label-badge is-muted">多选</span>
                </div>
                <div className="ast-mcp-pills">
                  {mcpServers.map((s) => {
                    const key = String(s.serverKey ?? s.id ?? '');
                    const checked = mcpKeys.includes(key);
                    return (
                      <button
                        key={key}
                        type="button"
                        className={`ast-mcp-pill${checked ? ' is-on' : ''}`}
                        onClick={() => toggleMcp(key)}
                      >
                        <Icon name={checked ? 'check' : 'spark'} />
                        {String(s.name ?? key)}
                      </button>
                    );
                  })}
                </div>
              </div>
            ) : null}

            <div className="eco-field">
              <div className="eco-label-row">
                <label>只读能力权限控制</label>
                <span className="eco-label-badge">访客本人权限隔离</span>
              </div>
              <div className="ast-cap-grid">
                {CAP_LABELS.map((item) => {
                  const on = caps[item.key];
                  return (
                    <button
                      key={item.key}
                      type="button"
                      className={`ast-cap-card${on ? ' is-on' : ''}`}
                      onClick={() => setCaps((prev) => ({ ...prev, [item.key]: !prev[item.key] }))}
                    >
                      <span>
                        <b>{item.label}</b>
                        <small>{item.desc}</small>
                      </span>
                      <span
                        role="switch"
                        aria-checked={on}
                        className={`eco-switch is-sm${on ? ' on' : ''}`}
                      />
                    </button>
                  );
                })}
              </div>
            </div>
          </div>
        )}
      </div>
    </Modal>
  );
}
