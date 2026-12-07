import { ApiError } from './client';
import { getPlatformToken } from '../lib/platformToken';

export type TokenUsageRange = 'all' | 'today' | '7d' | '30d' | '90d' | 'custom';
export type TokenUsageAppStatus = 'active' | 'all' | 'deleted';
export type TokenUsageSortBy =
  | 'totalTokens'
  | 'inputTokens'
  | 'outputTokens'
  | 'calls'
  | 'cost'
  | 'planningTotal'
  | 'buildingTotal'
  | 'runtimeTotal'
  | 'lastUsedAt';

export interface AppTokenUsageStages {
  preChat: number;
  plan: number;
  planGen?: number;
  planChat?: number;
  generate: number;
  modify: number;
  workbenchAsk: number;
  otherBuild: number;
  appAi: number;
  appAssistant: number;
}

export interface AppTokenUsageItem {
  rank: number;
  appId: string;
  appName: string;
  slug: string | null;
  type: string | null;
  projectKind: string | null;
  phase: string | null;
  published: boolean;
  deleted: boolean;
  purged: boolean;
  deletedAt: string | null;
  workspaceId: string | null;
  ownerLogin: string | null;
  ownerRealName: string | null;
  ownerName: string;
  totalTokens: number;
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
  calls: number;
  cost: number;
  taskCount: number;
  planningTotal: number;
  buildingTotal: number;
  runtimeTotal: number;
  sharePct: number;
  stages: AppTokenUsageStages;
  firstUsedAt: string | null;
  lastUsedAt: string | null;
}

export interface AppTokenUsageSummary {
  totalTokens: number;
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
  cacheHitRate: number;
  totalCalls: number;
  totalCost: number;
  appCountWithUsage: number;
  topAppId: string | null;
  topAppName: string | null;
  topAppTokens: number;
  nonAppTokens: number;
  nonAppCalls: number;
  nonAppCost: number;
  planningTotal: number;
  buildingTotal: number;
  runtimeTotal: number;
  stageTotals: AppTokenUsageStages;
}

export interface AppTokenUsageResponse {
  meta: {
    range: TokenUsageRange;
    startDate: string | null;
    endDate: string | null;
    status: TokenUsageAppStatus;
    stage: string;
    sortBy: TokenUsageSortBy;
    sortDir: 'asc' | 'desc';
  };
  summary: AppTokenUsageSummary;
  items: AppTokenUsageItem[];
  pagination: {
    page: number;
    pageSize: number;
    total: number;
    totalPages: number;
  };
}

export interface AppTokenStageBreakdown {
  stage: string;
  label: string;
  group: 'planning' | 'building' | 'runtime';
  calls: number;
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
  totalTokens: number;
  cost: number;
  sharePct: number;
}

export interface AppTokenModelBreakdown {
  provider: string;
  model: string;
  calls: number;
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
  totalTokens: number;
  avgTokensPerCall: number;
  cost: number;
  sharePct: number;
}

export interface AppTokenDailyPoint {
  date: string;
  totalTokens: number;
  planningTokens: number;
  buildingTokens: number;
  runtimeTokens: number;
  inputTokens: number;
  outputTokens: number;
  calls: number;
  cost: number;
}

export interface AppTokenRecentTask {
  id: string;
  type: string;
  status: string;
  phaseLabel: string | null;
  tokens: number;
  calls: number;
  cost: number;
  durationMs: number;
  createdAt: string;
}

export interface AppTokenRecentCall {
  id: number;
  taskId: string | null;
  conversationId: string | null;
  stage: string;
  stageLabel: string;
  group: 'planning' | 'building' | 'runtime';
  provider: string;
  model: string;
  inputTokens: number;
  outputTokens: number;
  cachedTokens: number;
  reasoningTokens: number;
  totalTokens: number;
  cost: number;
  createdAt: string;
}

