import { useEffect, useMemo, useRef, useState } from 'react';
import { DownloadButton, kindLabel } from './ChatFiles';
import { Icon } from '../lib/icons';
import { copyText } from '../lib/format';
import { plainQuestionsText } from '../lib/questionCard';
import { toast } from '../lib/store';

/** 回答里的一段：普通文字，或模型用 [[file:名称.md]] … [[/file]] 写出的文件（done=false 表示还在写） */
export type AnswerPart = { kind: 'text'; text: string } | { kind: 'file'; name: string; body: string; done: boolean };

const FILE_OPEN = /\[\[file:([^\]\n]{1,120})\]\]\s*\n?/;
const FILE_CLOSE = '[[/file]]';

export function splitFiles(text: string): AnswerPart[] {
  const parts: AnswerPart[] = [];
  let rest = text;
  for (;;) {
    const m = FILE_OPEN.exec(rest);
    if (!m) break;
    const before = rest.slice(0, m.index);
    if (before.trim()) parts.push({ kind: 'text', text: before });
    const after = rest.slice(m.index + m[0].length);
    const end = after.indexOf(FILE_CLOSE);
    const name = safeName(m[1]);
    if (end < 0) {
      // 流式输出时结束标记还没到；结尾可能是半截的「[[/fi」，先去掉
      parts.push({ kind: 'file', name, body: after.replace(/\n?\[\[\/?f?i?l?e?\]?\]?$/, '').trimEnd(), done: false });
      return parts;
    }
    parts.push({ kind: 'file', name, body: after.slice(0, end).trimEnd(), done: true });
    rest = after.slice(end + FILE_CLOSE.length);
  }
  if (rest.trim()) parts.push({ kind: 'text', text: rest });
  return parts;
}

function safeName(raw: string) {
  const n = raw.trim().replace(/[\\/:*?"<>|]+/g, '-') || '文档';
  return /\.(md|markdown|txt)$/i.test(n) ? n : n + '.md';
}

/** 复制整条回答时去掉文件与提问卡协议标记，只留可读正文 */
export function plainAnswer(text: string) {
  return splitFiles(plainQuestionsText(text)).map((p) => (p.kind === 'text' ? p.text.trim() : p.body)).filter(Boolean).join('\n\n');
}

const sizeLabel = (body: string) => {
  const n = body.replace(/\s+/g, '').length;
  return n >= 10000 ? `${(n / 10000).toFixed(1)} 万字` : `${n} 字`;
};

/** 文件卡片：写入中显示进度；写完后「预览」在右侧文件面板里打开，下载可选 Word 或原文 */
export function FileCard({ name, body, done, active, onPreview }: { name: string; body: string; done: boolean; active?: boolean; onPreview: () => void }) {
  const outline = useMemo(() => body.split('\n').filter((l) => /^##\s/.test(l)).map((l) => l.replace(/^##\s+/, '').replace(/^[\d一二三四五六七八九十]+[.、．]\s*/, '')).slice(0, 6), [body]);
  return (
    <div className={`chat-file ${done ? 'done' : 'writing'} ${active ? 'active' : ''}`}>
      <div className="chat-file-head">
        <button type="button" className="chat-file-open" disabled={!done} onClick={onPreview} title={done ? '在右侧预览' : undefined}>
          <span className="chat-file-icon" aria-hidden="true"><Icon name="file" /></span>
          <span className="chat-file-meta">
            <b title={name}>{name}</b>
            <small>
              {done ? `${kindLabel(name)} · ${sizeLabel(body)}` : (<><Icon name="refresh" className="spinning" /> 正在写入 · {sizeLabel(body)}</>)}
            </small>
          </span>
        </button>
        {done ? (
          <div className="chat-file-actions">
            <button type="button" onClick={onPreview} aria-pressed={active}>
              <Icon name="preview" />
              预览
            </button>
            <button type="button" onClick={() => void copyText(body).then((ok) => toast(ok ? '已复制文档内容' : '复制失败', ok ? 'ok' : 'error'))}>
              <Icon name="copy" />
              复制
            </button>
            <DownloadButton name={name} body={body} className="primary" />
          </div>
        ) : null}
      </div>
      {outline.length ? (
        <ol className="chat-file-outline" aria-label="文档目录">
          {outline.map((h) => <li key={h}>{h}</li>)}
        </ol>
      ) : null}
    </div>
  );
}

/** 清理思考过程中偶尔提及的内部控制协议标记，避免原始标签泄漏给用户 */
function cleanThinkingText(raw: string): string {
  return raw
    .replace(/\[\[(?:build(?::[^\]]*)?|create-plan(?::[^\]]*)?|modify(?::[^\]]*)?|ask(?::[^\]]*)?|next|\/?file(?::[^\]]*)?|\/?plan|\/?questions|execute|shape:[^\]]*)\]\]/gi, '')
    .replace(/\[\[(?:build(?::[^\]\r\n]*)?|create-plan(?::[^\]\r\n]*)?|modify(?::[^\]\r\n]*)?|ask(?::[^\]\r\n]*)?|next|\/?file(?::[^\]\r\n]*)?|\/?plan|\/?questions|execute|shape:[^\]\r\n]*)?$/gi, '')
    .replace(/\r\n?/g, '\n')
    .replace(/\n{3,}/g, '\n\n')
    .trim();
}

