// 由 docs/api-contract.md 手写而来。接口变更时先改约定，再同步这里。

export type AppType = '日常开发' | '开发网站' | '全栈应用' | '开发skill' | '技术文档';
export const APP_TYPES: AppType[] = ['日常开发', '开发网站', '全栈应用', '开发skill', '技术文档'];
/** stopped：生成时被主动停止，还没有任何版本（和 failed 分开显示） */
export type AppPhase = 'planning' | 'plan' | 'generating' | 'ready' | 'failed' | 'stopped';
export type StyleId = 'lavender' | 'mint' | 'sand' | 'rose' | 'ink' | 'cyber';
export type Mode = '快速' | '适中' | '深度';

export interface VersionRef {
  id: string;
  number: number;
  title: string;
  createdAt: string;
}

export type TaskType = 'plan' | 'generate' | 'modify' | 'visual_save' | 'import' | 'code_save' | 'clone';
export type TaskStatus =
  | 'QUEUED'
  | 'PREPARING'
  | 'RUNNING'
  | 'PAUSED'
  | 'VERIFYING'
  | 'COMMITTING'
  | 'SUCCEEDED'
  | 'FAILED'
  | 'CANCELLING'
  | 'CANCELLED';

export const TERMINAL_STATUSES: TaskStatus[] = ['SUCCEEDED', 'FAILED', 'CANCELLED'];
export const isTerminal = (s: TaskStatus | undefined | null) => !!s && TERMINAL_STATUSES.includes(s);

export interface TaskRef {
  id: string;
  type: TaskType;
  status: TaskStatus;
}

export interface Task extends TaskRef {
  appId: string;
  phaseLabel: string;
  progress: number;
  error: { code: string; message: string } | null;
  resultVersionId: string | null;
  result?: Record<string, unknown> | null;
  resumable: boolean;
  /** 用户已主动放弃或已被新任务替代的已停止/失败任务 */
  discarded?: boolean;
  /** 最新的待办清单（todo 事件） */
  todos?: TodoItem[] | null;
  retryable: boolean;
  /** 实际下发给编码 Agent 的修改指令 */
  instruction?: string | null;
  /** 用户原始输入的原文 */
  rawUserContent?: string | null;
  /** 本次任务实际使用的模型标识 */
  model?: string | null;
  /** 模型计费类型（FREE / PAID） */
  modelBilling?: string | null;
  createdAt: string;
  /** 开始执行的时间（排队期间为空/早于 createdAt 的情况都可能出现） */
  startedAt?: string | null;
  finishedAt: string | null;
}

export interface LatestTaskBrief {
  id: string;
  type: TaskType;
  status: TaskStatus;
  errorCode?: string | null;
  errorMessage?: string | null;
  resultVersionId?: string | null;
  discarded?: boolean;
  createdAt?: string | null;
  finishedAt?: string | null;
}

export interface ReleaseChangeItem {
  category: string;
  label: string;
  before: string;
  after: string;
  affectsRelease?: boolean;
}

export interface ReleaseDataImpact {
  totalExistingRows: number;
  tables: { table: string; rowCount: number }[];
  impactLevel: string;
  summary: string;
  preservesExistingRows: boolean;
}

export interface ReleaseDiff {
  isUpgrade: boolean;
  fromVersionNumber?: number | null;
  toVersionNumber?: number | null;
  accessChanges: ReleaseChangeItem[];
  permissionChanges: ReleaseChangeItem[];
  schemaChanges: ReleaseChangeItem[];
  dataImpact: ReleaseDataImpact;
}

export interface ReleaseVerifySummary {
  status: 'passed' | 'warning' | 'unknown' | string;
  passedCount?: number;
  totalCount?: number;
  summary: string;
  taskId?: string | null;
  taskType?: string | null;
  taskStatus?: string | null;
  finishedAt?: string | null;
  checks: { name: string; ok: boolean; message?: string }[];
}

export interface LegacyReconcileItem {
  code: string;
  severity: 'critical' | 'warning' | 'isolated' | string;
  title: string;
  detail: string;
  baseline?: Record<string, unknown>;
}

export interface AutoBackupOutcome {
  status: 'succeeded' | 'skipped_oversize' | 'failed' | 'not_applicable' | string;
  snapshotId?: string | null;
  snapshotLabel?: string | null;
  totalRows?: number | null;
  reason?: string | null;
  nextAction?: string | null;
}

export interface LegacyReconcileDiff {
  category: string;
  label: string;
  effectivePublished: string;
  currentDraft: string;
}

export interface LegacyReconcileAudit {
  appId: string;
  reconciledAt: string;
  publishedVersionId: string;
  publishedVersionNumber?: number | null;
  draftVersionId?: string | null;
  draftVersionNumber?: number | null;
  sameCodeVersionAccessChanged?: boolean;
  reconstructedFromGit: boolean;
  effectivePublished?: {
    level: string;
    members: string[];
    admins: string[];
    roles?: Record<string, string[]>;
    memberGrants?: Record<string, { menus: string[]; roles: string[] }>;
    basisSource?: string;
  } | null;
  verifiedBasis?: LegacyReconcileItem[];
  isolatedDraftDiffs: LegacyReconcileItem[];
  pendingDiffs?: LegacyReconcileDiff[];
  manualReviewItems: LegacyReconcileItem[];
  requiresManualReview: boolean;
}

export interface LiveRuntimeHealth {
  /** healthy=可用, sleeping=休眠中, unhealthy=异常, unknown=仅有发布记录/无真实运行探测 */
  status: 'healthy' | 'sleeping' | 'unhealthy' | 'unknown';
  source: 'service_runtime' | 'publish_record' | string;
  message?: string | null;
}

export interface ReleaseManifest {
  versionId: string;
  versionNumber: number;
  versionTitle?: string | null;
  gitCommit?: string | null;
  previousPublishedVersionId?: string | null;
  previousPublishedVersionNumber?: number | null;
  isUpgrade: boolean;
  cloudEnabled?: boolean;
  physicalTables?: string[];
  access?: { level: string; members: string[]; admins: string[]; rbac?: AppRbacConfig };
  declaredMenus?: AppMenuDef[];
  declaredRoles?: AppRoleDef[];
  tableSchemas?: Record<string, Record<string, string>>;
  tablePolicies?: Record<string, unknown>;
  rowCounts?: Record<string, number>;
  diffVsLive?: ReleaseDiff;
  verifySummary?: ReleaseVerifySummary;
  configFingerprint?: string;
  legacyReconcileAudit?: LegacyReconcileAudit | null;
}

export interface PublishConfigDrift {
  hasDrift: boolean;
  submittedFingerprint?: string | null;
  currentFingerprint?: string | null;
  changes: ReleaseChangeItem[];
  newerDraftVersion?: { id: string; number: number; title?: string } | null;
  currentDraftAccess?: { level: string; members: string[]; admins: string[]; rbac?: AppRbacConfig } | null;
  currentDraftMemberDetails?: PublishAccessMember[];
  currentDraftAdminDetails?: PublishAccessMember[];
  submittedCloudEnabled?: boolean;
  currentCloudEnabled?: boolean;
  submittedCloudUnavailable?: boolean;
  cloudDriftReason?: string | null;
  missingTables?: string[];
  incompatibleColumns?: string[];
  canApplySubmitted?: boolean;
  canApplyCurrent?: boolean;
}

export interface ReleaseHistoryItem {
  id: string;
  versionId: string;
  versionNumber: number;
  accessLevel: string;
  source: 'publish' | 'approve' | 'rollback' | 'promote' | string;
  actionKind?: string;
  triggerKind?: string;
  actor?: string | null;
  note?: string | null;
  backupStatus: 'succeeded' | 'skipped_oversize' | 'failed' | 'not_applicable' | string;
  backupSnapshotId?: string | null;
  backupDetail?: AutoBackupOutcome | null;
  createdAt: string;
}

export interface LiveRollbackPreview {
  appId: string;
  currentPublishedVersion: VersionRef;
  targetVersion: VersionRef;
  wasPublished: boolean;
  hasReleaseSnapshot: boolean;
  canRollbackDirect: boolean;
  blockedReason?: string | null;
  restoredAccess?: { level: string; members: string[]; admins: string[]; rbac?: AppRbacConfig };
  currentPublishedAccess?: { level: string; members: string[]; admins: string[]; rbac?: AppRbacConfig };
  diff?: ReleaseDiff;
  totalExistingRows: number;
  rowCounts?: Record<string, number>;
  whatWillRestore: string;
  dataHandling: string;
  estimatedBackupStatus?: 'will_backup' | 'may_skip_oversize' | 'not_applicable' | string;
  estimatedBackupMessage?: string;
}

export interface CloudDataSnapshotItem {
  id: string;
  appId: string;
  versionId?: string | null;
  versionNumber?: number | null;
  triggerKind: 'manual' | 'pre_publish' | 'pre_rollback' | 'pre_restore' | string;
  label: string;
  tableCounts: Record<string, number>;
  totalRows: number;
  createdBy?: string | null;
  createdAt: string;
}

