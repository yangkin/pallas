import type {
  ConfirmRequest,
  FinishedPayload,
  StatusPayload,
  StepDetail,
  Task,
  TaskEvent,
  TaskStatus,
  TodoItem,
  ToolPayload,
  VerifyCheck,
} from '../api/types.ts';

export interface ToolItem {
  id: string;
  name: string;
  summary: string;
  state: 'start' | 'end';
  ok?: boolean;
  /** 结束事件的 seq（详情按需加载用） */
  seq?: number;
  detail?: StepDetail | string;
  detailOmitted?: boolean;
}

/** 生成视图的时间线：按事件顺序交错显示文字、思考、步骤、阶段与检查 */
export type TimelineItem =
  | { kind: 'text'; key: string; text: string }
  | { kind: 'thinking'; key: string; seq: number; text: string; done: boolean; durationMs?: number; textOmitted?: boolean }
  | { kind: 'tool'; key: string; id: string }
  | { kind: 'stage'; key: string; label: string }
  | { kind: 'verify'; key: string; checks: VerifyCheck[]; imageUrl?: string }
  | { kind: 'steer'; key: string; text: string };

export interface TaskStreamState {
  taskId: string | null;
  task: Task | null;
  status: TaskStatus | null;
  phaseLabel: string;
  progress: number;
  phases: string[];
  tools: ToolItem[];
  checks: VerifyCheck[];
  timeline: TimelineItem[];
  todos: TodoItem[];
  /** 收到第一条 todo 事件（用于自动展开待办） */
  todoSeen: boolean;
  agentText: string;
  logs: string[];
  finished: FinishedPayload | null;
  /** 最近一次确认请求（pending 时在输入框上方显示确认卡） */
  confirm: ConfirmRequest | null;
  /** 收到 pending 确认请求时的客户端时间戳（毫秒），用于展示等待计时 */
  confirmReceivedAt: number | null;
  /** 方案 A 实时草稿预览（任务进行中产出，完成后切回正式版本预览） */
  draftPreview: { url: string; rev: number } | null;
  connected: boolean;
  lastSeq: number;
}

export const emptyTaskStream = (taskId: string | null): TaskStreamState => ({
  taskId,
  task: null,
  status: null,
  phaseLabel: '',
  progress: 0,
  phases: [],
  tools: [],
  checks: [],
  timeline: [],
  todos: [],
  todoSeen: false,
  agentText: '',
  logs: [],
  finished: null,
  confirm: null,
  confirmReceivedAt: null,
  draftPreview: null,
  connected: false,
  lastSeq: 0,
});

const CONFIRM_STATE: Record<ConfirmRequest['state'], string> = {
  pending: '等待你确认',
  accepted: '已启用',
  declined: '暂不启用',
  timeout: '没有回应，暂不启用',
};

function confirmSummary(summary: string, c: ConfirmRequest | null) {
  const base = summary.split(' · ')[0];
  return c ? `${base} · ${CONFIRM_STATE[c.state] ?? c.state}` : base;
}

/** 轮询快照合并待办：服务端空数组 [] 绝不能清空前端 SSE 已收到的有效待办列表。 */
export function mergePolledTodos(polled: TodoItem[] | null | undefined, current: TodoItem[]): TodoItem[] {
  return Array.isArray(polled) && polled.length > 0 ? polled : current;
}

