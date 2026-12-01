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
  category: 'feishu_bot' | 'feishu_bitable' | 'mcp';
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
    if (it.category === 'feishu_bitable') {
      return `- 飞书多维表格「${it.name}」（connectorId: \`${it.id}\`）：对话中可直接调用 \`bitable_list\` 实时查询真实字段与最新记录（需新增记录时调 \`bitable_create\`）；搭建看板或应用时先用 \`inspect_bitable\` 探测真实表头，再接入读写同步（云函数用 ctx.bitable，全栈后端用 ZHIYE_CONNECTOR_API/bitable）`;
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
        const prefix = it.category === 'mcp' ? 'MCP' : it.category === 'feishu_bitable' ? '多维表格' : '飞书机器人';
        return (
          <span
            key={`${it.category}:${it.id}`}
            className={`skill-chip msg-eco-chip is-${it.category}`}
            title={`${prefix} · ${it.name}（${it.id}）`}
          >
            <Icon name={it.category === 'feishu_bitable' ? 'database' : it.category === 'mcp' ? 'spark' : 'globe'} />
            {prefix} · {it.name}
          </span>
        );
      })}
    </span>
  );
}

export function EcosystemChips({
  items,
  onRemove,
}: {
  items: EcosystemItem[];
  onRemove: (id: string) => void;
}) {
  if (!items.length) return null;
  return (
    <>
      {items.map((it) => (
        <span
          key={`${it.category}:${it.id}`}
          style={{
            background: it.category === 'mcp' ? '#eef2ff' : '#ecfdf5',
            borderColor: it.category === 'mcp' ? '#c7d2fe' : '#a7f3d0',
            color: it.category === 'mcp' ? '#0e42d2' : '#047857',
          }}
        >
          <Icon name={it.category === 'feishu_bitable' ? 'database' : it.category === 'mcp' ? 'spark' : 'globe'} />
          {it.name}
          <button
            type="button"
            aria-label={`移除生态能力 ${it.name}`}
            onClick={() => onRemove(it.id)}
          >
            <Icon name="close" />
          </button>
        </span>
      ))}
    </>
  );
}

export function AssistantChip({
  name,
  onConfigure,
  onRemove,
}: {
  name?: string;
  onConfigure?: () => void;
  onRemove: () => void;
}) {
  const label = name && name.trim() ? name.trim() : 'Pallas 应用助手';
  return (
    <span
      style={{
        background: '#eff4ff',
        borderColor: '#bcd3ff',
        color: '#165dff',
        cursor: onConfigure ? 'pointer' : undefined,
      }}
      title={onConfigure ? '已开启应用内悬浮 AI 助手，点击配置人设、知识库与导出能力' : '创建应用时将自动开启应用内悬浮 AI 助手'}
      onClick={onConfigure}
    >
      <Icon name="spark" />
      AI 助手 · {label}
      <button
        type="button"
        aria-label="关闭应用 AI 助手"
        onClick={(e) => {
          e.stopPropagation();
          onRemove();
        }}
      >
        <Icon name="close" />
      </button>
    </span>
  );
}

/**
 * 聊天/创造栏极简「生态」选择器（只管选用，不塞任何配置表单；所有维护统一收口在左侧主菜单「生态」页面 /ecosystem）。
 */