export interface AppSummary {
  id: string;
  name: string;
  type: AppType;
  description: string;
  favorite: boolean;
  phase: AppPhase;
  source: 'create' | 'import';
  framework: string | null;
  createdAt: string;
  updatedAt: string;
  currentVersion: VersionRef | null;
  publishedVersionId: string | null;
  /** 当前线上正在运行的已发布版本 */
  publishedVersion?: VersionRef | null;
  /** 草稿版本与线上版本不一致（有未发布改动） */
  hasUnpublishedChanges?: boolean;
  previewUrl: string | null;
  siteUrl: string | null;
  hasDraft: boolean;
  /** 草稿基于的版本（与 currentVersion 不同表示草稿已过期） */
  draftBaseVersionId?: string | null;
  visualEditable: boolean;
  /** 是否已启用云服务（数据表/登录/云函数） */
  cloudEnabled?: boolean;
  /** 项目形态：template=生成的 Web 项目；static/vite=导入项目；service=单体后端/全栈托管；skill=技能包（只有文件，不能预览和发布） */
  projectKind?: 'template' | 'vue' | 'static' | 'vite' | 'service' | 'script' | 'skill';
  activeTask: TaskRef | null;
  /** 最近一次任务摘要（用于桌面卡片同时展示「线上 V3 可用」「草稿 V4 修改失败」） */
  latestTask?: LatestTaskBrief | null;
  /** SkillHub 发布状态（仅技能包） */
  skillhub?: { enabled: boolean; lastPublishedAt: string | null; url: string | null } | null;
  /** 单体后端应用运行状态摘要（仅 projectKind === 'service'） */
  service?: {
    runtime: string;
    framework: string;
    status: string;
    previewStatus?: string | null;
    liveReady?: boolean;
    previewReady?: boolean;
    lastError?: string | null;
    port: number;
    provider: string;
    pgEnabled: boolean;
    pvcEnabled: boolean;
    idleSleepMin: number;
    lastStartedAt?: string | null;
    lastAccessAt?: string | null;
  } | null;
  /** 线上真实运行健康状态（与 publishedVersionId 发布记录分离：仅真实探测/托管运行时返回 healthy/sleeping/unhealthy） */
  liveHealth?: LiveRuntimeHealth | null;
  /** 当前待审核的发布申请摘要 */
  pendingPublishRequest?: PublishRequestBrief | null;
  /** 最近一次发布审核申请摘要 */
  latestPublishRequest?: PublishRequestBrief | null;
}

export interface PublishRequestBrief {
  id: string;
  versionId: string;
  versionNumber: number;
  status: 'pending' | 'approved' | 'rejected' | 'cancelled';
  reviewComment?: string | null;
  reviewerActor?: string | null;
  reviewedAt?: string | null;
  createdAt: string;
}

export interface PublishRegistrationForm {
  appName: string;
  department: string;
  businessBg: string;
  painPoints: string;
  solution: string;
  expectedBenefit: string;
  targetUsers: string;
  deployMode: string;
  contacts: string;
  expectedUntil: string;
  techAndData: string;
}

export interface PublishAccessMember {
  loginName: string;
  realName?: string | null;
  /** 仅在开启平台登录白名单时返回：false 表示该员工未开通 Pallas 创作平台权限，仅可通过公司 SSO 访问此已发布应用 */
  inPlatformAllowlist?: boolean | null;
}

export interface PublishRequestItem extends PublishRegistrationForm {
  id: string;
  appId: string;
  workspaceId: string;
  versionId: string;
  versionNumber: number;
  accessLevel: string;
  accessMembers?: string[];
  accessAdmins?: string[];
  accessMemberDetails?: PublishAccessMember[];
  accessAdminDetails?: PublishAccessMember[];
  accessAuthor?: { loginName: string; realName?: string | null } | null;
  accessRbac?: AppRbacConfig | null;
  accessDeclaredMenus?: AppMenuDef[] | null;
  submittedSnapshot?: ReleaseManifest | null;
  effectiveSnapshot?: ReleaseManifest | null;
  diffVsLive?: ReleaseDiff | null;
  verifySummary?: ReleaseVerifySummary | null;
  configDrift?: PublishConfigDrift | null;
  configFingerprint?: string | null;
  status: 'pending' | 'approved' | 'rejected' | 'cancelled';
  submitterId?: string | null;
  submitterName?: string | null;
  reviewerActor?: string | null;
  reviewComment?: string | null;
  reviewedAt?: string | null;
  publishedSiteUrl?: string | null;
  createdAt: string;
  updatedAt: string;
}

export interface PublishRequestListResponse {
  reviewRequired: boolean;
  currentPending: PublishRequestItem | null;
  latestRequest: PublishRequestItem | null;
  history: PublishRequestItem[];
  defaults: PublishRegistrationForm & { suggestedTechAndData?: string };
  releasePreview?: ReleaseManifest | null;
}

export interface AdminPublishRequestItem extends PublishRequestItem {
  currentAppName?: string | null;
  appType?: string | null;
  framework?: string | null;
  projectKind?: string | null;
  slug?: string | null;
  versionTitle?: string | null;
  isPublished?: boolean;
  siteUrl?: string | null;
  previewUrl?: string | null;
  ownerLogin?: string | null;
  ownerRealName?: string | null;
}

export interface AdminPublishRequestsResponse {
  pendingCount: number;
  approvedCount: number;
  rejectedCount: number;
  cancelledCount: number;
  total: number;
  items: AdminPublishRequestItem[];
}

export interface ScriptEntryFile {
  path: string;
  runtime: 'python' | 'node';
  size: number;
}

export interface ScriptOutputFile {
  path: string;
  size: number;
  preview?: string;
}

export interface ScriptRunResult {
  id: string;
  versionId?: string | null;
  entryFile: string;
  runtime: 'python' | 'node';
  args: string;
  exitCode: number | null;
  timedOut: boolean;
  durationMs: number;
  stdout: string;
  stderr: string;
  outputFiles?: ScriptOutputFile[];
  createdAt: string;
}

export interface ScriptInspectResponse {
  appId: string;
  versionId: string | null;
  versionNumber: number | null;
  entries: ScriptEntryFile[];
  defaultEntry: string | null;
  sampleFiles: string[];
  history: ScriptRunResult[];
}

export interface Asset {
  id: string;
  name: string;
  mime: string;
  size: number;
  url: string;
  createdAt: string;
  /** 被公司文档加密系统（TSD）加密，问答无法读取正文 */
  encrypted?: boolean;
  encryptedHint?: string;
}

export interface AppDetail extends AppSummary {
  prompt: string;
  planDoc: string;
  style: StyleId;
  materials: boolean;
  mode: Mode;
  model: string;
  assets: Asset[];
  /** 应用上挂载的技能（持久保存） */
  skills?: { id: string; name: string }[];
}

export type TaskEventType =
  | 'status'
  | 'agent_text'
  | 'tool'
  | 'verify'
  | 'log'
  | 'finished'
  | 'todo'
  | 'thinking'
  | 'thinking_delta'
  | 'thinking_end'
  | 'steer'
  | 'confirm'
  | 'draft_preview';

/** agent 请求用户确认的操作（启用云服务 / 步数检查点继续 / 关键方案选择） */
export interface ConfirmRequest {
  id: string;
  /** cloud：启用云服务；storage：开通独立文件存储；continue：步数检查点问要不要继续；choice：agent 遇到关键歧义请用户拍板 */
  kind: 'cloud' | 'storage' | 'continue' | 'choice' | string;
  state: 'pending' | 'accepted' | 'declined' | 'timeout';
  reason?: string;
  title?: string;
  items?: string[];
  options?: string[];
  acceptLabel?: string;
  declineLabel?: string;
  /** 等待确认的超时分钟数或截止时间（后端提供时用于倒计时） */
  timeoutMinutes?: number | null;
  deadlineAt?: string | null;
  createdAt?: string | null;
}

export type TodoStatus = 'pending' | 'in_progress' | 'completed';
export interface TodoItem {
  content: string;
  status: TodoStatus;
}

/** tool 结束事件的详情（runner/src/steps.mjs stepDetail） */
export type StepDetail =
  | { kind: 'write'; path: string; created?: boolean; lines?: number; preview?: string; truncated?: boolean; error?: string }
  | { kind: 'edit'; path: string; added?: number; removed?: number; diff?: string; truncated?: boolean; error?: string }
  | { kind: 'read'; path: string; lines?: number; error?: string }
  | { kind: 'bash'; command: string; exitCode?: number | null; output?: string; truncated?: boolean; blocked?: boolean }
  | { kind: 'verify'; ok?: boolean; checks?: (VerifyCheck & { durationMs?: number })[]; imageUrl?: string }
  | { kind: 'screenshot'; ok?: boolean; imageUrl?: string; device?: string; route?: string; issues?: string[]; error?: string }
  | { kind: 'tool_output'; tool?: string; ok?: boolean; output?: string; durationMs?: number; truncated?: boolean };

/** GET /api/apps/{id}/versions/{vid}/changes */
export interface FileChange {
  path: string;
  status: 'A' | 'M' | 'D';
  added: number;
  removed: number;
}

export interface StatusPayload {
  status: TaskStatus;
  phaseLabel: string;
  progress: number;
}
export interface AgentTextPayload {
  delta: string;
}
export interface ToolPayload {
  id: string;
  name: string;
  summary: string;
  state: 'start' | 'end';
  ok?: boolean;
  detail?: StepDetail | string;
  detailOmitted?: boolean;
}
export interface VerifyCheck {
  name: string;
  ok: boolean;
  detail?: string;
  /** true 表示这一项本次被跳过（如技能包不做构建），界面上不应显示为失败 */
  skipped?: boolean;
}
export interface VerifyPayload {
  checks: VerifyCheck[];
}
export interface LogPayload {
  line: string;
}
export interface FinishedPayload {
  status: TaskStatus;
  versionId?: string;
  error?: { code: string; message: string };
}

export interface TaskEvent {
  seq: number;
  type: TaskEventType;
  createdAt: string;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  payload: any;
}

