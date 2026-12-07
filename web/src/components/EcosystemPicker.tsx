import { useEffect, useMemo, useRef, useState, type RefObject } from 'react';
import { createPortal } from 'react-dom';
import { useNavigate } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { api } from '../api/client';
import { Icon } from '../lib/icons';
import { useAnchoredPosition, useOutside } from './ComposerPopovers';
import { useSources } from './DataSourceDialog';
import type { DataSourceInfo } from '../api/types';

export interface EcosystemItem {
  id: string;
  category: 'feishu_bot' | 'feishu_bitable' | 'feishu_oauth' | 'mcp';
  name: string;
  subtitle?: string;
}

export interface EcosystemPrefillState {
  prefillPrompt?: string;
  prefillEcosystem?: EcosystemItem;
  prefillSource?: { id: string; name: string };
  prefillAssistant?: { presetId: string; name: string };
}

/** 将用户勾选的生态能力自动组装成结构化要求附加到 prompt，用户无需手动复制粘贴指令或记 connectorId。 */
export function appendEcosystemContext(prompt: string, items: EcosystemItem[]): string {
  if (!items.length) return prompt;
  const lines = items.map((it) => {
    if (it.category === 'feishu_oauth') {
      return `- 飞书个人授权「${it.name}」（authId: \`${it.id}\`）：已启用当前工作区个人身份授权（feishu_oauth），请直接调用 \`feishu_search\` 按名检索或 \`feishu_read_doc\` 直读用户的飞书多维表格、知识库、云文档与电子表格；要把多维表格做成应用前务必调用 \`feishu_bind_bitable\` 锁定目标单表白名单防越权`;
    }
    if (it.category === 'feishu_bitable') {
      return `- 飞书多维表格「${it.name}」（connectorId: \`${it.id}\`）：对话中可直接调用 \`bitable_list\` 实时查询真实字段与最新记录（需新增记录时调 \`bitable_create\`）；搭建看板或应用时先用 \`inspect_bitable\` 探测真实表头，普通网页直接用 \`window.zhiye.bitable.list('${it.id}')\` 免后端安全读取（云函数用 ctx.bitable，全栈后端用 ZHIYE_CONNECTOR_API/bitable）`;
    }
    if (it.category === 'mcp') {
      return `- 企业知识与工具 MCP「${it.name}」（serverKey: \`${it.id}\`）：对话与开发时均可直接调用 \`mcp_call\` 实时查询或获取真实规范与数据`;
    }
    return `- 飞书机器人「${it.name}」（connectorId: \`${it.id}\`）：已直接绑定目标飞书群（发卡免配群 ID，严禁索要 FEISHU_GROUP_ID / groupId）；对话中按需调用 \`feishu_send_card\` 发卡；普通网页应用直接用 \`window.zhiye.feishu.sendCard({ connectorId: '${it.id}', title, content, templateColor, fields })\` 免后端发卡；云函数用 \`ctx.feishu.sendCard\`；全栈后端用 \`POST \${ZHIYE_CONNECTOR_API}/feishu/send-card\`（运行态自动注入）`;
  });
  return `${prompt.trim()}\n\n【已选企业生态能力（免密直连，对话/开发均可直接调用）】\n${lines.join('\n')}`;
}

const ECO_BLOCK_RE = /\n*【已选企业生态能力[^】]*】\n([\s\S]*)$/;

