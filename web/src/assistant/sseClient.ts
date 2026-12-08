/**
 * 应用内悬浮 AI 助手 SSE 流式客户端：
 * - 预览态：携带 Bearer 应用令牌调用 {api}/assistant/*
 * - 发布态：同源 /__zhiye/assistant/* + X-Zhiye-Request + credentials: 'same-origin'
 */

export interface AssistantRuntimeCfg {
  appId: string;
  api: string;
  token?: string;
  site?: boolean;
  user?: { id?: string; loginName?: string; name?: string; admin?: boolean } | null;
  assistant?: {
    enabled: boolean;
    name: string;
    welcome: string;
    quickPrompts: string[];
    pageContext: boolean;
    reportExport: boolean;
    feishuPush: boolean;
  };
}

export type SourceAuthIdentity =
  | 'visitor'
  | 'workspace_owner'
  | 'connector'
  | 'app_credential'
  | 'repo_snapshot'
  | 'page_dom'
  | string;

export interface ProvenanceSource {
  name: string;
  kind: string;
  rows?: number;
  totalRows?: number;
  returnedRows?: number;
  partial?: boolean;
  scope?: string;
  authIdentity?: SourceAuthIdentity;
  authLabel?: string;
}

export interface ProvenancePayload {
  visitorScope?: string;
  visitorRoles?: string[];
  sources?: ProvenanceSource[];
}

export interface DoneMeta {
  tokens?: number;
  incomplete?: boolean;
  reason?: string;
  message?: string;
  completedSteps?: string[];
  uncompletedStep?: string;
  retryable?: boolean;
  canonicalContent?: string;
  verifiedCorrected?: boolean;
  verifiedDriven?: boolean;
  verifiedValue?: number | null;
  verifiedMetrics?: Record<string, unknown>[];
  expectedVerifiedMetric?: boolean;
}

export class AssistantStreamError extends Error {
  code?: string;
  incomplete?: boolean;
  completedSteps?: string[];
  uncompletedStep?: string;
  constructor(
    message: string,
    meta?: { code?: string; incomplete?: boolean; completedSteps?: string[]; uncompletedStep?: string },
  ) {
    super(message);
    this.name = 'AssistantStreamError';
    this.code = meta?.code;
    this.incomplete = meta?.incomplete;
    this.completedSteps = meta?.completedSteps;
    this.uncompletedStep = meta?.uncompletedStep;
  }
}

export interface StreamHandlers {
  onStatus?: (label: string) => void;
  onStepDone?: (step: { label: string; detail: string; ok?: boolean }) => void;
  onVerifiedMetric?: (metric: Record<string, unknown>) => void;
  onResetDelta?: () => void;
  onDelta: (text: string) => void;
  onProvenance?: (prov: ProvenancePayload) => void;
  onDone?: (meta: DoneMeta) => void;
}

function authHeaders(cfg: AssistantRuntimeCfg): Record<string, string> {
  const h: Record<string, string> = { 'Content-Type': 'application/json' };
  if (cfg.token) h.Authorization = `Bearer ${cfg.token}`;
  if (cfg.site) h['X-Zhiye-Request'] = '1';
  return h;
}

