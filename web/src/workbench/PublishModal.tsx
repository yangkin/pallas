import { useCallback, useEffect, useRef, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { ApiError, api, errorMessage, type AccessLevel, type AppMenuDef, type SiteAccess } from '../api/client';
import { qk, useInvalidateApp, useMeta } from '../api/queries';
import { waitForTask } from '../api/sse';
import {
  isServiceApp,
  isSkillApp,
  type AppDetail,
  type LegacyReconcileAudit,
  type PublishAccessMember,
  type PublishConfigDrift,
  type PublishRegistrationForm,
  type PublishRequestItem,
  type ReleaseDiff,
  type ReleaseManifest,
  type ReleaseVerifySummary,
  type Task,
} from '../api/types';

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

type ManifestWithSchemaCheck = ReleaseManifest & {
  currentSchemaIncompatible?: boolean;
  currentSchemaIncompatibilities?: SchemaTypeIncompatibility[];
  canApplyCurrent?: boolean;
};

function readSchemaIncompatibilities(
  obj?: PublishConfigDrift | ReleaseManifest | null,
): { incompatible: boolean; items: SchemaTypeIncompatibility[] } {
  const ext = obj as (DriftWithSchemaCheck & ManifestWithSchemaCheck) | null | undefined;
  if (!ext) return { incompatible: false, items: [] };
  const items = ext.currentSchemaIncompatibilities ?? [];
  const incompatible = Boolean(ext.currentSchemaIncompatible)
    || ext.canApplyCurrent === false
    || items.length > 0;
  return { incompatible, items };
}
import { Icon } from '../lib/icons';
import { copyText, fmtTime } from '../lib/format';
import { toast } from '../lib/store';
import { Modal } from '../components/Modal';
import { Select } from '../components/Select';
import { renderBackupBadge } from '../components/Versions';
import { ACCESS_OPTIONS, AccessForm, type AccessFormState } from './CloudConsole';

export function formatChineseDate(iso: string | null | undefined): string {
  if (!iso) return '— 年 — 月 — 日';
  const m = String(iso).trim().match(/^(\d{4})-(\d{2})-(\d{2})/);
  if (!m) return iso;
  return `${m[1]} 年 ${Number(m[2])} 月 ${Number(m[3])} 日`;
}

/** 展示发布审核单的「指定访问人员 / 管理员 / 菜单权限」完整名单（管理员审批抽屉与申请人待审态共用） */
export function PublishAccessSummaryCard({ item, access }: { item: PublishRequestItem; access?: SiteAccess | null }) {
  const members: PublishAccessMember[] = item.accessMemberDetails?.length
    ? item.accessMemberDetails
    : (item.accessMembers ?? []).map((loginName) => ({ loginName }));
  const admins: PublishAccessMember[] = item.accessAdminDetails?.length
    ? item.accessAdminDetails
    : (item.accessAdmins ?? []).map((loginName) => ({ loginName }));
  const rbac = access?.rbac ?? item.accessRbac ?? null;
  const declaredMenus = access?.declaredMenus ?? item.accessDeclaredMenus ?? [];
  const menuMap = new Map<string, AppMenuDef>();
  for (const m of declaredMenus) menuMap.set(m.key, m);
  for (const m of rbac?.menus ?? []) menuMap.set(m.key, m);
  const allMenus = [...menuMap.values()];
  const memberGrants = rbac?.memberGrants ?? {};
  const grantEntries = Object.entries(memberGrants).filter(([, g]) => (g.menus?.length ?? 0) > 0 || (g.roles?.length ?? 0) > 0);
  const show = item.accessLevel === 'members' || members.length > 0 || admins.length > 0 || allMenus.length > 0;
  if (!show) return null;

  return (
    <div className="review-access-card" aria-label="指定访问人员名单">
      <div className="review-access-head">
        <span className="review-access-title">
          <Icon name="lock" />
          指定访问人员名单（共 {members.length} 人）
        </span>
        <span className="review-access-sub">
          {item.accessAuthor
            ? `创建者 ${item.accessAuthor.realName ? `${item.accessAuthor.realName}（${item.accessAuthor.loginName}）` : item.accessAuthor.loginName} 默认可访问`
            : '应用创建者默认可访问'}
        </span>
      </div>
      <div className="review-access-group">
        {members.length ? (
          <div className="review-access-chips">
            {members.map((m) => (
              <span key={m.loginName} className="review-access-chip">
                {m.realName ? <b>{m.realName}</b> : null}
                <code>{m.loginName}</code>
                {m.inPlatformAllowlist === false ? (
                  <span
                    className="review-access-ext-tag"
                    title="该员工未开通 Pallas 创作平台权限，通过公司统一认证后仅可访问此已发布应用"
                  >
                    仅应用访客
                  </span>
                ) : null}
              </span>
            ))}
          </div>
        ) : (
          <span className="review-access-empty">未填写指定访问人员名单</span>
        )}
      </div>
      {admins.length ? (
        <div className="review-access-group">
          <span className="review-access-group-label">应用管理员（{admins.length} 人）</span>
          <div className="review-access-chips">
            {admins.map((a) => (
              <span key={a.loginName} className="review-access-chip is-admin">
                {a.realName ? <b>{a.realName}</b> : null}
                <code>{a.loginName}</code>
                {a.inPlatformAllowlist === false ? (
                  <span
                    className="review-access-ext-tag"
                    title="该员工未开通 Pallas 创作平台权限，通过公司统一认证后仅可访问此已发布应用"
                  >
                    仅应用访客
                  </span>
                ) : null}
              </span>
            ))}
          </div>
        </div>
      ) : null}
      {allMenus.length > 0 ? (
        <div className="review-access-group">
          <span className="review-access-group-label">
            菜单权限配置（共 {allMenus.length} 个菜单 · {grantEntries.length} 位成员已分配）
          </span>
          <div className="review-access-chips">
            {grantEntries.length ? (
              grantEntries.map(([login, g]) => {
                const labels = (g.menus ?? []).map((k) => menuMap.get(k)?.label ?? k);
                const roleLabels = (g.roles ?? []).map((rk) => `角色:${rk}`);
                const summary = [...labels, ...roleLabels].join('、');
                return (
                  <span key={login} className="review-access-chip">
                    <code>{login}</code>
                    <span style={{ opacity: 0.85 }}>→ {summary}</span>
                  </span>
                );
              })
            ) : (
              <span className="review-access-empty">
                已声明菜单：{allMenus.map((m) => m.label).join('、')}（管理员默认拥有全部菜单）
              </span>
            )}
          </div>
        </div>
      ) : null}
    </div>
  );
}

/** 展示本次发布的权限变化、数据影响与自动化验证结果（提审前预览 & 管理员审批抽屉共用） */
export function ReleaseReviewSummaryCard({
  versionNumber,
  fromVersionNumber,
  diff,
  verify,
  legacyAudit,
}: {
  versionNumber?: number | null;
  fromVersionNumber?: number | null;
  diff?: ReleaseDiff | null;
  verify?: ReleaseVerifySummary | null;
  legacyAudit?: LegacyReconcileAudit | null;
}) {
  if (!diff && !verify && !legacyAudit?.manualReviewItems?.length) return null;
  const accessChanges = diff?.accessChanges ?? [];
  const permChanges = diff?.permissionChanges ?? [];
  const schemaChanges = diff?.schemaChanges ?? [];
  const dataImpact = diff?.dataImpact;
  const checks = verify?.checks ?? [];

  return (
    <div
      className="release-review-summary"
      aria-label="版本变更、数据影响与验证结果"
      style={{
        border: '1px solid #e2e8f0',
        borderRadius: 10,
        padding: 12,
        background: '#f8fafc',
        display: 'flex',
        flexDirection: 'column',
        gap: 10,
        fontSize: 12,
      }}
    >
      <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: 6 }}>
        <b style={{ color: '#0f172a', fontSize: 13 }}>
          本次上线影响与验证摘要
        </b>
        <span
          style={{
            fontSize: 11,
            padding: '2px 8px',
            borderRadius: 999,
            background: diff?.isUpgrade ? '#eef2ff' : '#ecfdf5',
            color: diff?.isUpgrade ? '#3730a3' : '#065f46',
            fontWeight: 600,
          }}
        >
          {diff?.isUpgrade && fromVersionNumber != null
            ? `升级发布：线上 V${fromVersionNumber} → V${versionNumber ?? '?'}`
            : `首次上线：V${versionNumber ?? '?'}`}
        </span>
      </div>

      {/* 权限与访问变化 */}
      <div style={{ display: 'flex', flexDirection: 'column', gap: 4 }}>
        <span style={{ fontWeight: 600, color: '#475569' }}>访问范围与权限变化</span>
        {accessChanges.length + permChanges.length > 0 ? (
          <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 3, color: '#334155' }}>
            {[...accessChanges, ...permChanges].map((c, idx) => (
              <li key={idx}>
                <b>{c.label}</b>：{c.before} → <span style={{ color: '#1d4ed8', fontWeight: 500 }}>{c.after}</span>
              </li>
            ))}
          </ul>
        ) : (
          <span style={{ color: '#64748b' }}>与当前线上版本一致，无访问范围或角色/表权限变化。</span>
        )}
      </div>

      {/* 数据结构与已有业务数据影响 */}
      {dataImpact ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, paddingTop: 6, borderTop: '1px dashed #cbd5e1' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6, flexWrap: 'wrap' }}>
            <span style={{ fontWeight: 600, color: '#475569' }}>表结构与数据影响</span>
            <span style={{ fontSize: 11, color: '#047857', fontWeight: 500 }}>
              已有 {dataImpact.totalExistingRows} 条业务记录完整保留
            </span>
          </div>
          <p style={{ margin: 0, color: '#334155', lineHeight: 1.5 }}>{dataImpact.summary}</p>
          {schemaChanges.length > 0 ? (
            <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2, color: '#334155' }}>
              {schemaChanges.map((c, idx) => (
                <li key={idx}>
                  <b>{c.label}</b>：{c.before} → {c.after}
                </li>
              ))}
            </ul>
          ) : null}
        </div>
      ) : null}

      {/* 验证结果 */}
      {verify ? (
        <div style={{ display: 'flex', flexDirection: 'column', gap: 4, paddingTop: 6, borderTop: '1px dashed #cbd5e1' }}>
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 6 }}>
            <span style={{ fontWeight: 600, color: '#475569' }}>验证结果</span>
            <span
              style={{
                fontSize: 11,
                fontWeight: 600,
                color: verify.status === 'passed' ? '#047857' : verify.status === 'warning' ? '#b45309' : '#64748b',
              }}
            >
              {verify.summary}
            </span>
          </div>
          {checks.length > 0 ? (
            <div style={{ display: 'flex', flexWrap: 'wrap', gap: 5 }}>
              {checks.map((c, idx) => (
                <span
                  key={idx}
                  title={c.message || c.name}
                  style={{
                    fontSize: 11,
                    padding: '2px 7px',
                    borderRadius: 6,
                    background: c.ok ? '#ecfdf5' : '#fef3c7',
                    color: c.ok ? '#065f46' : '#92400e',
                    border: `1px solid ${c.ok ? '#a7f3d0' : '#fde68a'}`,
                  }}
                >
                  {c.ok ? '✓' : '!' } {c.name}
                </span>
              ))}
            </div>
          ) : null}
        </div>
      ) : null}

      {legacyAudit &&
      ((legacyAudit.manualReviewItems?.length ?? 0) > 0 ||
        (legacyAudit.verifiedBasis?.length ?? 0) > 0 ||
        (legacyAudit.pendingDiffs?.length ?? 0) > 0) ? (
        <div
          style={{
            padding: '8px 10px',
            borderRadius: 8,
            border: `1px solid ${legacyAudit.requiresManualReview ? '#f59e0b' : '#38bdf8'}`,
            background: legacyAudit.requiresManualReview ? '#fffbeb' : '#f0f9ff',
            color: legacyAudit.requiresManualReview ? '#92400e' : '#0c4a6e',
            display: 'flex',
            flexDirection: 'column',
            gap: 4,
          }}
        >
          <b>老应用历史授权核对（依据 vs 人工确认）</b>
          {legacyAudit.verifiedBasis?.length ? (
            <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2, color: '#065f46' }}>
              {legacyAudit.verifiedBasis.map((it, idx) => (
                <li key={idx}>
                  <b>[有依据] {it.title}</b>：{it.detail}
                </li>
              ))}
            </ul>
          ) : null}
          {legacyAudit.pendingDiffs?.length ? (
            <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2 }}>
              {legacyAudit.pendingDiffs.map((d, idx) => (
                <li key={idx}>
                  <b>[差异] {d.label}</b>：线上「{d.effectivePublished}」→ 草稿「{d.currentDraft}」
                </li>
              ))}
            </ul>
          ) : null}
          {legacyAudit.manualReviewItems?.length ? (
            <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 3 }}>
              {legacyAudit.manualReviewItems.map((it, idx) => (
                <li key={idx}>
                  <b>[需核对] {it.title}</b>：{it.detail}
                </li>
              ))}
            </ul>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}

