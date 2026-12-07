import { useEffect, useMemo, useRef, useState } from 'react';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import {
  api,
  errorMessage,
  type AccessLevel,
  type AppMenuDef,
  type AppRbacConfig,
  type AppRoleDef,
  type CloudPreset,
  type CloudRow,
  type CloudTableInfo,
  type SiteAccess,
  type TablePolicySummary,
} from '../api/client';
import { describeSiteGate, describeTablePolicy } from '../lib/cloudPolicyDisplay';
import { copyText, fmtDate, fmtTime } from '../lib/format';
import type { CloudDataSnapshotItem } from '../api/types';
import { Icon, type IconName } from '../lib/icons';
import { toast } from '../lib/store';
import { excelDate, parseCsv, parseXlsx, type Sheet } from '../lib/sheet';
import { Modal } from '../components/Modal';
import { Select } from '../components/Select';
import { EmployeePicker } from '../components/EmployeePicker';
import { EmptyState, ErrorState, LoadingState } from '../components/EmptyState';
import { confirmDialog } from '../components/ConfirmDialog';

const SYSTEM = ['id', 'created_by', 'created_by_name', 'created_at', 'updated_at', 'updated_by'];
const SYSTEM_LABEL: Record<string, string> = { id: 'ID', created_by_name: '提交人', created_at: '创建时间', updated_at: '更新时间' };
const HIDDEN = new Set(['created_by', 'updated_by']);
const PAGE = 50;

export const ACCESS_OPTIONS: { value: AccessLevel; label: string; hint: string }[] = [
  { value: 'public', label: '内网公开', hint: '公司内网打开链接就能用，不需要登录。适合看板、展示页、计算器' },
  { value: 'login', label: '员工登录', hint: '公司任意员工用统一账号登录后即可访问（无需开通 Pallas 创作平台权限）。适合申请、审批、个人数据' },
  { value: 'members', label: '指定人员', hint: '仅名单里的员工登录后可打开（支持任意公司 SSO 工号，无需开通 Pallas 创作平台权限）。适合敏感数据' },
];

const accessKey = (appId: string) => ['access', appId];
const consoleKey = (appId: string) => ['cloud-console', appId];

const splitLogins = (s: string) =>
  s
    .split(/[\s,，;；、]+/)
    .map((x) => x.trim())
    .filter(Boolean);

const EMPTY_RBAC: AppRbacConfig = { menus: [], roles: [], memberGrants: {} };
const MENU_KEY_RE = /^[a-z][a-z0-9_-]{0,47}$/;

const ROW_SCOPE_LABEL: Record<string, string> = {
  own: '仅本人数据',
  own_admin_read: '管理员可读全部',
  shared: '共享',
  admin_write: '仅管理员可写',
  anon_submit: '免登录提交',
  function_write: '仅云函数写入',
};

function normalizeRbac(raw?: AppRbacConfig | null): AppRbacConfig {
  if (!raw) return EMPTY_RBAC;
  const menus = Array.isArray(raw.menus)
    ? raw.menus.map((m) => ({
        key: (m.key ?? '').trim(),
        label: (m.label ?? '').trim(),
        ...(m.path ? { path: m.path.trim() } : {}),
        ...(m.description ? { description: m.description.trim() } : {}),
      }))
    : [];
  const roles = Array.isArray(raw.roles)
    ? raw.roles.map((r) => ({
        key: (r.key ?? '').trim(),
        label: (r.label ?? '').trim(),
        menus: Array.isArray(r.menus) ? [...new Set(r.menus)] : [],
      }))
    : [];
  const grants: AppRbacConfig['memberGrants'] = {};
  if (raw.memberGrants && typeof raw.memberGrants === 'object') {
    for (const login of Object.keys(raw.memberGrants).sort()) {
      const g = raw.memberGrants[login];
      const gm = Array.isArray(g?.menus) ? [...new Set(g.menus)].sort() : [];
      const gr = Array.isArray(g?.roles) ? [...new Set(g.roles)].sort() : [];
      if (gm.length || gr.length) grants[login] = { menus: gm, roles: gr };
    }
  }
  return { menus, roles, memberGrants: grants };
}

function mergeMenus(declared: AppMenuDef[] | undefined, custom: AppMenuDef[] | undefined): AppMenuDef[] {
  const map = new Map<string, AppMenuDef>();
  for (const m of declared ?? []) map.set(m.key, m);
  for (const m of custom ?? []) map.set(m.key, m);
  return [...map.values()];
}

function mergeRoles(declared: AppRoleDef[] | undefined, custom: AppRoleDef[] | undefined): AppRoleDef[] {
  const map = new Map<string, AppRoleDef>();
  for (const r of declared ?? []) map.set(r.key, r);
  for (const r of custom ?? []) map.set(r.key, r);
  return [...map.values()];
}

export interface AccessFormState {
  loading: boolean;
  error: boolean;
  dirty: boolean;
  level: AccessLevel;
  membersCount: number;
  save: () => Promise<SiteAccess>;
}

/** 发布访问设置：发布弹窗和数据控制台共用 */
/**
 * compact：发布弹窗里用，不显示说明和不一致警告，由发布弹窗通过 onBlocked 合成一条提示。
 * onBlocked：选中的访问级别下哪些表无法使用（需要登录身份），空数组表示可以发布。
 * onStateChange：向发布弹窗同步加载态、未保存状态与保存方法，避免未落库的权限选择被发布跳过。
 */