export async function streamAssistantChat(
  cfg: AssistantRuntimeCfg,
  payload: { runId: string; message: string; history: { role: 'user' | 'assistant'; content: string }[]; pageContext?: unknown },
  handlers: StreamHandlers,
  signal: AbortSignal,
): Promise<void> {
  const res = await fetch(`${cfg.api}/assistant/chat`, {
    method: 'POST',
    headers: { ...authHeaders(cfg), Accept: 'text/event-stream' },
    credentials: cfg.site ? 'same-origin' : 'omit',
    body: JSON.stringify(payload),
    signal,
  });
  if (!res.ok || !res.body) {
    let msg = `请求失败（HTTP ${res.status}）`;
    try {
      const err = (await res.json()) as { message?: string };
      if (err?.message) msg = err.message;
    } catch {
      // ignore
    }
    throw new Error(msg);
  }

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buf = '';
  let ev = '';
  let finished = false;

  const consume = (line: string) => {
    if (!line) {
      ev = '';
      return;
    }
    if (line.startsWith('event:')) {
      ev = line.slice(6).trim();
      return;
    }
    if (!line.startsWith('data:')) return;
    const raw = line.slice(5).trim();
    if (!raw) return;
    let data: Record<string, unknown>;
    try {
      data = JSON.parse(raw) as Record<string, unknown>;
    } catch {
      return;
    }
    if (ev === 'delta' && typeof data.text === 'string') handlers.onDelta(data.text);
    else if (ev === 'status' && typeof data.label === 'string') handlers.onStatus?.(data.label);
    else if (ev === 'step_done') {
      handlers.onStepDone?.({
        label: String(data.label ?? ''),
        detail: String(data.detail ?? ''),
        ...(typeof data.ok === 'boolean' ? { ok: data.ok } : {}),
      });
    } else if (ev === 'verified_metric') handlers.onVerifiedMetric?.(data);
    else if (ev === 'reset_delta') handlers.onResetDelta?.();
    else if (ev === 'provenance') handlers.onProvenance?.(data as unknown as ProvenancePayload);
    else if (ev === 'done') {
      finished = true;
      const completedSteps = Array.isArray(data.completedSteps)
        ? data.completedSteps.map((x) => String(x ?? '').trim()).filter(Boolean)
        : undefined;
      const verifiedMetrics = Array.isArray(data.verifiedMetrics)
        ? data.verifiedMetrics.filter((x): x is Record<string, unknown> => Boolean(x && typeof x === 'object'))
        : undefined;
      handlers.onDone?.({
        tokens: typeof data.tokens === 'number' ? data.tokens : undefined,
        incomplete: data.incomplete === true,
        reason: typeof data.reason === 'string' ? data.reason : undefined,
        message: typeof data.message === 'string' ? data.message : undefined,
        completedSteps,
        uncompletedStep: typeof data.uncompletedStep === 'string' ? data.uncompletedStep : undefined,
        retryable: typeof data.retryable === 'boolean' ? data.retryable : undefined,
        canonicalContent: typeof data.canonicalContent === 'string' ? data.canonicalContent : undefined,
        verifiedCorrected: typeof data.verifiedCorrected === 'boolean' ? data.verifiedCorrected : undefined,
        verifiedDriven: typeof data.verifiedDriven === 'boolean' ? data.verifiedDriven : undefined,
        verifiedValue:
          typeof data.verifiedValue === 'number' || data.verifiedValue === null ? data.verifiedValue : undefined,
        verifiedMetrics,
        expectedVerifiedMetric:
          typeof data.expectedVerifiedMetric === 'boolean' ? data.expectedVerifiedMetric : undefined,
      });
    } else if (ev === 'error') {
      const completedSteps = Array.isArray(data.completedSteps)
        ? data.completedSteps.map((x) => String(x ?? '').trim()).filter(Boolean)
        : undefined;
      throw new AssistantStreamError(String(data.message ?? '分析中断，请稍后重试。'), {
        code: typeof data.code === 'string' ? data.code : undefined,
        incomplete: data.incomplete === true,
        completedSteps,
        uncompletedStep: typeof data.uncompletedStep === 'string' ? data.uncompletedStep : undefined,
      });
    }
  };

  for (;;) {
    const { value, done } = await reader.read();
    if (done) break;
    buf += decoder.decode(value, { stream: true });
    let idx: number;
    while ((idx = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, idx).replace(/\r$/, '');
      buf = buf.slice(idx + 1);
      consume(line);
    }
  }
  buf += decoder.decode();
  if (buf) consume(buf.replace(/\r$/, ''));
  if (!finished && !signal.aborted) {
    throw new AssistantStreamError('分析连接意外中断，当前内容未完成，请点击「重试」。', {
      code: 'STREAM_INTERRUPTED',
      incomplete: true,
      uncompletedStep: '接收完整回复正文',
    });
  }
}

export async function stopAssistantRun(cfg: AssistantRuntimeCfg, runId: string): Promise<void> {
  try {
    await fetch(`${cfg.api}/assistant/stop`, {
      method: 'POST',
      headers: authHeaders(cfg),
      credentials: cfg.site ? 'same-origin' : 'omit',
      body: JSON.stringify({ runId }),
    });
  } catch {
    // ignore
  }
}

export async function pushReportFeishu(
  cfg: AssistantRuntimeCfg,
  body: { title: string; summary: string; kpis?: { label: string; value: string; unit?: string }[] },
): Promise<void> {
  const res = await fetch(`${cfg.api}/assistant/push-feishu`, {
    method: 'POST',
    headers: authHeaders(cfg),
    credentials: cfg.site ? 'same-origin' : 'omit',
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    let msg = `推送失败（HTTP ${res.status}）`;
    try {
      const err = (await res.json()) as { message?: string };
      if (err?.message) msg = err.message;
    } catch {
      // ignore
    }
    throw new Error(msg);
  }
}