/** 思考过程：思考时柔和展开并自动跟随滚动，开始输出正文后自动收起为「已深度思考 N 秒」，支持展开回看与步骤摘要 */
export function ThinkingBlock({
  text,
  live,
  seconds,
  status,
  steps,
}: {
  text: string;
  live: boolean;
  seconds?: number;
  status?: string;
  steps?: string[];
}) {
  const [toggled, setToggled] = useState<boolean | null>(null);
  const [elapsed, setElapsed] = useState(0);
  const bodyRef = useRef<HTMLDivElement>(null);
  const userScrolledUp = useRef(false);
  const liveStartedAt = useRef<number | null>(null);

  useEffect(() => {
    if (!live) {
      liveStartedAt.current = null;
      return;
    }
    if (liveStartedAt.current == null) liveStartedAt.current = Date.now();
    const tick = () => {
      if (liveStartedAt.current != null) {
        setElapsed(Math.max(1, Math.floor((Date.now() - liveStartedAt.current) / 1000)));
      }
    };
    tick();
    const timer = window.setInterval(tick, 1000);
    return () => window.clearInterval(timer);
  }, [live]);

  const open = toggled ?? live;
  const cleaned = useMemo(() => cleanThinkingText(text), [text]);
  const paragraphs = useMemo(
    () => (cleaned ? cleaned.split(/\n{2,}/).map((p) => p.trim()).filter(Boolean) : []),
    [cleaned],
  );
  const hasSteps = Boolean(steps && steps.length > 0);

  useEffect(() => {
    if (!live || !open || userScrolledUp.current) return;
    const el = bodyRef.current;
    if (el) el.scrollTop = el.scrollHeight;
  }, [cleaned, live, open]);

  if (!cleaned && !hasSteps) return null;

  const liveLabel = status?.trim() ? status.trim().replace(/[…\.]+$/, '') : '深度思考中';
  const duration = seconds ?? (elapsed > 0 ? elapsed : undefined);
  const doneLabel = duration ? `已深度思考 ${duration} 秒` : '思考过程';

  return (
    <div className={`chat-thinking ${live ? 'live' : 'done'}${open ? ' is-open' : ''}`}>
      <button
        type="button"
        className="chat-thinking-head"
        onClick={() => {
          userScrolledUp.current = false;
          setToggled(!open);
        }}
        aria-expanded={open}
      >
        {live ? <span className="chat-thinking-dot" aria-hidden="true" /> : <Icon name="spark" className="chat-thinking-spark" />}
        <span className="chat-thinking-title">{live ? liveLabel : doneLabel}</span>
        {live && elapsed > 0 ? <span className="chat-thinking-time">{elapsed}s</span> : null}
        {!live && hasSteps ? <span className="chat-thinking-badge">{steps!.length} 步</span> : null}
        <Icon name="chevron" className={`chat-thinking-chevron${open ? ' up' : ''}`} />
      </button>
      {open ? (
        <div
          ref={bodyRef}
          className="chat-thinking-body"
          onScroll={(e) => {
            const el = e.currentTarget;
            userScrolledUp.current = el.scrollHeight - el.scrollTop - el.clientHeight > 28;
          }}
        >
          {hasSteps ? (
            <div className="chat-thinking-steps" aria-label="已执行步骤">
              {steps!.map((st, idx) => (
                <span key={st + idx} className="chat-thinking-step">
                  <Icon name="check" />
                  {st}
                </span>
              ))}
            </div>
          ) : null}
          {paragraphs.length ? (
            <div className="chat-thinking-text">
              {paragraphs.map((p, idx) => (
                <p key={idx}>{p}</p>
              ))}
            </div>
          ) : null}
        </div>
      ) : null}
    </div>
  );
}
