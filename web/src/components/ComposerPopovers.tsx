import { useEffect, useLayoutEffect, useMemo, useRef, useState, type RefObject } from 'react';
import { createPortal } from 'react-dom';
import { useQuery } from '@tanstack/react-query';
import { api, errorMessage } from '../api/client';
import { qk, useMeta } from '../api/queries';
import type { Meta, Mode } from '../api/types';
import { Icon } from '../lib/icons';
import { toast } from '../lib/store';
import { DEFAULT_MODES, MODE_META, shortModelLabel } from '../lib/workbenchHelpers';
import { SkillHubMarket } from './SkillHubMarket';

export interface SkillRef {
  id: string;
  name: string;
}
export const MAX_SKILLS = 5;

/** 自己的技能包和当前工作空间已安装的 SkillHub 技能。 */
export function useMySkills(enabled = true) {
  const hub = useMeta().data?.hubSkills ?? [];
  return useQuery({
    queryKey: qk.apps({ type: '开发skill', sort: 'updated' }),
    queryFn: () => api.listApps({ type: '开发skill', sort: 'updated' }),
    enabled,
    staleTime: 30_000,
    select: (list) => [
      ...list.filter((a) => a.currentVersion).map((a) => ({ id: a.id, name: a.name, desc: a.description })),
      ...hub.map((s) => ({ id: s.id, name: s.title || s.name, desc: s.description })),
    ],
  });
}

/** 输入框光标前的「@查询」：在词边界输入 @ 时触发。 */
export function mentionAt(text: string, caret: number): { start: number; query: string } | null {
  const before = text.slice(0, caret);
  const m = /(^|\s)@([^\s@]{0,20})$/.exec(before);
  if (!m) return null;
  return { start: before.length - m[2].length - 1, query: m[2] };
}

export function useAnchoredPosition(
  anchor: RefObject<HTMLElement | null>,
  open: boolean,
  width: number,
  height: number,
  popover?: RefObject<HTMLElement | null>,
) {
  const [pos, setPos] = useState<{ left: number; top?: number; bottom?: number; maxHeight?: number }>({ left: 0, top: 0 });
  useLayoutEffect(() => {
    if (!open) return;
    const place = () => {
      const r = anchor.current?.getBoundingClientRect();
      if (!r) return;
      const popRect = popover?.current?.getBoundingClientRect();
      const w = popRect?.width || width;
      const naturalH = Math.min(popover?.current?.scrollHeight || height, height);
      const left = Math.max(8, Math.min(r.left, window.innerWidth - w - 8));
      const spaceBelow = Math.max(0, window.innerHeight - r.bottom - 16);
      const spaceAbove = Math.max(0, r.top - 16);
      // 优先完整放下的一侧；若上下都放不下完整高度，优先放下方（避免盖住输入框），并严格用 maxHeight 限制高度内部滚动
      const placeBelow =
        spaceBelow >= naturalH
          ? true
          : spaceAbove >= naturalH
            ? false
            : spaceBelow >= 240
              ? true
              : spaceBelow >= spaceAbove;
      if (placeBelow) {
        setPos({
          left: Math.round(left),
          top: Math.round(r.bottom + 8),
          maxHeight: Math.min(height, Math.max(160, Math.floor(spaceBelow))),
        });
      } else {
        setPos({
          left: Math.round(left),
          bottom: Math.round(window.innerHeight - r.top + 8),
          maxHeight: Math.min(height, Math.max(160, Math.floor(spaceAbove))),
        });
      }
    };
    place();
    window.addEventListener('resize', place);
    const ro = new ResizeObserver(place);
    if (anchor.current) ro.observe(anchor.current);
    if (popover?.current) ro.observe(popover.current);
    return () => {
      window.removeEventListener('resize', place);
      ro.disconnect();
    };
  }, [open, anchor, width, height, popover]);
  return pos;
}