/** 只读渲染《Vibe Coding 应用登记表》（用于待审核展示与管理员审批详情） */
export function VibeRegistrationReadonlyTable({ item }: { item: PublishRegistrationForm }) {
  const rows: { label: string; sub?: string; required?: boolean; value: string }[] = [
    { label: '应用名称', required: true, value: item.appName },
    { label: '应用所属部门', required: true, value: item.department },
    { label: '业务背景', sub: '描述现状与由来', required: true, value: item.businessBg },
    { label: '痛点', sub: '描述当前困难与影响', required: false, value: item.painPoints || '（未填）' },
    { label: '解决方案', sub: '做什么、不做什么、拟用工具、与系统交互的具体数据范围', required: true, value: item.solution },
    { label: '预期收益', sub: '节省工时 / 减少差错 / 有形无形收益等', required: true, value: item.expectedBenefit },
    { label: '预期用户与范围', sub: '本人 / 科室 / 部门或中心', required: true, value: item.targetUsers },
    { label: '部署方式', required: true, value: item.deployMode },
    { label: '主备联系人', required: true, value: item.contacts },
    { label: '预计使用周期', required: true, value: formatChineseDate(item.expectedUntil) },
    { label: '技术方案与数据说明', required: false, value: item.techAndData || '（未填）' },
  ];
  return (
    <div className="vibe-reg-sheet">
      <div className="vibe-reg-sheet-title">Vibe Coding 应用登记表</div>
      <table className="vibe-reg-table readonly">
        <tbody>
          {rows.map((r) => (
            <tr key={r.label}>
              <th>
                <div className="vibe-th-main">
                  {r.required ? <span className="vibe-req">*</span> : null}
                  <span>{r.label}</span>
                </div>
                {r.sub ? <div className="vibe-th-sub">{r.sub}</div> : null}
              </th>
              <td>
                <div className="vibe-td-text">{r.value}</div>
              </td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

interface Props {
  app: AppDetail;
  hasLocalDraft: boolean;
  commitDraft: () => Promise<Task | null>;
  onTaskStarted: (t: Task) => void;
  onOpenReleaseHistory?: () => void;
  onClose: () => void;
}

function formatEffectiveAccess(level: AccessLevel, membersCount: number): string {
  const opt = ACCESS_OPTIONS.find((o) => o.value === level);
  const label = opt?.label ?? level;
  if (level === 'members') return `${label}（白名单 ${membersCount} 人 + 创建者）`;
  return label;
}

const TARGET_USER_OPTIONS = [
  { value: '个人使用', label: '个人使用', hint: '本人自用提效' },
  { value: '科室使用', label: '科室使用', hint: '本科室 / 小组共用' },
  { value: '部门或中心', label: '部门或中心', hint: '跨科室或全中心推广' },
];
const DEPLOY_MODE_OPTIONS = [
  { value: '托管部署', label: '托管部署', hint: '由 Pallas 平台统一托管运行（推荐）' },
  { value: '本地部署', label: '本地部署', hint: '导出源码后在本地环境运行' },
  { value: '私有化部署', label: '私有化部署', hint: '部署到部门或产线独立服务器' },
];

function normalizeSelectOption(raw: string | undefined, options: { value: string }[], fallback: string): string {
  const s = (raw ?? '').trim();
  if (options.some((o) => o.value === s)) return s;
  if (s) {
    const partial = options.find((o) => s.includes(o.value) || o.value.includes(s));
    if (partial) return partial.value;
  }
  return fallback;
}

const EMPTY_FORM: PublishRegistrationForm = {
  appName: '',
  department: '',
  businessBg: '',
  painPoints: '',
  solution: '',
  expectedBenefit: '',
  targetUsers: '个人使用',
  deployMode: '托管部署',
  contacts: '',
  expectedUntil: '',
  techAndData: '',
};

export function PublishModal({ app, hasLocalDraft, commitDraft, onTaskStarted, onOpenReleaseHistory, onClose }: Props) {
  const navigate = useNavigate();
  const qc = useQueryClient();
  const invalidate = useInvalidateApp();
  const { data: meta } = useMeta();
  const isAdmin = Boolean(meta?.auth?.admin);

  const [step, setStep] = useState<'form' | 'working' | 'submitted' | 'done'>('form');
  const [label, setLabel] = useState('');
  const [error, setError] = useState('');
  const [siteUrl, setSiteUrl] = useState(app.siteUrl);
  const [publishBackup, setPublishBackup] = useState<import('../api/types').AutoBackupOutcome | null>(null);
  const [submittedReq, setSubmittedReq] = useState<PublishRequestItem | null>(null);
  const [effectiveAccess, setEffectiveAccess] = useState<{ level: AccessLevel; membersCount: number }>({ level: 'public', membersCount: 0 });
  const [cancelling, setCancelling] = useState(false);

  const v = app.currentVersion;
  const needsSave = hasLocalDraft || app.hasDraft;

  const cloud = useQuery({
    queryKey: ['cloud', app.id],
    queryFn: () => api.cloudStatus(app.id),
    enabled: !isServiceApp(app) && !isSkillApp(app),
  });
  const cloudOn = cloud.data?.enabled ?? false;

  const reviewQ = useQuery({
    queryKey: ['publish-requests', app.id],
    queryFn: () => api.publishRequests(app.id),
  });
  const accessQ = useQuery({
    queryKey: ['access', app.id],
    queryFn: () => api.access(app.id),
  });
  const releasesQ = useQuery({
    queryKey: ['releases', app.id],
    queryFn: () => api.releases(app.id),
    staleTime: 10_000,
  });
  const recentReleases = (releasesQ.data ?? []).slice(0, 3);
  const reviewRequired = reviewQ.data?.reviewRequired ?? meta?.publishReviewRequired ?? true;
  const currentPending = reviewQ.data?.currentPending ?? null;
  const latestRequest = reviewQ.data?.latestRequest ?? null;
  const suggestedTech = reviewQ.data?.defaults?.suggestedTechAndData ?? '';

  const [form, setForm] = useState<PublishRegistrationForm>({
    ...EMPTY_FORM,
    appName: app.name,
  });
  const [hydrated, setHydrated] = useState(false);

  useEffect(() => {
    if (!reviewQ.data || hydrated) return;
    const d = reviewQ.data.defaults;
    setForm({
      appName: d.appName || app.name,
      department: d.department || '',
      businessBg: d.businessBg || '',
      painPoints: d.painPoints || '',
      solution: d.solution || '',
      expectedBenefit: d.expectedBenefit || '',
      targetUsers: normalizeSelectOption(d.targetUsers, TARGET_USER_OPTIONS, '个人使用'),
      deployMode: normalizeSelectOption(d.deployMode, DEPLOY_MODE_OPTIONS, '托管部署'),
      contacts: d.contacts || meta?.auth?.user?.realName || meta?.auth?.user?.loginName || '',
      expectedUntil: d.expectedUntil || '',
      techAndData: d.techAndData || '',
    });
    setHydrated(true);
  }, [reviewQ.data, hydrated, app.name, meta?.auth?.user]);

  const setField = <K extends keyof PublishRegistrationForm>(k: K, val: PublishRegistrationForm[K]) => {
    setForm((prev) => ({ ...prev, [k]: val }));
    setError('');
  };

  const [blocked, setBlocked] = useState<{ tables: string[]; sources: string[]; sso: boolean }>({ tables: [], sources: [], sso: false });
  const onBlocked = useCallback((tables: string[], sso: boolean, sources: string[] = []) => setBlocked({ tables, sources, sso }), []);
  const accessStateRef = useRef<AccessFormState | null>(null);
  const [accessReady, setAccessReady] = useState(false);
  const [accessErr, setAccessErr] = useState(false);
  const onAccessStateChange = useCallback((st: AccessFormState) => {
    accessStateRef.current = st;
    setAccessReady(!st.loading && !st.error);
    setAccessErr(st.error);
  }, []);

  const saveDraftFirst = async () => {
    setLabel('正在保存未提交的编辑…');
    const task = await commitDraft();
    if (!task) return;
    onTaskStarted(task);
    const final = await waitForTask(task.id, (e) => {
      if (e.type === 'status' && e.payload?.phaseLabel) setLabel(`保存编辑：${e.payload.phaseLabel}`);
    });
    if (final.status !== 'SUCCEEDED') throw new Error(final.error?.message || '编辑没有保存成功，已暂停提交。');
  };

  const validateForm = (): string | null => {
    if (!form.appName.trim()) return '请填写必填项「应用名称」。';
    if (!form.department.trim()) return '请填写必填项「应用所属部门」。';
    if (!form.businessBg.trim()) return '请填写必填项「业务背景」。';
    if (!form.solution.trim()) return '请填写必填项「解决方案」。';
    if (!form.expectedBenefit.trim()) return '请填写必填项「预期收益」。';
    if (!form.targetUsers.trim()) return '请选择必填项「预期用户与范围」。';
    if (!form.deployMode.trim()) return '请选择必填项「部署方式」。';
    if (!form.contacts.trim()) return '请填写必填项「主备联系人」。';
    if (!form.expectedUntil.trim()) return '请选择必填项「预计使用周期」。';
    return null;
  };

  const handleSubmit = async () => {
    const acc = accessStateRef.current;
    if (!acc || acc.loading || acc.error) {
      setError('访问设置尚未加载完成，请稍后重试。');
      return;
    }
    if (reviewRequired) {
      const formErr = validateForm();
      if (formErr) {
        setError(formErr);
        return;
      }
    }
    setStep('working');
    setError('');
    try {
      let finalLevel: AccessLevel = acc.level;
      let finalMembersCount = acc.membersCount;
      if (acc.dirty) {
        setLabel('正在保存访问范围…');
        const saved = await acc.save();
        finalLevel = saved.level;
        finalMembersCount = saved.members.length;
      }
      if (needsSave) await saveDraftFirst();
      setEffectiveAccess({ level: finalLevel, membersCount: finalMembersCount });

      if (reviewRequired) {
        setLabel('正在提交发布审核申请…');
        const created = await api.submitPublishRequest(app.id, { form });
        setSubmittedReq(created);
        invalidate(app.id);
        void qc.invalidateQueries({ queryKey: ['publish-requests', app.id] });
        void qc.invalidateQueries({ queryKey: qk.adminOverview });
        setStep('submitted');
        toast('发布审核申请已提交，等待管理员审批通过后正式上线。');
      } else {
        setLabel('正在发布…');
        let res;
        try {
          res = await api.publish(app.id);
        } catch (err) {
          if (err instanceof ApiError && err.code === 'DRAFT_PENDING') {
            await saveDraftFirst();
            setLabel('正在发布…');
            res = await api.publish(app.id);
          } else throw err;
        }
        setSiteUrl(res.siteUrl);
        setPublishBackup(res.autoBackup ?? null);
        invalidate(app.id);
        void qc.invalidateQueries({ queryKey: ['releases', app.id] });
        void qc.invalidateQueries({ queryKey: ['service-status', app.id] });
        setStep('done');
        const bk = res.autoBackup;
        if (bk?.status === 'succeeded') {
          toast(`发布完成（上线前备份成功：${bk.snapshotId}，共 ${bk.totalRows ?? 0} 条）。`);
        } else if (bk?.status === 'skipped_oversize') {
          toast(`发布完成，但上线前自动备份已超限跳过：${bk.reason || '超过快照上限'}。`, 'error');
        } else if (bk?.status === 'failed') {
          toast(`发布完成，但上线前自动备份失败：${bk.reason || '备份异常'}。`, 'error');
        } else {
          toast('发布完成，线上版本与访问范围已生效。');
        }
      }
    } catch (err) {
      invalidate(app.id);
      if (
        err instanceof ApiError
        && (err.code === 'PUBLISH_IN_PROGRESS'
          || err.code === 'SUBMITTED_CLOUD_CONFIG_UNAVAILABLE'
          || err.code === 'SCHEMA_TYPE_INCOMPATIBLE')
      ) {
        setError(err.message);
        void reviewQ.refetch();
      } else {
        setError(errorMessage(err));
      }
      setStep('form');
    }
  };

  const withdrawPending = async (reqId: string) => {
    setCancelling(true);
    setError('');
    try {
      await api.cancelPublishRequest(app.id, reqId);
      invalidate(app.id);
      await qc.invalidateQueries({ queryKey: ['publish-requests', app.id] });
      void qc.invalidateQueries({ queryKey: qk.adminOverview });
      setSubmittedReq(null);
      setStep('form');
      toast('已撤回发布审核申请，可修改登记表后重新提交。');
    } catch (err) {
      setError(errorMessage(err));
    } finally {
      setCancelling(false);
    }
  };

  const unpublish = async () => {
    try {
      await api.unpublish(app.id);
      invalidate(app.id);
      void qc.invalidateQueries({ queryKey: ['releases', app.id] });
      void qc.invalidateQueries({ queryKey: ['service-status', app.id] });
      toast('站点已下线。');
      onClose();
    } catch (err) {
      if (err instanceof ApiError && err.code === 'PUBLISH_IN_PROGRESS') {
        setError(err.message);
        invalidate(app.id);
      } else {
        setError(errorMessage(err));
      }
    }
  };

  // 1. 直接发布成功视图（未开启审核时）
  if (step === 'done' && siteUrl) {
    return (
      <Modal
        title="已经上线啦"
        onClose={onClose}
        footer={
          <>
            <button className="subtle-button" onClick={onClose}>
              完成
            </button>
            <button className="primary-button" onClick={() => window.open(siteUrl, '_blank', 'noopener')}>
              打开站点 <Icon name="external" />
            </button>
          </>
        }
      >
        <div className="publish-art">
          <Icon name="cloud" />
          <i>✦</i>
        </div>
        <h3 className="center">{app.name}</h3>
        <div className="publish-detail">
          <span>
            <span className="publish-detail-label">线上版本</span>
            <b>{v ? `V${v.number} · ${v.title}` : '已发布'}</b>
          </span>
          <span>
            <span className="publish-detail-label">实际生效访问范围</span>
            <b>{formatEffectiveAccess(effectiveAccess.level, effectiveAccess.membersCount)}</b>
          </span>
          {publishBackup && publishBackup.status !== 'not_applicable' ? (
            <span>
              <span className="publish-detail-label">上线前业务数据备份</span>
              <b
                style={{
                  color:
                    publishBackup.status === 'succeeded'
                      ? '#047857'
                      : publishBackup.status === 'skipped_oversize'
                        ? '#b45309'
                        : '#b91c1c',
                }}
              >
                {publishBackup.status === 'succeeded'
                  ? `备份成功（快照 ${publishBackup.snapshotId} · ${publishBackup.totalRows ?? 0} 条）`
                  : publishBackup.status === 'skipped_oversize'
                    ? `超限跳过（${publishBackup.reason || '数据超限'}；${publishBackup.nextAction || '建议导出 CSV'}）`
                    : `备份失败（${publishBackup.reason || '异常'}；${publishBackup.nextAction || '请手动备份'}）`}
              </b>
            </span>
          ) : null}
        </div>
        <label className="field-label">访问地址与快捷分享</label>
        <div className="copy-field">
          <span>{siteUrl}</span>
          <button
            className="icon-button"
            aria-label="复制站点地址"
            title="复制地址"
            onClick={async () => toast((await copyText(siteUrl)) ? '站点地址已复制。' : '请手动复制地址。')}
          >
            <Icon name="copy" />
          </button>
        </div>
        <div className="publish-share-card">
          <div className="publish-share-info">
            <b>直接发到飞书群分享给同事</b>
            <p>已附带应用名称、访问范围说明和直达链接，粘贴即用。</p>
            <button
              type="button"
              className="subtle-button"
              onClick={async () => {
                const accessLabel = formatEffectiveAccess(effectiveAccess.level, effectiveAccess.membersCount);
                const msg = `【${app.name}】已上线（${accessLabel}）\n访问地址：${siteUrl}`;
                toast((await copyText(msg)) ? '飞书分享话术已复制，直接粘贴即可发送。' : '请手动复制分享内容。');
              }}
            >
              <Icon name="copy" /> 复制飞书分享话术
            </button>
          </div>
        </div>
      </Modal>
    );
  }

  // 2. 刚提交审核成功 或 已有待审核申请视图
  const activePending = step === 'submitted' ? submittedReq : currentPending;
  if (activePending) {
    return (
      <Modal
        className="publish-review-modal"
        title="发布审核中 · 等待管理员审批"
        onClose={onClose}
        footer={
          <>
            {app.publishedVersionId ? (
              <button className="subtle-button" disabled={cancelling} onClick={() => void unpublish()}>
                下线当前线上站点
              </button>
            ) : null}
            <button
              className="subtle-button"
              disabled={cancelling}
              onClick={() => void withdrawPending(activePending.id)}
            >
              {cancelling ? '撤回中…' : '撤回申请并修改'}
            </button>
            {isAdmin ? (
              <button
                className="primary-button"
                onClick={() => {
                  onClose();
                  navigate('/admin?tab=reviews');
                }}
              >
                前往管理控制台审核 <Icon name="arrow" />
              </button>
            ) : (
              <button className="primary-button" onClick={onClose}>
                知道了
              </button>
            )}
          </>
        }
      >
        <div className="publish-review-banner pending">
          <Icon name="history" />
          <div>
            <b>
              V{activePending.versionNumber} 发布申请已提交，正在等待管理员审核
            </b>
            <p>
              申请单号 <code>{activePending.id}</code> · 提交时间 {fmtTime(activePending.createdAt)}。管理员审核通过后将自动正式发布上线。
            </p>
          </div>
        </div>
        {error ? (
          <p className="inline-error" role="alert">
            {error}
          </p>
        ) : null}
        <PublishAccessSummaryCard item={activePending} access={accessQ.data} />
        <ReleaseReviewSummaryCard
          versionNumber={activePending.versionNumber}
          fromVersionNumber={activePending.diffVsLive?.fromVersionNumber ?? activePending.submittedSnapshot?.previousPublishedVersionNumber}
          diff={activePending.diffVsLive ?? activePending.submittedSnapshot?.diffVsLive}
          verify={activePending.verifySummary ?? activePending.submittedSnapshot?.verifySummary}
          legacyAudit={activePending.submittedSnapshot?.legacyReconcileAudit}
        />
        {(() => {
          const pendingSchemaCheck = readSchemaIncompatibilities(activePending.configDrift);
          if (pendingSchemaCheck.incompatible) {
            return (
              <div
                role="alert"
                aria-label="物理表字段类型不兼容警告"
                style={{
                  border: '1.5px solid #ef4444',
                  background: '#fef2f2',
                  borderRadius: 10,
                  padding: 10,
                  fontSize: 12,
                  color: '#991b1b',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 4,
                }}
              >
                <b>⚠ 云表字段类型与物理表不兼容（SCHEMA_TYPE_INCOMPATIBLE）</b>
                <p style={{ margin: 0, lineHeight: 1.5 }}>
                  目标版本 V{activePending.versionNumber} 的 <code>cloud/schema.sql</code> 存在与现有物理数据表列类型不一致的字段，审批时「按最新配置发布」与「按提审快照发布」均会被拦截：
                </p>
                {pendingSchemaCheck.items.length > 0 ? (
                  <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2 }}>
                    {pendingSchemaCheck.items.map((inc, idx) => (
                      <li key={idx}>
                        <code>{inc.table}.{inc.column}</code>：物理类型 <b>{inc.physicalType}</b> ≠ 声明类型{' '}
                        <b>{inc.declaredType}</b>
                      </li>
                    ))}
                  </ul>
                ) : null}
                <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 2 }}>
                  <span style={{ fontSize: 11.5 }}>请撤回申请并修正 cloud/schema.sql 字段类型，或完成物理表列类型迁移后刷新。</span>
                  <button
                    type="button"
                    className="subtle-button"
                    style={{ fontSize: 11, padding: '2px 8px', marginLeft: 'auto' }}
                    onClick={() => void reviewQ.refetch()}
                  >
                    <Icon name="refresh" /> 刷新差异
                  </button>
                </div>
              </div>
            );
          }
          if (activePending.configDrift?.submittedCloudUnavailable) {
            return (
              <div
                role="alert"
                style={{
                  border: '1.5px solid #ef4444',
                  background: '#fef2f2',
                  borderRadius: 10,
                  padding: 10,
                  fontSize: 12,
                  color: '#991b1b',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: 4,
                }}
              >
                <b>⚠ 提审时的云数据库配置已不可用（SUBMITTED_CLOUD_CONFIG_UNAVAILABLE）</b>
                <p style={{ margin: 0, lineHeight: 1.5 }}>
                  {activePending.configDrift.cloudDriftReason ||
                    '提审后云数据库被关闭或物理表结构发生变更，管理员无法按原提审快照直接发布。'}
                </p>
                {(activePending.configDrift.missingTables?.length ?? 0) > 0 ? (
                  <div style={{ fontSize: 11.5 }}>
                    缺失数据表：<code>{activePending.configDrift.missingTables!.join('、')}</code>
                  </div>
                ) : null}
                <div style={{ display: 'flex', gap: 8, alignItems: 'center', marginTop: 2 }}>
                  <span style={{ fontSize: 11.5 }}>请重新启用云数据库/恢复表结构，或撤回申请修改后重提。</span>
                  <button
                    type="button"
                    className="subtle-button"
                    style={{ fontSize: 11, padding: '2px 8px', marginLeft: 'auto' }}
                    onClick={() => void reviewQ.refetch()}
                  >
                    <Icon name="refresh" /> 刷新差异
                  </button>
                </div>
              </div>
            );
          }
          if (activePending.configDrift?.hasDrift) {
            return (
              <div
                role="alert"
                style={{
                  border: '1px solid #f59e0b',
                  background: '#fffbeb',
                  borderRadius: 10,
                  padding: 10,
                  fontSize: 12,
                  color: '#92400e',
                }}
              >
                <b>提示：提审后草稿访问/权限配置发生了变化</b>
                <p style={{ margin: '4px 0 0' }}>
                  审批人审核时将看到提审快照与当前最新草稿的差异，并需要明确选择以哪一份配置生效。
                </p>
              </div>
            );
          }
          return null;
        })()}
        <VibeRegistrationReadonlyTable item={activePending} />
      </Modal>
    );
  }

  // 3. 登记表填写与提交视图
  const online = !!app.publishedVersionId && app.publishedVersionId === v?.id && !needsSave;
  const rejectedNotice = latestRequest?.status === 'rejected' ? latestRequest : null;
  const previewSchemaCheck = readSchemaIncompatibilities(reviewQ.data?.releasePreview);

  return (
    <Modal
      className={reviewRequired ? 'publish-review-modal' : undefined}
      title={reviewRequired ? '提交发布审核（Vibe Coding 应用登记表）' : '让好作品，被看见。'}
      onClose={() => step !== 'working' && onClose()}
      footer={
        <>
          {app.publishedVersionId ? (
            <button className="subtle-button" disabled={step === 'working'} onClick={() => void unpublish()}>
              下线站点
            </button>
          ) : (
            <button className="subtle-button" disabled={step === 'working'} onClick={onClose}>
              取消
            </button>
          )}
          <button
            className="primary-button"
            disabled={
              step === 'working'
              || !v
              || blocked.tables.length > 0
              || blocked.sources.length > 0
              || !accessReady
              || accessErr
              || (!reviewRequired && previewSchemaCheck.incompatible)
            }
            onClick={() => void handleSubmit()}
          >
            {step === 'working'
              ? label || '正在提交…'
              : reviewRequired
                ? '提交发布审核'
                : online
                  ? '重新发布'
                  : '确认发布'}{' '}
            <Icon name="arrow" />
          </button>
        </>
      }
    >
      {rejectedNotice ? (
        <div className="publish-review-banner rejected" role="alert">
          <Icon name="alert" />
          <div>
            <b>上次发布申请（V{rejectedNotice.versionNumber}）被管理员驳回</b>
            <p>
              驳回意见：{rejectedNotice.reviewComment || '无'}
              {rejectedNotice.reviewerActor ? ` · 审核人 ${rejectedNotice.reviewerActor}` : ''}
              {rejectedNotice.reviewedAt ? ` · ${fmtTime(rejectedNotice.reviewedAt)}` : ''}
            </p>
          </div>
        </div>
      ) : null}

      <div className="publish-detail">
        <span>
          <span className="publish-detail-label">申请发布的版本</span>
          <b>{v ? `V${v.number} · ${v.title}` : '还没有版本'}</b>
        </span>
        <span>
          <span className="publish-detail-label">当前线上状态</span>
          <b>
            {app.publishedVersion
              ? `线上 V${app.publishedVersion.number} 运行中${app.siteUrl ? `（${app.siteUrl}）` : ''}`
              : app.siteUrl
                ? app.siteUrl
                : '尚未发布（审核通过后正式上线）'}
          </b>
        </span>
      </div>

      {reviewQ.data?.releasePreview ? (
        <ReleaseReviewSummaryCard
          versionNumber={reviewQ.data.releasePreview.versionNumber}
          fromVersionNumber={reviewQ.data.releasePreview.previousPublishedVersionNumber}
          diff={reviewQ.data.releasePreview.diffVsLive}
          verify={reviewQ.data.releasePreview.verifySummary}
          legacyAudit={reviewQ.data.releasePreview.legacyReconcileAudit}
        />
      ) : null}

      {previewSchemaCheck.incompatible ? (
        <div
          role="alert"
          aria-label="物理表字段类型不兼容警告"
          style={{
            border: '1.5px solid #ef4444',
            background: '#fef2f2',
            borderRadius: 10,
            padding: 10,
            fontSize: 12,
            color: '#991b1b',
            display: 'flex',
            flexDirection: 'column',
            gap: 4,
          }}
        >
          <b>⚠ 当前版本云表字段类型与物理表不兼容（SCHEMA_TYPE_INCOMPATIBLE）</b>
          <p style={{ margin: 0, lineHeight: 1.5 }}>
            检测到以下字段在 <code>cloud/schema.sql</code> 中的声明类型与物理 PostgreSQL 表列类型不一致，正式发布与管理员审批「按最新配置发布」均会被拦截：
          </p>
          {previewSchemaCheck.items.length > 0 ? (
            <ul style={{ margin: 0, paddingLeft: 16, display: 'flex', flexDirection: 'column', gap: 2 }}>
              {previewSchemaCheck.items.map((inc, idx) => (
                <li key={idx}>
                  <code>{inc.table}.{inc.column}</code>：物理类型 <b>{inc.physicalType}</b> ≠ 声明类型{' '}
                  <b>{inc.declaredType}</b>
                </li>
              ))}
            </ul>
          ) : null}
          <span style={{ fontSize: 11.5 }}>
            请先在代码编辑中修正 <code>cloud/schema.sql</code> 字段类型，或对物理表完成兼容迁移后再发布。
          </span>
        </div>
      ) : null}

      <div className="publish-access">
        <label className="field-label">上线后谁能打开</label>
        <AccessForm appId={app.id} compact onBlocked={onBlocked} onStateChange={onAccessStateChange} />
      </div>

      {reviewRequired ? (
        <div className="vibe-reg-sheet">
          <div className="vibe-reg-sheet-head">
            <span className="vibe-reg-sheet-title">Vibe Coding 应用登记表</span>
            <span className="vibe-reg-sheet-tip">带 <i className="vibe-req">*</i> 为必填项，管理员审批通过后自动正式发布</span>
          </div>
          <table className="vibe-reg-table">
            <tbody>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>应用名称</span>
                  </div>
                </th>
                <td>
                  <input
                    aria-label="登记表-应用名称"
                    maxLength={80}
                    placeholder="填写应用名称"
                    value={form.appName}
                    onChange={(e) => setField('appName', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>应用所属部门</span>
                  </div>
                </th>
                <td>
                  <input
                    aria-label="登记表-应用所属部门"
                    maxLength={120}
                    placeholder="例如：数字化与工业智能中心 / T6厂务科"
                    value={form.department}
                    onChange={(e) => setField('department', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>业务背景</span>
                  </div>
                  <div className="vibe-th-sub">描述现状与由来</div>
                </th>
                <td>
                  <textarea
                    aria-label="登记表-业务背景"
                    rows={3}
                    maxLength={2000}
                    placeholder="描述现状与由来…"
                    value={form.businessBg}
                    onChange={(e) => setField('businessBg', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span>痛点</span>
                  </div>
                  <div className="vibe-th-sub">描述当前困难与影响</div>
                </th>
                <td>
                  <textarea
                    aria-label="登记表-痛点"
                    rows={2}
                    maxLength={2000}
                    placeholder="选填：描述当前困难与影响…"
                    value={form.painPoints}
                    onChange={(e) => setField('painPoints', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>解决方案</span>
                  </div>
                  <div className="vibe-th-sub">做什么、不做什么、拟用工具、与系统交互的具体数据范围</div>
                </th>
                <td>
                  <textarea
                    aria-label="登记表-解决方案"
                    rows={3}
                    maxLength={3000}
                    placeholder="写明做什么、不做什么、拟用工具及与外部/企业系统交互的数据范围…"
                    value={form.solution}
                    onChange={(e) => setField('solution', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>预期收益</span>
                  </div>
                  <div className="vibe-th-sub">节省工时 / 减少差错 / 有形无形收益等</div>
                </th>
                <td>
                  <textarea
                    aria-label="登记表-预期收益"
                    rows={2}
                    maxLength={2000}
                    placeholder="例如：每周节省 6 小时手工核对工时，降低人工抄录差错率…"
                    value={form.expectedBenefit}
                    onChange={(e) => setField('expectedBenefit', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>预期用户与范围</span>
                  </div>
                  <div className="vibe-th-sub">本人 / 科室 / 部门或中心</div>
                </th>
                <td>
                  <Select
                    className="vibe-reg-select"
                    ariaLabel="登记表-预期用户与范围"
                    value={form.targetUsers}
                    options={TARGET_USER_OPTIONS}
                    onChange={(v) => setField('targetUsers', v)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>部署方式</span>
                  </div>
                </th>
                <td>
                  <Select
                    className="vibe-reg-select"
                    ariaLabel="登记表-部署方式"
                    value={form.deployMode}
                    options={DEPLOY_MODE_OPTIONS}
                    onChange={(v) => setField('deployMode', v)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>主备联系人</span>
                  </div>
                </th>
                <td>
                  <input
                    aria-label="登记表-主备联系人"
                    maxLength={200}
                    placeholder="填写主联系人（可补充备用联系人）"
                    value={form.contacts}
                    onChange={(e) => setField('contacts', e.target.value)}
                  />
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span className="vibe-req">*</span>
                    <span>预计使用周期</span>
                  </div>
                </th>
                <td>
                  <div className="vibe-date-cell">
                    <input
                      type="date"
                      aria-label="登记表-预计使用周期"
                      value={form.expectedUntil}
                      onChange={(e) => setField('expectedUntil', e.target.value)}
                    />
                    <span className="vibe-date-zh">{formatChineseDate(form.expectedUntil)}</span>
                  </div>
                </td>
              </tr>
              <tr>
                <th>
                  <div className="vibe-th-main">
                    <span>技术方案与数据说明</span>
                  </div>
                </th>
                <td>
                  <div className="vibe-tech-cell">
                    <textarea
                      aria-label="登记表-技术方案与数据说明"
                      rows={3}
                      maxLength={4000}
                      placeholder="选填：架构栈、数据库/表结构、接入的外部数据源与飞书连接器说明…"
                      value={form.techAndData}
                      onChange={(e) => setField('techAndData', e.target.value)}
                    />
                    {suggestedTech ? (
                      <button
                        type="button"
                        className="vibe-autofill-btn"
                        onClick={() => setField('techAndData', suggestedTech)}
                      >
                        <Icon name="spark" /> 一键填入当前应用技术概况
                      </button>
                    ) : null}
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      ) : null}

      {app.siteUrl ? (
        <div className="publish-share-card">
          <div className="publish-share-info">
            <b>当前已上线版本地址（审核期间线上保持可访问）</b>
            <p>复制直达链接或飞书话术即可分享当前线上版本。</p>
            <div style={{ display: 'flex', gap: 8, flexWrap: 'wrap' }}>
              <button
                type="button"
                className="subtle-button"
                onClick={async () => {
                  const acc = accessStateRef.current;
                  const accessLabel = acc ? formatEffectiveAccess(acc.level, acc.membersCount) : '线上可访问';
                  const msg = `【${app.name}】已上线（${accessLabel}）\n访问地址：${app.siteUrl}`;
                  toast((await copyText(msg)) ? '飞书分享话术已复制。' : '请手动复制分享内容。');
                }}
              >
                <Icon name="copy" /> 复制飞书分享话术
              </button>
              <button
                type="button"
                className="subtle-button"
                onClick={async () => toast((await copyText(app.siteUrl!)) ? '站点地址已复制。' : '请手动复制地址。')}
              >
                复制地址
              </button>
            </div>
          </div>
        </div>
      ) : null}

      {blocked.tables.length || blocked.sources.length ? (
        <p className="cc-warn" role="alert">
          <Icon name="alert" />
          {blocked.tables.length > 0
            ? blocked.sso
              ? `表 ${blocked.tables.join('、')} 需要登录身份，请改成「员工登录」或「指定人员」后再提交。`
              : `表 ${blocked.tables.join('、')} 需要登录身份，暂时不能公开发布。请在左侧对话让 Pallas 调整表的数据权限，或接入统一登录后改为「员工登录」。`
            : ''}
          {blocked.tables.length > 0 && blocked.sources.length > 0 ? ' ' : ''}
          {blocked.sources.length > 0
            ? blocked.sso
              ? `数据源 ${blocked.sources.join('、')} 按当前登录员工身份鉴权，请改成「员工登录」或「指定人员」后再提交。`
              : `数据源 ${blocked.sources.join('、')} 按当前登录员工身份鉴权，暂时不能公开发布，请先接入公司统一登录并改为「员工登录」或「指定人员」。`
            : ''}
        </p>
      ) : needsSave ? (
        <p className="notice-box">有未保存的编辑，提交审核前会先存成新版本。</p>
      ) : cloudOn && !app.publishedVersionId ? (
        <p className="notice-box">预览和线上共用一份数据，测试数据可先在「云服务」里清空。</p>
      ) : null}

      {recentReleases.length > 0 ? (
        <div
          aria-label="最近发布与备份记录"
          style={{
            border: '1px solid #e2e8f0',
            borderRadius: 10,
            padding: '10px 12px',
            background: '#f8fafc',
            display: 'flex',
            flexDirection: 'column',
            gap: 6,
            fontSize: 12,
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: 8 }}>
            <b style={{ color: '#0f172a', fontSize: 12.5 }}>最近发布与回退备份记录</b>
            {onOpenReleaseHistory ? (
              <button
                type="button"
                className="text-button"
                style={{ fontSize: 11.5, color: '#2563eb' }}
                onClick={() => {
                  onClose();
                  onOpenReleaseHistory();
                }}
              >
                查看全部 ({releasesQ.data?.length ?? recentReleases.length}) →
              </button>
            ) : null}
          </div>
          {recentReleases.map((r) => {
            const isRb = (r.actionKind || r.source) === 'rollback';
            return (
              <div
                key={r.id}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  gap: 8,
                  flexWrap: 'wrap',
                  padding: '5px 8px',
                  background: '#fff',
                  border: '1px solid #e2e8f0',
                  borderRadius: 7,
                }}
              >
                <span style={{ color: '#334155', fontSize: 11.5 }}>
                  <b>{isRb ? `回退至 V${r.versionNumber}` : `V${r.versionNumber}`}</b>
                  {' · '}
                  {r.actor || '创作者'}
                  {' · '}
                  {fmtTime(r.createdAt)}
                </span>
                {renderBackupBadge(r)}
              </div>
            );
          })}
        </div>
      ) : null}

      {error && !blocked.tables.length && !blocked.sources.length ? (
        <p className="inline-error" role="alert">
          {error}
        </p>
      ) : null}
    </Modal>
  );
}