export interface ElementContext {
  appId: string;
  baseVersionId: string;
  loc: string;
  tag: string;
  text: string;
  instanceIndex?: number;
  instanceText?: string;
  outerHTML?: string;
  styles?: Record<string, string>;
}

/** 当前任务结束后自动执行的补充要求。 */
export interface QueuedMessage {
  id: string;
  taskId: string;
  appId: string;
  content: string;
  status: string;
  createdAt: string;
  /** 轮到这条消息时先启用云服务（任务进行中点「共享云服务」排进来的） */
  enableCloud?: boolean;
}

export interface Message {
  id: string;
  role: 'user' | 'assistant' | 'system';
  content: string;
  /** 模型思考过程（工作台计划讨论与问答持久化返回，默认折叠展示） */
  thinking?: string | null;
  elementContext: ElementContext | null;
  taskId: string | null;
  status: 'ok' | 'pending' | 'failed' | 'cancelled';
  createdAt: string;
  /** 本条消息使用的技能（开发skill 应用 id） */
  skillAppIds?: string[];
  /** 这条消息附带的素材（图片 / 文档） */
  assets?: { id: string; name: string; mime?: string }[];
  /** 生成中途补充的要求 */
  steer?: boolean;
  /** 这条消息对应的版本（助手消息；后端未提供时用 taskId 查任务的 resultVersionId） */
  versionId?: string | null;
}

export interface Version {
  id: string;
  appId: string;
  number: number;
  title: string;
  source: 'generate' | 'modify' | 'visual' | 'restore' | 'import' | 'code';
  createdAt: string;
  favorite: boolean;
  note: string | null;
  isCurrent: boolean;
  isPublished: boolean;
  /** 该版本是否曾正式发布上线过（用于区分可直接「将线上切回此版」的历史版本） */
  wasPublished?: boolean;
  restoredFromNumber: number | null;
  previewUrl: string | null;
}

export interface HistoryRow {
  app: { id: string; name: string; type: AppType };
  version: Version;
}

export interface Patch {
  loc: string;
  text?: string;
  styles?: Record<string, string>;
  href?: string;
  removed?: boolean;
  /** 仅编辑桥：只改同 loc 的第 index 个实例；这类补丁不进入服务端草稿 */
  index?: number;
  /** 仅编辑桥：该实例的原始文字，用于列表重排后找回 */
  match?: string;
  /** 仅本地：元素标签，用于生成对话指令 */
  tag?: string;
}

export interface Draft {
  baseVersionId: string;
  patches: Patch[];
  updatedAt: string;
}

export interface ImportManifest {
  uploadId: string;
  name: string;
  format: 'html' | 'zip' | 'script';
  framework: string;
  projectKind?: 'static' | 'vite' | 'service' | 'script' | 'skill' | null;
  deployable: boolean;
  unsupportedReason: string | null;
  fileCount: number;
  totalSize: number;
  files: { path: string; size: number }[];
  rootDir?: string;
  candidates?: ImportCandidate[];
  warnings?: ImportWarning[];
}

export interface ImportCandidate {
  dir: string;
  kind: 'static' | 'vite' | 'service' | 'script' | 'skill';
  framework: string;
  label: string;
  prebuilt: boolean;
}

export interface ImportWarning {
  level: 'risk' | 'info';
  code: string;
  title: string;
  detail: string;
}

export interface Meta {
  models: { id: string; label: string; desc?: string; cost?: number; billingType?: 'FREE' | 'PAID' }[];
  modes: Mode[];
  styles: { id: StyleId; label: string; accent: string }[];
  limits: { uploadMaxBytes: number; uploadMaxFiles: number; assetMaxBytes: number };
  /** 登录方式。缺省视为 anonymous（免登录），旧服务端不返回该字段时也能正常使用 */
  auth?: AuthInfo;
  /** Pallas 内置技能（编码、问答时按需自动加载） */
  builtinSkills?: { name: string; title: string; description: string }[];
  /** 当前工作空间已安装的 SkillHub 技能 */
  hubSkills?: { id: string; skillId: string; name: string; title: string; description: string; version: string; source: 'skillhub' }[];
  /** 是否已配置公司 SkillHub */
  skillhub?: boolean;
  /** 模型与额度以五星AI岛为准：模型列表改用 /api/llm/models，并显示个人额度 */
  fivestar?: boolean;
  /** 是否开启管理员发布审核门禁（Vibe Coding 应用登记表） */
  publishReviewRequired?: boolean;
}

export interface LlmModel {
  /** auto（五星默认）或「供应商ID:模型ID」 */
  id: string;
  label: string;
  desc?: string;
  provider?: string;
  multimodal?: boolean;
  /** FREE 用平台公共免费 Key；PAID 计入个人五星AI岛额度 */
  billingType?: 'FREE' | 'PAID';
}

export interface LlmModels {
  source: 'local' | 'fivestar';
  models: LlmModel[];
  defaultId: string | null;
}

/** 五星AI岛个人套餐与额度（字段含义同 openclaw 的 TokenCostUsageVO） */
export interface LlmQuota {
  enabled: boolean;
  packageName?: string | null;
  /** ACTIVE / ENROLLING（默认套餐建档中）/ INACTIVE */
  status?: string | null;
  usedTokens?: number | null;
  limitTokens?: number | null;
  remainingTokens?: number | null;
  /** UTC ISO 时间 */
  resetAt?: string | null;
  usableModels?: string[];
}

export interface AuthUser {
  id: string;
  loginName: string;
  realName: string;
  email?: string | null;
}

export interface AuthInfo {
  mode: 'anonymous' | 'sso';
  user: AuthUser | null;
  admin?: boolean;
}

export interface Workspace {
  id: string;
  createdAt: string;
  recoveryUrl: string | null;
}

export interface FileEntry {
  path: string;
  size: number;
}

export interface ApiErrorBody {
  code: string;
  message: string;
}

// ---- 预览编辑桥 ----
export interface Selection {
  loc: string;
  tag: string;
  text: string;
  canEditText: boolean;
  canInlineEdit: boolean;
  dynamic: boolean;
  sameLocCount: number;
  instanceIndex?: number;
  instanceText?: string;
  href: string | null;
  styles: Record<string, string>;
  rect: { left: number; top: number; width: number; height: number };
  parentLoc: string | null;
  outerHTML: string;
}

export type BridgeInbound =
  | { channel: 'zhiye-editor'; type: 'ready'; editable: boolean }
  | { channel: 'zhiye-editor'; type: 'selected'; selection: Selection }
  | { channel: 'zhiye-editor'; type: 'selection-position'; selection: Selection }
  | { channel: 'zhiye-editor'; type: 'deselect' }
  | { channel: 'zhiye-editor'; type: 'inline-edit'; loc: string; text: string; index?: number; match?: string }
  | {
      channel: 'zhiye-editor';
      type: 'runtime-error';
      kind: string;
      message: string;
      source?: string;
      line?: number;
      detail?: string;
      url?: string;
      method?: string;
      status?: number;
      responseSnippet?: string;
      route?: string;
    };

export type BridgeOutbound =
  | { type: 'toggle'; enabled: boolean; loc?: string; mode?: 'chat' | 'visual' | 'manual' }
  | { type: 'apply-patches'; patches: Patch[] }
  | { type: 'select-parent' }
  | { type: 'deselect' }
  | { type: 'reset-errors' };

/** 技能包应用：只有文件，没有预览与发布 */
export const isSkillApp = (a: { projectKind?: string; type: string }) => a.projectKind === 'skill' || (a.projectKind === undefined && a.type === '开发skill');
/** 纯脚本项目：没有页面预览，和技能包一样只交付代码 */
export const isScriptApp = (a: { projectKind?: string }) => a.projectKind === 'script';
/** 单体后端/前后端一体托管应用（Python / Node / Java / Go / Dockerfile） */
export const isServiceApp = (a: { projectKind?: string }) => a.projectKind === 'service';
export const hasNoPreview = (a: { projectKind?: string; type: string }) => isSkillApp(a) || isScriptApp(a);

export interface MonolithEnvVar {
  key: string;
  value: string;
  secret: boolean;
  hasValue?: boolean;
  keepExisting?: boolean;
  updatedAt?: string;
}

export interface MonolithRelease {
  id: string;
  versionId: string | null;
  versionNumber?: number | null;
  slot?: 'live' | 'preview' | string;
  status: 'building' | 'succeeded' | 'failed';
  imageRef: string | null;
  durationMs?: number | null;
  promotedFromReleaseId?: string | null;
  errorCategory?: string | null;
  formallyPublished?: boolean;
  isCurrentLive?: boolean;
  rollbackable?: boolean;
  rollbackBlockedReason?: string | null;
  zeroRebuildReady?: boolean;
  error: string | null;
  startedAt: string;
  finishedAt: string | null;
}

export interface DeployDiagnosis {
  category: string;
  severity: string;
  title: string;
  summary: string;
  rootCause: string;
  suggestedFixes: string[];
  missingModules?: string[];
  envHints?: string[];
  autoHealable: boolean;
  excerpt?: string;
}

export interface ServiceMetrics {
  provider: string;
  running: boolean;
  pid: number | null;
  port: number | null;
  rssMb: number | null;
  cpuPercent: number | null;
  uptimeSeconds: number | null;
  memoryLimitMb: number;
  cpuLimitMillicores: number;
  releases: {
    totalReleases: number;
    succeededReleases: number;
    successRate: number;
    avgBuildMs: number;
    maxBuildMs: number;
  };
}

