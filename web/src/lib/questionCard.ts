export interface QuestionOption {
  label: string;
  description?: string;
  recommended?: boolean;
}

export interface QuestionItem {
  id: string;
  question: string;
  multiSelect?: boolean;
  options: QuestionOption[];
}

export interface SplitQuestionsResult {
  body: string;
  questions: QuestionItem[];
  /** 流式输出时刚收到 [[questions]] 开头尚未闭合，避免原始 JSON 闪到界面上 */
  pending: boolean;
}

const QUESTIONS_OPEN = '[[questions]]';
const QUESTIONS_BLOCK_RE = /\[\[questions\]\]\s*([\s\S]*?)\s*\[\[\/questions\]\]/g;

function normalizeQuestions(raw: unknown): QuestionItem[] {
  const list = Array.isArray(raw)
    ? raw
    : raw && typeof raw === 'object' && Array.isArray((raw as { questions?: unknown }).questions)
      ? (raw as { questions: unknown[] }).questions
      : [];
  const out: QuestionItem[] = [];
  for (let i = 0; i < list.length && out.length < 3; i++) {
    const item = list[i];
    if (!item || typeof item !== 'object') continue;
    const rec = item as Record<string, unknown>;
    const qText = typeof rec.question === 'string' ? rec.question.trim() : '';
    const rawOpts = Array.isArray(rec.options) ? rec.options : [];
    const options: QuestionOption[] = [];
    const seenLabels = new Set<string>();
    let hasRec = false;
    for (const o of rawOpts) {
      if (options.length >= 5) break;
      if (typeof o === 'string') {
        const label = o.trim();
        if (label && !seenLabels.has(label)) {
          seenLabels.add(label);
          options.push({ label: label.slice(0, 48) });
        }
        continue;
      }
      if (!o || typeof o !== 'object') continue;
      const oRec = o as Record<string, unknown>;
      const label = typeof oRec.label === 'string' ? oRec.label.trim() : '';
      if (!label || seenLabels.has(label)) continue;
      seenLabels.add(label);
      const description = typeof oRec.description === 'string' ? oRec.description.trim() : '';
      const recommended = Boolean(oRec.recommended) && !hasRec;
      if (recommended) hasRec = true;
      options.push({
        label: label.slice(0, 48),
        ...(description ? { description: description.slice(0, 96) } : {}),
        ...(recommended ? { recommended: true } : {}),
      });
    }
    if (!qText || options.length < 2) continue;
    const id = typeof rec.id === 'string' && rec.id.trim() ? rec.id.trim().slice(0, 32) : `q${out.length + 1}`;
    out.push({
      id,
      question: qText.slice(0, 120),
      multiSelect: Boolean(rec.multiSelect),
      options,
    });
  }
  return out;
}

/** 从助手消息中拆分出 [[questions]]...[[/questions]] 结构化提问卡，流式未闭合时自动隐藏原始 JSON。 */
export function splitQuestions(text: string): SplitQuestionsResult {
  if (!text || !text.includes('[[q')) {
    return { body: text || '', questions: [], pending: false };
  }
  const questions: QuestionItem[] = [];
  let body = text.replace(QUESTIONS_BLOCK_RE, (_m, inner: string) => {
    try {
      const parsed = JSON.parse(inner.trim());
      questions.push(...normalizeQuestions(parsed));
    } catch {
      // 忽略畸形 JSON，保持界面干净
    }
    return '';
  });

  let pending = false;
  const openIdx = body.indexOf(QUESTIONS_OPEN);
  if (openIdx >= 0) {
    pending = true;
    body = body.slice(0, openIdx);
  } else {
    // 剥离末尾半截的 "[[quest" 前缀，避免流式输出时闪烁控制字符
    const tail = body.replace(/\s*\[\[(?:q(?:u(?:e(?:s(?:t(?:i(?:o(?:n(?:s)?)?)?)?)?)?)?)?)?\]?$/, '');
    if (tail.length !== body.length) {
      pending = true;
      body = tail;
    }
  }
  return {
    body: body.replace(/\n{3,}/g, '\n\n').trim(),
    questions: questions.slice(0, 3),
    pending,
  };
}

/** 将包含 [[questions]] 的消息转为适合复制到剪贴板的纯文本。 */
export function plainQuestionsText(text: string): string {
  const { body, questions } = splitQuestions(text);
  if (!questions.length) return body;
  const lines = questions.map((q, i) => {
    const opts = q.options.map((o) => (o.recommended ? `${o.label}（推荐）` : o.label)).join(' / ');
    return `${i + 1}. ${q.question}：${opts}`;
  });
  return [body, lines.join('\n')].filter(Boolean).join('\n\n');
}

/** 将用户在提问卡里的点选结果组装成清晰自然的用户回复消息。 */
export function formatQuestionReply(
  questions: QuestionItem[],
  selections: Record<string, string[]>,
  customNote: string,
): string {
  const note = customNote.trim();
  const pickedLines: { question: string; answer: string }[] = [];
  for (const q of questions) {
    const chosen = (selections[q.id] ?? []).map((s) => s.trim()).filter(Boolean);
    if (chosen.length) {
      pickedLines.push({ question: q.question, answer: chosen.join('、') });
    }
  }
  if (!pickedLines.length && !note) return '';
  if (pickedLines.length === 1 && questions.length === 1 && !note) {
    return `${pickedLines[0].question.replace(/[？?：:\s]+$/, '')}：${pickedLines[0].answer}`;
  }
  const out: string[] = [];
  if (pickedLines.length) {
    out.push('已确认以下选择：');
    pickedLines.forEach((item, idx) => {
      out.push(`${idx + 1}. ${item.question.replace(/[？?：:\s]+$/, '')}：${item.answer}`);
    });
  }
  if (note) {
    out.push(pickedLines.length ? `补充说明：${note}` : note);
  }
  return out.join('\n');
}
