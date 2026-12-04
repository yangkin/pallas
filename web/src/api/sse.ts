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
      return () => {
        closed = true;
      };
    }

    const open = () => {
      es = new EventSource(api.taskEventsUrl(taskId), { withCredentials: true });
      es.onopen = () => !closed && setState((s) => ({ ...s, connected: true }));
      es.addEventListener('task', (ev) => {
        if (closed) return;
        let event: TaskEvent;
        try {
          event = JSON.parse((ev as MessageEvent).data);
        } catch {
          return;
        }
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
              else setTimeout(() => !closed && open(), 3000);
            })
            .catch(() => setTimeout(() => !closed && open(), 5000));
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
      window.clearInterval(reconcile);
      es?.close();
    };
  }, [taskId, historical]);

  return state;
}

/** 等待任务结束（用于「先保存草稿再发布」这种串行流程）。 */
export function waitForTask(taskId: string, onEvent?: (e: TaskEvent) => void): Promise<Task> {
  return new Promise((resolve, reject) => {
    let done = false;
    const es = new EventSource(api.taskEventsUrl(taskId), { withCredentials: true });
    const settle = async () => {
      if (done) return;
      done = true;
      es.close();
      try {
        resolve(await api.getTask(taskId));
      } catch (error) {
        reject(error);
      }
    };
    es.addEventListener('task', (ev) => {
      try {
        const event: TaskEvent = JSON.parse((ev as MessageEvent).data);
        onEvent?.(event);
        if (event.type === 'finished') void settle();
      } catch {
        /* ignore */
      }
    });
    es.onerror = () => {
      if (done) return;
      api
        .getTask(taskId)
        .then((t) => {
          if (isTerminal(t.status)) void settle();
        })
        .catch(() => undefined);
    };
  });
}