export interface AppTokenDetailResponse {
  meta: {
    range: TokenUsageRange;
    startDate: string | null;
    endDate: string | null;
  };
  app: {
    id: string;
    name: string;
    slug: string | null;
    type: string | null;
    projectKind: string | null;
    phase: string | null;
    published: boolean;
    deleted: boolean;
    purged: boolean;
    deletedAt?: string | null;
    workspaceId: string | null;
    ownerLogin?: string | null;
    ownerRealName?: string | null;
    ownerName: string;
    createdAt?: string | null;
    updatedAt?: string | null;
  };
  summary: {
    totalTokens: number;
    inputTokens: number;
    outputTokens: number;
    cachedTokens: number;
    reasoningTokens: number;
    cacheHitRate: number;
    calls: number;
    cost: number;
    taskCount: number;
    planningTotal: number;
    buildingTotal: number;
    runtimeTotal: number;
    firstUsedAt: string | null;
    lastUsedAt: string | null;
  };
  byStage: AppTokenStageBreakdown[];
  byModel: AppTokenModelBreakdown[];
  daily: AppTokenDailyPoint[];
  recentTasks: AppTokenRecentTask[];
  recentCalls: AppTokenRecentCall[];
}

export interface AppTokenUsageQuery {
  range?: TokenUsageRange;
  startDate?: string;
  endDate?: string;
  q?: string;
  workspaceId?: string;
  status?: TokenUsageAppStatus;
  stage?: string;
  sortBy?: TokenUsageSortBy;
  sortDir?: 'asc' | 'desc';
  page?: number;
  pageSize?: number;
}

async function getJson<T>(path: string, params: Record<string, string | number | undefined | null> = {}): Promise<T> {
  const sp = new URLSearchParams();
  for (const [k, v] of Object.entries(params)) {
    if (v === undefined || v === null || v === '') continue;
    sp.set(k, String(v));
  }
  const url = sp.size > 0 ? `${path}?${sp.toString()}` : path;
  const headers: Record<string, string> = { Accept: 'application/json' };
  const token = getPlatformToken();
  if (token) headers.Authorization = `Bearer ${token}`;

  let res: Response;
  try {
    res = await fetch(url, { method: 'GET', headers, credentials: 'include' });
  } catch {
    throw new ApiError('网络连接中断，请检查网络后重试。', 'NETWORK', 0);
  }
  if (!res.ok) {
    let code = `HTTP_${res.status}`;
    let message = `请求未完成（${res.status}），请稍后重试。`;
    try {
      const err = await res.json();
      if (err && typeof err.message === 'string') message = err.message;
      if (err && typeof err.code === 'string') code = err.code;
    } catch {
      /* 非 JSON 错误体 */
    }
    throw new ApiError(message, code, res.status);
  }
  const text = await res.text();
  return (text ? JSON.parse(text) : {}) as T;
}

export function fetchAdminAppTokenUsage(query: AppTokenUsageQuery = {}): Promise<AppTokenUsageResponse> {
  return getJson<AppTokenUsageResponse>('/api/admin/token-usage/apps', {
    range: query.range ?? 'all',
    startDate: query.startDate,
    endDate: query.endDate,
    q: query.q?.trim() || undefined,
    workspaceId: query.workspaceId || undefined,
    status: query.status ?? 'active',
    stage: query.stage && query.stage !== 'all' ? query.stage : undefined,
    sortBy: query.sortBy ?? 'totalTokens',
    sortDir: query.sortDir ?? 'desc',
    page: query.page ?? 1,
    pageSize: query.pageSize ?? 20,
  });
}

export function fetchAdminAppTokenDetail(
  appId: string,
  params: { range?: TokenUsageRange; startDate?: string; endDate?: string } = {},
): Promise<AppTokenDetailResponse> {
  return getJson<AppTokenDetailResponse>(`/api/admin/token-usage/apps/${encodeURIComponent(appId)}`, {
    range: params.range ?? 'all',
    startDate: params.startDate,
    endDate: params.endDate,
  });
}