/** 从用户消息里剥离系统自动附带的【已选企业生态能力】说明块，还原干净正文与结构化生态胶囊（兼容历史消息）。 */
export function parseEcosystemContext(raw: string): { text: string; items: EcosystemItem[] } {
  if (!raw) return { text: '', items: [] };
  const m = ECO_BLOCK_RE.exec(raw);
  if (!m) return { text: raw, items: [] };
  const text = raw.slice(0, m.index).trimEnd();
  const items: EcosystemItem[] = [];
  for (const line of m[1].split('\n')) {
    const trimmed = line.trim();
    if (!trimmed.startsWith('-')) continue;
    const oauthM = /飞书个人授权「([^」]+)」[（(]authId:\s*`?([^`)）]+)`?[）)]/.exec(trimmed);
    if (oauthM) {
      items.push({ id: oauthM[2].trim(), category: 'feishu_oauth', name: oauthM[1].trim() });
      continue;
    }
    const mcpM = /MCP「([^」]+)」[（(]serverKey:\s*`?([^`)）]+)`?[）)]/.exec(trimmed);
    if (mcpM) {
      items.push({ id: mcpM[2].trim(), category: 'mcp', name: mcpM[1].trim() });
      continue;
    }
    const bitableM = /飞书多维表格「([^」]+)」[（(]connectorId:\s*`?([^`)）]+)`?[）)]/.exec(trimmed);
    if (bitableM) {
      items.push({ id: bitableM[2].trim(), category: 'feishu_bitable', name: bitableM[1].trim() });
      continue;
    }
    const botM = /飞书机器人「([^」]+)」[（(]connectorId:\s*`?([^`)）]+)`?[）)]/.exec(trimmed);
    if (botM) {
      items.push({ id: botM[2].trim(), category: 'feishu_bot', name: botM[1].trim() });
    }
  }
  return { text, items };
}

/** 对话气泡内展示的精简只读生态胶囊（替代冗长的系统指令文本） */
export function MessageEcosystemBadges({ items }: { items: EcosystemItem[] }) {
  if (!items.length) return null;
  return (
    <span className="msg-skills msg-eco-chips" aria-label="已选企业生态">
      {items.map((it) => {
        const prefix =
          it.category === 'mcp'
            ? 'MCP'
            : it.category === 'feishu_oauth'
              ? '个人飞书'
              : it.category === 'feishu_bitable'
                ? '多维表格'
                : '飞书机器人';
        return (
          <span
            key={`${it.category}:${it.id}`}
            className={`skill-chip msg-eco-chip is-${it.category}`}
            title={`${prefix} · ${it.name}（${it.id}）`}
          >
            <Icon name={it.category === 'feishu_bitable' ? 'database' : it.category === 'mcp' ? 'spark' : 'globe'} />
            {it.category === 'feishu_oauth' ? it.name : `${prefix} · ${it.name}`}
          </span>
        );
      })}
    </span>
  );
}

/**
 * Kimi 风格输入框单行能力胶囊条（统一收纳 AI 助手 + 数据源 + 飞书/MCP + 技能）：
 * - 永远保持单行 26px 紧凑高度，单条 max-width 省略号截断；
 * - 超出 maxCollapsed 时自动折叠为 `+N` 胶囊，点击弹出悬浮管理清单（逐项删除 / 一键清空），绝不撑高输入框。
 */
