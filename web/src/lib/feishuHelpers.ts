export type BitableAuthMode = 'user_oauth' | 'tenant_app';

export interface FeishuOAuthStatus {
  hasApp: boolean;
  connected: boolean;
  status: 'unconfigured' | 'app_only' | 'active' | 'expired' | 'error';
  brand: 'feishu' | 'lark';
  appId: string;
  starclawUrl: string;
  name?: string;
  openId?: string;
  avatar?: string;
  grantedScopes?: string;
  canReadBitable: boolean;
  canWriteBitable: boolean;
  canReadWiki: boolean;
  canReadDocx: boolean;
  canReadSheets: boolean;
  canSearchDrive: boolean;
  accessExpiresAt?: string;
  refreshExpiresAt?: string;
  lastError?: string;
  updatedAt?: string;
}

export interface FeishuDeviceStartResponse {
  flowId: string;
  verificationUrl: string;
  verificationUri?: string;
  userCode?: string;
  interval: number;
  expiresIn: number;
  expiresAt: string;
  requestedScope: string;
  requestedScopeCount?: number;
  discoveredFromApp?: boolean;
  scopeFallbackNote?: string;
  appId: string;
  brand: 'feishu' | 'lark';
}

export interface FeishuDevicePollResponse {
  status: 'pending' | 'authorized' | 'denied' | 'expired' | 'error';
  interval?: number;
  slowDown?: boolean;
  message?: string;
  oauth?: FeishuOAuthStatus;
}

export interface FeishuProbeTable {
  tableId: string;
  name: string;
  revision?: number;
}

export interface FeishuProbeResult {
  ok: boolean;
  appToken: string;
  selectedTableId: string;
  tables: FeishuProbeTable[];
  fieldNames: string[];
  authModeUsed: BitableAuthMode;
  authLabel: string;
  fallbackUsed: boolean;
  writable: boolean;
}

export interface ParsedBitableUrl {
  kind: 'base' | 'wiki' | 'unknown';
  appToken?: string;
  wikiToken?: string;
  tableId?: string;
  valid: boolean;
}

const BASE_RE = /\/base\/([A-Za-z0-9_-]+)/;
const WIKI_RE = /\/wiki\/([A-Za-z0-9_-]+)/;
const TABLE_RE = /[?&]table=([A-Za-z0-9_-]+)/;

/** 解析飞书多维表格浏览器链接（支持 /base/ 直连与 /wiki/ 知识库节点，可选 ?table=）。 */
export function parseFeishuBitableUrl(raw: string): ParsedBitableUrl {
  const url = (raw || '').trim();
  if (!url) return { kind: 'unknown', valid: false };
  const tableMatch = TABLE_RE.exec(url);
  const tableId = tableMatch?.[1] || undefined;

  const baseMatch = BASE_RE.exec(url);
  if (baseMatch?.[1]) {
    return { kind: 'base', appToken: baseMatch[1], tableId, valid: true };
  }
  const wikiMatch = WIKI_RE.exec(url);
  if (wikiMatch?.[1]) {
    return { kind: 'wiki', wikiToken: wikiMatch[1], tableId, valid: true };
  }
  return { kind: 'unknown', tableId, valid: false };
}

/** 将新的 tableId 写入（或替换到）多维表格 URL 的查询参数中。 */
export function replaceBitableUrlTableId(rawUrl: string, tableId: string): string {
  const url = (rawUrl || '').trim();
  if (!url || !tableId.trim()) return url;
  const tid = tableId.trim();
  if (TABLE_RE.test(url)) {
    return url.replace(/([?&]table=)[A-Za-z0-9_-]+/, `$1${tid}`);
  }
  return `${url}${url.includes('?') ? '&' : '?'}table=${encodeURIComponent(tid)}`;
}

/** 返回多维表格连接器卡片上的身份状态徽章。 */
export function bitableAuthBadge(connector: Record<string, unknown>): {
  label: string;
  tone: 'green' | 'blue' | 'amber';
  title?: string;
} {
  const cfg = (connector.config && typeof connector.config === 'object'
    ? connector.config
    : {}) as Record<string, unknown>;
  const authMode = String(connector.authMode ?? cfg.authMode ?? 'tenant_app');
  const writable = connector.writable !== false;
  if (authMode === 'user_oauth') {
    if (connector.oauthReady === false) {
      return {
        label: '个人身份授权 · 需重授',
        tone: 'amber',
        title: '工作区个人飞书授权已过期或已解除，请重新授权',
      };
    }
    return {
      label: writable ? '个人身份授权 · 可读写' : '个人身份授权 · 只读',
      tone: 'green',
      title: writable
        ? '使用工作区个人飞书身份读写，免逐表添加文档应用'
        : '当前个人飞书授权为只读（如星Claw默认 bitable:app:readonly），适合查询、统计与看板',
    };
  }
  return {
    label: '应用身份授权',
    tone: 'blue',
    title: '使用飞书应用凭证（tenant_access_token）访问，无需个人授权',
  };
}

