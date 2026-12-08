import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

// 直接读取 ChatPage.tsx 与 ConfirmCard.tsx 中的核心规则做回归守护
const chatSrc = readFileSync('src/pages/ChatPage.tsx', 'utf8');
const confirmSrc = readFileSync('src/workbench/ConfirmCard.tsx', 'utf8');

function extractRegex(src: string, name: string): RegExp {
  const m = src.match(new RegExp(`export const ${name}\\s*=\\s*\\n?\\s*/([^\\n]+)/;`));
  assert.ok(m, `expected ${name} regex in source`);
  return new RegExp(m[1]);
}

test('DEFER_BUILD_REQUEST blocks premature auto-build on hold-off phrases while START_REQUEST allows explicit immediate starts', () => {
  const DEFER = extractRegex(chatSrc, 'DEFER_BUILD_REQUEST');
  const START = extractRegex(chatSrc, 'START_REQUEST');

  const deferred = [
    '这只是需求文档，我后面给你html页面，你到时基于那个页面再开始',
    '先别开始，我等会发你原型图',
    '不要直接生成，先聊聊方案',
    '暂不开发，后面我再传压缩包',
    '等我把html发你再动手',
    '负责人签完字以后我们就可以开始做',
    '签完字以后我们就可以开始做',
    '审批通过后我们就可以开始做',
    '生产流程还在由工艺和安环部门会签',
    '系统评估报告经总经理批过之后，请直接创建台账页面',
  ];
  for (const s of deferred) {
    assert.equal(DEFER.test(s), true, `should defer: ${s}`);
  }

  const starts = [
    '好的，开始做吧',
    '直接生成吧',
    'HTML页面发你了，现在基于这个页面开始开发吧',
    '就按这个开始',
    '已经签字通过，按当前方案开始做',
    '已经审批通过，按当前方案开始做',
    '直接创建一个静态计数器',
  ];
  for (const s of starts) {
    assert.equal(DEFER.test(s), false, `should not defer: ${s}`);
    assert.equal(START.test(s), true, `should allow start: ${s}`);
  }
});

test('CLOUD_CONFIRM_ITEMS describes Cloud DB without legacy bundled file storage bullet', () => {
  assert.ok(!confirmSrc.includes('文件存储（图片、附件、导出文件）'));
  assert.ok(confirmSrc.includes('PostgreSQL'));
});