export function AccessForm({
  appId,
  compact = false,
  onBlocked,
  onStateChange,
  onAiConfigureRbac,
  aiBusy = false,
}: {
  appId: string;
  compact?: boolean;
  onBlocked?: (tables: string[], ssoAvailable: boolean, sources: string[]) => void;
  onStateChange?: (state: AccessFormState) => void;
  onAiConfigureRbac?: (instruction: string) => void;
  aiBusy?: boolean;
}) {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: accessKey(appId), queryFn: () => api.access(appId) });
  const [level, setLevel] = useState<AccessLevel>('public');
  const [members, setMembers] = useState('');
  const [admins, setAdmins] = useState('');
  const [rbac, setRbac] = useState<AppRbacConfig>(EMPTY_RBAC);
  const [aiRbacGoal, setAiRbacGoal] = useState('');
  const [showAdvancedManual, setShowAdvancedManual] = useState(false);
  const [newMenuKey, setNewMenuKey] = useState('');
  const [newMenuLabel, setNewMenuLabel] = useState('');
  const [newMenuPath, setNewMenuPath] = useState('');
  const [showRoles, setShowRoles] = useState(false);
  const [newRoleKey, setNewRoleKey] = useState('');
  const [newRoleLabel, setNewRoleLabel] = useState('');
  const [extraGrantLogin, setExtraGrantLogin] = useState('');
  const [rbacErr, setRbacErr] = useState('');
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  useEffect(() => {
    if (!q.data) return;
    setLevel(q.data.level);
    setMembers(q.data.members.join('\n'));
    setAdmins(q.data.admins.join('\n'));
    const nextRbac = normalizeRbac(q.data.rbac);
    setRbac(nextRbac);
    if (nextRbac.roles.length > 0 || (q.data.declaredRoles?.length ?? 0) > 0) setShowRoles(true);
  }, [q.data]);

  const a = q.data as SiteAccess | undefined;
  const rbacDirty = Boolean(a && JSON.stringify(normalizeRbac(rbac)) !== JSON.stringify(normalizeRbac(a.rbac)));
  const dirty = Boolean(a && (level !== a.level || members !== a.members.join('\n') || admins !== a.admins.join('\n') || rbacDirty));
  const memberList = useMemo(() => splitLogins(members), [members]);
  const adminList = useMemo(() => splitLogins(admins), [admins]);
  const declaredMenus = useMemo(() => a?.declaredMenus ?? [], [a?.declaredMenus]);
  const declaredMenuKeys = useMemo(() => new Set(declaredMenus.map((m) => m.key)), [declaredMenus]);
  const allMenus = useMemo(() => mergeMenus(declaredMenus, rbac.menus), [declaredMenus, rbac.menus]);
  const declaredRoles = useMemo(() => a?.declaredRoles ?? [], [a?.declaredRoles]);
  const declaredRoleKeys = useMemo(() => new Set(declaredRoles.map((r) => r.key)), [declaredRoles]);
  const allRoles = useMemo(() => mergeRoles(declaredRoles, rbac.roles), [declaredRoles, rbac.roles]);
  const tablePolicies: TablePolicySummary[] = useMemo(() => a?.tablePolicies ?? [], [a?.tablePolicies]);

  const matrixLogins = useMemo(() => {
    const set = new Set<string>();
    for (const m of memberList) set.add(m);
    for (const k of Object.keys(rbac.memberGrants)) set.add(k);
    return [...set];
  }, [memberList, rbac.memberGrants]);

  const menuLabelOf = (key: string) => allMenus.find((m) => m.key === key)?.label ?? key;

  const toggleMemberMenu = (login: string, menuKey: string) => {
    setRbac((prev) => {
      const cur = prev.memberGrants[login] ?? { menus: [], roles: [] };
      const has = cur.menus.includes(menuKey);
      const nextMenus = has ? cur.menus.filter((k) => k !== menuKey) : [...cur.menus, menuKey];
      const nextGrants = { ...prev.memberGrants };
      if (nextMenus.length || cur.roles.length) nextGrants[login] = { menus: nextMenus, roles: cur.roles };
      else delete nextGrants[login];
      return { ...prev, memberGrants: nextGrants };
    });
  };

  const toggleMemberRole = (login: string, roleKey: string) => {
    setRbac((prev) => {
      const cur = prev.memberGrants[login] ?? { menus: [], roles: [] };
      const has = cur.roles.includes(roleKey);
      const nextRoles = has ? cur.roles.filter((k) => k !== roleKey) : [...cur.roles, roleKey];
      const nextGrants = { ...prev.memberGrants };
      if (cur.menus.length || nextRoles.length) nextGrants[login] = { menus: cur.menus, roles: nextRoles };
      else delete nextGrants[login];
      return { ...prev, memberGrants: nextGrants };
    });
  };

  const setMemberAllMenus = (login: string, grantAll: boolean) => {
    setRbac((prev) => {
      const cur = prev.memberGrants[login] ?? { menus: [], roles: [] };
      const nextMenus = grantAll ? allMenus.map((m) => m.key) : [];
      const nextGrants = { ...prev.memberGrants };
      if (nextMenus.length || cur.roles.length) nextGrants[login] = { menus: nextMenus, roles: cur.roles };
      else delete nextGrants[login];
      return { ...prev, memberGrants: nextGrants };
    });
  };

  const addCustomMenu = () => {
    const key = newMenuKey.trim();
    const label = newMenuLabel.trim() || key;
    const path = newMenuPath.trim();
    if (!MENU_KEY_RE.test(key)) {
      setRbacErr('菜单标识需小写字母开头，仅含小写字母、数字、_ 或 -（如 menu1）');
      return;
    }
    if (allMenus.some((m) => m.key === key)) {
      setRbacErr(`菜单标识「${key}」已存在`);
      return;
    }
    setRbacErr('');
    setRbac((prev) => ({
      ...prev,
      menus: [...prev.menus, { key, label, ...(path ? { path } : {}) }],
    }));
    setNewMenuKey('');
    setNewMenuLabel('');
    setNewMenuPath('');
  };

  const removeCustomMenu = (key: string) => {
    setRbac((prev) => {
      const nextGrants: AppRbacConfig['memberGrants'] = {};
      for (const [login, g] of Object.entries(prev.memberGrants)) {
        const nextMenus = g.menus.filter((k) => k !== key);
        if (nextMenus.length || g.roles.length) nextGrants[login] = { menus: nextMenus, roles: g.roles };
      }
      return {
        menus: prev.menus.filter((m) => m.key !== key),
        roles: prev.roles.map((r) => ({ ...r, menus: r.menus.filter((k) => k !== key) })),
        memberGrants: nextGrants,
      };
    });
  };

  const addCustomRole = () => {
    const key = newRoleKey.trim();
    const label = newRoleLabel.trim() || key;
    if (!MENU_KEY_RE.test(key)) {
      setRbacErr('角色标识需小写字母开头，仅含小写字母、数字、_ 或 -（如 ops）');
      return;
    }
    if (allRoles.some((r) => r.key === key)) {
      setRbacErr(`角色标识「${key}」已存在`);
      return;
    }
    setRbacErr('');
    setRbac((prev) => ({
      ...prev,
      roles: [...prev.roles, { key, label, menus: [] }],
    }));
    setNewRoleKey('');
    setNewRoleLabel('');
  };

  const toggleRoleMenu = (roleKey: string, menuKey: string) => {
    setRbac((prev) => {
      const existsCustom = prev.roles.some((r) => r.key === roleKey);
      const baseRole = allRoles.find((r) => r.key === roleKey);
      if (!baseRole) return prev;
      const nextMenus = baseRole.menus.includes(menuKey)
        ? baseRole.menus.filter((m) => m !== menuKey)
        : [...baseRole.menus, menuKey];
      const nextRole: AppRoleDef = { ...baseRole, menus: nextMenus };
      return {
        ...prev,
        roles: existsCustom ? prev.roles.map((r) => (r.key === roleKey ? nextRole : r)) : [...prev.roles, nextRole],
      };
    });
  };

  const removeCustomRole = (roleKey: string) => {
    setRbac((prev) => {
      const nextGrants: AppRbacConfig['memberGrants'] = {};
      for (const [login, g] of Object.entries(prev.memberGrants)) {
        const nextRoles = g.roles.filter((k) => k !== roleKey);
        if (g.menus.length || nextRoles.length) nextGrants[login] = { menus: g.menus, roles: nextRoles };
      }
      return {
        ...prev,
        roles: prev.roles.filter((r) => r.key !== roleKey),
        memberGrants: nextGrants,
      };
    });
  };

  const addExtraGrantMember = () => {
    const login = extraGrantLogin.trim();
    if (!login) return;
    if (!/^[A-Za-z0-9._@-]{1,64}$/.test(login)) {
      setRbacErr('成员登录名格式不合法（仅允许字母、数字、. _ - @）');
      return;
    }
    setRbacErr('');
    if (!memberList.includes(login)) {
      setMembers((prev) => (prev.trim() ? `${prev.trim()}\n${login}` : login));
    }
    setExtraGrantLogin('');
  };

  const save = async (): Promise<SiteAccess> => {
    setBusy(true);
    setErr('');
    try {
      const next = await api.saveAccess(appId, {
        level,
        members: splitLogins(members),
        admins: splitLogins(admins),
        rbac: normalizeRbac(rbac),
      });
      qc.setQueryData(accessKey(appId), next);
      void qc.invalidateQueries({ queryKey: consoleKey(appId) });
      if (!compact) {
        toast(
          next.draftOnlySave
            ? '草稿访问与权限设置已保存（仅预览生效，发布/审批上线后对线上用户生效）。'
            : '访问与权限设置已保存。',
        );
      }
      return next;
    } catch (e) {
      setErr(errorMessage(e));
      throw e;
    } finally {
      setBusy(false);
    }
  };
  const saveRef = useRef(save);
  saveRef.current = save;

  useEffect(() => {
    onStateChange?.({
      loading: q.isLoading,
      error: Boolean(q.error),
      dirty,
      level,
      membersCount: memberList.length,
      save: () => saveRef.current(),
    });
  }, [q.isLoading, q.error, dirty, level, memberList.length, onStateChange]);

  if (q.isLoading) return <LoadingState label="正在读取访问设置…" />;
  if (q.error || !a) return <ErrorState message={errorMessage(q.error)} onRetry={() => q.refetch()} />;
  const sourcesNeedingLogin = a.sourcesNeedingLogin ?? [];
  const mismatchTables = level === 'public' && a.tablesNeedingLogin.length > 0;
  const mismatchSources = level === 'public' && sourcesNeedingLogin.length > 0;
  const mismatch = mismatchTables || mismatchSources;
  const grantedMemberCount = Object.values(rbac.memberGrants).filter((g) => g.menus.length > 0 || g.roles.length > 0).length;
  return (
    <>
    <BlockedReport
      tables={mismatchTables ? a.tablesNeedingLogin : []}
      sources={mismatchSources ? sourcesNeedingLogin : []}
      sso={a.ssoAvailable}
      onBlocked={onBlocked}
    />
    <div className={`cc-access ${compact ? 'is-compact' : ''}`}>
      {!compact && a.publishedAccess ? (
        <div
          style={{
            padding: '8px 12px',
            borderRadius: 8,
            border: `1px solid ${a.publishedAccess.hasDrift ? '#f59e0b' : '#cbd5e1'}`,
            background: a.publishedAccess.hasDrift ? '#fffbeb' : '#f8fafc',
            fontSize: 12,
            color: a.publishedAccess.hasDrift ? '#92400e' : '#475569',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            gap: 8,
            flexWrap: 'wrap',
          }}
        >
          <span>
            <b>草稿与线上已隔离：</b>
            线上当前按「{ACCESS_OPTIONS.find((o) => o.value === a.publishedAccess?.level)?.label ?? a.publishedAccess.level}」运行；
            {a.draftOnlySave
              ? ' 此处修改仅作用于草稿预览，提交发布审批/更新线上后才对线上用户生效。'
              : ' 如新建草稿版本或修改菜单角色权限，将不会干扰线上旧版用户。'}
          </span>
          {a.publishedAccess.hasDrift ? (
            <span
              style={{
                fontSize: 11,
                fontWeight: 600,
                padding: '1px 7px',
                borderRadius: 999,
                background: '#fef3c7',
                color: '#b45309',
              }}
            >
              草稿权限待发布
            </span>
          ) : null}
        </div>
      ) : null}
      {a.legacyReconcileAudit &&
      ((a.legacyReconcileAudit.manualReviewItems?.length ?? 0) > 0 ||
        (a.legacyReconcileAudit.pendingDiffs?.length ?? 0) > 0 ||
        (a.legacyReconcileAudit.verifiedBasis?.length ?? 0) > 0) ? (
        <div
          role="alert"
          style={{
            padding: '10px 12px',
            borderRadius: 9,
            border: `1px solid ${a.legacyReconcileAudit.requiresManualReview ? '#f59e0b' : '#38bdf8'}`,
            background: a.legacyReconcileAudit.requiresManualReview ? '#fffbeb' : '#f0f9ff',
            color: a.legacyReconcileAudit.requiresManualReview ? '#92400e' : '#0c4a6e',
            fontSize: 12,
            display: 'flex',
            flexDirection: 'column',
            gap: 6,
          }}
        >
          <b>
            老应用升级授权核对
            {a.legacyReconcileAudit.sameCodeVersionAccessChanged ? '（同代码版本控制台访问改动）' : '（已隔离草稿差异）'}
          </b>
          {a.legacyReconcileAudit.effectivePublished ? (
            <div style={{ fontSize: 11.5, background: 'rgba(255,255,255,0.65)', padding: '6px 8px', borderRadius: 6 }}>
              <b>当前线上实际生效：</b>
              级别 <code>{a.legacyReconcileAudit.effectivePublished.level}</code> · 成员（
              {a.legacyReconcileAudit.effectivePublished.members?.length ?? 0}）：
              {a.legacyReconcileAudit.effectivePublished.members?.length
                ? a.legacyReconcileAudit.effectivePublished.members.join('、')
                : '无'}
              {a.legacyReconcileAudit.effectivePublished.admins?.length
                ? ` · 管理员：${a.legacyReconcileAudit.effectivePublished.admins.join('、')}`
                : ''}
            </div>
          ) : null}
          {a.legacyReconcileAudit.verifiedBasis?.length ? (
            <div>
              <span style={{ fontWeight: 600, color: '#047857' }}>✓ 有历史依据已自动还原：</span>
              <ul style={{ margin: '2px 0 0', paddingLeft: 18, display: 'flex', flexDirection: 'column', gap: 2, color: '#065f46' }}>
                {a.legacyReconcileAudit.verifiedBasis.map((it, idx) => (
                  <li key={idx}>
                    <b>{it.title}</b>：{it.detail}
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
          {a.legacyReconcileAudit.pendingDiffs?.length ? (
            <div>
              <span style={{ fontWeight: 600 }}>⇄ 待确认差异（线上生效 vs 当前草稿）：</span>
              <ul style={{ margin: '2px 0 0', paddingLeft: 18, display: 'flex', flexDirection: 'column', gap: 2 }}>
                {a.legacyReconcileAudit.pendingDiffs.map((d, idx) => (
                  <li key={idx}>
                    <b>{d.label}</b>：线上「{d.effectivePublished}」 vs 草稿「{d.currentDraft}」
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
          {a.legacyReconcileAudit.manualReviewItems?.length ? (
            <div>
              <span style={{ fontWeight: 600 }}>⚠ 历史不足以还原，需人工核对：</span>
              <ul style={{ margin: '2px 0 0', paddingLeft: 18, display: 'flex', flexDirection: 'column', gap: 3 }}>
                {a.legacyReconcileAudit.manualReviewItems.map((it, idx) => (
                  <li key={idx}>
                    <b>{it.title}</b>：{it.detail}
                  </li>
                ))}
              </ul>
            </div>
          ) : null}
        </div>
      ) : null}
      <div className="cc-access-options" role="radiogroup" aria-label="谁能打开这个应用">
        {ACCESS_OPTIONS.map((o) => {
          const locked = o.value !== 'public' && !a.ssoAvailable;
          return (
            <button
              key={o.value}
              type="button"
              role="radio"
              aria-checked={level === o.value}
              className={level === o.value ? 'active' : ''}
              disabled={locked || busy}
              title={locked ? '当前环境还没有接入公司统一登录' : o.hint}
              onClick={() => setLevel(o.value)}
            >
              <b>
                <Icon name={o.value === 'public' ? 'globe' : 'lock'} />
                {o.label}
              </b>
              {compact ? null : <small>{o.hint}</small>}
            </button>
          );
        })}
      </div>
      {!a.ssoAvailable ? (
        <p className="cc-hint">当前环境尚未接入公司统一登录（SSO），暂仅支持「内网公开」；接入公司 SSO 后可自由选择「员工登录」或「指定人员」。</p>
      ) : null}
      {level === 'members' ? (
        <div className="cc-field">
          <span>可以打开的人（从公司员工目录搜索添加）</span>
          <EmployeePicker value={memberList} onChange={(next) => setMembers(next.join('\n'))} disabled={busy} />
          <small className="cc-hint">支持选择未开通 Pallas 创作平台权限的公司员工；对方通过公司统一认证后仅可访问本应用，无法进入 Pallas 创作平台。</small>
        </div>
      ) : null}
      {!compact || level !== 'public' ? (
        <div className="cc-field">
          <span>应用管理员（默认拥有全部菜单和数据管理权限）</span>
          <EmployeePicker value={adminList} onChange={(next) => setAdmins(next.join('\n'))} disabled={busy} />
          <small className="cc-hint">
            {a.author
              ? `应用作者 ${a.author.realName ? `${a.author.realName}（${a.author.loginName}）` : a.author.loginName} 默认为管理员；此处可额外添加协作管理员。`
              : '应用作者默认为管理员；此处可额外添加协作管理员。'}
          </small>
        </div>
      ) : null}
      {compact && (allMenus.length > 0 || grantedMemberCount > 0) ? (
        <p className="cc-hint" style={{ marginTop: 2 }}>
          <Icon name="lock" /> 已配置 {allMenus.length} 个功能菜单 · {grantedMemberCount} 位成员菜单授权（可在「云服务 → 访问与登录」细调成员×菜单矩阵）。
        </p>
      ) : null}
      {!compact ? (
        <div
          style={{
            marginTop: 8,
            padding: 14,
            borderRadius: 10,
            border: '1px solid var(--st-line)',
            background: 'var(--st-raised)',
            display: 'flex',
            flexDirection: 'column',
            gap: 12,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: 8 }}>
              <Icon name="lock" />
              <b style={{ fontSize: 13, color: 'var(--st-ink)' }}>菜单与数据权限</b>
              <span
                style={{
                  fontSize: 11,
                  padding: '1px 7px',
                  borderRadius: 999,
                  background: 'var(--st-accent-softer)',
                  color: 'var(--st-accent-ink)',
                }}
              >
                {allMenus.length} 个菜单
              </span>
            </div>
            <div style={{ display: 'flex', alignItems: 'center', gap: 6 }}>
              {allRoles.length > 0 ? (
                <button
                  type="button"
                  className="subtle-button"
                  style={{ fontSize: 11, padding: '3px 8px' }}
                  onClick={() => setShowRoles((v) => !v)}
                >
                  {showRoles ? '收起角色组' : `角色组（${allRoles.length}）`}
                </button>
              ) : null}
              <button
                type="button"
                className="subtle-button"
                style={{ fontSize: 11, padding: '3px 8px' }}
                onClick={() => setShowAdvancedManual((v) => !v)}
              >
                {showAdvancedManual ? '收起高级手动配置' : '高级手动配置'}
              </button>
            </div>
          </div>
          <p className="cc-hint" style={{ margin: 0 }}>
            按角色和菜单控制页面可见性与对应数据表/云函数的接口权限（服务端接口层强制执行；作者与管理员自动拥有全部权限）。
          </p>

          {/* AI 自动梳理菜单、角色与数据权限（业务人员免手写 key） */}
          {onAiConfigureRbac ? (
            <div
              style={{
                padding: '10px 12px',
                borderRadius: 9,
                border: '1px solid #c7d2fe',
                background: 'linear-gradient(135deg, #eef2ff 0%, #f8fafc 100%)',
                display: 'flex',
                flexDirection: 'column',
                gap: 8,
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                <b style={{ fontSize: 12.5, color: '#312e81' }}>
                  <Icon name="spark" /> 让 AI 自动梳理并配置菜单、角色与数据权限（无需手动填 key）
                </b>
                <span style={{ fontSize: 11, color: '#4338ca' }}>自动写入 cloud/policies.json 并联动页面导航</span>
              </div>
              <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', alignItems: 'center' }}>
                <input
                  aria-label="用自然语言描述权限规则"
                  placeholder="直接描述分工，如：报修人只能看自己的单，维修员处理分给自己的单，主管看部门汇总（留空则自动识别现有页面模块）"
                  value={aiRbacGoal}
                  disabled={busy || aiBusy}
                  onChange={(e) => setAiRbacGoal(e.target.value)}
                  onKeyDown={(e) => {
                    if (e.key === 'Enter' && !busy && !aiBusy) {
                      e.preventDefault();
                      onAiConfigureRbac(aiRbacGoal.trim());
                      setAiRbacGoal('');
                    }
                  }}
                  style={{
                    flex: '1 1 320px',
                    border: '1px solid #c7d2fe',
                    borderRadius: 7,
                    padding: '6px 10px',
                    fontSize: 12,
                    background: '#ffffff',
                    color: '#0f172a',
                  }}
                />
                <button
                  type="button"
                  className="primary-button"
                  style={{ fontSize: 12, padding: '6px 12px', whiteSpace: 'nowrap' }}
                  disabled={busy || aiBusy}
                  onClick={() => {
                    onAiConfigureRbac(aiRbacGoal.trim());
                    setAiRbacGoal('');
                  }}
                >
                  <Icon name="spark" />
                  {aiBusy ? 'AI 配置中…' : allMenus.length ? '让 AI 调整权限规则' : '让 AI 自动配置权限'}
                </button>
              </div>
            </div>
          ) : null}

          {/* 菜单定义列表（自动检测优先；手动添加收纳至高级手动配置） */}
          <div style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
            <span style={{ fontSize: 11, fontWeight: 500, color: 'var(--st-muted)' }}>已识别的应用菜单</span>
            {allMenus.length ? (
              <div style={{ display: 'flex', flexWrap: 'wrap', gap: 6 }}>
                {allMenus.map((m) => {
                  const isDeclared = declaredMenuKeys.has(m.key);
                  return (
                    <span
                      key={m.key}
                      title={m.description || m.path || m.key}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: 6,
                        padding: '4px 8px',
                        borderRadius: 8,
                        border: '1px solid var(--st-line)',
                        background: 'var(--st-bg)',
                        fontSize: 12,
                        color: 'var(--st-ink-2)',
                      }}
                    >
                      <b>{m.label}</b>
                      <code style={{ fontSize: 11, color: 'var(--st-muted)' }}>{m.key}</code>
                      {m.path ? <small style={{ fontSize: 11, color: 'var(--st-faint)' }}>{m.path}</small> : null}
                      {isDeclared ? (
                        <small
                          style={{
                            fontSize: 10,
                            padding: '0 5px',
                            borderRadius: 4,
                            background: 'var(--st-accent-softer)',
                            color: 'var(--st-accent-ink)',
                          }}
                        >
                          AI 自动声明
                        </small>
                      ) : (
                        <button
                          type="button"
                          aria-label={`删除自定义菜单 ${m.label}`}
                          disabled={busy}
                          onClick={() => removeCustomMenu(m.key)}
                          style={{ fontSize: 12, color: 'var(--st-muted)', padding: '0 2px', lineHeight: 1 }}
                        >
                          ×
                        </button>
                      )}
                    </span>
                  );
                })}
              </div>
            ) : (
              <p className="cc-hint" style={{ margin: 0 }}>
                当前应用尚未拆分菜单权限。点击上方「让 AI 自动配置权限」，AI 会自动分析页面模块、声明菜单与角色并配置数据表行级隔离；如需自行填写标识，可展开右上角「高级手动配置」。
              </p>
            )}
            {showAdvancedManual ? (
              <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', alignItems: 'center', marginTop: 4 }}>
                <input
                  aria-label="自定义菜单标识"
                  placeholder="标识（如 menu1）"
                  value={newMenuKey}
                  disabled={busy}
                  onChange={(e) => setNewMenuKey(e.target.value)}
                  style={{ width: 130, border: '1px solid var(--st-line)', borderRadius: 7, padding: '5px 8px', fontSize: 12, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                />
                <input
                  aria-label="自定义菜单名称"
                  placeholder="名称（如 菜单1）"
                  value={newMenuLabel}
                  disabled={busy}
                  onChange={(e) => setNewMenuLabel(e.target.value)}
                  style={{ width: 140, border: '1px solid var(--st-line)', borderRadius: 7, padding: '5px 8px', fontSize: 12, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                />
                <input
                  aria-label="自定义菜单路径"
                  placeholder="路径选填（如 /menu1）"
                  value={newMenuPath}
                  disabled={busy}
                  onChange={(e) => setNewMenuPath(e.target.value)}
                  style={{ width: 150, border: '1px solid var(--st-line)', borderRadius: 7, padding: '5px 8px', fontSize: 12, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                />
                <button type="button" className="subtle-button" disabled={busy || !newMenuKey.trim()} onClick={addCustomMenu}>
                  <Icon name="plus" /> 添加菜单
                </button>
              </div>
            ) : null}
          </div>

          {/* 可选角色组配置 */}
          {showRoles || showAdvancedManual ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8, paddingTop: 8, borderTop: '1px dashed var(--st-line)' }}>
              <span style={{ fontSize: 11, fontWeight: 500, color: 'var(--st-muted)' }}>角色组（批量授予一组菜单）</span>
              {allRoles.map((r) => {
                const isCustom = !declaredRoleKeys.has(r.key);
                return (
                  <div
                    key={r.key}
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: 10,
                      flexWrap: 'wrap',
                      padding: '6px 10px',
                      borderRadius: 8,
                      background: 'var(--st-bg)',
                      border: '1px solid var(--st-line)',
                      fontSize: 12,
                    }}
                  >
                    <b>{r.label}</b>
                    <code style={{ fontSize: 11, color: 'var(--st-muted)' }}>{r.key}</code>
                    <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap', flex: 1 }}>
                      {allMenus.map((m) => (
                        <label key={m.key} style={{ display: 'inline-flex', alignItems: 'center', gap: 4, cursor: 'pointer', fontSize: 11.5 }}>
                          <input
                            type="checkbox"
                            disabled={busy}
                            checked={r.menus.includes(m.key)}
                            onChange={() => toggleRoleMenu(r.key, m.key)}
                          />
                          {m.label}
                        </label>
                      ))}
                    </div>
                    {isCustom ? (
                      <button type="button" className="cc-link" disabled={busy} onClick={() => removeCustomRole(r.key)}>
                        删除
                      </button>
                    ) : null}
                  </div>
                );
              })}
              {showAdvancedManual ? (
                <div style={{ display: 'flex', gap: 6, flexWrap: 'wrap', alignItems: 'center' }}>
                  <input
                    aria-label="自定义角色标识"
                    placeholder="角色 key（如 ops）"
                    value={newRoleKey}
                    disabled={busy}
                    onChange={(e) => setNewRoleKey(e.target.value)}
                    style={{ width: 140, border: '1px solid var(--st-line)', borderRadius: 7, padding: '5px 8px', fontSize: 12, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                  />
                  <input
                    aria-label="自定义角色名称"
                    placeholder="角色名称（如 运营专员）"
                    value={newRoleLabel}
                    disabled={busy}
                    onChange={(e) => setNewRoleLabel(e.target.value)}
                    style={{ width: 160, border: '1px solid var(--st-line)', borderRadius: 7, padding: '5px 8px', fontSize: 12, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                  />
                  <button type="button" className="subtle-button" disabled={busy || !newRoleKey.trim()} onClick={addCustomRole}>
                    <Icon name="plus" /> 添加角色
                  </button>
                </div>
              ) : null}
            </div>
          ) : null}

          {rbacErr ? (
            <p className="inline-error" role="alert" style={{ margin: 0 }}>
              {rbacErr}
            </p>
          ) : null}

          {/* 成员 × 菜单 权限矩阵 */}
          {allMenus.length > 0 ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 8, paddingTop: 8, borderTop: '1px dashed var(--st-line)' }}>
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8, flexWrap: 'wrap' }}>
                <span style={{ fontSize: 11, fontWeight: 500, color: 'var(--st-muted)' }}>成员 × 菜单授权矩阵</span>
                {level !== 'members' ? (
                  <div style={{ display: 'inline-flex', gap: 6, alignItems: 'center' }}>
                    <input
                      aria-label="添加待授权员工登录名"
                      placeholder="输入员工登录名（如 zhangsan）"
                      value={extraGrantLogin}
                      disabled={busy}
                      onChange={(e) => setExtraGrantLogin(e.target.value)}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter') {
                          e.preventDefault();
                          addExtraGrantMember();
                        }
                      }}
                      style={{ width: 190, border: '1px solid var(--st-line)', borderRadius: 7, padding: '4px 8px', fontSize: 11.5, background: 'var(--st-bg)', color: 'var(--st-ink)' }}
                    />
                    <button type="button" className="subtle-button" style={{ fontSize: 11, padding: '4px 8px' }} disabled={busy || !extraGrantLogin.trim()} onClick={addExtraGrantMember}>
                      添加成员
                    </button>
                  </div>
                ) : null}
              </div>
              {matrixLogins.length > 0 ? (
                <div style={{ overflowX: 'auto', border: '1px solid var(--st-line)', borderRadius: 8, background: 'var(--st-bg)' }}>
                  <table className="cc-grid" aria-label="成员菜单权限矩阵">
                    <thead>
                      <tr>
                        <th>成员</th>
                        {allMenus.map((m) => (
                          <th key={m.key} style={{ textAlign: 'center' }}>
                            <div>{m.label}</div>
                            <small style={{ fontWeight: 400, color: 'var(--st-faint)' }}>{m.key}</small>
                          </th>
                        ))}
                        {allRoles.length > 0 ? <th>角色</th> : null}
                        <th style={{ textAlign: 'right' }}>快捷</th>
                      </tr>
                    </thead>
                    <tbody>
                      {matrixLogins.map((login) => {
                        const grant = rbac.memberGrants[login] ?? { menus: [], roles: [] };
                        const inheritedMenus = new Set<string>();
                        for (const rk of grant.roles) {
                          const rd = allRoles.find((r) => r.key === rk);
                          for (const mk of rd?.menus ?? []) inheritedMenus.add(mk);
                        }
                        const isAdminMember = adminList.some((x) => x.toLowerCase() === login.toLowerCase());
                        const allChecked = allMenus.every((m) => grant.menus.includes(m.key));
                        return (
                          <tr key={login}>
                            <td>
                              <code>{login}</code>
                              {isAdminMember ? (
                                <small
                                  style={{
                                    marginLeft: 6,
                                    fontSize: 10,
                                    padding: '1px 5px',
                                    borderRadius: 4,
                                    background: 'var(--st-accent-softer)',
                                    color: 'var(--st-accent-ink)',
                                  }}
                                >
                                  管理员（全部）
                                </small>
                              ) : null}
                            </td>
                            {allMenus.map((m) => {
                              const direct = grant.menus.includes(m.key);
                              const viaRole = !direct && inheritedMenus.has(m.key);
                              return (
                                <td key={m.key} style={{ textAlign: 'center' }}>
                                  <input
                                    type="checkbox"
                                    aria-label={`${login} - ${m.label}`}
                                    disabled={busy || isAdminMember}
                                    checked={isAdminMember || direct || viaRole}
                                    title={isAdminMember ? '管理员默认拥有全部菜单' : viaRole ? '已通过角色继承该菜单' : undefined}
                                    onChange={() => toggleMemberMenu(login, m.key)}
                                  />
                                </td>
                              );
                            })}
                            {allRoles.length > 0 ? (
                              <td>
                                <div style={{ display: 'flex', gap: 4, flexWrap: 'wrap' }}>
                                  {allRoles.map((r) => {
                                    const active = grant.roles.includes(r.key);
                                    return (
                                      <button
                                        key={r.key}
                                        type="button"
                                        disabled={busy || isAdminMember}
                                        onClick={() => toggleMemberRole(login, r.key)}
                                        style={{
                                          fontSize: 11,
                                          padding: '1px 6px',
                                          borderRadius: 999,
                                          border: '1px solid ' + (active ? 'var(--st-accent)' : 'var(--st-line)'),
                                          background: active ? 'var(--st-accent-softer)' : 'transparent',
                                          color: active ? 'var(--st-accent-ink)' : 'var(--st-muted)',
                                        }}
                                      >
                                        {r.label}
                                      </button>
                                    );
                                  })}
                                </div>
                              </td>
                            ) : null}
                            <td style={{ textAlign: 'right', whiteSpace: 'nowrap' }}>
                              {!isAdminMember ? (
                                <button
                                  type="button"
                                  className="cc-link"
                                  style={{ padding: '2px 6px' }}
                                  disabled={busy}
                                  onClick={() => setMemberAllMenus(login, !allChecked)}
                                >
                                  {allChecked ? '清空' : '全选'}
                                </button>
                              ) : (
                                <small style={{ color: 'var(--st-faint)' }}>默认全部</small>
                              )}
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              ) : (
                <p className="cc-hint" style={{ margin: 0 }}>
                  {level === 'members'
                    ? '先在上方「可以打开的人」添加成员（如 zhangsan、lisi），即可在此勾选每人可访问的菜单。'
                    : '在右上角输入员工登录名后，即可为其配置单独的菜单权限（并在顶部「预览身份」里逐一切换预览验证）。'}
                </p>
              )}
            </div>
          ) : null}

          {/* 数据表菜单门禁 + 行级隔离摘要 */}
          {tablePolicies.length > 0 ? (
            <div style={{ display: 'flex', flexDirection: 'column', gap: 6, paddingTop: 8, borderTop: '1px dashed var(--st-line)' }}>
              <span style={{ fontSize: 11, fontWeight: 500, color: 'var(--st-muted)' }}>数据表菜单门禁与行级范围（服务端接口层强制执行）</span>
              <div style={{ display: 'flex', flexDirection: 'column', gap: 5 }}>
                {tablePolicies.map((tp) => {
                  const gates = [...new Set([...(tp.allowMenus ?? []), ...(tp.readMenus ?? []), ...(tp.writeMenus ?? [])])];
                  const scopeText = ROW_SCOPE_LABEL[tp.preset] ?? tp.preset;
                  return (
                    <div
                      key={tp.table}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: 8,
                        flexWrap: 'wrap',
                        padding: '6px 10px',
                        borderRadius: 8,
                        background: 'var(--st-bg)',
                        border: '1px solid var(--st-line)',
                        fontSize: 12,
                      }}
                    >
                      <code style={{ fontWeight: 600, color: 'var(--st-ink)' }}>{tp.table}</code>
                      <div style={{ display: 'flex', alignItems: 'center', gap: 6, flexWrap: 'wrap' }}>
                        {gates.length ? (
                          <span
                            style={{
                              fontSize: 11,
                              padding: '1px 7px',
                              borderRadius: 999,
                              background: 'var(--st-accent-softer)',
                              color: 'var(--st-accent-ink)',
                            }}
                          >
                            菜单：{gates.map(menuLabelOf).join('、')}
                          </span>
                        ) : (
                          <span style={{ fontSize: 11, color: 'var(--st-faint)' }}>不限菜单</span>
                        )}
                        <span
                          style={{
                            fontSize: 11,
                            padding: '1px 7px',
                            borderRadius: 999,
                            background: tp.preset === 'own' || tp.preset === 'own_admin_read' ? '#fff4e5' : '#f1f5f9',
                            color: tp.preset === 'own' || tp.preset === 'own_admin_read' ? '#b45309' : '#475569',
                          }}
                        >
                          {scopeText}
                        </span>
                        {tp.ownerField ? (
                          <span style={{ fontSize: 11, color: 'var(--st-muted)' }}>归属字段：{tp.ownerField}</span>
                        ) : null}
                      </div>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : null}
        </div>
      ) : null}
      {mismatch && !compact ? (
        <p className="cc-warn" role="alert">
          <Icon name="alert" />
          {mismatchTables
            ? `数据表 ${a.tablesNeedingLogin.join('、')} 需要知道是谁在用，「内网公开」时无法发布。请改成「员工登录」或「指定人员」，或在数据控制台调整这些表的权限。`
            : ''}
          {mismatchTables && mismatchSources ? ' ' : ''}
          {mismatchSources
            ? `数据源 ${sourcesNeedingLogin.join('、')} 按当前登录员工身份鉴权，「内网公开」时无法发布。请改成「员工登录」或「指定人员」。`
            : ''}
        </p>
      ) : null}
      {err ? (
        <p className="inline-error" role="alert">
          {err}
        </p>
      ) : null}
      {dirty && !compact ? (
        <div className="cc-access-save">
          <button className="primary-button" disabled={busy} onClick={() => void save().catch(() => undefined)}>
            {busy ? '正在保存…' : '保存访问与权限设置'}
          </button>
        </div>
      ) : null}
      {dirty && compact ? (
        <p className="cc-hint" style={{ marginTop: 6 }}>
          点击「确认发布」时将先保存此访问范围，保存失败会自动暂停发布。
        </p>
      ) : null}
    </div>
    </>
  );
}

function BlockedReport({
  tables,
  sources,
  sso,
  onBlocked,
}: {
  tables: string[];
  sources: string[];
  sso: boolean;
  onBlocked?: (tables: string[], sso: boolean, sources: string[]) => void;
}) {
  const tKey = tables.join(',');
  const sKey = sources.join(',');
  useEffect(
    () => onBlocked?.(tKey ? tKey.split(',') : [], sso, sKey ? sKey.split(',') : []),
    [tKey, sKey, sso, onBlocked],
  );
  return null;
}

type Section = 'db' | 'files' | 'functions' | 'access';
const NAV: [Section, string, IconName][] = [
  ['db', '数据库', 'database'],
  ['files', '文件存储', 'folder'],
  ['functions', '云函数', 'code'],
  ['access', '访问与登录', 'lock'],
];

function fmtDbBytes(bytes: number) {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 KB';
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(bytes >= 100 * 1024 ? 0 : 1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(bytes >= 100 * 1024 * 1024 ? 1 : 2)} MB`;
}

/** 数据控制台（云服务已启用时，对照 WorkBuddy）：左侧分区导航；各能力在各自视图内独立开关 */
export function CloudConsole({
  appId,
  onDisable,
  disabling,
  onEnableCloud,
  onEnableStorage,
  onDisableStorage,
  initialSection,
  initialDbTab,
  onAiConfigureRbac,
  aiBusy,
}: {
  appId: string;
  onDisable: () => void;
  disabling: boolean;
  onEnableCloud: () => void;
  onEnableStorage: () => void;
  onDisableStorage: () => void;
  initialSection?: Section;
  initialDbTab?: 'data' | 'policy' | 'snapshots';
  onAiConfigureRbac?: (instruction: string) => void;
  aiBusy?: boolean;
}) {
  const [section, setSection] = useState<Section>(initialSection ?? 'db');
  const [dbTab, setDbTab] = useState<'data' | 'policy' | 'snapshots'>(initialDbTab ?? 'data');
  const ov = useQuery({ queryKey: consoleKey(appId), queryFn: () => api.consoleOverview(appId) });
  const acc = useQuery({ queryKey: accessKey(appId), queryFn: () => api.access(appId) });
  const accessLevel = acc.data?.level;
  const siteGate = describeSiteGate(accessLevel);
  const [table, setTable] = useState<string | null>(null);
  const tables = ov.data?.tables ?? [];
  const cloudOn = ov.data?.cloudEnabled ?? false;
  const storageOn = ov.data?.storageEnabled ?? false;
  const dbQuota = ov.data?.dbQuota;
  const current = tables.find((t) => t.name === table) ?? tables[0] ?? null;
  const initForApp = useRef<string | null>(null);
  useEffect(() => {
    if (initialSection) setSection(initialSection);
  }, [initialSection]);
  useEffect(() => {
    if (initialDbTab) setDbTab(initialDbTab);
  }, [initialDbTab]);
  useEffect(() => {
    if (!ov.data || initForApp.current === appId) return;
    initForApp.current = appId;
    if (!initialSection) setSection(ov.data.cloudEnabled ? 'db' : 'files');
  }, [appId, ov.data, initialSection]);
  return (
    <div className="cc cc-layout">
      <nav className="cc-nav" aria-label="云服务">
        {NAV.map(([v, label, icon]) => {
          const isOn = v === 'db' ? cloudOn : v === 'files' ? storageOn : v === 'functions' ? cloudOn : null;
          return (
            <button
              key={v}
              type="button"
              aria-current={section === v ? 'page' : undefined}
              className={section === v ? 'active' : ''}
              onClick={() => setSection(v)}
            >
              <Icon name={icon} />
              <span className="cc-nav-label">{label}</span>
              {isOn !== null ? (
                <i
                  className={`cc-nav-dot ${isOn ? 'is-on' : ''}`}
                  title={isOn ? '已启用' : '未开通'}
                  aria-label={isOn ? '已启用' : '未开通'}
                />
              ) : null}
            </button>
          );
        })}
        <span className="cc-spacer" />
        {cloudOn ? (
          <button type="button" className="cc-link" disabled={disabling} onClick={onDisable}>
            {disabling ? '正在关闭…' : '关闭云数据库'}
          </button>
        ) : null}
      </nav>
      <section className="cc-main">
        {ov.isLoading ? (
          <LoadingState label="正在读取数据…" />
        ) : ov.error ? (
          <ErrorState message={errorMessage(ov.error)} onRetry={() => ov.refetch()} />
        ) : section === 'db' ? (
          !cloudOn ? (
            <div className="cc-capability-off">
              <div className="cc-capability-ico">
                <Icon name="database" />
              </div>
              <h3>尚未开通云数据库</h3>
              <p>当前应用仅开通了独立文件存储，不创建数据库 Schema。需要结构化数据表、多端读写或行级权限时，可随时按需开通。</p>
              <button type="button" className="primary-button" disabled={disabling} onClick={onEnableCloud}>
                <Icon name="cloud" /> 让 AI 设计表结构并开通
              </button>
            </div>
          ) : (
            <>
              <div className="cc-subtabs" role="tablist" aria-label="数据库">
                {([['data', '数据'], ['policy', '权限'], ['snapshots', '数据快照（恢复业务数据）']] as const).map(([v, label]) => (
                  <button key={v} type="button" role="tab" aria-selected={dbTab === v} className={dbTab === v ? 'active' : ''} onClick={() => setDbTab(v)}>
                    {label}
                  </button>
                ))}
                {dbQuota ? (
                  <div className={`cc-db-quota is-${dbQuota.status}`} title={`单表上限 ${dbQuota.maxRowsPerTable.toLocaleString()} 行，单条记录上限 ${Math.round(dbQuota.maxRowBytes / 1024)} KB`}>
                    <span className="cc-db-quota-text">
                      容量 {fmtDbBytes(dbQuota.usedBytes)} / {dbQuota.quotaMb} MB
                    </span>
                    <span className="cc-db-quota-track" aria-hidden="true">
                      <i style={{ width: `${Math.min(100, Math.max(dbQuota.usedBytes > 0 ? 2 : 0, dbQuota.usagePercent))}%` }} />
                    </span>
                    <span className="cc-db-quota-meta">
                      单表上限 {dbQuota.maxRowsPerTable.toLocaleString()} 行 · 单行 ≤ {Math.round(dbQuota.maxRowBytes / 1024)} KB
                    </span>
                  </div>
                ) : null}
              </div>
              {dbQuota?.writeBlocked ? (
                <div className="cc-db-quota-alert is-blocked" role="alert">
                  <Icon name="alert" />
                  <div>
                    <b>{dbQuota.blockedByAdmin ? '数据库写入已被管理员限制' : '数据库容量已达上限，写入已自动暂停'}</b>
                    <p>
                      {dbQuota.blockedReason || '当前应用暂不允许新增或修改记录。'}
                      {dbQuota.blockedByAdmin ? ' 如需恢复请联系平台管理员。' : ' 删除无用记录或点击「清空数据」降至 90% 以下后将自动恢复写入，也可联系管理员扩容。'}
                    </p>
                  </div>
                </div>
              ) : dbQuota?.status === 'warning' ? (
                <div className="cc-db-quota-alert is-warn" role="status">
                  <Icon name="alert" />
                  <span>
                    当前数据库占用已达 {dbQuota.usagePercent}%（{fmtDbBytes(dbQuota.usedBytes)} / {dbQuota.quotaMb} MB），建议及时清理历史测试数据或联系管理员扩容。
                  </span>
                </div>
              ) : null}
              {!tables.length ? (
                <EmptyState icon="database" title="还没有数据表" desc="让 AI 按应用设计表结构，任务成功后会自动建表。" />
              ) : dbTab === 'data' && current ? (
                <TableView key={current.name} appId={appId} table={current} tables={tables} counts={ov.data!.counts} onPick={setTable} presets={ov.data!.presets} accessLevel={accessLevel} />
              ) : dbTab === 'snapshots' ? (
                <DataSnapshotsView appId={appId} currentCounts={ov.data!.counts} />
              ) : (
                <div className="cc-section">
                  <div className="cc-policy-note" style={{ marginTop: 0, marginBottom: 10 }}>
                    <Icon name="lock" />
                    <div style={{ flex: 1 }}>
                      <b>{siteGate.title}</b>
                      <p>
                        {siteGate.desc}{' '}
                        <button type="button" className="cc-link" style={{ padding: 0, marginLeft: 4 }} onClick={() => setSection('access')}>
                          调整访问与登录 →
                        </button>
                      </p>
                    </div>
                  </div>
                  <div className="cc-presets">
                    {tables.map((t) => (
                      <PresetRow key={t.name} table={t} presets={ov.data!.presets} accessLevel={accessLevel} />
                    ))}
                  </div>
                  <div className="cc-policy-note">
                    <Icon name="lock" />
                    <div>
                      <b>平台接口层强制执行（页面代码绕不过去）</b>
                      <p>
                        为避免手动切换导致页面按钮与接口权限不一致，数据表权限统一由 Pallas 按业务需求自动维护。如需调整表内隔离方式（例如改为「每人只看和改自己的」或「自己提交，管理员看全部」），直接在左侧对话告诉 Pallas 即可。
                      </p>
                    </div>
                  </div>
                </div>
              )}
            </>
          )
        ) : section === 'files' ? (
          <StorageManager
            appId={appId}
            mode="web"
            enabled={storageOn}
            busy={disabling}
            onEnable={onEnableStorage}
            onDisable={onDisableStorage}
          />
        ) : section === 'functions' ? (
          !cloudOn ? (
            <div className="cc-capability-off">
              <div className="cc-capability-ico">
                <Icon name="code" />
              </div>
              <h3>尚未开通云函数</h3>
              <p>Deno 云函数随云数据库一起提供，用于审批流转、多表事务与定时触发器等服务端逻辑。</p>
              <button type="button" className="primary-button" disabled={disabling} onClick={onEnableCloud}>
                <Icon name="cloud" /> 让 AI 设计表结构并开通
              </button>
            </div>
          ) : (
            <FunctionsView appId={appId} />
          )
        ) : (
          <div className="cc-section">
            <h3>谁能打开这个应用</h3>
            <AccessForm appId={appId} onAiConfigureRbac={onAiConfigureRbac} aiBusy={aiBusy} />
          </div>
        )}
      </section>
    </div>
  );
}

const SNAP_KIND_LABEL: Record<string, string> = {
  manual: '手动备份',
  pre_publish: '发布前自动备份',
  pre_rollback: '线上切回前备份',
  pre_restore: '数据恢复前备份',
};

function DataSnapshotsView({ appId, currentCounts }: { appId: string; currentCounts: Record<string, number> }) {
  const qc = useQueryClient();
  const q = useQuery({ queryKey: ['cloud-snapshots', appId], queryFn: () => api.consoleSnapshots(appId) });
  const [label, setLabel] = useState('');
  const [creating, setCreating] = useState(false);
  const [restoreTarget, setRestoreTarget] = useState<CloudDataSnapshotItem | null>(null);
  const [restoring, setRestoring] = useState(false);
  const [err, setErr] = useState('');
  const [restoreAbortedReason, setRestoreAbortedReason] = useState('');

  const items = q.data?.items ?? [];
  const currentTotal = Object.values(currentCounts).reduce((s, n) => s + (Number(n) || 0), 0);

  const createSnapshot = async () => {
    setCreating(true);
    setErr('');
    setRestoreAbortedReason('');
    try {
      await api.createConsoleSnapshot(appId, label.trim() || undefined);
      setLabel('');
      await qc.invalidateQueries({ queryKey: ['cloud-snapshots', appId] });
      toast('已创建当前云表业务数据快照。');
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setCreating(false);
    }
  };

  const confirmRestore = async () => {
    if (!restoreTarget) return;
    setRestoring(true);
    setErr('');
    setRestoreAbortedReason('');
    try {
      const res = await api.restoreConsoleSnapshot(appId, restoreTarget.id);
      await Promise.all([
        qc.invalidateQueries({ queryKey: ['cloud-snapshots', appId] }),
        qc.invalidateQueries({ queryKey: consoleKey(appId) }),
        qc.invalidateQueries({ queryKey: ['cloud-rows', appId] }),
      ]);
      toast(`已从「${res.snapshotLabel}」恢复 ${res.restoredTotal} 条业务记录（代码版本与权限规则未改动）。`);
      setRestoreTarget(null);
    } catch (e) {
      const msg = errorMessage(e);
      setRestoreAbortedReason(msg);
      toast(`没有执行恢复：${msg}`, 'error');
    } finally {
      setRestoring(false);
    }
  };

  return (
    <div className="cc-section" style={{ display: 'flex', flexDirection: 'column', gap: 12 }}>
      <div
        style={{
          padding: '10px 12px',
          borderRadius: 9,
          border: '1px solid #cbd5e1',
          background: '#f8fafc',
          fontSize: 12,
          color: '#334155',
          lineHeight: 1.55,
        }}
      >
        <b>操作类型：恢复业务数据（与「恢复到编辑区」「将线上切回旧版」严格分离）</b>
        <div>
          此处仅备份和回退云数据库中的业务记录，<b>不会改动草稿或线上代码版本、字段声明与权限规则</b>。每次正式发布上线、将线上切回旧版以及执行数据恢复前，系统都会先自动备份一份当前数据。
        </div>
      </div>

      <div style={{ display: 'flex', gap: 8, alignItems: 'center', flexWrap: 'wrap' }}>
        <input
          aria-label="数据快照备注"
          placeholder="快照备注（选填，例如：升级 V4 前基线数据）"
          value={label}
          disabled={creating}
          onChange={(e) => setLabel(e.target.value)}
          style={{
            flex: '1 1 240px',
            border: '1px solid var(--st-line)',
            borderRadius: 7,
            padding: '6px 10px',
            fontSize: 12,
            background: 'var(--st-bg)',
            color: 'var(--st-ink)',
          }}
        />
        <button type="button" className="primary-button" disabled={creating} onClick={() => void createSnapshot()}>
          <Icon name="plus" /> {creating ? '正在备份…' : `创建业务数据快照（当前共 ${currentTotal} 条）`}
        </button>
      </div>

      {restoreAbortedReason ? (
        <div
          role="alert"
          style={{
            padding: '10px 12px',
            borderRadius: 9,
            border: '1px solid #f59e0b',
            background: '#fffbeb',
            color: '#92400e',
            fontSize: 12,
            lineHeight: 1.55,
          }}
        >
          <b>没有执行恢复（原表业务数据已完全保留）：</b>
          <div>{restoreAbortedReason}</div>
        </div>
      ) : null}

      {err ? (
        <p className="inline-error" role="alert" style={{ margin: 0 }}>
          {err}
        </p>
      ) : null}

      {q.isLoading ? (
        <LoadingState label="正在读取业务数据快照…" />
      ) : q.error ? (
        <ErrorState message={errorMessage(q.error)} onRetry={() => q.refetch()} />
      ) : items.length === 0 ? (
        <EmptyState
          icon="database"
          title="还没有业务数据快照"
          desc="点击上方按钮立即备份当前记录；在升级上线或切回旧版时，系统也会自动创建安全快照。"
        />
      ) : (
        <div style={{ border: '1px solid var(--st-line)', borderRadius: 9, overflow: 'hidden', background: 'var(--st-bg)' }}>
          <table className="cc-grid" aria-label="业务数据快照列表">
            <thead>
              <tr>
                <th>快照说明</th>
                <th>来源</th>
                <th>记录数</th>
                <th>创建时间</th>
                <th style={{ textAlign: 'right' }}>操作</th>
              </tr>
            </thead>
            <tbody>
              {items.map((sn) => {
                const tableSummary = Object.entries(sn.tableCounts ?? {})
                  .map(([k, v]) => `${k}: ${v}`)
                  .join(' · ');
                return (
                  <tr key={sn.id}>
                    <td>
                      <div style={{ fontWeight: 500, color: 'var(--st-ink)' }}>{sn.label}</div>
                      {tableSummary ? <small style={{ color: 'var(--st-muted)' }}>{tableSummary}</small> : null}
                    </td>
                    <td>
                      <span
                        style={{
                          fontSize: 11,
                          padding: '2px 7px',
                          borderRadius: 999,
                          background: sn.triggerKind === 'manual' ? '#eef2ff' : '#f1f5f9',
                          color: sn.triggerKind === 'manual' ? '#3730a3' : '#475569',
                        }}
                      >
                        {SNAP_KIND_LABEL[sn.triggerKind] ?? sn.triggerKind}
                        {sn.versionNumber ? ` · V${sn.versionNumber}` : ''}
                      </span>
                    </td>
                    <td>
                      <b>{sn.totalRows}</b> 条
                    </td>
                    <td style={{ whiteSpace: 'nowrap', color: 'var(--st-muted)' }}>
                      {fmtDate(sn.createdAt)} {fmtTime(sn.createdAt)}
                    </td>
                    <td style={{ textAlign: 'right' }}>
                      <button
                        type="button"
                        className="subtle-button"
                        style={{ fontSize: 11.5, padding: '4px 9px', color: '#b45309' }}
                        onClick={() => {
                          setErr('');
                          setRestoreAbortedReason('');
                          setRestoreTarget(sn);
                        }}
                      >
                        <Icon name="history" /> 恢复业务数据
                      </button>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {restoreTarget ? (
        <Modal
          title="确认恢复业务数据？"
          onClose={() => !restoring && setRestoreTarget(null)}
          footer={
            <>
              <button className="subtle-button" disabled={restoring} onClick={() => setRestoreTarget(null)}>
                取消
              </button>
              <button className="danger-button" disabled={restoring} onClick={() => void confirmRestore()}>
                {restoring ? '正在恢复业务数据…' : '确认覆盖并恢复业务数据'}
              </button>
            </>
          }
        >
          <div style={{ display: 'flex', flexDirection: 'column', gap: 10, fontSize: 12.5 }}>
            <div className="notice-box" style={{ display: 'flex', flexDirection: 'column', gap: 6 }}>
              <div>
                <b>操作类型：恢复业务数据（仅回退云数据库记录）</b>
              </div>
              <div>
                • <b>恢复目标：</b>「{restoreTarget.label}」（{fmtDate(restoreTarget.createdAt)} {fmtTime(restoreTarget.createdAt)}，共 <b>{restoreTarget.totalRows}</b> 条记录）
              </div>
              <div>
                • <b>已有业务记录处理：</b>当前云表中的 <b>{currentTotal}</b> 条记录将被替换为该快照时间点的数据（恢复前系统会先自动备份一份当前数据；若备份失败或超过上限，系统将立即中止且<b>不会执行恢复</b>，原表数据完全保留）。
              </div>
              <div>
                • <b>代码版本与权限：</b>草稿版本、线上已发布版本及访问权限规则<b>完全保持不变</b>。
              </div>
            </div>
            <div style={{ border: '1px solid #e2e8f0', borderRadius: 8, padding: 10, background: '#f8fafc' }}>
              <b style={{ display: 'block', marginBottom: 6, color: '#334155' }}>各表记录数变化对比</b>
              {Object.entries(restoreTarget.tableCounts ?? {}).map(([tbl, snapCnt]) => (
                <div key={tbl} style={{ display: 'flex', justifyContent: 'space-between', padding: '2px 0', color: '#475569' }}>
                  <code>{tbl}</code>
                  <span>
                    当前 <b>{currentCounts[tbl] ?? 0}</b> 条 → 恢复为 <b>{snapCnt}</b> 条
                  </span>
                </div>
              ))}
            </div>
            {restoreAbortedReason ? (
              <div
                role="alert"
                style={{
                  padding: '10px 12px',
                  borderRadius: 8,
                  border: '1px solid #ef4444',
                  background: '#fef2f2',
                  color: '#991b1b',
                  fontSize: 12,
                  lineHeight: 1.55,
                }}
              >
                <b>没有执行恢复（原表业务数据已完全保留）</b>
                <div style={{ marginTop: 4 }}>{restoreAbortedReason}</div>
              </div>
            ) : null}
            {err ? (
              <p className="inline-error" role="alert">
                {err}
              </p>
            ) : null}
          </div>
        </Modal>
      ) : null}
    </div>
  );
}

function PresetRow({
  table,
  presets,
  accessLevel,
}: {
  table: CloudTableInfo;
  presets: CloudPreset[];
  accessLevel?: AccessLevel;
}) {
  const effective = describeTablePolicy(table.policy?.preset, presets, accessLevel);
  const menuGates = [
    ...new Set([
      ...(table.policy?.allowMenus ?? []),
      ...(table.policy?.readMenus ?? []),
      ...(table.policy?.writeMenus ?? []),
    ]),
  ];
  return (
    <div className="cc-preset-row is-readonly">
      <div className="cc-preset-name">
        <code>{table.name}</code>
        {table.description ? <span>{table.description}</span> : null}
        {menuGates.length ? (
          <small
            style={{
              fontSize: 11,
              padding: '1px 6px',
              borderRadius: 999,
              background: 'var(--st-accent-softer)',
              color: 'var(--st-accent-ink)',
            }}
          >
            菜单：{menuGates.join('、')}
          </small>
        ) : null}
      </div>
      <div className="cc-preset-badge" title={effective.tooltip} aria-label={`${table.name} 的当前数据权限：${effective.label}（${effective.loginTag}）`}>
        <Icon name="lock" />
        <b>{effective.label}</b>
        <small className={effective.loginProtected ? 'needs-login' : ''}>{effective.loginTag}</small>
      </div>
    </div>
  );
}

function fmt(v: unknown) {
  if (v === null || v === undefined) return '';
  if (typeof v === 'object') return JSON.stringify(v);
  const s = String(v);
  return /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}/.test(s) ? s.slice(0, 16).replace('T', ' ') : s;
}

function TableView({
  appId,
  table,
  tables,
  counts,
  onPick,
  presets,
  accessLevel,
}: {
  appId: string;
  table: CloudTableInfo;
  tables: CloudTableInfo[];
  counts: Record<string, number>;
  onPick: (name: string) => void;
  presets: CloudPreset[];
  accessLevel?: AccessLevel;
}) {
  const qc = useQueryClient();
  const userCols = Object.keys(table.columns).filter((c) => !SYSTEM.includes(c));
  const shown = ['id', ...userCols, ...SYSTEM.filter((c) => c !== 'id' && !HIDDEN.has(c) && c in table.columns)];
  const [offset, setOffset] = useState(0);
  const [keyword, setKeyword] = useState('');
  const [searchCol, setSearchCol] = useState(userCols[0] ?? 'id');
  const [editing, setEditing] = useState<CloudRow | 'new' | null>(null);
  const [importing, setImporting] = useState<Sheet | null>(null);
  const [filtering, setFiltering] = useState(false);
  const fileRef = useRef<HTMLInputElement>(null);
  const params = useMemo(() => {
    const p: Record<string, string> = { limit: String(PAGE), offset: String(offset) };
    if (keyword.trim()) p[`${searchCol}__like`] = keyword.trim();
    return p;
  }, [offset, keyword, searchCol]);
  const rows = useQuery({ queryKey: [...consoleKey(appId), table.name, params], queryFn: () => api.consoleRows(appId, table.name, params) });
  const refresh = () => qc.invalidateQueries({ queryKey: consoleKey(appId) });
  const total = rows.data?.total ?? 0;
  const effectivePolicy = describeTablePolicy(table.policy?.preset, presets, accessLevel);

  const pick = async (f: File) => {
    try {
      const sheet = /\.xlsx$/i.test(f.name) ? parseXlsx(await f.arrayBuffer()) : parseCsv(await f.text());
      if (!sheet.headers.length || !sheet.rows.length) throw new Error('文件里没有数据（第一行要是表头）');
      if (sheet.rows.length > 5000) throw new Error(`一次最多导入 5000 行，这个文件有 ${sheet.rows.length} 行`);
      setImporting(sheet);
    } catch (e) {
      toast(/\.xls$/i.test(f.name) ? '暂不支持旧版 .xls，请在 Excel 里另存为 .xlsx 或 CSV。' : errorMessage(e));
    }
  };

  return (
    <div className="cc-table">
      <div className="cc-toolbar">
        <Select
          className="cc-table-select"
          ariaLabel="选择数据表"
          value={table.name}
          options={tables.map((t) => ({ value: t.name, label: t.name, hint: `${counts[t.name] ?? 0} 条` }))}
          onChange={onPick}
        />
        <span className="cc-spacer" />
        <button type="button" className="cc-icon" aria-label="刷新" title="刷新" onClick={() => void refresh()}>
          <Icon name="refresh" />
        </button>
        <button
          type="button"
          className={`cc-icon ${filtering || keyword ? 'active' : ''}`}
          aria-label="筛选"
          title="筛选"
          aria-pressed={filtering}
          onClick={() => setFiltering((v) => !v)}
        >
          <Icon name="search" />
        </button>
        <button
          type="button"
          className="cc-icon danger"
          aria-label="清空数据"
          title="清空数据"
          disabled={!total}
          onClick={async () => {
            if (!(await confirmDialog({ title: `清空 ${table.name} 的全部 ${total} 条数据？`, message: '清空后不能恢复。', confirmLabel: '清空', danger: true }))) return;
            try {
              const r = await api.consoleClear(appId, table.name);
              toast(`已清空 ${r.deleted} 条数据。`);
              setOffset(0);
              void refresh();
            } catch (e) {
              toast(errorMessage(e));
            }
          }}
        >
          <Icon name="trash" />
        </button>
        <button type="button" className="studio-outline" onClick={() => setEditing('new')}>
          <Icon name="plus" />
          添加行
        </button>
        <button type="button" className="studio-outline" onClick={() => fileRef.current?.click()}>
          <Icon name="clip" />
          导入
        </button>
        <a className={`studio-outline ${total ? '' : 'is-disabled'}`} href={api.consoleExportUrl(appId, table.name)} download aria-disabled={!total}>
          <Icon name="download" />
          导出 CSV
        </a>
        <input
          ref={fileRef}
          type="file"
          hidden
          accept=".csv,.xlsx,text/csv,application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
          onChange={(e) => {
            const f = e.target.files?.[0];
            e.target.value = '';
            if (f) void pick(f);
          }}
        />
      </div>
      <div className="cc-meta">
        {table.description ? <span>描述：{table.description}</span> : <span>{userCols.length} 个字段</span>}
        <span className="cc-preset-tag" title={effectivePolicy.tooltip}>
          <Icon name="lock" />
          {effectivePolicy.label}
        </span>
        <span className="cc-spacer" />
        {rows.data ? <span>共 {total} 条</span> : null}
      </div>
      {filtering ? (
        <div className="cc-search">
          <Select ariaLabel="搜索字段" value={searchCol} options={userCols.map((c) => ({ value: c, label: c }))} onChange={setSearchCol} />
          <input
            autoFocus
            value={keyword}
            placeholder="包含…"
            aria-label="搜索内容"
            onChange={(e) => {
              setKeyword(e.target.value);
              setOffset(0);
            }}
          />
        </div>
      ) : null}
      {rows.error ? (
        <ErrorState message={errorMessage(rows.error)} onRetry={() => rows.refetch()} />
      ) : (
        <div className="cc-grid-wrap">
          <table className="cc-grid">
            <thead>
              <tr>
                {shown.map((c) => (
                  <th key={c} title={table.columns[c]}>
                    {SYSTEM_LABEL[c] ?? c}
                  </th>
                ))}
                <th aria-label="操作" />
              </tr>
            </thead>
            <tbody>
              {!rows.data?.rows.length ? (
                <tr className="cc-empty-row">
                  <td colSpan={shown.length + 1}>{rows.isLoading ? '正在读取…' : keyword ? '没有匹配的数据' : '暂无数据'}</td>
                </tr>
              ) : null}
              {(rows.data?.rows ?? []).map((r) => (
                <tr key={r.id}>
                  {shown.map((c) => (
                    <td key={c} title={fmt(r[c])}>
                      {fmt(r[c])}
                    </td>
                  ))}
                  <td className="cc-row-actions">
                    <button className="icon-button" aria-label="编辑" onClick={() => setEditing(r)}>
                      <Icon name="edit" />
                    </button>
                    <button
                      className="icon-button"
                      aria-label="删除"
                      onClick={async () => {
                        if (!(await confirmDialog({ title: `删除第 ${r.id} 条数据？`, confirmLabel: '删除', danger: true }))) return;
                        try {
                          await api.consoleDelete(appId, table.name, r.id);
                          void refresh();
                        } catch (e) {
                          toast(errorMessage(e));
                        }
                      }}
                    >
                      <Icon name="trash" />
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      {total > PAGE ? (
        <div className="cc-pager">
          <button className="subtle-button" disabled={offset === 0} onClick={() => setOffset(Math.max(0, offset - PAGE))}>
            上一页
          </button>
          <span>
            {offset + 1}–{Math.min(offset + PAGE, total)} / 共 {total} 条
          </span>
          <button className="subtle-button" disabled={offset + PAGE >= total} onClick={() => setOffset(offset + PAGE)}>
            下一页
          </button>
        </div>
      ) : null}
      {editing ? (
        <RowEditor appId={appId} table={table} row={editing === 'new' ? null : editing} cols={userCols} onClose={() => setEditing(null)} onSaved={() => void refresh()} />
      ) : null}
      {importing ? <ImportDialog appId={appId} table={table} cols={userCols} sheet={importing} onClose={() => setImporting(null)} onDone={() => void refresh()} /> : null}
    </div>
  );
}

function RowEditor({
  appId,
  table,
  row,
  cols,
  onClose,
  onSaved,
}: {
  appId: string;
  table: CloudTableInfo;
  row: CloudRow | null;
  cols: string[];
  onClose: () => void;
  onSaved: () => void;
}) {
  const [values, setValues] = useState<Record<string, string>>(() => Object.fromEntries(cols.map((c) => [c, row ? fmt(row[c]) : ''])));
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const save = async () => {
    setBusy(true);
    setErr('');
    const body: Record<string, unknown> = {};
    for (const c of cols) {
      const v = values[c];
      if (row ? v !== fmt(row[c]) : v !== '') body[c] = v === '' ? null : v;
    }
    try {
      if (row) await api.consoleUpdate(appId, table.name, row.id, body);
      else await api.consoleInsert(appId, table.name, body);
      onSaved();
      onClose();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title={row ? `编辑第 ${row.id} 条` : `新增到 ${table.name}`}
      overline="数据控制台"
      onClose={onClose}
      footer={
        <>
          <button className="subtle-button" onClick={onClose}>
            取消
          </button>
          <button className="primary-button" disabled={busy} onClick={() => void save()}>
            {busy ? '正在保存…' : '保存'}
          </button>
        </>
      }
    >
      <div className="cc-form">
        {cols.map((c) => (
          <label key={c} className="cc-field">
            <span>
              {c} <small>{table.columns[c]}</small>
            </span>
            {table.columns[c] === 'boolean' ? (
              <Select
                ariaLabel={c}
                value={values[c] || ''}
                options={[
                  { value: '', label: '（空）' },
                  { value: 'true', label: '是' },
                  { value: 'false', label: '否' },
                ]}
                onChange={(v) => setValues({ ...values, [c]: v })}
              />
            ) : (
              <input
                value={values[c]}
                type={table.columns[c] === 'date' ? 'date' : 'text'}
                onChange={(e) => setValues({ ...values, [c]: e.target.value })}
              />
            )}
          </label>
        ))}
        {err ? (
          <p className="inline-error" role="alert">
            {err}
          </p>
        ) : null}
        <p className="cc-hint">保存时会按 cloud/policies.json 里的字段规则和状态流转校验。</p>
      </div>
    </Modal>
  );
}

/** 导入：自动按同名匹配字段，可手动调整映射，预览前 5 行后整批提交 */
function ImportDialog({
  appId,
  table,
  cols,
  sheet,
  onClose,
  onDone,
}: {
  appId: string;
  table: CloudTableInfo;
  cols: string[];
  sheet: Sheet;
  onClose: () => void;
  onDone: () => void;
}) {
  const [map, setMap] = useState<Record<string, string>>(() => {
    const norm = (s: string) => s.toLowerCase().replace(/[\s_-]/g, '');
    return Object.fromEntries(cols.map((c) => [c, sheet.headers.find((h) => norm(h) === norm(c)) ?? '']));
  });
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState('');
  const mapped = cols.filter((c) => map[c]);
  const build = () =>
    sheet.rows.map((r) => {
      const o: Record<string, unknown> = {};
      for (const c of mapped) {
        let v = r[sheet.headers.indexOf(map[c])] ?? '';
        const t = table.columns[c];
        if (t === 'date' || t.startsWith('timestamp')) v = excelDate(v, t !== 'date');
        if (v !== '') o[c] = v;
      }
      return o;
    });
  const preview = useMemo(build, [map, sheet]); // eslint-disable-line react-hooks/exhaustive-deps
  const go = async () => {
    setBusy(true);
    setErr('');
    try {
      const r = await api.consoleImport(appId, table.name, preview);
      toast(`已导入 ${r.inserted} 条数据。`);
      onDone();
      onClose();
    } catch (e) {
      setErr(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Modal
      title={`导入到 ${table.name}`}
      overline="数据控制台"
      wide
      onClose={onClose}
      footer={
        <>
          <button className="subtle-button" onClick={onClose}>
            取消
          </button>
          <button className="primary-button" disabled={busy || !mapped.length} onClick={() => void go()}>
            {busy ? '正在导入…' : `导入 ${sheet.rows.length} 条`}
          </button>
        </>
      }
    >
      <p className="cc-hint">文件有 {sheet.rows.length} 行数据。把表里的字段对应到文件的列，没对应的字段留空。任何一行不符合规则时整批不导入，并告诉你是第几行。</p>
      <div className="cc-mapping">
        {cols.map((c) => (
          <label key={c} className="cc-field">
            <span>
              {c} <small>{table.columns[c]}</small>
            </span>
            <Select
              ariaLabel={`${c} 对应的列`}
              value={map[c]}
              options={[{ value: '', label: '（不导入）' }, ...sheet.headers.filter(Boolean).map((h) => ({ value: h, label: h }))]}
              onChange={(v) => setMap({ ...map, [c]: v })}
            />
          </label>
        ))}
      </div>
      {mapped.length ? (
        <div className="cc-grid-wrap">
          <table className="cc-grid">
            <thead>
              <tr>
                {mapped.map((c) => (
                  <th key={c}>{c}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {preview.slice(0, 5).map((r, i) => (
                <tr key={i}>
                  {mapped.map((c) => (
                    <td key={c}>{fmt(r[c])}</td>
                  ))}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}
      {err ? (
        <p className="inline-error" role="alert">
          {err}
        </p>
      ) : null}
    </Modal>
  );
}

/** 独立对象文件存储管理面板（前端应用的「云服务 → 文件存储」与托管服务的「服务托管 → 文件存储」共用） */
export function StorageManager({
  appId,
  mode,
  enabled,
  busy,
  onEnable,
  onDisable,
}: {
  appId: string;
  mode: 'web' | 'service';
  enabled: boolean;
  busy: boolean;
  onEnable: () => void;
  onDisable: () => void;
}) {
  const q = useQuery({
    queryKey: [...consoleKey(appId), 'files'],
    queryFn: () => api.consoleFiles(appId),
    enabled: !!appId && enabled,
  });
  const inputRef = useRef<HTMLInputElement>(null);
  const [uploading, setUploading] = useState(false);
  const [dragging, setDragging] = useState(false);
  const [tsdHint, setTsdHint] = useState<string | null>(null);

  const uploadMany = async (fileList: FileList | File[]) => {
    const list = Array.from(fileList);
    if (!list.length || uploading) return;
    setUploading(true);
    let okCount = 0;
    let encryptedCount = 0;
    let lastPath = '';
    try {
      for (const file of list) {
        try {
          const result = await api.consoleUploadFile(appId, file);
          okCount++;
          lastPath = result.path;
          if (result.encrypted) {
            encryptedCount++;
            const msg = result.encryptedHint || `「${file.name}」带有公司 TSD 加密头：已原样保存，内网下载无影响，但在线解析/预览需先解密。`;
            setTsdHint(msg);
            toast(msg, 'error');
          }
        } catch (e) {
          toast(`${file.name}：${errorMessage(e)}`, 'error');
        }
      }
      if (okCount > 0) {
        if (encryptedCount === 0) toast(okCount === 1 ? `已上传 ${lastPath}` : `已上传 ${okCount} 个文件`);
        await q.refetch();
      }
    } finally {
      setUploading(false);
    }
  };

  const files = q.data?.files ?? [];

  return (
    <div
      className={`cc-storage-shell ${dragging ? 'is-dragging' : ''}`}
      onDragOver={(e) => {
        if (!enabled) return;
        e.preventDefault();
        setDragging(true);
      }}
      onDragLeave={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget as Node)) setDragging(false);
      }}
      onDrop={(e) => {
        if (!enabled) return;
        e.preventDefault();
        setDragging(false);
        if (e.dataTransfer.files?.length) void uploadMany(e.dataTransfer.files);
      }}
    >
      <header className="cc-storage-head">
        <div className="cc-storage-head-top">
          <div className="cc-storage-head-left">
            <span className={`cc-storage-ico ${enabled ? 'is-on' : ''}`}>
              <Icon name="folder" />
            </span>
            <div className="cc-storage-title-row">
              <h3>独立文件存储</h3>
              <span className={`cc-storage-pill ${enabled ? 'is-on' : ''}`}>
                {enabled ? '已开通' : '未开通'}
              </span>
              {enabled && files.length > 0 ? <span className="cc-storage-count">{files.length} 个文件</span> : null}
            </div>
          </div>
          <div className="cc-storage-head-actions">
            {enabled ? (
              <>
                <button
                  type="button"
                  className="primary-button cc-storage-upload-btn"
                  disabled={uploading || busy}
                  onClick={() => inputRef.current?.click()}
                >
                  <Icon name={uploading ? 'refresh' : 'plus'} className={uploading ? 'spinning' : ''} />
                  {uploading ? '正在上传…' : '上传文件'}
                </button>
                <input
                  ref={inputRef}
                  type="file"
                  multiple
                  hidden
                  aria-label="选择要上传的文件"
                  onChange={(e) => {
                    if (e.target.files?.length) void uploadMany(e.target.files);
                    e.target.value = '';
                  }}
                />
              </>
            ) : null}
            <label className="cc-storage-switch-wrap" title={enabled ? '点击关闭文件存储' : '点击开通文件存储'}>
              <span>{enabled ? '已开启' : '未开启'}</span>
              <button
                type="button"
                role="switch"
                aria-checked={enabled}
                aria-label={enabled ? '关闭文件存储' : '开通文件存储'}
                disabled={busy}
                className={`svc-switch ${enabled ? 'is-on' : ''}`}
                onClick={() => (enabled ? onDisable() : onEnable())}
              >
                <span />
              </button>
            </label>
          </div>
        </div>
        <p className="cc-storage-desc">
          {mode === 'service'
            ? '按应用隔离保存到对象存储，服务重启或休眠不丢失；运行时自动注入受控回调令牌，不暴露 S3 密钥。'
            : '按应用隔离保存图片、文档和附件到对象存储，不创建数据库 Schema；页面可直接调用 window.zhiye.storage。'}
        </p>
      </header>

      {mode === 'service' && enabled ? (
        <div className="cc-storage-env-bar">
          <span>运行时自动注入：</span>
          <code>ZHIYE_STORAGE_API</code>
          <code>ZHIYE_STORAGE_TOKEN</code>
          <small>首次开启或关闭后，重新部署 / 重启服务即可更新容器环境变量</small>
        </div>
      ) : null}

      {tsdHint ? (
        <div className="cc-tsd-notice" role="status">
          <Icon name="alert" />
          <span>{tsdHint}</span>
          <button type="button" className="icon-button" aria-label="关闭提示" onClick={() => setTsdHint(null)}>
            <Icon name="close" />
          </button>
        </div>
      ) : null}

      {!enabled ? (
        <div className="cc-capability-off">
          <div className="cc-capability-ico">
            <Icon name="folder" />
          </div>
          <h3>尚未开通独立文件存储</h3>
          <p>
            {mode === 'service'
              ? '开启后立即分配本应用专属的对象存储空间，上传附件不再依赖本地磁盘或 /data，重启和扩容均持久保留。'
              : '开启后立即分配本应用专属的对象存储空间，无需创建数据库；已有文件在关闭后也会保留，随时可重新开启。'}
          </p>
          <button type="button" className="primary-button" disabled={busy} onClick={onEnable}>
            <Icon name="folder" /> {busy ? '正在开通…' : '立即开通文件存储'}
          </button>
        </div>
      ) : q.isLoading ? (
        <LoadingState label="正在读取文件…" />
      ) : q.error ? (
        <ErrorState message={errorMessage(q.error)} onRetry={() => void q.refetch()} />
      ) : !files.length ? (
        <div
          className="cc-storage-dropzone"
          role="button"
          tabIndex={0}
          onClick={() => inputRef.current?.click()}
          onKeyDown={(e) => {
            if (e.key === 'Enter' || e.key === ' ') {
              e.preventDefault();
              inputRef.current?.click();
            }
          }}
        >
          <Icon name="folder" />
          <b>还没有文件</b>
          <p>
            {mode === 'service'
              ? '拖拽文件到这里，或点击上方「上传文件」；后端服务通过 ZHIYE_STORAGE_API 上传的文件也会显示在这里。'
              : '拖拽文件到这里，或点击上方「上传文件」；页面里通过 window.zhiye.storage 上传的文件也会显示在这里。'}
          </p>
        </div>
      ) : (
        <div className="cc-files">
          {files.map((f) => (
            <div key={f} className="cc-file-row">
              <Icon name="file" />
              <b title={f}>{f}</b>
              <button
                type="button"
                className="icon-button"
                aria-label="复制路径"
                title="复制文件路径"
                onClick={async () => toast((await copyText(f)) ? '已复制文件路径' : '请手动复制')}
              >
                <Icon name="copy" />
              </button>
              <a className="icon-button" aria-label="下载" title="下载文件" href={api.consoleFileUrl(appId, f)} download>
                <Icon name="download" />
              </a>
              <button
                type="button"
                className="icon-button"
                aria-label="删除"
                title="删除文件"
                onClick={async () => {
                  if (!(await confirmDialog({ title: `删除文件 ${f}？`, confirmLabel: '删除', danger: true }))) return;
                  try {
                    await api.consoleDeleteFile(appId, f);
                    toast('已删除文件');
                    void q.refetch();
                  } catch (e) {
                    toast(errorMessage(e), 'error');
                  }
                }}
              >
                <Icon name="trash" />
              </button>
            </div>
          ))}
        </div>
      )}
    </div>
  );
}

function FunctionsView({ appId }: { appId: string }) {
  const q = useQuery({ queryKey: [...consoleKey(appId), 'functions'], queryFn: () => api.consoleFunctions(appId), refetchInterval: 15_000 });
  const [open, setOpen] = useState<number | null>(null);
  if (q.isLoading) return <LoadingState label="正在读取函数…" />;
  if (q.error) return <ErrorState message={errorMessage(q.error)} onRetry={() => q.refetch()} />;
  const d = q.data!;
  if (!d.functions.length)
    return (
      <EmptyState
        icon="code"
        title="还没有云函数"
        desc="审批流转、多表一起写、提交前的业务校验这类逻辑，可以让 AI 写成云函数（functions/*.ts），在服务端执行。"
      />
    );
  return (
    <div className="cc-section">
      {!d.available ? <p className="cc-warn">当前环境没有安装云函数运行服务，函数暂时无法调用。</p> : null}
      <div className="cc-files">
        {d.functions.map((f) => (
          <div key={f.name} className="cc-file-row">
            <Icon name="code" />
            <b>functions/{f.name}.ts</b>
            <small className="cc-fn-stat">24 小时 {f.calls} 次</small>
            <small className={`cc-fn-stat ${f.errors ? 'bad' : ''}`}>{f.errors} 次报错</small>
          </div>
        ))}
      </div>
      <h3>最近调用</h3>
      {d.logs.length ? (
        <div className="cc-files">
          {d.logs.map((l, i) => (
            <div key={i} className="cc-fn-log">
              <button className="cc-file-row" onClick={() => setOpen(open === i ? null : i)}>
                <span className={`cc-dot ${l.ok ? 'ok' : 'bad'}`} />
                <b>{l.name}</b>
                <small className="cc-fn-stat">{l.ok ? `${l.durationMs} ms` : (l.error ?? '').split('\n')[0]}</small>
                <small className="cc-fn-stat">{l.caller ?? '未登录'} · {l.at.slice(5, 16).replace('T', ' ')}</small>
              </button>
              {open === i && (l.error || l.logs) ? <pre className="cc-fn-detail">{[l.error, l.logs].filter(Boolean).join('\n\n')}</pre> : null}
            </div>
          ))}
        </div>
      ) : (
        <p className="cc-hint">还没有调用记录。</p>
      )}
      <p className="cc-hint">记录保留 7 天。函数报错后，在对话里说一句「某某按钮报错了」，AI 会读取最近的报错来修。</p>
    </div>
  );
}
