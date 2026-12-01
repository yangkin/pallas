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

export interface ProvenancePayload {
  visitorScope?: string;
  sources?: { name: string; kind: string; rows?: number; scope?: string }[];
}

export interface StreamHandlers {
  onStatus?: (label: string) => void;
  onStepDone?: (step: { label: string; detail: string }) => void;
  onResetDelta?: () => void;
  onDelta: (text: string) => void;
  onProvenance?: (prov: ProvenancePayload) => void;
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
    else if (ev === 'step_done') handlers.onStepDone?.({ label: String(data.label ?? ''), detail: String(data.detail ?? '') });
    else if (ev === 'reset_delta') handlers.onResetDelta?.();
    else if (ev === 'provenance') handlers.onProvenance?.(data as unknown as ProvenancePayload);
    else if (ev === 'done') finished = true;
    else if (ev === 'error') throw new Error(String(data.message ?? '分析中断，请稍后重试。'));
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
    throw new Error('分析连接意外中断，请重试。');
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
