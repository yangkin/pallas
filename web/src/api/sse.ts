import { useEffect, useRef, useState } from 'react';
import { api } from './client';
import { isTerminal, type Task, type TaskEvent } from './types';
import {
  emptyTaskStream,
  mergePolledTodos,
  reduceEvent,
  type TaskStreamState,
  type TimelineItem,
  type ToolItem,
} from '../lib/taskStreamReducer';

export { mergePolledTodos, reduceEvent, type TaskStreamState, type TimelineItem, type ToolItem };

/**
 * 订阅任务 SSE。进度来自服务端事件和真实任务快照；SSE 被代理缓冲或断连时每 3 秒回查一次，避免卡片永久停在旧状态。
 * onFinished 在流里收到 finished（或快照即为终态）后调用一次，参数为最新的 Task。
 */
export function useTaskStream(
  taskId: string | null | undefined,
  onFinished?: (task: Task) => void,
  opts?: { historical?: boolean },
): TaskStreamState {
  const [state, setState] = useState<TaskStreamState>(() => emptyTaskStream(taskId ?? null));
  const cb = useRef(onFinished);
  cb.current = onFinished;
  const historical = !!opts?.historical;

  useEffect(() => {
    setState(emptyTaskStream(taskId ?? null));
    if (!taskId) return;
    let closed = false;
    let es: EventSource | null = null;
    let reconnectTimer: number | null = null;
    let lastSeq = 0;
    let finishedFired = false;

    const finish = async () => {
      if (finishedFired) return;
      finishedFired = true;
      es?.close();
      try {
        const task = await api.getTask(taskId);
        if (closed) return;
        setState((s) => ({
          ...s,
          task,
          status: task.status,
          phaseLabel: task.phaseLabel || s.phaseLabel,
          progress: task.status === 'SUCCEEDED' ? 100 : s.progress,
          draftPreview: null,
          connected: false,
        }));
        cb.current?.(task);
      } catch {
        if (!closed) setState((s) => ({ ...s, connected: false }));
      }
    };

    api
      .getTask(taskId)
      .then((task) => {
        if (closed) return;
        setState((s) =>
          s.lastSeq > 0
            ? { ...s, task, todos: mergePolledTodos(task.todos, s.todos) }
            : {
                ...s,
                task,
                status: task.status,
                phaseLabel: task.phaseLabel,
                progress: Math.max(s.progress, task.progress),
                todos: mergePolledTodos(task.todos, s.todos),
              },
        );
      })
      .catch(() => undefined);

    if (historical) {
      // 历史暂停/失败任务同样回放已持久化的任务事件，让用户看清中断前做了什么；收到 finished 或空闲超时即关闭，绝不触发 onFinished 回调
      let idleTimer: number | null = null;
      const stopReplay = () => {
        if (idleTimer !== null) {
          window.clearTimeout(idleTimer);
          idleTimer = null;
        }
        es?.close();
        es = null;
      };
      const bumpIdle = (ms: number) => {
        if (idleTimer !== null) window.clearTimeout(idleTimer);
        idleTimer = window.setTimeout(stopReplay, ms);
      };
      es = new EventSource(api.taskEventsUrl(taskId), { withCredentials: true });
      bumpIdle(5000);
      es.addEventListener('task', (ev) => {
        if (closed) return;
        let event: TaskEvent;
        try {
          event = JSON.parse((ev as MessageEvent).data);
        } catch {
          return;
        }
        if (typeof event.seq === 'number' && event.seq > lastSeq) lastSeq = event.seq;
        setState((s) => reduceEvent(s, event));
        if (event.type === 'finished') stopReplay();
        else bumpIdle(2500);
      });
      es.onerror = () => {
        stopReplay();
      };
      return () => {
        closed = true;
        stopReplay();
      };
    }

    const scheduleReconnect = (delayMs: number) => {
      if (closed || finishedFired) return;
      if (reconnectTimer !== null) window.clearTimeout(reconnectTimer);
      reconnectTimer = window.setTimeout(() => {
        reconnectTimer = null;
        if (!closed && !finishedFired) open();
      }, delayMs);
    };

    const open = () => {
      es?.close();
      es = new EventSource(api.taskEventsUrl(taskId, lastSeq > 0 ? lastSeq : undefined), { withCredentials: true });
      es.onopen = () => !closed && setState((s) => ({ ...s, connected: true }));
      es.addEventListener('task', (ev) => {
        if (closed) return;
        let event: TaskEvent;
        try {
          event = JSON.parse((ev as MessageEvent).data);
        } catch {
          return;
        }
        if (typeof event.seq === 'number' && event.seq > lastSeq) lastSeq = event.seq;
        setState((s) => reduceEvent(s, event));
        if (event.type === 'finished') void finish();
      });
      es.onerror = () => {
        if (closed) return;
        setState((s) => ({ ...s, connected: false }));
        if (es && es.readyState === EventSource.CLOSED) {
          api
            .getTask(taskId)
            .then((task) => {
              if (closed) return;
              if (isTerminal(task.status)) void finish();
              else scheduleReconnect(3000);
            })
            .catch(() => scheduleReconnect(5000));
        }
      };
    };
    open();
    const reconcile = window.setInterval(() => {
      if (closed || finishedFired) return;
      api
        .getTask(taskId)
        .then((task) => {
          if (closed || finishedFired) return;
          setState((s) =>
            reduceEvent(
              { ...s, task, todos: mergePolledTodos(task.todos, s.todos) },
              { seq: 0, createdAt: new Date().toISOString(), type: 'status', payload: { status: task.status, phaseLabel: task.phaseLabel, progress: task.progress } },
            ),
          );
          if (isTerminal(task.status)) void finish();
        })
        .catch(() => undefined);
    }, 3000);
    return () => {
      closed = true;
      if (reconnectTimer !== null) window.clearTimeout(reconnectTimer);
      window.clearInterval(reconcile);
      es?.close();
    };
  }, [taskId, historical]);

  return state;
}

