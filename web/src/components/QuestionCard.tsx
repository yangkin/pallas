import { useMemo, useState } from 'react';
import { Icon } from '../lib/icons';
import { formatQuestionReply, type QuestionItem } from '../lib/questionCard';

interface Props {
  questions: QuestionItem[];
  /** 是否已有后续用户消息（已回复的历史提问卡自动折叠成只读完成态） */
  answered?: boolean;
  disabled?: boolean;
  onSubmit: (replyText: string) => void;
}

/** 结构化点选提问卡（类 Claude Code AskUserQuestion）：支持单选/多选、一键选推荐与自定义补充。 */
export function QuestionCard({ questions, answered = false, disabled = false, onSubmit }: Props) {
  const [selections, setSelections] = useState<Record<string, string[]>>({});
  const [customNote, setCustomNote] = useState('');
  const [submittedLocal, setSubmittedLocal] = useState(false);
  const [expandedDone, setExpandedDone] = useState(false);

  const isDone = answered || submittedLocal;
  const answeredCount = useMemo(
    () => questions.filter((q) => (selections[q.id]?.length ?? 0) > 0).length,
    [questions, selections],
  );
  const hasRecommended = useMemo(
    () => questions.some((q) => q.options.some((o) => o.recommended)),
    [questions],
  );
  const canSubmit = !disabled && !isDone && (answeredCount > 0 || customNote.trim().length > 0);

  if (!questions.length) return null;

  const toggleOption = (q: QuestionItem, label: string) => {
    if (disabled || isDone) return;
    setSelections((prev) => {
      const cur = prev[q.id] ?? [];
      if (q.multiSelect) {
        const next = cur.includes(label) ? cur.filter((x) => x !== label) : [...cur, label];
        return { ...prev, [q.id]: next };
      }
      return { ...prev, [q.id]: cur[0] === label ? [] : [label] };
    });
  };

  const pickRecommended = () => {
    if (disabled || isDone) return;
    const next: Record<string, string[]> = {};
    for (const q of questions) {
      const rec = q.options.find((o) => o.recommended) ?? q.options[0];
      if (rec) next[q.id] = [rec.label];
    }
    setSelections(next);
  };

  const handleSubmit = () => {
    if (!canSubmit) return;
    const reply = formatQuestionReply(questions, selections, customNote);
    if (!reply) return;
    setSubmittedLocal(true);
    onSubmit(reply);
  };

  if (isDone && !expandedDone) {
    return (
      <div className="question-card is-done">
        <button
          type="button"
          className="question-card-done-bar"
          onClick={() => setExpandedDone(true)}
          aria-expanded={false}
        >
          <span className="question-card-done-mark" aria-hidden="true">
            <Icon name="check" />
          </span>
          <span className="question-card-done-title">已完成快速确认（{questions.length} 项）</span>
          <Icon name="chevron" className="question-card-chevron" />
        </button>
      </div>
    );
  }

  return (
    <section className={`question-card${isDone ? ' is-readonly' : ''}`} aria-label="快速确认选项">
      <header className="question-card-head">
        <span className="question-card-badge">
          <Icon name="spark" />
          快速确认
        </span>
        <span className="question-card-progress">
          {isDone ? '已回复' : `已选 ${answeredCount} / ${questions.length}`}
        </span>
        {!isDone && hasRecommended ? (
          <button type="button" className="question-card-quick" disabled={disabled} onClick={pickRecommended}>
            一键选推荐
          </button>
        ) : null}
        {isDone ? (
          <button
            type="button"
            className="question-card-quick"
            onClick={() => setExpandedDone(false)}
          >
            收起
          </button>
        ) : null}
      </header>

      <div className="question-card-list">
        {questions.map((q, idx) => {
          const picked = selections[q.id] ?? [];
          return (
            <div key={q.id} className="question-card-item">
              <div className="question-card-q">
                <span className="question-card-num">{idx + 1}</span>
                <b>{q.question}</b>
                {q.multiSelect ? <span className="question-card-multi">可多选</span> : null}
              </div>
              <div
                className="question-card-options"
                role={q.multiSelect ? 'group' : 'radiogroup'}
                aria-label={q.question}
              >
                {q.options.map((opt) => {
                  const active = picked.includes(opt.label);
                  return (
                    <button
                      key={opt.label}
                      type="button"
                      role={q.multiSelect ? 'checkbox' : 'radio'}
                      aria-checked={active}
                      disabled={disabled || isDone}
                      className={`question-opt${active ? ' is-selected' : ''}`}
                      onClick={() => toggleOption(q, opt.label)}
                    >
                      <span className={`question-opt-indicator${q.multiSelect ? ' is-box' : ''}`} aria-hidden="true">
                        {active ? <Icon name="check" /> : null}
                      </span>
                      <span className="question-opt-copy">
                        <span className="question-opt-head">
                          <strong>{opt.label}</strong>
                          {opt.recommended ? <em className="question-opt-rec">推荐</em> : null}
                        </span>
                        {opt.description ? <small>{opt.description}</small> : null}
                      </span>
                    </button>
                  );
                })}
              </div>
            </div>
          );
        })}
      </div>

      {!isDone ? (
        <footer className="question-card-footer">
          <input
            type="text"
            className="question-card-note"
            value={customNote}
            disabled={disabled}
            maxLength={300}
            placeholder="其他补充说明（可选，例如自定义需求或限制）…"
            aria-label="其他补充说明"
            onChange={(e) => setCustomNote(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === 'Enter' && !e.nativeEvent.isComposing && canSubmit) {
                e.preventDefault();
                handleSubmit();
              }
            }}
          />
          <button
            type="button"
            className="question-card-submit"
            disabled={!canSubmit}
            onClick={handleSubmit}
          >
            确认选择并发送
          </button>
        </footer>
      ) : null}
    </section>
  );
}