export function ComposerCapabilityTray({
  assistant,
  sources = [],
  onRemoveSource,
  onClearSources,
  ecosystems,
  onRemoveEcosystem,
  onClearEcosystems,
  skills = [],
  onRemoveSkill,
  onClearSkills,
  maxCollapsed = 3,
  persistentAppLevel = false,
}: {
  assistant?: { name?: string; onConfigure?: () => void; onRemove: () => void } | null;
  sources?: { id: string; name: string }[];
  onRemoveSource?: (id: string) => void;
  onClearSources?: () => void;
  ecosystems: EcosystemItem[];
  onRemoveEcosystem: (id: string) => void;
  onClearEcosystems?: () => void;
  skills?: { id: string; name: string }[];
  onRemoveSkill?: (id: string) => void;
  onClearSkills?: () => void;
  maxCollapsed?: number;
  /** 工作台模式：AI 助手与已绑定数据源为持久应用级配置，默认受保护不随批量清空误删 */
  persistentAppLevel?: boolean;
}) {
  const [popOpen, setPopOpen] = useState(false);
  const [confirmClear, setConfirmClear] = useState(false);
  const moreBtn = useRef<HTMLButtonElement>(null);
  const popBox = useRef<HTMLDivElement>(null);
  const pos = useAnchoredPosition(moreBtn, popOpen, 326, 340, popBox);
  useOutside(popOpen, [popBox, moreBtn], () => {
    setPopOpen(false);
    setConfirmClear(false);
  });

  type CapEntry = {
    key: string;
    kind: 'assistant' | 'source' | 'feishu' | 'mcp' | 'skill';
    tag: string;
    label: string;
    icon: 'spark' | 'database' | 'globe' | 'book';
    persistent?: boolean;
    onClick?: () => void;
    onRemove?: () => void;
  };

  const entries: CapEntry[] = [];
  if (assistant) {
    const n = assistant.name?.trim() || '应用 AI 助手';
    entries.push({
      key: 'ast',
      kind: 'assistant',
      tag: 'AI 助手',
      label: n === 'Pallas 应用助手' ? '应用 AI 助手' : n,
      icon: 'spark',
      persistent: persistentAppLevel,
      onClick: assistant.onConfigure,
      onRemove: assistant.onRemove,
    });
  }
  for (const s of sources) {
    entries.push({
      key: `src:${s.id}`,
      kind: 'source',
      tag: '数据源',
      label: s.name,
      icon: 'database',
      persistent: persistentAppLevel,
      onRemove: onRemoveSource ? () => onRemoveSource(s.id) : undefined,
    });
  }
  for (const it of ecosystems) {
    entries.push({
      key: `eco:${it.category}:${it.id}`,
      kind: it.category === 'mcp' ? 'mcp' : 'feishu',
      tag:
        it.category === 'mcp'
          ? 'MCP'
          : it.category === 'feishu_oauth'
            ? '个人飞书'
            : it.category === 'feishu_bitable'
              ? '多维表格'
              : '飞书',
      label: it.name,
      icon: it.category === 'feishu_bitable' ? 'database' : it.category === 'mcp' ? 'spark' : 'globe',
      onRemove: () => onRemoveEcosystem(it.id),
    });
  }
  for (const sk of skills) {
    entries.push({
      key: `sk:${sk.id}`,
      kind: 'skill',
      tag: '技能',
      label: sk.name,
      icon: 'book',
      onRemove: onRemoveSkill ? () => onRemoveSkill(sk.id) : undefined,
    });
  }

  useEffect(() => {
    if (entries.length <= maxCollapsed) {
      setPopOpen(false);
      setConfirmClear(false);
    }
  }, [entries.length, maxCollapsed]);

  if (!entries.length) return null;

  const hasOverflow = entries.length > maxCollapsed;
  const visible = hasOverflow ? entries.slice(0, maxCollapsed) : entries;
  const hiddenCount = entries.length - maxCollapsed;
  const ephemeralCount = ecosystems.length + skills.length;
  const persistentCount = persistentAppLevel ? (assistant ? 1 : 0) + sources.length : 0;

  const clearEphemeralOnly = () => {
    if (onClearEcosystems) onClearEcosystems();
    else ecosystems.forEach((e) => onRemoveEcosystem(e.id));
    if (onClearSkills) onClearSkills();
    else skills.forEach((sk) => onRemoveSkill?.(sk.id));
    setConfirmClear(false);
    setPopOpen(false);
  };

  const clearAllIncludingPersistent = () => {
    if (assistant) assistant.onRemove();
    if (onClearSources) onClearSources();
    else sources.forEach((s) => onRemoveSource?.(s.id));
    if (onClearEcosystems) onClearEcosystems();
    else ecosystems.forEach((e) => onRemoveEcosystem(e.id));
    if (onClearSkills) onClearSkills();
    else skills.forEach((sk) => onRemoveSkill?.(sk.id));
    setConfirmClear(false);
    setPopOpen(false);
  };

  return (
    <div className="composer-caps-strip" aria-label="已选能力与数据源">
      {visible.map((e) => (
        <span
          key={e.key}
          className={`cap-pill is-${e.kind}`}
          title={e.onClick ? `${e.tag} · ${e.label}（点击自定义）` : `${e.tag} · ${e.label}`}
          style={e.onClick ? { cursor: 'pointer' } : undefined}
          onClick={e.onClick}
        >
          <Icon name={e.icon} />
          <span className="cap-pill-text">{e.label}</span>
          {e.onRemove ? (
            <button
              type="button"
              className="cap-pill-x"
              aria-label={`移除 ${e.label}`}
              onClick={(ev) => {
                ev.stopPropagation();
                e.onRemove?.();
              }}
            >
              <Icon name="close" />
            </button>
          ) : null}
        </span>
      ))}
      {hasOverflow ? (
        <button
          ref={moreBtn}
          type="button"
          className={`chip-overflow-toggle${popOpen ? ' is-open' : ''}`}
          aria-expanded={popOpen}
          title={`查看全部 ${entries.length} 项已选生态、数据源与技能`}
          onClick={() => setPopOpen((v) => !v)}
        >
          +{hiddenCount}
        </button>
      ) : null}
      {popOpen
        ? createPortal(
            <div ref={popBox} className="cap-overflow-pop" role="dialog" aria-label="已选能力清单" style={pos}>
              <div className="cap-overflow-head">
                <span>已选能力（{entries.length} 项）</span>
                <button
                  type="button"
                  className="eco-pop-clear"
                  onClick={() => setConfirmClear((v) => !v)}
                >
                  {persistentCount > 0 && ephemeralCount > 0 ? '清空本轮' : '清空全部'}
                </button>
              </div>
              {confirmClear ? (
                <div className="cap-clear-confirm" role="alertdialog" aria-label="确认清空能力">
                  <p>
                    {persistentCount > 0 && ephemeralCount > 0
                      ? `将清空本轮临时选中的 ${ephemeralCount} 项生态/技能；应用级「AI 助手」与已绑定数据源将保持开启，如需关闭请逐项移除。`
                      : persistentCount > 0
                        ? '当前均为应用级持久配置（AI 助手 / 已绑定数据源），清空后将直接关闭或解绑，确认操作？'
                        : `确认清空已选的 ${entries.length} 项能力？`}
                  </p>
                  <div className="cap-clear-confirm-actions">
                    <button type="button" className="eco-pop-clear" onClick={() => setConfirmClear(false)}>
                      取消
                    </button>
                    {persistentCount > 0 && ephemeralCount > 0 ? (
                      <button type="button" className="cap-clear-btn primary" onClick={clearEphemeralOnly}>
                        仅清空本轮 ({ephemeralCount})
                      </button>
                    ) : (
                      <button type="button" className="cap-clear-btn danger" onClick={clearAllIncludingPersistent}>
                        {persistentCount > 0 ? '确认清除应用级配置' : '确认清空'}
                      </button>
                    )}
                  </div>
                </div>
              ) : null}
              <div className="cap-overflow-list">
                {entries.map((e) => (
                  <div key={e.key} className="cap-overflow-row">
                    <span className={`cap-overflow-tag is-${e.kind}`}>{e.tag}</span>
                    <span
                      className="cap-overflow-name"
                      title={e.label}
                      style={e.onClick ? { cursor: 'pointer', color: '#165dff' } : undefined}
                      onClick={() => {
                        if (e.onClick) {
                          setPopOpen(false);
                          e.onClick();
                        }
                      }}
                    >
                      {e.label}
                    </span>
                    {e.persistent ? <em className="cap-overflow-scope" title="应用级持久配置，不随本轮清空">应用级</em> : null}
                    {e.onRemove ? (
                      <button
                        type="button"
                        className="cap-pill-x"
                        aria-label={`移除 ${e.label}`}
                        onClick={e.onRemove}
                      >
                        <Icon name="close" />
                      </button>
                    ) : null}
                  </div>
                ))}
              </div>
            </div>,
            document.body,
          )
        : null}
    </div>
  );
}