export function useOutside(
  open: boolean,
  refs: RefObject<HTMLElement | null>[],
  onClose: () => void,
  options?: { closeOnScroll?: boolean },
) {
  const cb = useRef(onClose);
  cb.current = onClose;
  const closeOnScroll = options?.closeOnScroll ?? true;
  useEffect(() => {
    if (!open) return;
    const down = (e: PointerEvent) => {
      const t = e.target instanceof Node ? e.target : null;
      if (!t || !refs.some((r) => r.current?.contains(t))) cb.current();
    };
    const onScroll = (e: Event) => {
      // 弹层内部列表滚动不关闭；外部页面滚动时自动收起，避免浮层脱离按钮漂在屏幕顶部
      const t = e.target instanceof Node ? e.target : null;
      if (!t || !refs.some((r) => r.current?.contains(t))) cb.current();
    };
    const key = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        e.stopPropagation();
        cb.current();
      }
    };
    const onBlur = () => cb.current();
    document.addEventListener('pointerdown', down, true);
    if (closeOnScroll) window.addEventListener('scroll', onScroll, true);
    document.addEventListener('keydown', key, true);
    window.addEventListener('blur', onBlur);
    return () => {
      document.removeEventListener('pointerdown', down, true);
      if (closeOnScroll) window.removeEventListener('scroll', onScroll, true);
      document.removeEventListener('keydown', key, true);
      window.removeEventListener('blur', onBlur);
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open, closeOnScroll]);
}

interface SkillPickerProps {
  open: boolean;
  /** 弹层锚点（技能按钮或输入框） */
  anchor: RefObject<HTMLElement | null>;
  picked: SkillRef[];
  /** 由 @ 触发时的查询文字（受控）；按钮打开时为 null，使用弹层里的搜索框 */
  mentionQuery: string | null;
  onPick: (s: SkillRef) => void;
  onClose: () => void;
}