export interface ServiceDbTables {
  pgEnabled: boolean;
  schema: string | null;
  role: string | null;
  tables: {
    name: string;
    estimatedRows: number;
    columns: { name: string; type: string; nullable: boolean; defaultValue: string | null }[];
  }[];
}

export interface ServiceDbQueryResult {
  schema: string;
  durationMs: number;
  readOnly: boolean;
  kind: 'query' | 'update';
  columns: string[];
  rows: Record<string, unknown>[];
  rowCount?: number;
  affectedRows?: number;
}

export interface ServiceTopology {
  appId: string;
  customized: boolean;
  yaml: string;
  services: Record<string, unknown>[];
  updatedAt: string | null;
}

export interface ServiceGitCicd {
  configured: boolean;
  provider: 'gitlab' | 'github' | string;
  repoUrl: string;
  branch: string;
  hasWebhookSecret: boolean;
  hasAccessToken: boolean;
  autoDeploy: boolean;
  deploySlot: 'preview' | 'live' | string;
  lastCommitSha?: string | null;
  lastCommitMsg?: string | null;
  lastSyncAt?: string | null;
  lastStatus?: string | null;
  lastError?: string | null;
  updatedAt?: string | null;
  webhookPath: string;
  generatedWebhookSecret?: string;
}

export interface MonolithServiceStatus {
  appId: string;
  slug: string;
  provider: string;
  k8sNamespace?: string | null;
  configured: boolean;
  runtime?: string;
  framework?: string;
  frontendDir?: string;
  backendDir?: string;
  buildCmd?: string;
  startCmd?: string;
  port?: number;
  healthPath?: string;
  memoryMb?: number;
  cpuMillicores?: number;
  idleSleepMin?: number;
  pgEnabled?: boolean;
  pgSchema?: string | null;
  pvcEnabled?: boolean;
  pvcSizeGi?: number;
  status: 'building' | 'running' | 'sleeping' | 'stopped' | 'failed';
  desiredVersionId?: string | null;
  runningVersionId?: string | null;
  publishedVersionId?: string | null;
  previewVersionId?: string | null;
  previewStatus?: string | null;
  liveReady?: boolean;
  previewReady?: boolean;
  hasUnpublishedChanges?: boolean;
  canPromotePreview?: boolean;
  diagnosis?: DeployDiagnosis | null;
  imageRef?: string | null;
  lastAccessAt?: string | null;
  lastStartedAt?: string | null;
  lastError?: string | null;
  updatedAt?: string | null;
  envVars: MonolithEnvVar[];
  platformInjectedEnv?: { key: string; desc: string }[];
  releases: MonolithRelease[];
  quota?: {
    maxMemoryMb: number;
    maxCpuMillicores: number;
    maxPvcSizeGi: number;
    minIdleSleepMinutes: number;
    allowNeverSleep: boolean;
    maxServicesPerWorkspace: number;
    workspaceServiceCount: number;
    maxWorkspaceRunningMemoryMb: number;
    maxWorkspaceRunningCpuMillicores: number;
    workspaceRunningMemoryMb: number;
    workspaceRunningCpuMillicores: number;
  };
}

export interface MonolithLogs {
  status: string;
  provider: string;
  runtimeLogs: string;
  buildLog: string;
  lastError: string | null;
}

export interface MonolithDockerfile {
  custom: boolean;
  content: string;
}

export interface HelpKnowledgeArticle {
  id: string;
  slug: string;
  category: 'limits' | 'monolith' | 'preflight' | 'cloud' | 'guide' | 'faq' | string;
  title: string;
  shortTitle: string;
  badge?: string | null;
  summary: string;
  contentMd: string;
  keywords: string;
  askPrompt: string;
  sortOrder: number;
  forDocs: boolean;
  forBot: boolean;
  enabled: boolean;
  updatedBy?: string | null;
  updatedAt?: string | null;
}

export interface WorkspaceMemoryItem {
  id: string;
  category: 'profile' | 'preference' | 'stack' | 'domain' | 'rule';
  categoryLabel: string;
  content: string;
  source: 'manual' | 'auto';
  enabled: boolean;
  createdAt?: string | null;
  updatedAt?: string | null;
}

// ---- 应用访问统计 ----
export interface AppsSummary {
  total: number;
  published: number;
  totalPv: number;
  /** 每人最多拥有的应用数（不含已删除） */
  appLimit?: number;
  appsUsed?: number;
  /** 同时进行的任务数上限 */
  taskLimit?: number;
}
export type StatsRange = 'all' | 'today' | '7d' | '3d';
export interface AppStats {
  todayPv: number;
  totalPv: number;
  rangePv: number;
  daily: { date: string; pv: number }[];
}

// ---- SkillHub ----
export type SkillVisibility = 'private' | 'team' | 'public';
export interface SkillHubScope {
  value: string;
  label: string;
  kind: 'org';
  level: number;
  desc: string;
}
export interface SkillhubPublication {
  id?: string;
  versionId: string;
  visibility: SkillVisibility;
  changelog?: string;
  url: string;
  publishedAt?: string;
  skillId?: string;
  skillVersion?: string;
  status?: string;
  reviewStatus?: string;
  scanStatus?: number | null;
  scanStatusText?: string;
}
export interface SkillHubCategory {
  id: string;
  name: string;
  description?: string;
  count?: number;
  /** 父分类；根分类为空或 "0" */
  parentId?: string | null;
  icon?: string | null;
}
export interface SkillHubMarketItem {
  skillId: string;
  slug: string;
  name: string;
  summary?: string;
  owner?: string;
  version?: string;
  updatedAt?: string;
}
export interface SkillHubMarket {
  items: SkillHubMarketItem[];
  total: number;
  pageNo: number;
  limit: number;
}
export interface SkillHubInstall {
  id: string;
  skillId: string;
  name: string;
  description?: string;
  version: string;
  installed: boolean;
}

/** GET /api/tasks/active：当前用户进行中的任务（每人同时 1 个） */
export interface ActiveTaskInfo {
  task: Task;
  appId: string;
  appName: string;
}

export interface ConversationSummary {
  id: string;
  title: string;
  createdAt: string;
  updatedAt: string;
  lastMessage?: string | null;
}

export interface ConversationMessage {
  id: string;
  role: 'user' | 'assistant';
  content: string;
  createdAt: string;
}

export interface ConversationDetail extends ConversationSummary {
  messages: ConversationMessage[];
}

/** 数据源参数定义 */
export interface DataSourceParam {
  name: string;
  type: 'string' | 'number' | 'integer' | 'boolean' | 'date' | 'json';
  required: boolean;
  description: string;
  example: string;
  position?: 'query' | 'path' | 'header' | 'body' | null;
}

export interface AgwCallableApi {
  projectCode: string;
  projectName: string;
  projectPublicId: string;
  projectRole: string | null;
  apiId: string;
  apiName: string;
  apiCode: string;
  apiMethod: 'GET' | 'POST';
  apiPubUrl: string;
  grantTier: 'project' | 'person';
  matchedBy: string;
}

/** 人员管理：平台登录白名单条目 */
export interface LoginAllowlistItem {
  loginName: string;
  realName: string;
  note: string;
  /** user=普通用户，admin=管理员（登录时同步到 app_user.role） */
  role: 'user' | 'admin';
  enabled: boolean;
  createdBy: string;
  createdAt: string;
  updatedAt: string;
}

/** 登记的数据源（凭证永远不会返回，只有 hasSecret） */

export interface DataSourceInfo {
  id: string;
  key: string;
  name: string;
  description: string;
  method: 'GET' | 'POST';
  url: string;
  params: DataSourceParam[];
  sample: string | null;
  authType: 'none' | 'bearer' | 'header' | 'basic' | 'agw' | 'agw_key' | 'agw_client' | 'agw_user';
  authHeader: string | null;
  hasSecret: boolean;
  /** 平台登记（全员可用，只读） */
  platform: boolean;
  editable: boolean;
  provider: 'manual' | 'agw' | string;
  externalId: string | null;
  createdAt: string;
}

export interface AgwApiItem {
  id: string;
  name: string;
  code: string;
  description: string;
  method: string;
  path: string;
  appName: string | null;
  appCode: string | null;
  dataSourceName: string | null;
  paramCount: number;
  supported: boolean;
  unsupportedReason: string | null;
  importedSourceId: string | null;
}
export interface AgwApiPage {
  items: AgwApiItem[];
  totalElements: number;
  totalPages: number;
  number: number;
  size: number;
}

export interface DataSourceInput {
  key: string;
  name: string;
  description: string;
  method: 'GET' | 'POST';
  url: string;
  params: Partial<DataSourceParam>[];
  sample: string;
  authType: DataSourceInfo['authType'];
  authHeader?: string;
  /** 只在填写/更换时提交 */
  secret?: string;
}

export interface DataSourceCall {
  appId: string | null;
  origin: 'preview' | 'site' | 'test';
  status: number | null;
  ok: boolean;
  durationMs: number;
  error: string | null;
  at: string;
}

export interface TemplateRequirementDataSource {
  key: string;
  name: string;
  description?: string;
  platform?: boolean;
  provider?: string;
}

export interface TemplateRequirementConnector {
  kind: string;
  kindLabel: string;
  name: string;
  scope: 'platform' | 'workspace';
  sourceConnectorId?: string;
}

export interface TemplateRequirementEnvVar {
  key: string;
  secret?: boolean;
  source?: string;
}

