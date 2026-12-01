import { useEffect, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import type { AppAssistantConfig, AssistantCapabilities } from '../api/types';
import { Modal } from '../components/Modal';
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

  const [enabled, setEnabled] = useState(initial?.enabled ?? false);
  const [presetId, setPresetId] = useState<string>(initial?.presetId || 'builtin-default');
  const [name, setName] = useState(initial?.name || 'Pallas 应用助手');
  const [welcomeMessage, setWelcomeMessage] = useState(initial?.welcomeMessage || '');
  const [quickText, setQuickText] = useState((initial?.quickPrompts ?? []).join('\n'));
  const [systemPersona, setSystemPersona] = useState(initial?.systemPersona || '');
  const [knowledgeText, setKnowledgeText] = useState(initial?.knowledgeText || '');
  const [mcpKeys, setMcpKeys] = useState<string[]>(initial?.mcpServerKeys ?? []);
  const [feishuId, setFeishuId] = useState(initial?.feishuConnectorId || '');
  const [caps, setCaps] = useState<AssistantCapabilities>(initial?.capabilities ?? DEFAULT_CAPS);
  const [saving, setSaving] = useState(false);

  useEffect(() => {
    if (!initial) return;
    setEnabled(initial.enabled);
    setPresetId(initial.presetId || 'builtin-default');
    setName(initial.name || 'Pallas 应用助手');
    setWelcomeMessage(initial.welcomeMessage || '');
    setQuickText((initial.quickPrompts ?? []).join('\n'));
    setSystemPersona(initial.systemPersona || '');
    setKnowledgeText(initial.knowledgeText || '');
    setMcpKeys(initial.mcpServerKeys ?? []);
    setFeishuId(initial.feishuConnectorId || '');
    setCaps(initial.capabilities ?? DEFAULT_CAPS);
  }, [initial]);

  const feishuBots = (connQ.data ?? []).filter((c) => String(c.kind ?? 'feishu_bot') === 'feishu_bot');
  const mcpServers = mcpQ.data ?? [];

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
    toast(`已套用预设「${p.name}」`);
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
      title="配置应用 AI 助手"
      wide
      className="eco-modal"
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
      <div className="eco-form" style={{ maxHeight: '66vh', overflowY: 'auto', paddingRight: 4 }}>
        <div
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            padding: '12px 14px',
            borderRadius: 12,
            border: `1px solid ${enabled ? '#bcd3ff' : '#e5eaf2'}`,
            background: enabled ? '#eff4ff' : '#f8fafc',
          }}
        >
          <div>
            <div style={{ fontWeight: 700, fontSize: 14, color: '#0f172a' }}>启用应用内悬浮 AI 助手</div>
            <div style={{ fontSize: 12, color: '#64748b', marginTop: 2 }}>
              零侵入注入预览与发布站点（不改动应用源码），按访客本人身份只读查数、画交互图并生成 Word/PDF 报告。
            </div>
          </div>
          <label style={{ display: 'inline-flex', alignItems: 'center', gap: 8, cursor: 'pointer', flex: 'none', fontWeight: 600, fontSize: 13, color: enabled ? '#165dff' : '#64748b' }}>
            <input type="checkbox" checked={enabled} onChange={(e) => setEnabled(e.target.checked)} style={{ width: 18, height: 18, accentColor: '#165dff' }} />
            {enabled ? '已开启' : '未开启'}
          </label>
        </div>

        {(presetsQ.data?.length ?? 0) > 0 ? (
          <label className="eco-field">
            <span>套用生态预设（可选，一键填充下方配置）</span>
            <select value={presetId} onChange={(e) => applyPreset(e.target.value)}>
              {(presetsQ.data ?? []).map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}{p.builtin ? '（内置默认）' : ''}
                </option>
              ))}
            </select>
          </label>
        ) : null}

        <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 12 }}>
          <label className="eco-field">
            <span>助手显示名称</span>
            <input value={name} maxLength={40} onChange={(e) => setName(e.target.value)} placeholder="Pallas 应用助手" />
          </label>
          <label className="eco-field">
            <span>报告推送目标飞书群（可选）</span>
            <select value={feishuId} onChange={(e) => setFeishuId(e.target.value)}>
              <option value="">不指定（暂不开放飞书群推送）</option>
              {feishuBots.map((c) => (
                <option key={String(c.id)} value={String(c.id)}>
                  {String(c.name || c.id)}
                </option>
              ))}
            </select>
          </label>
        </div>

        <label className="eco-field">
          <span>开场欢迎语</span>
          <textarea rows={2} maxLength={400} value={welcomeMessage} onChange={(e) => setWelcomeMessage(e.target.value)} placeholder="你好！我是这个应用的 AI 分析助手…" />
        </label>

        <label className="eco-field">
          <span>快捷推荐问题（每行一条，最多 6 条）</span>
          <textarea
            rows={3}
            value={quickText}
            onChange={(e) => setQuickText(e.target.value)}
            placeholder={'帮我汇总今年的核心效益指标\n按部门对比效益并画柱状图\n帮我生成一份经营效益分析报告'}
          />
        </label>

        <label className="eco-field">
          <span>角色人设与分析偏好（可选）</span>
          <textarea
            rows={2}
            maxLength={2000}
            value={systemPersona}
            onChange={(e) => setSystemPersona(e.target.value)}
            placeholder="例如：你是华星经营分析专家，回答优先给出核心结论与环比变化，金额统一保留两位小数。"
          />
        </label>

        <label className="eco-field">
          <span>专属业务口径 / 指标说明（可选，AI 会严格遵循）</span>
          <textarea
            rows={3}
            maxLength={8000}
            value={knowledgeText}
            onChange={(e) => setKnowledgeText(e.target.value)}
            placeholder="例如：总效益 = 降本收益 + 良率提升折算收益；目标达成率 ≥ 95% 为达标，< 80% 标记为高风险。"
          />
        </label>

        {mcpServers.length > 0 ? (
          <div className="eco-field">
            <span>授权检索的企业知识库 / MCP（多选）</span>
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 8, marginTop: 4 }}>
              {mcpServers.map((s) => {
                const key = String(s.serverKey ?? s.id ?? '');
                const checked = mcpKeys.includes(key);
                return (
                  <label
                    key={key}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: 6,
                      padding: '5px 10px',
                      borderRadius: 999,
                      border: `1px solid ${checked ? '#165dff' : '#e2e8f0'}`,
                      background: checked ? '#eff4ff' : '#fff',
                      color: checked ? '#165dff' : '#334155',
                      fontSize: 12,
                      cursor: 'pointer',
                    }}
                  >
                    <input type="checkbox" checked={checked} onChange={() => toggleMcp(key)} style={{ accentColor: '#165dff' }} />
                    {String(s.name ?? key)}
                  </label>
                );
              })}
            </div>
          </div>
        ) : null}

        <div className="eco-field">
          <span>能力权限控制（全部严格只读安全）</span>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: 8, marginTop: 4 }}>
            {CAP_LABELS.map((item) => (
              <label
                key={item.key}
                style={{
                  display: 'flex',
                  alignItems: 'flex-start',
                  gap: 8,
                  padding: '8px 10px',
                  borderRadius: 10,
                  border: '1px solid #eef0f4',
                  background: '#fafbfc',
                  cursor: 'pointer',
                }}
              >
                <input
                  type="checkbox"
                  checked={caps[item.key]}
                  onChange={(e) => setCaps((prev) => ({ ...prev, [item.key]: e.target.checked }))}
                  style={{ marginTop: 2, accentColor: '#165dff' }}
                />
                <span style={{ display: 'block' }}>
                  <b style={{ display: 'block', fontSize: 12.5, color: '#0f172a' }}>{item.label}</b>
                  <small style={{ display: 'block', fontSize: 11, color: '#64748b', lineHeight: 1.4 }}>{item.desc}</small>
                </span>
              </label>
            ))}
          </div>
        </div>
      </div>
    </Modal>
  );
}