/** 技能选择弹层（role=dialog，aria-label=技能）。键盘：↑↓ 选择、Enter 添加、Esc 关闭。 */
export function SkillPicker({ open, anchor, picked, mentionQuery, onPick, onClose }: SkillPickerProps) {
  const box = useRef<HTMLDivElement>(null);
  const search = useRef<HTMLInputElement>(null);
  const [q, setQ] = useState('');
  const [tab, setTab] = useState<'mine' | 'builtin'>('mine');
  const [active, setActive] = useState(0);
  const [hubOpen, setHubOpen] = useState(false);
  const skills = useMySkills(open);
  const meta = useMeta().data;
  const builtin = meta?.builtinSkills ?? [];
  const query = (mentionQuery ?? q).trim().toLowerCase();
  const list = useMemo(() => (skills.data ?? []).filter((s) => !query || s.name.toLowerCase().includes(query)), [skills.data, query]);
  const pos = useAnchoredPosition(anchor, open, 320, 410, box);
  useOutside(open && !hubOpen, [box, anchor], onClose);

  useEffect(() => {
    if (!open) {
      setHubOpen(false);
      return;
    }
    setActive(0);
    if (mentionQuery === null) {
      setQ('');
      requestAnimationFrame(() => search.current?.focus());
    }
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [open]);
  useEffect(() => setActive(0), [query]);

  const choose = (i: number) => {
    const s = list[i];
    if (!s) return;
    if (picked.some((p) => p.id === s.id)) return toast('这个技能已经添加了。');
    if (picked.length >= MAX_SKILLS) return toast(`最多添加 ${MAX_SKILLS} 个技能。`);
    onPick({ id: s.id, name: s.name });
  };

  // @ 触发时键盘事件来自输入框，由这里统一处理
  useEffect(() => {
    if (!open || mentionQuery === null) return;
    const onKey = (e: KeyboardEvent) => {
      if (e.isComposing) return;
      if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
        e.preventDefault();
        setActive((a) => Math.max(0, Math.min(list.length - 1, a + (e.key === 'ArrowDown' ? 1 : -1))));
      } else if ((e.key === 'Enter' || e.key === 'Tab') && list.length) {
        e.preventDefault();
        e.stopPropagation();
        choose(active);
      }
    };
    document.addEventListener('keydown', onKey, true);
    return () => document.removeEventListener('keydown', onKey, true);
  });

  if (!open) return null;
  return createPortal(
    <div className="skill-picker" role="dialog" aria-label="技能" ref={box} style={{ ...pos, visibility: hubOpen ? 'hidden' : 'visible' }}>
      {mentionQuery === null ? (
        <label className="skill-picker-search">
          <Icon name="search" />
          <input
            ref={search}
            placeholder="搜索技能"
            aria-label="搜索技能"
            value={q}
            onChange={(e) => setQ(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
                e.preventDefault();
                setActive((a) => Math.max(0, Math.min(list.length - 1, a + (e.key === 'ArrowDown' ? 1 : -1))));
              } else if (e.key === 'Enter') {
                e.preventDefault();
                choose(active);
              }
            }}
          />
        </label>
      ) : null}
      <div className="skill-picker-tabs" role="tablist">
        <button type="button" role="tab" aria-selected={tab === 'mine'} className={tab === 'mine' ? 'active' : ''} onClick={() => setTab('mine')}>
          我的技能
        </button>
        <button type="button" role="tab" aria-selected={tab === 'builtin'} className={tab === 'builtin' ? 'active' : ''} onClick={() => setTab('builtin')}>
          内置技能
        </button>
      </div>
      {tab === 'mine' ? <div className="skill-picker-count">已添加 {picked.length} 项技能</div> : null}
      {tab === 'builtin' ? (
        <ul className="skill-picker-list skill-picker-builtin" aria-label="内置技能">
          <li className="skill-picker-note">系统按需求自动命中加载，也可点击任意一项强制启用</li>
          {builtin
            .filter((b) => !query || b.title.toLowerCase().includes(query) || b.name.includes(query))
            .map((b) => {
              const bid = `builtin:${b.name}`;
              const selected = picked.some((p) => p.id === bid);
              return (
                <li
                  key={b.name}
                  className={`is-clickable${selected ? ' is-selected' : ''}`}
                  title={b.description}
                  role="button"
                  tabIndex={0}
                  onClick={() => {
                    if (selected) return toast('该内置技能已添加到本轮。');
                    if (picked.length >= MAX_SKILLS) return toast(`最多添加 ${MAX_SKILLS} 个技能。`);
                    onPick({ id: bid, name: b.title });
                  }}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' || e.key === ' ') {
                      e.preventDefault();
                      if (selected) return toast('该内置技能已添加到本轮。');
                      if (picked.length >= MAX_SKILLS) return toast(`最多添加 ${MAX_SKILLS} 个技能。`);
                      onPick({ id: bid, name: b.title });
                    }
                  }}
                >
                  <Icon name="spark" />
                  <span>
                    <b>{b.title}</b>
                    <small>{b.description}</small>
                  </span>
                  <em className={`skill-picker-auto${selected ? ' is-picked' : ''}`}>{selected ? '已选' : '自动'}</em>
                </li>
              );
            })}
        </ul>
      ) : null}
      <ul className="skill-picker-list" role="listbox" aria-label="我的技能" hidden={tab !== 'mine'}>
        {skills.isLoading ? <li className="skill-picker-empty">正在读取技能…</li> : null}
        {!skills.isLoading && !list.length ? (
          <li className="skill-picker-empty">{skills.data?.length ? '没有匹配的技能' : '还没有技能包，可以在「创造」里选择「开发skill」生成一个'}</li>
        ) : null}
        {list.map((s, i) => {
          const on = picked.some((p) => p.id === s.id);
          return (
            <li
              key={s.id}
              role="option"
              aria-selected={on}
              className={`${i === active ? 'active' : ''} ${on ? 'picked' : ''}`}
              onMouseEnter={() => setActive(i)}
              onMouseDown={(e) => e.preventDefault()}
              onClick={() => choose(i)}
            >
              <Icon name="book" />
              <span>
                <b>{s.name}</b>
                {s.desc ? <small>{s.desc}</small> : null}
              </span>
              {on ? <Icon name="check" /> : null}
            </li>
          );
        })}
      </ul>
      <button
        type="button"
        className="skill-picker-more"
        onClick={() => meta?.skillhub ? setHubOpen(true) : toast('SkillHub 还没有配置服务地址，当前可以先使用自己的技能包。')}
      >
        SkillHub 技能市场
      </button>
      {hubOpen ? <SkillHubMarket picked={picked} onPick={onPick} onClose={() => setHubOpen(false)} /> : null}
    </div>,
    document.body,
  );
}