export interface TemplateRequirements {
  dataSources?: TemplateRequirementDataSource[];
  connectors?: TemplateRequirementConnector[];
  envVars?: TemplateRequirementEnvVar[];
  cloud?: boolean;
  managedPg?: boolean;
  pvc?: boolean;
  strippedSecretFileCount?: number;
  projectKind?: string;
  sourceOrigin?: string;
  hasExternalDeps?: boolean;
}

export interface AppSetupCheckItem {
  category: 'dataSource' | 'connector' | 'envVar';
  key?: string;
  kind?: string;
  kindLabel?: string;
  name: string;
  description?: string;
  scope?: 'platform' | 'workspace';
  secret?: boolean;
  sourceConnectorId?: string;
  matchingSourceId?: string;
  matchingSourceName?: string;
  matchingConnectorId?: string;
  matchingConnectorName?: string;
  status: 'ready' | 'missing';
  action?: 'bind_source' | 'open_sources' | 'open_ecosystem' | 'rebind_connector' | 'open_service';
  hint: string;
}

export interface AppSetupCheck {
  needsSetup: boolean;
  sourceTemplateId: string | null;
  strippedSecretFileCount?: number;
  cloud?: boolean;
  managedPg?: boolean;
  pvc?: boolean;
  items: AppSetupCheckItem[];
  summary: { total: number; pending: number; ready: number };
}

export interface TemplateItem {
  id: string;
  name: string;
  description: string;
  type: AppType;
  projectKind: string | null;
  framework: string | null;
  sourceVersion: number | null;
  fileCount: number;
  mine: boolean;
  sourceAppId?: string | null;
  author: string | null;
  previewUrl: string | null;
  cloneCount: number;
  viewCount: number;
  likeCount: number;
  liked: boolean;
  featured: boolean;
  pinnedOrder: number;
  requirements?: TemplateRequirements;
  createdAt: string;
}

export interface TemplateDetail extends TemplateItem {
  siteUrl: string | null;
  related: TemplateItem[];
}

export type TemplateTab = 'all' | 'liked' | 'mine';
export type TemplateSort = 'new' | 'likes' | 'uses';
export interface TemplateQuery {
  tab?: TemplateTab;
  sort?: TemplateSort;
  type?: string;
  q?: string;
}

export type DashboardRange = 'today' | '7d' | '30d' | '90d' | 'all' | 'custom';
export type DashboardScope = 'platform' | 'workspace';

export interface DashboardActor {
  kind: 'user' | 'workspace';
  value: string;
  userId: string | null;
  workspaceId: string | null;
  loginName: string;
  realName: string;
  apps: number;
  tasks: number;
  label: string;
}

export interface DashboardCountItem {
  key: string;
  count: number;
  sample?: string;
}

export interface DashboardDailyRow {
  date: string;
  pv: number;
  appsCreated: number;
  activeWorkspaces: number;
  tasksTotal: number;
  tasksSucceeded: number;
  tasksFailed: number;
  versions: number;
  deployments: number;
  tokens: number;
  modelCalls: number;
  cost: number;
  messages: number;
  fnCalls: number;
  sourceCalls: number;
}

export interface DashboardTaskItem {
  id: string;
  workspaceId: string;
  appId: string;
  appName: string;
  type: string;
  status: string;
  phaseLabel: string;
  progress: number;
  errorCode: string | null;
  errorMessage: string | null;
  tokenUsed: number;
  durationMs: number;
  createdAt: string;
}

export interface DashboardData {
  meta: {
    scope: DashboardScope;
    range: DashboardRange;
    startDate: string;
    endDate: string;
    days: number;
    filterWorkspaceId: string | null;
    filterUserId: string | null;
    filterLabel: string;
    generatedAt: string;
    workspaceId: string;
    fivestarEnabled: boolean;
    skillhubEnabled: boolean;
  };
  actors: DashboardActor[];
  overview: {
    workspacesTotal: number;
    workspacesProductive: number;
    workspacesActiveRange: number;
    workspacesPrevRange?: number;
    ssoUsersTotal: number;
    appsTotal: number;
    appsRange: number;
    appsPrevRange: number;
    appsLimit: number;
    appsUsedInMyWs: number;
    appsPublished: number;
    appsFavorite: number;
    appsDeleted: number;
    appsReady: number;
    appsFailed: number;
    appsStopped: number;
    appsInProgress: number;
    pvTotal: number;
    pvRange: number;
    pvPrevRange: number;
    pvToday: number;
    pvYesterday: number;
    pvAvgDaily: number;
    appsWithPv: number;
    tasksTotal: number;
    tasksRange: number;
    tasksPrevRange: number;
    tasksSucceeded: number;
    tasksFailed: number;
    tasksCancelled: number;
    tasksActive: number;
    taskSuccessRate: number;
    taskAvgDurationSec: number;
    taskP50DurationSec: number;
    taskP90DurationSec: number;
    taskP95DurationSec: number;
    versionsTotal: number;
    versionsRange: number;
    versionsPrevRange?: number;
    deploymentsTotal: number;
    buildsTotal: number;
    modelCallsTotal: number;
    modelCallsRange: number;
    tokensInput: number;
    tokensOutput: number;
    tokensTotal: number;
    tokensRange: number;
    tokensPrevRange: number;
    costTotal: number;
    conversationsTotal: number;
    conversationsConverted: number;
    workbenchMessagesTotal: number;
    helpMessagesTotal: number;
    helpFeedbackTotal: number;
    cloudEnabledApps: number;
    cloudTablesTotal: number;
    fnCallsTotal: number;
    dataSourcesTotal: number;
    sourceCallsTotal: number;
    assetsTotal: number;
    assetsSizeBytes: number;
    templatesPublished: number;
    skillhubInstalled: number;
  };
  funnel: {
    key: string;
    label: string;
    count: number;
    baseKey?: string | null;
    rateLabel?: string | null;
    rateText?: string | null;
    subNote?: string | null;
    medianSec?: number | null;
  }[];
  trends: {
    daily: DashboardDailyRow[];
  };
  hourly: { hour: number; total: number; succeeded: number; failed: number }[];
  calendarHeatmap?: { date: string; tasks: number; apps: number; pv: number; total: number }[];
  cohortRetention?: {
    offsets: number[];
    totalNew: number;
    avgRates: (number | null)[];
    rows: { date: string; newUsers: number; rates: (number | null)[] }[];
  };
  sankeyFlow?: {
    total: number;
    nodes: { id: string; col: number; label: string; value: number }[];
    links: { source: string; target: string; value: number }[];
    topPaths: { path: string[]; count: number }[];
  };
  assetHealth?: {
    totalActive: number;
    readyCount: number;
    publishedCount: number;
    active7dCount: number;
    zombie7dCount: number;
    stalledCount: number;
    zombieSites: {
      id: string;
      workspaceId: string;
      name: string;
      slug: string;
      type: string;
      ownerName: string;
      ownerLogin: string;
      totalPv: number;
      lastPvDay: string | null;
      updatedAt: string;
    }[];
    stalledApps: {
      id: string;
      workspaceId: string;
      name: string;
      slug: string;
      type: string;
      phase: string;
      ownerName: string;
      ownerLogin: string;
      updatedAt: string;
    }[];
  };
  workspaces: {
    workspaceId: string;
    userId: string | null;
    ownerName: string;
    loginName: string;
    apps: number;
    published: number;
    tasks: number;
    rangeTasks: number;
    successRate: number;
    tokens: number;
    cost: number;
    pv: number;
    todayPv: number;
    lastActiveAt: string | null;
    trend7d?: number[];
  }[];
  apps: {
    byType: { key: string; count: number; published: number; pv: number }[];
    byProjectKind: DashboardCountItem[];
    byPhase: DashboardCountItem[];
    bySource: DashboardCountItem[];
    byMode: DashboardCountItem[];
    byStyle: DashboardCountItem[];
    topApps: {
      id: string;
      workspaceId: string;
      name: string;
      type: string;
      projectKind: string;
      phase: string;
      style: string;
      published: boolean;
      cloudEnabled: boolean;
      accessLevel: string;
      versions: number;
      tasks: number;
      tokensUsed: number;
      totalPv: number;
      todayPv: number;
      updatedAt: string;
      trend7d?: number[];
    }[];
  };
  tasks: {
    byType: {
      type: string;
      total: number;
      succeeded: number;
      failed: number;
      cancelled: number;
      active: number;
      successRate: number;
      avgDurationMs: number;
      maxDurationMs: number;
      avgTokens: number;
    }[];
    byStatus: DashboardCountItem[];
    errorCodes: DashboardCountItem[];
    retries: number;
    steerCount: number;
    checkpointsCount: number;
    eventsCount: number;
    queue: { pending: number; sent: number; cancelled: number; enableCloudCount: number };
    activeList: DashboardTaskItem[];
    recentFailures: DashboardTaskItem[];
    recentTasks: DashboardTaskItem[];
  };
  agentTelemetry: {
    tools: { tool: string; calls: number; failed: number; passRate: number }[];
    verifyChecks: { name: string; total: number; passed: number; failed: number; passRate: number }[];
    confirms: { kind: string; state: string; count: number }[];
    eventBreakdown: { thinking: number; todo: number; steer: number; verify: number };
  };
  llm: {
    totalCalls: number;
    inputTokens: number;
    outputTokens: number;
    totalTokens: number;
    totalCost: number;
    byModel: {
      provider: string;
      model: string;
      calls: number;
      inputTokens: number;
      outputTokens: number;
      totalTokens: number;
      avgTokensPerCall: number;
      cost: number;
    }[];
    byTaskType: { taskType: string; calls: number; inputTokens: number; outputTokens: number; totalTokens: number; cost: number }[];
    byAppModelSetting: DashboardCountItem[];
    quota: {
      enabled: boolean;
      available: boolean;
      packageName?: string | null;
      status?: string | null;
      usedTokens?: number | null;
      limitTokens?: number | null;
      remainingTokens?: number | null;
      resetAt?: string | null;
    };
  };
  versions: {
    bySource: DashboardCountItem[];
    byTaskStage: DashboardCountItem[];
    favoritedCount: number;
    notedCount: number;
    restoredCount: number;
    buildsTotal: number;
    buildsEditable: number;
    deploymentsTotal: number;
    deploymentsSucceeded: number;
    deploymentsFailed: number;
    pendingDrafts: number;
  };
  cloud: {
    enabledApps: number;
    disabledApps: number;
    tablesCount: number;
    tablePolicies: DashboardCountItem[];
    siteAccessLevels: DashboardCountItem[];
    activeSiteSessions: number;
    functions: {
      totalCalls: number;
      okCalls: number;
      errorCalls: number;
      successRate: number;
      avgDurationMs: number;
      p95DurationMs: number;
      byName: { name: string; calls: number; errors: number; avgDurationMs: number }[];
      recentErrors: { appId: string; appName: string; name: string; error: string | null; durationMs: number; at: string }[];
    };
  };
  monolithServices?: {
    total: number;
    running: number;
    sleeping: number;
    stopped: number;
    failed: number;
    pgEnabled: number;
    pvcEnabled: number;
    runningMemoryMb: number;
    byRuntime: DashboardCountItem[];
    releasesTotal: number;
    releasesSucceeded: number;
    releasesFailed: number;
    releaseSuccessRate: number;
  };
  dataSources: {
    workspaceCount: number;
    platformCount: number;
    boundAppsCount: number;
    totalBindings: number;
    byProvider: DashboardCountItem[];
    byMethod: DashboardCountItem[];
    byAuthType: DashboardCountItem[];
    calls: {
      totalCalls: number;
      okCalls: number;
      errorCalls: number;
      successRate: number;
      avgDurationMs: number;
      byOrigin: { origin: string; calls: number; errors: number }[];
      topSources: { id: string; key: string; name: string; provider: string; calls: number; errors: number; avgDurationMs: number }[];
    };
  };
  interactions: {
    conversations: {
      total: number;
      convertedToApp: number;
      conversionRate: number;
      userMessages: number;
      assistantMessages: number;
      thinkingMessages: number;
      filesTotal: number;
      fileVersionsTotal: number;
    };
    workbench: {
      totalMessages: number;
      userMessages: number;
      assistantMessages: number;
      systemMessages: number;
      elementContextMessages: number;
      skillAttachedMessages: number;
      assetAttachedMessages: number;
      steerMessages: number;
    };
    assets: {
      total: number;
      totalBytes: number;
      byCategory: { category: string; count: number; bytes: number }[];
      uploadsTotal: number;
      uploadsByFormat: DashboardCountItem[];
    };
    help: {
      conversations: number;
      userQuestions: number;
      assistantReplies: number;
      feedbackCount: number;
      recentFeedbacks: { id: string; workspaceId: string; content: string; createdAt: string }[];
    };
  };
  ecosystem: {
    skills: {
      selfBuiltCount: number;
      builtinCount: number;
      hubInstalledCount: number;
      hubInstalledBytes: number;
      hubInstalledFiles: number;
      publicationsCount: number;
      publicationsByReview: DashboardCountItem[];
      publicationsByVisibility: DashboardCountItem[];
    };
    myCommunity: {
      publishedWorks: number;
      totalViews: number;
      totalClones: number;
      totalLikes: number;
      likedByMe: number;
    };
    platformCommunity: {
      totalWorks: number;
      totalViews: number;
      totalClones: number;
      totalLikes: number;
      byAppType: { type: string; count: number; likes: number; clones: number }[];
      topWorks: { id: string; name: string; appType: string; author: string; views: number; clones: number; likes: number; createdAt: string }[];
    };
  };
  system: {
    runtime: {
      scope?: string;
      instances?: string[];
      tasks?: {
        total: number;
        succeeded: number;
        failed: number;
        cancelled: number;
        avgMs?: number;
        p95Ms?: number;
        maxMs?: number;
        byType?: Record<string, { count: number; errors: number; avgMs: number; p95Ms?: number; maxMs: number }>;
        failureCodes?: Record<string, number>;
      };
      sandbox?: { count: number; errors: number; avgMs: number; p95Ms?: number; maxMs: number };
      llm?: { count: number; errors: number; avgMs: number; p95Ms?: number; maxMs: number; retries: number; quotaErrors: number; quotaErrorRate: number };
      trend?: { hour: string; tasks: number; taskFailures: number; llmCalls: number; quotaErrors: number }[];
      alerts?: { level?: string; code: string; message: string; value: number; threshold: number }[];
    };
    rateLimits: {
      hitsLast10Min: number;
      rejectedLast10Min?: number;
      allowedLast10Min?: number;
      rejected24h?: number;
      activeWindowHits?: number;
      byBucket: { bucket: string; count: number; rejected10m?: number; allowed10m?: number; rejected24h?: number }[];
    };
    taskSignals: { pending: number; consumed: number };
    platformPulse: {
      workspaces: number;
      ssoUsers: number;
      totalApps: number;
      publishedApps: number;
      totalTasks: number;
      activeTasks: number;
      totalVersions: number;
      totalPv: number;
    };
    cluster?: {
      totalNodes?: number;
      onlineNodes?: number;
      workerSlotsTotal?: number;
      activeSandboxes?: number;
      queuedTasks?: number;
      expiredLeases?: number;
    };
  };
}