export function reduceEvent(s: TaskStreamState, e: TaskEvent): TaskStreamState {
  if (e.seq && e.seq <= s.lastSeq) return s; // 重连回放去重
  const next: TaskStreamState = { ...s, lastSeq: e.seq || s.lastSeq };
  const p = e.payload ?? {};
  switch (e.type) {
    case 'status': {
      const st = p as StatusPayload;
      next.status = st.status ?? next.status;
      if (typeof st.progress === 'number') {
        const clamped = Math.max(0, Math.min(100, st.progress));
        next.progress = Math.max(s.progress, clamped);
      }
      if (st.phaseLabel) {
        next.phaseLabel = st.phaseLabel;
        if (next.phases[next.phases.length - 1] !== st.phaseLabel && !next.phases.includes(st.phaseLabel)) {
          next.phases = [...next.phases, st.phaseLabel];
          next.timeline = [...next.timeline, { kind: 'stage', key: 'st' + (e.seq || next.timeline.length), label: st.phaseLabel }];
        }
      }
      break;
    }
    case 'agent_text': {
      const delta = String(p.delta ?? '');
      next.agentText = (next.agentText + delta).slice(-6000);
      if (!delta) break;
      const last = next.timeline[next.timeline.length - 1];
      next.timeline =
        last?.kind === 'text'
          ? [...next.timeline.slice(0, -1), { ...last, text: last.text + delta }]
          : [...next.timeline, { kind: 'text', key: 'tx' + (e.seq || next.timeline.length), text: delta }];
      break;
    }
    case 'tool': {
      const t = p as ToolPayload;
      const idx = next.tools.findIndex((x) => x.id === t.id);
      const item: ToolItem = {
        id: t.id,
        name: t.name,
        summary: t.summary,
        state: t.state,
        ok: t.ok,
        ...(t.state === 'end' ? { seq: e.seq } : {}),
        ...(t.detail !== undefined ? { detail: t.detail } : {}),
        ...(t.detailOmitted ? { detailOmitted: true } : {}),
      };
      if (t.name === 'request_confirm') item.summary = confirmSummary(t.summary, next.confirm);
      next.tools = idx >= 0 ? next.tools.map((x, i) => (i === idx ? { ...x, ...item } : x)) : [...next.tools, item].slice(-300);
      if (idx < 0 && t.name !== 'todo_write') next.timeline = [...next.timeline, { kind: 'tool', key: 'tl' + t.id, id: t.id }];
      break;
    }
    case 'verify':
      next.checks = Array.isArray(p.checks) ? p.checks : next.checks;
      if (Array.isArray(p.checks)) {
        const i = next.timeline.findIndex((x) => x.kind === 'verify');
        const prevShot = i >= 0 && next.timeline[i].kind === 'verify' ? next.timeline[i].imageUrl : undefined;
        const imageUrl = typeof p.imageUrl === 'string' && p.imageUrl.trim() ? p.imageUrl.trim() : prevShot;
        const item: TimelineItem = { kind: 'verify', key: 'vf', checks: p.checks, ...(imageUrl ? { imageUrl } : {}) };
        next.timeline = i >= 0 ? next.timeline.map((x, j) => (j === i ? item : x)) : [...next.timeline, item];
      }
      break;
    case 'todo':
      if (Array.isArray(p.items) && (p.items.length > 0 || s.todos.length === 0)) {
        next.todos = p.items;
        if (p.items.length > 0) next.todoSeen = true;
      }
      break;
    case 'thinking': {
      const seq = e.seq;
      const i = next.timeline.findIndex((x) => x.kind === 'thinking' && x.seq === seq);
      const item: TimelineItem = {
        kind: 'thinking',
        key: 'th' + seq,
        seq,
        text: String(p.text ?? ''),
        done: !!p.done,
        ...(typeof p.durationMs === 'number' ? { durationMs: p.durationMs } : {}),
        ...(p.textOmitted ? { textOmitted: true } : {}),
      };
      next.timeline = i >= 0 ? next.timeline.map((x, j) => (j === i ? item : x)) : [...next.timeline, item];
      break;
    }
    case 'thinking_delta': {
      const i = next.timeline.findIndex((x) => x.kind === 'thinking' && x.seq === p.blockSeq);
      if (i < 0) break;
      const cur = next.timeline[i] as Extract<TimelineItem, { kind: 'thinking' }>;
      if (typeof p.offset === 'number' && p.offset !== cur.text.length) break;
      next.timeline = next.timeline.map((x, j) => (j === i ? { ...cur, text: cur.text + String(p.delta ?? '') } : x));
      break;
    }
    case 'thinking_end': {
      next.timeline = next.timeline.map((x) =>
        x.kind === 'thinking' && x.seq === p.blockSeq ? { ...x, done: true, durationMs: typeof p.durationMs === 'number' ? p.durationMs : x.durationMs } : x,
      );
      break;
    }
    case 'steer':
      next.timeline = [...next.timeline, { kind: 'steer', key: 'sr' + (e.seq || next.timeline.length), text: String(p.text ?? '') }];
      break;
    case 'confirm': {
      const c = p as ConfirmRequest;
      const isNewPending = c.state === 'pending' && (next.confirm?.id !== c.id || next.confirm?.state !== 'pending');
      next.confirm =
        next.confirm?.id === c.id
          ? {
              ...next.confirm,
              ...c,
              title: c.title ?? next.confirm.title,
              items: c.items ?? next.confirm.items,
              options: c.options ?? next.confirm.options,
              createdAt: c.createdAt ?? next.confirm.createdAt ?? e.createdAt,
            }
          : { ...c, createdAt: c.createdAt ?? e.createdAt };
      if (isNewPending) {
        const parsed = e.createdAt ? Date.parse(e.createdAt) : NaN;
        next.confirmReceivedAt = Number.isFinite(parsed) ? parsed : Date.now();
      } else if (c.state !== 'pending') {
        next.confirmReceivedAt = null;
      }
      const ti = next.tools.map((x) => x.name).lastIndexOf('request_confirm');
      if (ti >= 0) next.tools = next.tools.map((x, i) => (i === ti ? { ...x, summary: confirmSummary(x.summary, next.confirm) } : x));
      break;
    }
    case 'draft_preview': {
      const url = typeof p.url === 'string' ? p.url.trim() : '';
      const rev = typeof p.rev === 'number' ? p.rev : (s.draftPreview?.rev ?? 0) + 1;
      if (url) next.draftPreview = { url, rev };
      break;
    }
    case 'log':
      next.logs = [...next.logs, String(p.line ?? '')].slice(-200);
      break;
    case 'finished': {
      const f = p as FinishedPayload;
      next.finished = f;
      next.status = f.status ?? next.status;
      next.draftPreview = null;
      if (f.status === 'SUCCEEDED') next.progress = 100;
      break;
    }
  }
  return next;
}
