import test from 'node:test';
import assert from 'node:assert/strict';
import { formatQuestionReply, plainQuestionsText, splitQuestions } from '../src/lib/questionCard.ts';

test('splitQuestions parses structured [[questions]] block with intro, options, recommended, and multiSelect', () => {
  const raw = [
    '动手前快速确认 2 个点：',
    '',
    '[[questions]]',
    JSON.stringify({
      questions: [
        {
          id: 'q1',
          question: '目标交付形态是哪一种？',
          options: [
            { label: '交互式看板', description: '含筛选与图表联动', recommended: true },
            { label: 'Word 汇报导出', description: '一键导出 .docx 文档' },
          ],
        },
        {
          id: 'q2',
          question: '需要包含哪些模块？',
          multiSelect: true,
          options: [
            { label: 'KPI 汇总卡' },
            { label: '明细台账' },
            { label: '导出按钮' },
          ],
        },
      ],
    }),
    '[[/questions]]',
    '',
    '选完后我会立即按你的选择继续。',
  ].join('\n');

  const parsed = splitQuestions(raw);
  assert.equal(parsed.body, '动手前快速确认 2 个点：\n\n选完后我会立即按你的选择继续。');
  assert.equal(parsed.pending, false);
  assert.equal(parsed.questions.length, 2);
  assert.equal(parsed.questions[0].options[0].recommended, true);
  assert.equal(parsed.questions[1].multiSelect, true);
  assert.equal(parsed.questions[1].options.length, 3);
});

test('splitQuestions hides partial streaming [[questions]] JSON until closing tag arrives', () => {
  const partial = '动手前确认一下：\n\n[[questions]]\n{"questions":[{"id":"q1","question":"风格';
  const parsed = splitQuestions(partial);
  assert.equal(parsed.body, '动手前确认一下：');
  assert.deepEqual(parsed.questions, []);
  assert.equal(parsed.pending, true);
});

test('plainQuestionsText renders clean human-readable summary without raw JSON', () => {
  const raw = '先确认 1 个点：\n[[questions]]\n{"questions":[{"id":"q1","question":"视觉风格","options":[{"label":"现代工业蓝"},{"label":"极简留白"}]}]}\n[[/questions]]';
  const plain = plainQuestionsText(raw);
  assert.doesNotMatch(plain, /\[\[questions\]\]|\{"questions"/);
  assert.match(plain, /视觉风格/);
  assert.match(plain, /现代工业蓝 \/ 极简留白/);
});

test('formatQuestionReply formats single-select, multi-select, and custom note cleanly', () => {
  const qs = [
    {
      id: 'q1',
      question: '目标形态',
      options: [{ label: '数据看板', recommended: true }, { label: 'Word 文档' }],
    },
    {
      id: 'q2',
      question: '重点功能',
      multiSelect: true,
      options: [{ label: '趋势折线' }, { label: '异常高亮' }],
    },
  ];
  const reply = formatQuestionReply(
    qs,
    { q1: ['数据看板'], q2: ['趋势折线', '异常高亮'] },
    '希望配色偏深蓝专业风格',
  );
  assert.equal(
    reply,
    '已确认以下选择：\n1. 目标形态：数据看板\n2. 重点功能：趋势折线、异常高亮\n补充说明：希望配色偏深蓝专业风格',
  );
});