export interface ClusterNodeInfo {
  instanceId: string;
  isCurrent?: boolean;
  role: string;
  hostname: string;
  port: number;
  sandboxProvider: string;
  workerOwner: string;
  workerConcurrency: number;
  activeTasks: number;
  activeSandboxes: number;
  cpuPercent: number | null;
  heapUsedBytes: number;
  heapMaxBytes: number;
  heapPercent: number;
  sysMemUsedBytes: number;
  sysMemTotalBytes: number;
  status: 'online' | 'degraded' | 'offline' | string;
  persistedStatus?: string;
  gracefulStop?: boolean;
  staleHeartbeat?: boolean;
  heartbeatAgeSeconds: number;
  startedAt: string | null;
  heartbeatAt: string | null;
}

export interface ClusterQueueStats {
  queued: number;
  preparing: number;
  running: number;
  verifying: number;
  committing: number;
  cancelling: number;
  activeTotal: number;
  runningTotal: number;
  expiredLeases: number;
  oldestQueuedSeconds: number;
}

export interface SandboxItem {
  sandboxId: string;
  provider: string;
  kind?: 'session' | 'unregistered' | 'ledger-ghost' | 'destroyed' | 'failed' | string;
  state: string;
  taskId: string | null;
  taskStatus?: string | null;
  taskProgress?: number | null;
  taskPhase?: string | null;
  appId: string | null;
  appName?: string | null;
  workspaceId: string | null;
  userId?: string | null;
  ownerName?: string | null;
  ownerLoginName?: string | null;
  ownerInstance: string;
  ownerReplicaStatus?: string;
  onThisReplica?: boolean;
  taskRunning?: boolean;
  workerOwner?: string;
  externalRef: string;
  imageOrCmd: string;
  cpuLimit?: string | null;
  memoryLimit?: string | null;
  allowNet?: boolean;
  pid?: number | null;
  startupMs?: number | null;
  cpuPercent?: number | null;
  memoryUsedBytes?: number | null;
  memoryLimitBytes?: number | null;
  memoryPercent?: number | null;
  sampledAt?: string | null;
  createdAt: string | null;
  readyAt?: string | null;
  lastActiveAt?: string | null;
  destroyedAt?: string | null;
  destroyedBy?: string | null;
  destroyReason?: string | null;
  ageSeconds?: number;
  idleSeconds?: number;
  durationSeconds?: number;
  events?: OpsPlatformEvent[];
}

export interface SandboxInventorySummary {
  total: number;
  totalRows?: number;
  onThisReplica: number;
  runningTasks: number;
  byKind: Record<string, number>;
  byProvider: Record<string, number>;
  ghostCount: number;
  unregisteredCount: number;
  memoryUsedBytesTotal: number;
  memoryLimitBytesTotal: number;
  cpuPercentAvg: number | null;
  avgStartupMs: number;
  controlPlaneAvailable: boolean;
  controlPlaneComplete?: boolean;
  ledgerHistoryTruncated?: boolean;
  controlPlaneMessage?: string;
}

export interface ClusterOverviewResponse {
  generatedAt: string;
  currentInstanceId: string;
  sandboxProvider: string;
  nodesSummary: {
    total: number;
    online: number;
    degraded: number;
    offline: number;
    workerSlotsTotal: number;
    workerSlotsUsed: number;
  };
  nodes: ClusterNodeInfo[];
  queue: ClusterQueueStats;
  sandboxes: {
    ok: boolean;
    replicaId: string;
    provider: string;
    summary: SandboxInventorySummary;
    items: SandboxItem[];
  };
  runtimeMetrics: DashboardData['system']['runtime'];
}

export interface OpsSandboxLogsResponse {
  range: OpsLogRange;
  summary: {
    total: number;
    active: number;
    failed: number;
    destroyed: number;
    avgStartupMs: number;
    p95StartupMs: number;
  };
  total: number;
  items: SandboxItem[];
  events: OpsPlatformEvent[];
  limit: number;
  offset: number;
}