/** 等待任务结束（用于「先保存草稿再发布」这种串行流程；带 3 秒轮询兜底，防止 SSE 静默断连导致永久挂死）。 */
export function waitForTask(taskId: string, onEvent?: (e: TaskEvent) => void): Promise<Task> {
  return new Promise((resolve, reject) => {
    let done = false;
    let lastSeq = 0;
    let es: EventSource | null = null;
    let reconnectTimer: number | null = null;

    const cleanup = () => {
      if (reconnectTimer !== null) {
        window.clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      window.clearInterval(reconcile);
      es?.close();
    };

    const settle = async (prefetched?: Task) => {
      if (done) return;
      done = true;
      cleanup();
      try {
        resolve(prefetched ?? (await api.getTask(taskId)));
      } catch (error) {
        reject(error);
      }
    };

    const open = () => {
      if (done) return;
      es?.close();
      es = new EventSource(api.taskEventsUrl(taskId, lastSeq > 0 ? lastSeq : undefined), { withCredentials: true });
      es.addEventListener('task', (ev) => {
        if (done) return;
        try {
          const event: TaskEvent = JSON.parse((ev as MessageEvent).data);
          if (typeof event.seq === 'number' && event.seq > lastSeq) lastSeq = event.seq;
          onEvent?.(event);
          if (event.type === 'finished') void settle();
        } catch {
          /* ignore */
        }
      });
      es.onerror = () => {
        if (done) return;
        const closedNow = es?.readyState === EventSource.CLOSED;
        api
          .getTask(taskId)
          .then((t) => {
            if (done) return;
            if (isTerminal(t.status)) void settle(t);
            else if (closedNow) {
              reconnectTimer = window.setTimeout(() => {
                reconnectTimer = null;
                open();
              }, 3000);
            }
          })
          .catch(() => {
            if (!done && closedNow) {
              reconnectTimer = window.setTimeout(() => {
                reconnectTimer = null;
                open();
              }, 5000);
            }
          });
      };
    };

    const reconcile = window.setInterval(() => {
      if (done) return;
      api
        .getTask(taskId)
        .then((t) => {
          if (!done && isTerminal(t.status)) void settle(t);
        })
        .catch(() => undefined);
    }, 3000);

    open();
  });
}
