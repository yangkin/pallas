import test from 'node:test';
import assert from 'node:assert/strict';
import {
  bitableAuthBadge,
  formatBitableTestSummary,
  formatFeishuScopeBadges,
  parseFeishuBitableUrl,
  replaceBitableUrlTableId,
  validateBitableDraft,
} from '../src/lib/feishuHelpers.ts';

test('parses /base/ and /wiki/ URLs with or without table param', () => {
  assert.deepEqual(
    parseFeishuBitableUrl('https://csot.feishu.cn/base/bascnAbc123?table=tblXYZ&view=vew1'),
    { kind: 'base', appToken: 'bascnAbc123', tableId: 'tblXYZ', valid: true },
  );
  assert.deepEqual(
    parseFeishuBitableUrl('https://csot.feishu.cn/wiki/WikiNode99'),
    { kind: 'wiki', wikiToken: 'WikiNode99', tableId: undefined, valid: true },
  );
  assert.deepEqual(
    parseFeishuBitableUrl('https://example.com/not-feishu'),
    { kind: 'unknown', tableId: undefined, valid: false },
  );
});

test('replaces or appends tableId in Bitable URL cleanly', () => {
  assert.equal(
    replaceBitableUrlTableId('https://csot.feishu.cn/base/bascn1', 'tblNew'),
    'https://csot.feishu.cn/base/bascn1?table=tblNew',
  );
  assert.equal(
    replaceBitableUrlTableId('https://csot.feishu.cn/wiki/wk1?table=tblOld&view=v1', 'tblNew'),
    'https://csot.feishu.cn/wiki/wk1?table=tblNew&view=v1',
  );
});

test('produces accurate auth badges for user_oauth and tenant_app with fallback', () => {
  assert.equal(
    bitableAuthBadge({ authMode: 'user_oauth', oauthReady: true, writable: false }).label,
    '个人飞书授权 · 只读',
  );
  assert.equal(
    bitableAuthBadge({ authMode: 'user_oauth', oauthReady: true, writable: true }).label,
    '个人飞书授权 · 可读写',
  );
  assert.equal(
    bitableAuthBadge({ authMode: 'user_oauth', oauthReady: false }).tone,
    'amber',
  );
  assert.equal(
    bitableAuthBadge({ authMode: 'tenant_app', config: { fallbackToUserOAuth: true } }).label,
    '应用身份 · 无权自动回退个人',
  );
  assert.equal(
    bitableAuthBadge({ authMode: 'tenant_app', config: { useWorkspaceApp: true } }).label,
    '应用身份（复用星Claw应用）',
  );
});

test('formats StarClaw multi-domain capability badges', () => {
  const badges = formatFeishuScopeBadges({
    connected: true,
    canReadBitable: true,
    canWriteBitable: false,
    canReadWiki: true,
    canReadDocx: true,
    canReadSheets: true,
    canSearchDrive: true,
  });
  assert.deepEqual(
    badges.map((b) => b.label),
    ['多维表格（只读）', '知识库 Wiki', '云文档 Docx', '电子表格', '云空间检索'],
  );
});

test('validates Bitable draft rules for user_oauth and tenant_app', () => {
  const err1 = validateBitableDraft({
    name: '设备台账',
    bitableUrl: 'https://csot.feishu.cn/wiki/Wk1',
    authMode: 'user_oauth',
    oauthConnected: false,
    useWorkspaceApp: false,
    hasWorkspaceApp: false,
    appId: '',
    appSecret: '',
    isEdit: false,
    hasExistingSecrets: false,
  });
  assert.ok(err1 && err1.includes('个人飞书授权'));

  assert.equal(
    validateBitableDraft({
      name: '设备台账',
      bitableUrl: 'https://csot.feishu.cn/wiki/Wk1',
      authMode: 'user_oauth',
      oauthConnected: true,
      useWorkspaceApp: false,
      hasWorkspaceApp: true,
      appId: '',
      appSecret: '',
      isEdit: false,
      hasExistingSecrets: false,
    }),
    null,
  );

  assert.equal(
    validateBitableDraft({
      name: '设备台账',
      bitableUrl: 'https://csot.feishu.cn/base/bascn1',
      authMode: 'tenant_app',
      oauthConnected: false,
      useWorkspaceApp: true,
      hasWorkspaceApp: true,
      appId: '',
      appSecret: '',
      isEdit: false,
      hasExistingSecrets: false,
    }),
    null,
  );
});

test('formats test summary including fields and fallback hint', () => {
  const text = formatBitableTestSummary({
    total: 18,
    fieldNames: ['工单号', '产线', '良率', '状态', '责任人'],
    authModeUsed: 'user_oauth',
    fallbackUsed: true,
  });
  assert.ok(text.includes('共 18 条记录'));
  assert.ok(text.includes('表头：工单号、产线、良率、状态 等 5 列'));
  assert.ok(text.includes('应用无权限已自动回退个人飞书授权'));
});