// ---- 日志排查中心 ----
export type OpsLogRange = '1h' | '24h' | '7d' | '30d' | 'all';

export interface OpsLogActor {
  kind: 'user' | 'workspace';
  value: string;
  userId: string | null;
  workspaceId: string | null;
  loginName: string;
  realName: string;
  tasks: number;
  failed: number;
}

export interface OpsTaskSummary {
  id: string;
  workspaceId: string;
  isMine: boolean;
  appId: string;
  appName: string;
  appType: string;
  projectKind: string;
  model: string;
  mode: string;
  ownerUserId: string | null;
  ownerLoginName: string;
  ownerName: string;
  type: TaskType;
  status: TaskStatus;
  active: boolean;
  phaseLabel: string;
  progress: number;
  attempt: number;
  errorCode: string | null;
  errorMessage: string | null;
  leaseOwner: string | null;
  tokenUsed: number;
  durationMs: number;
  eventCount: number;
  logEventCount: number;
  toolErrorCount: number;
  hasLogFile: boolean;
  logFileBytes: number;
  promptPreview: string;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
}

export interface OpsTaskDetail extends OpsTaskSummary {
  baseVersionId: string | null;
  resultVersionId: string | null;
  parentTaskId: string | null;
  idempotencyKey: string | null;
  leaseUntil: string | null;
  tokenBudget: number;
  input: Record<string, unknown>;
  result: Record<string, unknown> | null;
  todos: TodoItem[] | null;
  appDeleted: boolean;
}

export interface OpsTasksResponse {
  meta: {
    range: OpsLogRange;
    currentWorkspaceId: string;
    generatedAt: string;
  };
  summary: {
    total: number;
    active: number;
    failed: number;
    succeeded: number;
    cancelled: number;
  };
  errorCodes: { code: string; count: number }[];
  actors: OpsLogActor[];
  items: OpsTaskSummary[];
  total: number;
  limit: number;
  offset: number;
}

export interface OpsTaskEventRow {
  seq: number;
  type: string;
  payload: Record<string, unknown>;
  createdAt: string;
}

export interface OpsLogFileLine {
  no: number;
  level?: 'ERROR' | 'WARN' | 'INFO' | string;
  text: string;
}

export interface OpsLogFileView {
  fileName: string;
  exists: boolean;
  sizeBytes: number;
  updatedAt: string | null;
  totalLines: number;
  matchedLines: number;
  errorLines?: number;
  warnLines?: number;
  truncated: boolean;
  lines: OpsLogFileLine[];
}

export interface OpsModelUsageRow {
  id: number;
  provider: string;
  model: string | null;
  inputTokens: number;
  outputTokens: number;
  cost: number;
  createdAt: string;
}

export interface OpsTaskMessageRow {
  id: string;
  role: string;
  content: string;
  steer: boolean;
  elementContext: Record<string, unknown> | null;
  createdAt: string;
}

export interface OpsFunctionLogItem {
  id: number;
  appId: string;
  appName: string;
  workspaceId: string | null;
  ownerName: string;
  name: string;
  versionId: string | null;
  ok: boolean;
  durationMs: number;
  error: string | null;
  logs: string | null;
  caller: string | null;
  createdAt: string;
}

export interface OpsSourceCallItem {
  id: number;
  sourceId: string;
  sourceKey: string;
  sourceName: string;
  method: string;
  appId: string | null;
  appName: string;
  origin: 'preview' | 'site' | 'test' | string;
  status: number | null;
  ok: boolean;
  durationMs: number;
  error: string | null;
  createdAt: string;
}

export interface OpsPlatformEvent {
  id: number;
  category: 'cloud_schema' | 'llm_gateway' | 'api_error' | 'sandbox' | 'lifecycle' | string;
  level: 'INFO' | 'WARN' | 'ERROR' | string;
  action: string;
  workspaceId: string | null;
  userId: string | null;
  appId: string | null;
  appName: string | null;
  ownerName: string;
  taskId: string | null;
  ok: boolean;
  statusCode: number | null;
  durationMs: number | null;
  summary: string;
  detail: string | null;
  meta: Record<string, unknown>;
  createdAt: string;
}

export interface OpsPlatformEventsResponse {
  range: OpsLogRange;
  total: number;
  errorCount: number;
  byCategory: { category: string; count: number; errors: number }[];
  items: OpsPlatformEvent[];
  limit: number;
  offset: number;
}

export interface OpsCloudSchemaRow {
  appId: string;
  appName: string;
  workspaceId: string | null;
  ownerName: string;
  status: string;
  schemaName: string;
  tableCount: number;
  tableNames: string[];
  enabledAt: string | null;
  updatedAt: string | null;
}

export interface OpsSchemasResponse extends OpsPlatformEventsResponse {
  schemas: OpsCloudSchemaRow[];
}

export interface OpsTaskDetailResponse {
  task: OpsTaskDetail;
  eventCounts: Record<string, number>;
  events: OpsTaskEventRow[];
  modelUsages: OpsModelUsageRow[];
  messages: OpsTaskMessageRow[];
  checkpoint: {
    workspaceDir: string;
    agentDir: string | null;
    sessionFile: string | null;
    draftApplied: boolean;
  } | null;
  runnerLog: OpsLogFileView;
  sandboxes?: SandboxItem[];
  fnLogs: OpsFunctionLogItem[];
  sourceCalls: OpsSourceCallItem[];
  platformEvents?: OpsPlatformEvent[];
  cloudStatus?: {
    appId: string;
    status: string;
    schemaName: string;
    storagePrefix: string;
    enabledAt: string | null;
    updatedAt: string | null;
  } | null;
  cloudTables?: {
    name: string;
    columns: Record<string, string>;
    policy: Record<string, unknown> | null;
  }[];
}

export interface OpsTaskEventsDeltaResponse {
  task: {
    id: string;
    status: TaskStatus;
    phaseLabel: string;
    progress: number;
    errorCode: string | null;
    errorMessage: string | null;
    tokenUsed: number;
    startedAt: string | null;
    finishedAt: string | null;
    terminal: boolean;
  };
  events: OpsTaskEventRow[];
  lastSeq: number;
}

export interface OpsRuntimeResponse {
  target: 'api' | 'site' | 'web-build';
  sandboxProvider: string;
  runtimeDir: string;
  prometheusEndpoint: string;
  metrics: DashboardData['system']['runtime'] & {
    scope?: string;
    instances?: string[];
    alerts?: { code: string; level?: string; message: string; value: number; threshold: number }[];
  };
  clusterNodes?: ClusterNodeInfo[];
  file: OpsLogFileView;
  rateLimitHits?: {
    bucket: string;
    outcome?: 'allowed' | 'rejected' | string;
    code?: string | null;
    windowSeconds?: number;
    maxRequests?: number;
    currentCount?: number;
    createdAt: string;
  }[];
  auditLogs?: {
    id: string;
    actor: string;
    action: string;
    targetType: string;
    targetId: string;
    detail: Record<string, unknown>;
    createdAt: string;
  }[];
}

export type AdminFeedbackStatus = 'open' | 'in_progress' | 'resolved' | 'ignored';

export interface AdminCustomQuota {
  workspaceId: string;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  maxApps: number | null;
  dailyTaskLimit: number | null;
  maxConcurrentTasks: number | null;
  cloudDbQuotaMb?: number | null;
  serviceDbQuotaMb?: number | null;
  note: string | null;
  updatedBy: string | null;
  updatedAt: string;
  appCount: number;
  tasksToday: number;
  activeTasks: number;
}

export interface CloudDbQuotaInfo {
  usedBytes: number;
  quotaMb: number;
  quotaBytes: number;
  usagePercent: number;
  maxRowsPerTable: number;
  maxRowBytes: number;
  maxFieldBytes: number;
  writeBlocked: boolean;
  blockedByAdmin: boolean;
  blockedReason?: string | null;
  status: 'ok' | 'warning' | 'exceeded' | 'manual_blocked';
}

export interface AdminDatabaseUsageItem {
  appId: string;
  appName: string;
  kind: 'cloud' | 'service';
  schema: string;
  workspaceId: string;
  ownerLogin?: string | null;
  ownerRealName?: string | null;
  ownerName: string;
  usedBytes: number;
  quotaMb: number;
  customQuotaMb: number | null;
  usagePercent: number;
  rowEstimate: number;
  tableCount: number;
  status: 'ok' | 'warning' | 'exceeded' | 'manual_blocked';
  writeBlocked: boolean;
  blockedByAdmin: boolean;
  blockedReason?: string | null;
  lastScannedAt?: string | null;
}

export interface AdminDatabaseUsageResponse {
  defaults: {
    cloudMaxRowBytes: number;
    cloudMaxFieldBytes: number;
    cloudMaxRowsPerTable: number;
    cloudDefaultQuotaMb: number;
    cloudWritesPerSecond: number;
    cloudWritesPerMinute: number;
    serviceDefaultQuotaMb: number;
    serviceRoleConnectionLimit: number;
    serviceStatementTimeoutMs: number;
    serviceIdleTxTimeoutMs: number;
    serviceTempFileLimitMb: number;
    warnThresholdPercent: number;
    recoverThresholdPercent: number;
  };
  summary: {
    totalApps: number;
    cloudCount: number;
    serviceCount: number;
    totalUsedBytes: number;
    totalQuotaBytes: number;
    warningCount: number;
    blockedCount: number;
    lastScannedAt?: string | null;
  };
  items: AdminDatabaseUsageItem[];
}