export function SkillChips({ skills, onRemove }: { skills: SkillRef[]; onRemove: (id: string) => void }) {
  if (!skills.length) return null;
  return (
    <>
      {skills.map((k) => (
        <span key={'s' + k.id} className="skill-chip">
          <Icon name="book" />
          <span className="chip-label" title={k.name}>技能 · {k.name}</span>
          <button type="button" aria-label={`移除技能 ${k.name}`} onClick={() => onRemove(k.id)}>
            <Icon name="close" />
          </button>
        </span>
      ))}
    </>
  );
}

// ---------------- 模型与额度 ----------------

type ModelInfo = Meta['models'][number] & { desc?: string; cost?: number; multimodal?: boolean };
const COST = ['', '便宜', '较贵', '超贵'];

export { shortModelLabel };

/** 可选模型：五星模式下是用户在五星AI岛配置的模型（含「五星默认」和平台免费模型），否则是平台统一模型 */
export function useModelList(): { fivestar: boolean; models: ModelInfo[]; defaultId: string | null } {
  const meta = useMeta().data;
  const fivestar = !!meta?.fivestar;
  const q = useQuery({ queryKey: ['llm-models'], queryFn: api.llmModels, enabled: fivestar, staleTime: 60_000, retry: false });
  return {
    fivestar,
    models: fivestar ? (q.data?.models ?? []) : (meta?.models ?? []),
    defaultId: fivestar ? (q.data?.defaultId ?? null) : 'auto',
  };
}

/** 当前模型是否付费；五星之外一律免费 */
export function billingOf(models: { id: string; billingType?: 'FREE' | 'PAID' }[], id: string): 'FREE' | 'PAID' | undefined {
  return models.find((m) => m.id === id)?.billingType;
}

/** 1234567 → 123.5 万 */
const tokens = (n: number) => (n >= 10_000 ? `${(n / 10_000).toFixed(n >= 1_000_000 ? 0 : 1)} 万` : n.toLocaleString('zh-CN'));

function resetLabel(iso?: string | null) {
  if (!iso) return '';
  const d = new Date(iso);
  if (Number.isNaN(d.getTime())) return '';
  return `${d.getMonth() + 1}月${d.getDate()}日 ${String(d.getHours()).padStart(2, '0')}:${String(d.getMinutes()).padStart(2, '0')} 重置`;
}

/** 模型弹层里的个人额度（五星AI岛套餐） */
function QuotaRow() {
  const q = useQuery({ queryKey: ['llm-quota'], queryFn: api.llmQuota, staleTime: 30_000, retry: false });
  if (q.isLoading) return <div className="model-quota is-muted">正在查询额度…</div>;
  if (q.error) return <div className="model-quota is-muted">{errorMessage(q.error)}</div>;
  const d = q.data;
  if (!d) return null;
  if (d.status === 'ENROLLING' || d.limitTokens == null)
    return <div className="model-quota is-muted">{d.packageName ?? '默认套餐'}建档中，稍后再看额度</div>;
  const limit = Math.max(1, d.limitTokens);
  const remaining = Math.max(0, d.remainingTokens ?? limit - (d.usedTokens ?? 0));
  const pct = Math.min(100, Math.round(((limit - remaining) / limit) * 100));
  const level = remaining <= 0 ? 'is-out' : pct >= 85 ? 'is-low' : '';
  return (
    <div className={`model-quota ${level}`} title="额度以五星AI岛为准，和星Claw、星域工作台共用">
      <div className="model-quota-head">
        <span>{d.packageName ?? '套餐'} · 本周额度</span>
        <b>{remaining <= 0 ? '已用完' : `剩余 ${tokens(remaining)}`}</b>
      </div>
      <i className="model-quota-bar" aria-hidden="true">
        <em style={{ width: `${pct}%` }} />
      </i>
      <small>
        已用 {tokens(limit - remaining)} / {tokens(limit)}
        {resetLabel(d.resetAt) ? ` · ${resetLabel(d.resetAt)}` : ''}
      </small>
    </div>
  );
}