type PopCat = 'all' | 'feishu' | 'mcp' | 'source';

/**
 * 独立高质感「生态」选择弹框（Kimi / Linear 风格，完全脱离 .skill-picker 样式）：
 * - 顶部固定内置单开关「应用 AI 助手」（零配置，不列预设）
 * - 支持搜索 + 分类胶囊筛选 + 右侧统一精致 Toggle 开关 + 底部计数/清空/管理入口
 */
export function EcosystemPickerModal({
  open,
  anchor,
  onClose,
  selected,
  onToggle,
  onClearEcosystems,
  pickedSourceIds,
  onPickSource,
  onRemoveSource,
  onClearSources,
  assistantEnabled,
  onToggleAssistant,
  onConfigureAssistant,
  persistentAppLevel = false,
}: {
  open: boolean;
  anchor: RefObject<HTMLElement | null>;
  onClose: () => void;
  selected: EcosystemItem[];
  onToggle: (item: EcosystemItem) => void;
  onClearEcosystems?: () => void;
  pickedSourceIds?: string[];
  onPickSource?: (source: DataSourceInfo) => void;
  onRemoveSource?: (sourceId: string) => void;
  onClearSources?: () => void;
  assistantEnabled?: boolean;
  assistantPresetId?: string | null;
  onToggleAssistant?: (enabled: boolean, preset?: { id: string; name: string }) => void;
  onConfigureAssistant?: () => void;
  persistentAppLevel?: boolean;
}) {
  const navigate = useNavigate();
  const box = useRef<HTMLDivElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);
  const [q, setQ] = useState('');
  const [cat, setCat] = useState<PopCat>('all');
  const [confirmClear, setConfirmClear] = useState(false);

  const pos = useAnchoredPosition(anchor, open, 372, 448, box);
  useOutside(open, [box, anchor], onClose);

  useEffect(() => {
    if (!open) {
      setQ('');
      setCat('all');
      setConfirmClear(false);
      return;
    }
    requestAnimationFrame(() => searchRef.current?.focus());
  }, [open]);

  const connQ = useQuery({
    queryKey: ['workspace-connectors'],
    queryFn: api.connectorsList,
    enabled: open,
    staleTime: 15_000,
  });
  const feishuOAuthQ = useQuery({
    queryKey: ['workspace-feishu-oauth'],
    queryFn: api.feishuOAuthStatus,
    enabled: open,
    staleTime: 20_000,
  });
  const mcpQ = useQuery({
    queryKey: ['workspace-mcp-servers'],
    queryFn: api.mcpServersList,
    enabled: open,
    staleTime: 30_000,
  });
  const sourcesQ = useSources(open);

  const kw = q.trim().toLowerCase();
  const allConnectors = connQ.data ?? [];
  const allMcp = mcpQ.data ?? [];
  const allSources = onPickSource ? (sourcesQ.data ?? []) : [];

  const connectors = useMemo(
    () =>
      cat !== 'all' && cat !== 'feishu'
        ? []
        : allConnectors.filter((c) => !kw || `${String(c.name ?? '')} ${String(c.id ?? '')}`.toLowerCase().includes(kw)),
    [allConnectors, cat, kw],
  );
  const mcpServers = useMemo(
    () =>
      cat !== 'all' && cat !== 'mcp'
        ? []
        : allMcp.filter((s) => !kw || `${String(s.name ?? '')} ${String(s.serverKey ?? '')} ${String(s.description ?? '')}`.toLowerCase().includes(kw)),
    [allMcp, cat, kw],
  );
  const sources = useMemo(
    () =>
      cat !== 'all' && cat !== 'source'
        ? []
        : allSources.filter((s) => !kw || `${s.name} ${s.description ?? ''}`.toLowerCase().includes(kw)),
    [allSources, cat, kw],
  );

  if (!open) return null;

  const selectedIds = new Set(selected.map((x) => x.id));
  const pickedSrcSet = new Set(pickedSourceIds ?? []);
  const oauthSt = feishuOAuthQ.data;
  const oauthConnected = Boolean(oauthSt?.connected);
  const oauthName = `个人飞书 · ${oauthSt?.name || '已授权账号'}`;
  const showPersonalFeishu =
    oauthConnected &&
    (cat === 'all' || cat === 'feishu') &&
    (!kw || `${oauthName} 个人身份授权 飞书 文档 多维表格 知识库 云文档 检索`.toLowerCase().includes(kw));
  const feishuTotalCount = allConnectors.length + (oauthConnected ? 1 : 0);
  const effectiveAssistantOn = Boolean(onToggleAssistant && assistantEnabled);
  const showAssistant = Boolean(onToggleAssistant) && cat === 'all' && (!kw || '应用 ai 助手 悬浮 副驾驶 图表 统计 研报 word pdf'.includes(kw));
  const hasAnyList = showPersonalFeishu || connectors.length > 0 || mcpServers.length > 0 || sources.length > 0;
  const totalPicked = (effectiveAssistantOn ? 1 : 0) + selected.length + pickedSrcSet.size;
  const showTabs = [feishuTotalCount > 0, allMcp.length > 0, allSources.length > 0].filter(Boolean).length >= 2;

  const persistentPickedCount = persistentAppLevel ? (effectiveAssistantOn ? 1 : 0) + pickedSrcSet.size : 0;

  const handleClearEphemeral = () => {
    if (onClearEcosystems) onClearEcosystems();
    else selected.forEach((it) => onToggle(it));
    setConfirmClear(false);
  };

  const handleClearAll = () => {
    if (effectiveAssistantOn && onToggleAssistant) onToggleAssistant(false);
    if (onClearEcosystems) onClearEcosystems();
    else selected.forEach((it) => onToggle(it));
    if (onClearSources) onClearSources();
    else (pickedSourceIds ?? []).forEach((sid) => onRemoveSource?.(sid));
    setConfirmClear(false);
  };

  return createPortal(
    <div className="eco-popover" role="dialog" aria-label="生态能力" ref={box} style={pos}>
      <div className="eco-pop-head">
        <label className="eco-pop-search">
          <Icon name="search" />
          <input
            ref={searchRef}
            placeholder={onToggleAssistant ? '搜索 AI 助手、飞书、MCP 或 AGW 接口' : '搜索飞书、MCP 或 AGW 接口'}
            aria-label="搜索生态能力"
            value={q}
            onChange={(e) => setQ(e.target.value)}
          />
        </label>
        {showTabs ? (
          <div className="eco-pop-tabs" role="tablist" aria-label="生态分类筛选">
            <button type="button" className={`eco-pop-tab${cat === 'all' ? ' active' : ''}`} onClick={() => setCat('all')}>
              全部
            </button>
            {feishuTotalCount > 0 ? (
              <button type="button" className={`eco-pop-tab${cat === 'feishu' ? ' active' : ''}`} onClick={() => setCat('feishu')}>
                飞书 ({feishuTotalCount})
              </button>
            ) : null}
            {allMcp.length > 0 ? (
              <button type="button" className={`eco-pop-tab${cat === 'mcp' ? ' active' : ''}`} onClick={() => setCat('mcp')}>
                知识 / MCP ({allMcp.length})
              </button>
            ) : null}
            {allSources.length > 0 ? (
              <button type="button" className={`eco-pop-tab${cat === 'source' ? ' active' : ''}`} onClick={() => setCat('source')}>
                数据源 ({allSources.length})
              </button>
            ) : null}
          </div>
        ) : null}
      </div>

      {showAssistant && onToggleAssistant ? (
        <div
          className={`eco-pop-assistant${assistantEnabled ? ' is-on' : ''}`}
          role="button"
          tabIndex={0}
          onMouseDown={(e) => e.preventDefault()}
          onClick={() => onToggleAssistant(!assistantEnabled)}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              onToggleAssistant(!assistantEnabled);
            }
          }}
        >
          <div className="eco-pop-ai-icon">
            <Icon name="spark" />
          </div>
          <div className="eco-pop-item-copy">
            <div className="eco-pop-item-title">应用 AI 助手</div>
            <div className="eco-pop-item-desc">自动适配本应用与多数据源 · 图表 / Word 研报</div>
          </div>
          {assistantEnabled && onConfigureAssistant ? (
            <button
              type="button"
              className="eco-picker-cfg-btn"
              onClick={(e) => {
                e.stopPropagation();
                onClose();
                onConfigureAssistant();
              }}
            >
              配置
            </button>
          ) : null}
          <button
            type="button"
            role="switch"
            aria-checked={Boolean(assistantEnabled)}
            aria-label="开启或关闭应用 AI 助手"
            className={`eco-switch${assistantEnabled ? ' on' : ''}`}
            onClick={(e) => {
              e.stopPropagation();
              onToggleAssistant(!assistantEnabled);
            }}
          />
        </div>
      ) : null}

      <div className="eco-pop-body" role="listbox" aria-label="选用企业生态">
        {!hasAnyList && !showAssistant && !connQ.isLoading && !mcpQ.isLoading && !sourcesQ.isLoading ? (
          <div className="eco-pop-empty">没有匹配的生态能力，点击右下角前往「生态」管理与添加。</div>
        ) : null}

        {showPersonalFeishu || connectors.length > 0 ? (
          <>
            <div className="eco-pop-group">飞书生态</div>
            {showPersonalFeishu ? (() => {
              const on = selectedIds.has('feishu_oauth');
              const writable = Boolean(oauthSt?.canWriteBitable);
              return (
                <div
                  key="feishu_oauth"
                  role="option"
                  aria-selected={on}
                  className={`eco-pop-item${on ? ' is-on' : ''}`}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => onToggle({ id: 'feishu_oauth', category: 'feishu_oauth', name: oauthName })}
                >
                  <div className="eco-pop-item-icon is-feishu">
                    <Icon name="globe" />
                  </div>
                  <div className="eco-pop-item-copy">
                    <div className="eco-pop-item-title">
                      <span>{oauthName}</span>
                      <span className="eco-pop-tag is-personal">个人身份</span>
                    </div>
                    <div className="eco-pop-item-desc">
                      {writable
                        ? '按名检索或直读飞书多维表格/知识库/云文档（可读写）'
                        : '按名检索或直读飞书多维表格/知识库/云文档（只读）'}
                    </div>
                  </div>
                  <span role="switch" aria-checked={on} className={`eco-switch is-sm${on ? ' on' : ''}`} />
                </div>
              );
            })() : null}
            {connectors.map((c) => {
              const id = String(c.id ?? '');
              const name = String(c.name ?? id);
              const kind = String(c.kind ?? 'feishu_bot') === 'feishu_bitable' ? 'feishu_bitable' : 'feishu_bot';
              const authMode = String(c.authMode ?? '');
              const on = selectedIds.has(id);
              const isPersonal = kind === 'feishu_bitable' && authMode === 'user_oauth';
              return (
                <div
                  key={id}
                  role="option"
                  aria-selected={on}
                  className={`eco-pop-item${on ? ' is-on' : ''}`}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => onToggle({ id, category: kind, name })}
                >
                  <div className="eco-pop-item-icon is-feishu">
                    <Icon name={kind === 'feishu_bitable' ? 'database' : 'globe'} />
                  </div>
                  <div className="eco-pop-item-copy">
                    <div className="eco-pop-item-title">
                      <span>{name}</span>
                      {kind === 'feishu_bitable' ? (
                        <span className={`eco-pop-tag ${isPersonal ? 'is-personal' : 'is-app'}`}>
                          {isPersonal ? '个人身份' : '应用身份'}
                        </span>
                      ) : null}
                    </div>
                    <div className="eco-pop-item-desc">
                      {kind === 'feishu_bitable'
                        ? '飞书多维表格 · 查字段/做看板/同步读写'
                        : '飞书群机器人 · 发通知/审批卡片'}
                    </div>
                  </div>
                  <span role="switch" aria-checked={on} className={`eco-switch is-sm${on ? ' on' : ''}`} />
                </div>
              );
            })}
          </>
        ) : null}

        {mcpServers.length > 0 ? (
          <>
            <div className="eco-pop-group">企业知识与工具 (MCP)</div>
            {mcpServers.map((s) => {
              const key = String(s.serverKey ?? s.id ?? '');
              const name = String(s.name ?? key);
              const desc = String(s.description ?? '');
              const on = selectedIds.has(key);
              return (
                <div
                  key={key}
                  role="option"
                  aria-selected={on}
                  className={`eco-pop-item${on ? ' is-on' : ''}`}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => onToggle({ id: key, category: 'mcp', name, subtitle: desc })}
                >
                  <div className="eco-pop-item-icon is-mcp">
                    <Icon name="spark" />
                  </div>
                  <div className="eco-pop-item-copy">
                    <div className="eco-pop-item-title">{name}</div>
                    {desc ? <div className="eco-pop-item-desc">{desc}</div> : null}
                  </div>
                  <span role="switch" aria-checked={on} className={`eco-switch is-sm${on ? ' on' : ''}`} />
                </div>
              );
            })}
          </>
        ) : null}

        {onPickSource && sources.length > 0 ? (
          <>
            <div className="eco-pop-group">AGW 企业数据源</div>
            {sources.map((s) => {
              const on = pickedSrcSet.has(s.id);
              return (
                <div
                  key={s.id}
                  role="option"
                  aria-selected={on}
                  className={`eco-pop-item${on ? ' is-on' : ''}`}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => {
                    if (on) onRemoveSource?.(s.id);
                    else onPickSource(s);
                  }}
                >
                  <div className="eco-pop-item-icon is-source">
                    <Icon name="database" />
                  </div>
                  <div className="eco-pop-item-copy">
                    <div className="eco-pop-item-title">{s.name}</div>
                    {s.description ? <div className="eco-pop-item-desc">{s.description}</div> : null}
                  </div>
                  <span role="switch" aria-checked={on} className={`eco-switch is-sm${on ? ' on' : ''}`} />
                </div>
              );
            })}
          </>
        ) : null}
      </div>

      {confirmClear && totalPicked > 0 ? (
        <div className="cap-clear-confirm is-modal-foot" role="alertdialog" aria-label="确认清空生态能力">
          <p>
            {persistentPickedCount > 0 && selected.length > 0
              ? `仅清空本轮临时选中的 ${selected.length} 项飞书/MCP，保留应用级 AI 助手与已绑定数据源。`
              : persistentPickedCount > 0
                ? '清空将关闭应用级 AI 助手并解绑全部已绑定数据源，确认继续？'
                : `确认清空已选的 ${totalPicked} 项生态能力？`}
          </p>
          <div className="cap-clear-confirm-actions">
            <button type="button" className="eco-pop-clear" onClick={() => setConfirmClear(false)}>
              取消
            </button>
            {persistentPickedCount > 0 && selected.length > 0 ? (
              <button type="button" className="cap-clear-btn primary" onClick={handleClearEphemeral}>
                仅清空本轮
              </button>
            ) : (
              <button type="button" className="cap-clear-btn danger" onClick={handleClearAll}>
                {persistentPickedCount > 0 ? '确认清除应用级配置' : '确认清空'}
              </button>
            )}
          </div>
        </div>
      ) : null}
      <div className="eco-pop-foot">
        <div className="eco-pop-foot-left">
          <span>{totalPicked > 0 ? `已启用 ${totalPicked} 项` : '按需拨动开关即刻生效'}</span>
          {totalPicked > 0 ? (
            <button type="button" className="eco-pop-clear" onClick={() => setConfirmClear((v) => !v)}>
              {persistentPickedCount > 0 && selected.length > 0 ? '清空本轮' : '清空'}
            </button>
          ) : null}
        </div>
        <button
          type="button"
          className="eco-pop-manage"
          onClick={() => {
            onClose();
            navigate('/ecosystem');
          }}
        >
          管理生态 →
        </button>
      </div>
    </div>,
    document.body,
  );
}