export interface AdminFeedbackItem {
  id: string;
  workspaceId: string;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  conversationId: string | null;
  content: string;
  assetCount: number;
  status: AdminFeedbackStatus;
  adminNote: string | null;
  resolvedAt: string | null;
  createdAt: string;
}

export interface AdminDeletedAppItem {
  id: string;
  workspaceId: string;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  name: string;
  type: string;
  projectKind: string;
  phase: string;
  versionCount: number;
  deletedAt: string;
  updatedAt: string;
}

export interface AdminTemplateItem {
  id: string;
  workspaceId: string;
  name: string;
  description: string | null;
  type: string;
  projectKind: string;
  author: string | null;
  cloneCount: number;
  viewCount: number;
  likeCount: number;
  featured: boolean;
  pinnedOrder: number;
  createdAt: string;
}

export interface AdminRateLimitBucket {
  bucket: string;
  activeHits?: number;
  rejected24h?: number;
  allowed24h?: number;
  totalRejected?: number;
  totalHits: number;
  hits24h: number;
  lastHitAt: string;
  lastRejectedAt?: string | null;
}

export interface AdminAuditLogItem {
  id: string;
  actor: string;
  action: string;
  targetType: string;
  targetId: string;
  detail: Record<string, unknown>;
  createdAt: string;
}

export interface AdminUserItem {
  id: string;
  loginName: string;
  realName: string;
  email: string | null;
  role: 'admin' | 'user' | string;
  dbRole?: string;
  allowlisted: boolean;
  self: boolean;
  workspaceCount: number;
  appCount: number;
  createdAt: string;
  lastLoginAt: string | null;
}

export interface AdminPublishedAppItem {
  id: string;
  workspaceId: string;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  name: string;
  slug: string;
  type: string;
  projectKind: string;
  accessLevel: 'public' | 'login' | 'members' | string;
  publishedVersionId: string;
  totalPv: number;
  todayPv: number;
  updatedAt: string;
}

export interface AdminAppItem {
  id: string;
  workspaceId: string;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  name: string;
  slug: string;
  type: string;
  projectKind: string;
  phase: string;
  published: boolean;
  publishedVersionId: string | null;
  accessLevel: 'public' | 'login' | 'members' | string;
  versionCount: number;
  cloudEnabled: boolean;
  totalPv: number;
  todayPv: number;
  updatedAt: string;
  createdAt: string;
}

export interface AdminWorkspaceItem {
  workspaceId: string;
  ownerUserId: string | null;
  ownerLogin: string | null;
  ownerRealName?: string | null;
  ownerBound?: boolean;
  ownerName: string;
  appCount: number;
  publishedCount: number;
  deletedAppCount: number;
  conversationCount: number;
  dataSourceCount: number;
  sampleApps?: string[];
  lastActiveAt?: string | null;
  createdAt: string;
}

export interface AdminMonolithServiceItem {
  appId: string;
  name: string;
  slug: string;
  workspaceId: string;
  published: boolean;
  ownerLogin?: string | null;
  ownerRealName?: string | null;
  ownerName: string;
  runtime: string;
  framework: string;
  provider: string;
  status: string;
  port: number;
  memoryMb: number;
  cpuMillicores: number;
  idleSleepMin: number;
  pgEnabled: boolean;
  pgSchema?: string | null;
  pvcEnabled: boolean;
  pvcSizeGi: number;
  lastAccessAt?: string | null;
  lastStartedAt?: string | null;
  lastError?: string | null;
  updatedAt?: string | null;
}

export interface AdminOverview {
  currentActor: string;
  ssoRestricted: boolean;
  defaultQuota: {
    maxApps: number;
    dailyTaskLimit: number;
    maxConcurrentTasks: number;
    cloudDbQuotaMb?: number;
    serviceDbQuotaMb?: number;
  };
  customQuotas: AdminCustomQuota[];
  users?: AdminUserItem[];
  feedbacks: AdminFeedbackItem[];
  feedbackOpenCount: number;
  publishedApps?: AdminPublishedAppItem[];
  monolithServices?: AdminMonolithServiceItem[];
  allApps?: AdminAppItem[];
  workspaces?: AdminWorkspaceItem[];
  deletedApps: AdminDeletedAppItem[];
  templates: AdminTemplateItem[];
  rateLimitStats: {
    totalHits: number;
    activeWindowHits?: number;
    rejected24h?: number;
    allowed24h?: number;
    recentHits24h: number;
    buckets: AdminRateLimitBucket[];
  };
  pendingPublishReviewCount?: number;
  auditLogs: AdminAuditLogItem[];
}

export interface AdminWorkspaceProfile {
  owner: {
    workspaceId: string;
    ownerUserId: string | null;
    ownerLogin: string | null;
    ownerRealName: string | null;
    ownerEmail: string | null;
    ownerBound: boolean;
    ownerName: string;
    appCount: number;
    publishedCount: number;
    conversationCount: number;
    dataSourceCount: number;
    activeDays30d: number;
    totalPv30d: number;
    totalTasks30d: number;
    taskSuccessRate30d: number;
    lastLoginAt: string | null;
    createdAt: string;
  };
  daily30d: { date: string; tasks: number; pv: number }[];
  typeBreakdown: { key: string; count: number }[];
  apps: {
    id: string;
    name: string;
    slug: string;
    type: string;
    phase: string;
    published: boolean;
    totalPv: number;
    updatedAt: string;
  }[];
  timeline: {
    id: string;
    kind: string;
    taskType: string;
    status: string;
    errorCode: string | null;
    errorMessage: string | null;
    appId: string | null;
    appName: string;
    durationMs: number;
    createdAt: string;
  }[];
}

/** 生态级「应用 AI 助手」能力开关 */
export interface AssistantCapabilities {
  pageContext: boolean;
  cloudDb: boolean;
  dataSources: boolean;
  bitable: boolean;
  mcp: boolean;
  reportExport: boolean;
  feishuPush: boolean;
}

/** 工作空间级可复用 AI 助手预设（含内置 builtin-default 零配置标准版） */
export interface AssistantPreset {
  id: string;
  name: string;
  description: string;
  welcomeMessage: string;
  systemPersona: string;
  knowledgeText: string;
  quickPrompts: string[];
  mcpServerKeys: string[];
  feishuConnectorId: string | null;
  capabilities: AssistantCapabilities;
  builtin: boolean;
  createdAt: string | null;
  updatedAt: string | null;
}

export interface AssistantPresetInput {
  name: string;
  description?: string;
  welcomeMessage?: string;
  systemPersona?: string;
  knowledgeText?: string;
  quickPrompts?: string[];
  mcpServerKeys?: string[];
  feishuConnectorId?: string | null;
  capabilities?: Partial<AssistantCapabilities>;
}

/** 应用菜单权限定义（来自 cloud/policies.json 或控制台自定义） */
export interface AppMenuDef {
  key: string;
  label: string;
  path?: string | null;
  description?: string | null;
}

/** 应用角色定义（可聚合多个菜单权限） */
export interface AppRoleDef {
  key: string;
  label: string;
  menus: string[];
}

/** 单个成员的菜单与角色授权 */
export interface AppMemberGrant {
  menus: string[];
  roles: string[];
}

/** 应用 RBAC 菜单与角色权限配置（存入 app_site_access.rbac_config） */
export interface AppRbacConfig {
  menus: AppMenuDef[];
  roles: AppRoleDef[];
  memberGrants: Record<string, AppMemberGrant>;
}

/** 单表权限摘要（用于访问与登录页展示表级菜单门禁与行级范围） */
export interface TablePolicySummary {
  table: string;
  preset: string;
  allowMenus?: string[];
  allowRoles?: string[];
  readMenus?: string[];
  writeMenus?: string[];
  ownerField?: string | null;
}

/** 单应用 AI 助手运行配置 */
export interface AppAssistantConfig {
  appId: string;
  enabled: boolean;
  presetId: string | null;
  name: string;
  welcomeMessage: string;
  systemPersona: string;
  knowledgeText: string;
  quickPrompts: string[];
  mcpServerKeys: string[];
  feishuConnectorId: string | null;
  capabilities: AssistantCapabilities;
  updatedAt: string | null;
}

export interface AppAssistantSaveInput {
  enabled?: boolean;
  presetId?: string | null;
  applyPreset?: boolean;
  name?: string;
  welcomeMessage?: string;
  systemPersona?: string;
  knowledgeText?: string;
  quickPrompts?: string[];
  mcpServerKeys?: string[];
  feishuConnectorId?: string | null;
  capabilities?: Partial<AssistantCapabilities>;
}

/** 应用菜单权限定义（来自 cloud/policies.json 或控制台自定义） */
export interface AppMenuDef {
  key: string;
  label: string;
  path?: string | null;
  description?: string | null;
}

/** 应用角色定义（可聚合多个菜单权限） */
export interface AppRoleDef {
  key: string;
  label: string;
  menus: string[];
}

/** 单个成员的菜单与角色授权 */
export interface AppMemberGrant {
  menus: string[];
  roles: string[];
}

/** 应用 RBAC 菜单与角色权限配置（存入 app_site_access.rbac_config） */
export interface AppRbacConfig {
  menus: AppMenuDef[];
  roles: AppRoleDef[];
  memberGrants: Record<string, AppMemberGrant>;
}

/** 单表权限摘要（用于访问与登录页展示表级菜单门禁与行级范围） */
export interface TablePolicySummary {
  table: string;
  preset: string;
  allowMenus?: string[];
  allowRoles?: string[];
  readMenus?: string[];
  writeMenus?: string[];
  ownerField?: string | null;
}