interface ModelPopoverProps {
  models: ModelInfo[];
  modes: Mode[];
  model: string;
  mode: Mode;
  onModel: (id: string) => void;
  onMode: (m: Mode) => void;
  /** 只读展示（工作台：应用已有的模型与模式） */
  className?: string;
}

/** 「模型与思考深度」按钮 + 弹层（role=dialog，aria-label=模型与思考深度）。 */
export function ModelModeButton({ models, modes, model, mode, onModel, onMode, className = 'model-button' }: ModelPopoverProps) {
  const [open, setOpen] = useState(false);
  const [sub, setSub] = useState(false);
  const btn = useRef<HTMLButtonElement>(null);
  const box = useRef<HTMLDivElement>(null);
  const { fivestar, models: fivestarModels } = useModelList();
  const modeList: Mode[] = modes.length ? modes : DEFAULT_MODES;
  const activeMode: Mode = modeList.includes(mode) ? mode : (modeList[1] ?? modeList[0] ?? '适中');
  const pos = useAnchoredPosition(btn, open, 296, fivestar ? 256 : 156, box);
  useOutside(open, [box, btn], () => {
    setOpen(false);
    setSub(false);
  });
  const source = fivestar ? fivestarModels : models;
  const list: ModelInfo[] = source.length ? source : [{ id: 'auto', label: fivestar ? '五星默认' : 'Auto' }];
  const current = list.find((m) => m.id === model) ?? list[0];
  const flipSub = pos.left + 320 + 340 > window.innerWidth;
  const openUp = pos.bottom !== undefined || (pos.top ?? 0) > window.innerHeight * 0.45;
  return (
    <>
      <button
        ref={btn}
        type="button"
        className={className}
        aria-haspopup="dialog"
        aria-expanded={open}
        title={!open ? `${current.label} · 思考深度：${activeMode}` : undefined}
        onClick={() => {
          setOpen((v) => !v);
          setSub(false);
        }}
      >
        <span className="model-orb">✦</span>
        <span className="model-label">{shortModelLabel(current.label)}</span>
        <span className={`model-mode-pill${activeMode !== '适中' ? ' is-accent' : ''}`}>{activeMode}</span>
        <Icon name="down" />
      </button>
      {open
        ? createPortal(
            <div className="model-pop" role="dialog" aria-label="模型与思考深度" ref={box} style={{ left: pos.left, top: pos.top, bottom: pos.bottom }}>
              {list.length > 1 ? (
                <button type="button" className="model-pop-row" aria-haspopup="menu" aria-expanded={sub} onClick={() => setSub((v) => !v)} onMouseEnter={() => setSub(true)}>
                  <span>选择模型</span>
                  {current.billingType === 'PAID' ? <span className="model-paid">付费</span> : null}
                  <span className="model-pop-value" title={current.label}>
                    <span className="model-pop-value-text">{shortModelLabel(current.label)}</span>
                    <i aria-hidden="true">›</i>
                  </span>
                </button>
              ) : (
                // 只有一个可用模型：清晰两行卡片展示，避免长模型名或说明与标题重叠变形
                <div className="model-pop-row is-static">
                  <div className="model-pop-static-head">
                    <span>当前模型</span>
                    <span className="model-pop-static-badges">
                      <span className="model-pop-badge" title={current.label}>{shortModelLabel(current.label)}</span>
                      {current.multimodal ? (
                        <span className="model-vision-badge" title="支持图片输入（多模态）">多模态</span>
                      ) : null}
                    </span>
                  </div>
                  {current.desc ? <p className="model-pop-static-desc">{current.desc}</p> : null}
                </div>
              )}
              <div className="model-pop-mode" onMouseEnter={() => setSub(false)}>
                <div className="model-pop-mode-head">
                  <span>思考深度</span>
                  <small>{MODE_META[activeMode]?.hint ?? ''}</small>
                </div>
                <div className="model-pop-mode-pills" role="radiogroup" aria-label="思考深度">
                  {modeList.map((m) => (
                    <button
                      key={m}
                      type="button"
                      role="radio"
                      aria-checked={m === activeMode}
                      className={m === activeMode ? 'on' : ''}
                      title={MODE_META[m]?.hint}
                      onClick={() => onMode(m)}
                    >
                      {m}
                    </button>
                  ))}
                </div>
              </div>
              {fivestar ? <QuotaRow /> : null}
              {sub && list.length > 1 ? (
                <div className={`model-pop-sub${flipSub ? ' is-flip' : ''}${openUp ? ' is-up' : ''}`} role="menu" aria-label="选择模型">
                  {list.map((m) => {
                    const cost = Math.max(0, Math.min(3, m.cost ?? 0));
                    return (
                      <button
                        key={m.id}
                        type="button"
                        role="menuitemradio"
                        aria-checked={m.id === model}
                        className={m.id === model ? 'on' : ''}
                        onClick={() => {
                          if (m.billingType === 'PAID') toast('该模型会计入你在五星AI岛的个人额度，超出本周额度会暂停使用');
                          onModel(m.id);
                          setSub(false);
                          setOpen(false);
                        }}
                      >
                        <span className="model-pop-name">
                          <b title={m.label}>{shortModelLabel(m.label)}</b>
                          <small>{m.desc ?? (m.id === 'auto' ? '根据需求自动选择合适的模型（优先免费）' : '')}</small>
                        </span>
                        {m.multimodal ? (
                          <span className="model-vision-badge" title="支持图片输入（多模态）">多模态</span>
                        ) : null}
                        {m.billingType === 'PAID' ? (
                          <span className="model-paid" title="使用该模型会扣减你在五星AI岛的个人额度">付费</span>
                        ) : null}
                        {cost ? (
                          <span className="model-cost" aria-label={`费用：${COST[cost]}`}>
                            {'●'.repeat(cost)}
                            <i>{'●'.repeat(3 - cost)}</i> {COST[cost]}
                          </span>
                        ) : null}
                        {m.id === model ? <Icon name="check" /> : null}
                      </button>
                    );
                  })}
                  <div className="model-pop-more" aria-disabled="true">
                    {fivestar ? '模型在五星AI岛里配置和管理' : '更多模型即将接入'}
                  </div>
                </div>
              ) : null}
            </div>,
            document.body,
          )
        : null}
    </>
  );
}

/** 润色提示词：把粗略需求改写得更清楚；只在有内容时可用 */
export function PolishButton({ value, onPolished, className = 'polish-button' }: { value: string; onPolished: (text: string) => void; className?: string }) {
  const [busy, setBusy] = useState(false);
  const disabled = !value.trim() || busy;
  const label = busy ? '润色中…' : '润色';
  const run = async () => {
    if (disabled) return;
    setBusy(true);
    try {
      const r = await api.polish(value);
      onPolished(r.text);
      toast('已润色，可以再改改');
    } catch (err) {
      toast(errorMessage(err), 'error');
    } finally {
      setBusy(false);
    }
  };
  return (
    <span className="polish-wrap">
      <button
        type="button"
        className={className}
        aria-label={label}
        disabled={disabled}
        onClick={() => void run()}
      >
        <Icon name={busy ? 'refresh' : 'spark'} className={busy ? 'spinning' : ''} />
      </button>
      <span className="polish-tip" role="tooltip" aria-hidden="true">
        {label}
      </span>
    </span>
  );
}