export function EcosystemPickerModal({
  open,
  anchor,
  onClose,
  selected,
  onToggle,
  pickedSourceIds,
  onPickSource,
  onRemoveSource,
  assistantEnabled,
  assistantPresetId,
  onToggleAssistant,
  onConfigureAssistant,
}: {
  open: boolean;
  anchor: RefObject<HTMLElement | null>;
  onClose: () => void;
  selected: EcosystemItem[];
  onToggle: (item: EcosystemItem) => void;
  pickedSourceIds?: string[];
  onPickSource?: (source: DataSourceInfo) => void;
  onRemoveSource?: (sourceId: string) => void;
  assistantEnabled?: boolean;
  assistantPresetId?: string | null;
  onToggleAssistant?: (enabled: boolean, preset?: { id: string; name: string }) => void;
  onConfigureAssistant?: () => void;
}) {
  const navigate = useNavigate();
  const box = useRef<HTMLDivElement>(null);
  const searchRef = useRef<HTMLInputElement>(null);
  const [q, setQ] = useState('');

  const pos = useAnchoredPosition(anchor, open, 356, 390, box);
  // 生态弹层支持多选（连续勾选 AI 助手/AGW/飞书/MCP），且 useAnchoredPosition 会跟随按钮动态重排，因此不由布局滚动误关
  useOutside(open, [box, anchor], onClose, { closeOnScroll: false });

  useEffect(() => {
    if (!open) {
      setQ('');
      return;
    }
    requestAnimationFrame(() => searchRef.current?.focus());
  }, [open]);

  const presetsQ = useQuery({
    queryKey: ['workspace-assistant-presets'],
    queryFn: api.assistantPresets,
    enabled: open && Boolean(onToggleAssistant),
    staleTime: 20_000,
  });
  const connQ = useQuery({
    queryKey: ['workspace-connectors'],
    queryFn: api.connectorsList,
    enabled: open,
    staleTime: 15_000,
  });
  const mcpQ = useQuery({
    queryKey: ['workspace-mcp-servers'],
    queryFn: api.mcpServersList,
    enabled: open,
    staleTime: 30_000,
  });
  const sourcesQ = useSources(open);

  const kw = q.trim().toLowerCase();
  const presets = useMemo(
    () =>
      (presetsQ.data ?? []).filter(
        (p) => !kw || `${p.name} ${p.description} ai助手 悬浮助手 报告`.toLowerCase().includes(kw),
      ),
    [presetsQ.data, kw],
  );
  const connectors = useMemo(
    () => (connQ.data ?? []).filter((c) => !kw || `${String(c.name ?? '')} ${String(c.id ?? '')}`.toLowerCase().includes(kw)),
    [connQ.data, kw],
  );
  const mcpServers = useMemo(
    () => (mcpQ.data ?? []).filter((s) => !kw || `${String(s.name ?? '')} ${String(s.serverKey ?? '')} ${String(s.description ?? '')}`.toLowerCase().includes(kw)),
    [mcpQ.data, kw],
  );
  const sources = useMemo(
    () => (sourcesQ.data ?? []).filter((s) => !kw || `${s.name} ${s.description ?? ''}`.toLowerCase().includes(kw)),
    [sourcesQ.data, kw],
  );

  if (!open) return null;

  const selectedIds = new Set(selected.map((x) => x.id));
  const pickedSrcSet = new Set(pickedSourceIds ?? []);
  const activePresetId = assistantEnabled ? (assistantPresetId || 'builtin-default') : null;

  const groupHeadStyle = {
    fontSize: 11,
    fontWeight: 600,
    color: 'var(--st-faint, #94a3b8)',
    padding: '6px 8px 3px',
    cursor: 'default',
    background: 'transparent',
  } as const;

  const hasAny = (onToggleAssistant && presets.length > 0) || connectors.length > 0 || mcpServers.length > 0 || sources.length > 0;

  return createPortal(
    <div
      className="skill-picker"
      role="dialog"
      aria-label="生态"
      ref={box}
      style={{ ...pos, width: 356, maxHeight: 410, display: 'flex', flexDirection: 'column', overflow: 'hidden' }}
    >
      <label className="skill-picker-search" style={{ flex: 'none' }}>
        <Icon name="search" />
        <input
          ref={searchRef}
          placeholder="搜索 AI 助手、飞书、MCP 或 AGW 接口"
          aria-label="搜索生态能力"
          value={q}
          onChange={(e) => setQ(e.target.value)}
        />
      </label>

      <ul className="skill-picker-list" role="listbox" aria-label="选用企业生态" style={{ flex: 1, minHeight: 0, maxHeight: 312 }}>
        {!hasAny && !presetsQ.isLoading && !connQ.isLoading && !mcpQ.isLoading && !sourcesQ.isLoading ? (
          <li className="skill-picker-empty">没有匹配的生态能力，点击下方前往「生态」页面添加。</li>
        ) : null}

        {onToggleAssistant && presets.length > 0 ? (
          <>
            <li style={groupHeadStyle} role="presentation">应用 AI 助手 · 悬浮副驾驶 / 数据聚合 / 研报导出</li>
            {presets.map((p) => {
              const on = assistantEnabled && (activePresetId === p.id || (p.builtin && !assistantPresetId));
              return (
                <li
                  key={`ast:${p.id}`}
                  role="option"
                  aria-selected={Boolean(on)}
                  className={on ? 'picked' : ''}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => {
                    if (on) onToggleAssistant(false);
                    else onToggleAssistant(true, { id: p.id, name: p.builtin ? 'Pallas 应用助手' : p.name });
                  }}
                >
                  <Icon name="spark" />
                  <span>
                    <b>{p.name}</b>
                    <small>{p.description || '零侵入嵌入应用右下角，支持多源查数、图表与 Word/PDF 研报'}</small>
                  </span>
                  {on && onConfigureAssistant ? (
                    <button
                      type="button"
                      style={{
                        border: '1px solid #bcd3ff',
                        background: '#eff4ff',
                        color: '#165dff',
                        borderRadius: 999,
                        padding: '2px 8px',
                        fontSize: 11,
                        fontWeight: 600,
                        cursor: 'pointer',
                        flex: 'none',
                      }}
                      onClick={(e) => {
                        e.stopPropagation();
                        onClose();
                        onConfigureAssistant();
                      }}
                    >
                      配置
                    </button>
                  ) : null}
                  {on ? <Icon name="check" /> : null}
                </li>
              );
            })}
          </>
        ) : null}

        {connectors.length > 0 ? (
          <>
            <li style={groupHeadStyle} role="presentation">飞书与多维表格 · 对话直调 / 应用同步</li>
            {connectors.map((c) => {
              const id = String(c.id ?? '');
              const name = String(c.name ?? id);
              const kind = String(c.kind ?? 'feishu_bot') === 'feishu_bitable' ? 'feishu_bitable' : 'feishu_bot';
              const on = selectedIds.has(id);
              return (
                <li
                  key={id}
                  role="option"
                  aria-selected={on}
                  className={on ? 'picked' : ''}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => onToggle({ id, category: kind, name })}
                >
                  <Icon name={kind === 'feishu_bitable' ? 'database' : 'globe'} />
                  <span>
                    <b>{name}</b>
                    <small>{kind === 'feishu_bitable' ? '飞书多维表格 · 查字段/做看板/同步写入' : '飞书群机器人 · 发通知/审批卡片'}</small>
                  </span>
                  {on ? <Icon name="check" /> : null}
                </li>
              );
            })}
          </>
        ) : null}

        {mcpServers.length > 0 ? (
          <>
            <li style={groupHeadStyle} role="presentation">企业知识与工具 (MCP) · 对话与开发直调</li>
            {mcpServers.map((s) => {
              const key = String(s.serverKey ?? s.id ?? '');
              const name = String(s.name ?? key);
              const desc = String(s.description ?? '');
              const on = selectedIds.has(key);
              return (
                <li
                  key={key}
                  role="option"
                  aria-selected={on}
                  className={on ? 'picked' : ''}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => onToggle({ id: key, category: 'mcp', name, subtitle: desc })}
                >
                  <Icon name="spark" />
                  <span>
                    <b>{name}</b>
                    {desc ? <small>{desc}</small> : null}
                  </span>
                  {on ? <Icon name="check" /> : null}
                </li>
              );
            })}
          </>
        ) : null}

        {onPickSource && sources.length > 0 ? (
          <>
            <li style={groupHeadStyle} role="presentation">AGW 企业接口 · 对话查数 / 一键看板</li>
            {sources.map((s) => {
              const on = pickedSrcSet.has(s.id);
              return (
                <li
                  key={s.id}
                  role="option"
                  aria-selected={on}
                  className={on ? 'picked' : ''}
                  onMouseDown={(e) => e.preventDefault()}
                  onClick={() => {
                    if (on) onRemoveSource?.(s.id);
                    else onPickSource(s);
                  }}
                >
                  <Icon name="database" />
                  <span>
                    <b>{s.name}</b>
                    {s.description ? <small>{s.description}</small> : null}
                  </span>
                  {on ? <Icon name="check" /> : null}
                </li>
              );
            })}
          </>
        ) : null}
      </ul>

      <button
        type="button"
        className="skill-picker-more"
        style={{ flex: 'none' }}
        onClick={() => {
          onClose();
          navigate('/ecosystem');
        }}
      >
        前往「生态」管理与添加 →
      </button>
    </div>,
    document.body,
  );
}