/** 将个人飞书授权已获权限转换为直观能力胶囊清单。 */
export function formatFeishuScopeBadges(
  status: Partial<FeishuOAuthStatus> | null | undefined,
): Array<{ label: string; tone: 'green' | 'blue' | 'muted' }> {
  if (!status?.connected) return [];
  const out: Array<{ label: string; tone: 'green' | 'blue' | 'muted' }> = [];
  if (status.canWriteBitable) out.push({ label: '多维表格（可读写）', tone: 'green' });
  else if (status.canReadBitable) out.push({ label: '多维表格（只读）', tone: 'green' });
  if (status.canReadWiki) out.push({ label: '知识库 Wiki', tone: 'blue' });
  if (status.canReadDocx) out.push({ label: '云文档 Docx', tone: 'blue' });
  if (status.canReadSheets) out.push({ label: '电子表格', tone: 'blue' });
  if (status.canSearchDrive) out.push({ label: '云空间检索', tone: 'muted' });
  return out;
}

export interface BitableDraftValidationInput {
  name: string;
  bitableUrl: string;
  authMode: BitableAuthMode;
  oauthConnected: boolean;
  useWorkspaceApp: boolean;
  hasWorkspaceApp: boolean;
  appId: string;
  appSecret: string;
  isEdit: boolean;
  hasExistingSecrets: boolean;
}

/** 校验多维表格连接器草稿表单；无错误返回 null。 */
export function validateBitableDraft(input: BitableDraftValidationInput): string | null {
  if (!input.name.trim()) return '请填写连接器名称';
  const parsed = parseFeishuBitableUrl(input.bitableUrl);
  if (!parsed.valid) {
    return '请粘贴包含 /base/ 或 /wiki/ 的完整飞书多维表格链接';
  }
  if (input.authMode === 'user_oauth') {
    if (!input.oauthConnected) {
      return '当前工作区尚未完成个人身份授权，请先在「飞书授权 → 个人身份授权」中完成授权';
    }
    return null;
  }
  if (input.useWorkspaceApp) {
    if (!input.hasWorkspaceApp) {
      return '当前工作区尚未保存飞书应用，请填写飞书 App ID 与 App Secret';
    }
    return null;
  }
  if (!input.appId.trim()) return '请填写飞书应用的 App ID';
  if (!input.appSecret.trim() && !(input.isEdit && input.hasExistingSecrets)) {
    return '请填写飞书应用的 App Secret';
  }
  return null;
}

/** 整理多维表格连通测试结果文案，包含记录条数、表头列名与身份提示。 */
export function formatBitableTestSummary(res: Record<string, unknown> | null | undefined): string {
  if (!res) return '连通正常，已连接飞书开放平台';
  const total = typeof res.total === 'number' ? res.total : undefined;
  const fields = Array.isArray(res.fieldNames) ? res.fieldNames.map(String).filter(Boolean) : [];
  const fallbackUsed = Boolean(res.fallbackUsed);
  const authUsed = String(res.authModeUsed ?? '');

  const parts: string[] = ['连通正常'];
  if (total !== undefined) parts.push(`共 ${total} 条记录`);
  if (fields.length > 0) {
    const preview = fields.slice(0, 4).join('、') + (fields.length > 4 ? ` 等 ${fields.length} 列` : '');
    parts.push(`表头：${preview}`);
  }
  if (fallbackUsed) {
    parts.push('个人身份授权');
  } else if (authUsed === 'user_oauth') {
    parts.push('个人身份授权');
  } else if (authUsed === 'tenant_app') {
    parts.push('应用身份授权');
  }
  return parts.join(' · ');
}

export const FEISHU_FLOW_STORAGE_KEY = 'pallas.feishu.oauth.flow';

const FEISHU_SCOPE_DOMAIN_LABELS: Record<string, string> = {
  bitable: '多维表格',
  wiki: '知识库 Wiki',
  docx: '云文档 Docx',
  docs: '云文档',
  sheets: '电子表格',
  drive: '云空间',
  contact: '通讯录',
  im: '消息与群组',
  calendar: '日历',
  task: '任务',
  minutes: '妙记',
  search: '搜索',
};

/** 把 Device Flow 返回的真实 scope 字符串按业务域分组展示，避免只显示数量不显示权限内容。 */
export function groupFeishuScopes(rawScope: string | null | undefined): Array<{ domain: string; label: string; scopes: string[] }> {
  const scopes = [...new Set((rawScope ?? '').trim().split(/[\s,]+/).filter(Boolean))].sort();
  const groups = new Map<string, { domain: string; label: string; scopes: string[] }>();
  for (const scope of scopes) {
    const domain = scope.includes(':') ? scope.split(':', 1)[0] : scope;
    const key = domain || 'other';
    if (!groups.has(key)) {
      groups.set(key, { domain: key, label: FEISHU_SCOPE_DOMAIN_LABELS[key] ?? key, scopes: [] });
    }
    groups.get(key)!.scopes.push(scope);
  }
  return [...groups.values()];
}
