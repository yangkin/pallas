import test from 'node:test';
import assert from 'node:assert/strict';
import { describeSiteGate, describeTablePolicy } from '../src/lib/cloudPolicyDisplay.ts';
import type { CloudPreset } from '../src/api/client.ts';

const PRESETS: CloudPreset[] = [
  { id: 'shared', label: '所有人可看可改', needsLogin: false },
  { id: 'admin_write', label: '所有人可看，管理员可改', needsLogin: true },
  { id: 'own', label: '每人只看和改自己的', needsLogin: true },
  { id: 'own_admin_read', label: '自己提交，管理员看全部', needsLogin: true },
  { id: 'anon_submit', label: '免登录可提交，管理员查看', needsLogin: false },
  { id: 'function_write', label: '所有人可看，仅云函数可改', needsLogin: false },
];

test('shared preset under SSO login never shows 免登录可访问 or 所有人可看可改', () => {
  const res = describeTablePolicy('shared', PRESETS, 'login');
  assert.equal(res.label, '已登录员工共享读写');
  assert.equal(res.loginTag, '已受 SSO 登录保护');
  assert.equal(res.loginProtected, true);
  assert.ok(!res.label.includes('所有人'));
  assert.ok(!res.loginTag.includes('免登录'));
});

test('shared preset under members SSO shows 指定成员共享读写 and 指定人员 SSO 保护', () => {
  const res = describeTablePolicy('shared', PRESETS, 'members');
  assert.equal(res.label, '指定成员共享读写');
  assert.equal(res.loginTag, '已受指定人员 SSO 保护');
  assert.equal(res.loginProtected, true);
});

test('shared preset under public access preserves 所有人可看可改 and 免登录可访问', () => {
  const res = describeTablePolicy('shared', PRESETS, 'public');
  assert.equal(res.label, '所有人可看可改');
  assert.equal(res.loginTag, '免登录可访问');
  assert.equal(res.loginProtected, false);
});

test('row-isolated presets under login/members reflect both SSO gate and role isolation', () => {
  const ownLogin = describeTablePolicy('own', PRESETS, 'login');
  assert.equal(ownLogin.label, '每人只看和改自己的');
  assert.equal(ownLogin.loginTag, 'SSO 登录后按角色隔离');
  assert.equal(ownLogin.loginProtected, true);

  const adminMembers = describeTablePolicy('admin_write', PRESETS, 'members');
  assert.equal(adminMembers.label, '指定成员可看，管理员可改');
  assert.equal(adminMembers.loginTag, '已受指定人员 SSO 保护');
  assert.equal(adminMembers.loginProtected, true);
});

test('describeSiteGate accurately reflects login, members, and public levels', () => {
  assert.equal(describeSiteGate('login').protected, true);
  assert.match(describeSiteGate('login').title, /员工登录/);
  assert.equal(describeSiteGate('members').protected, true);
  assert.match(describeSiteGate('members').title, /指定人员/);
  assert.equal(describeSiteGate('public').protected, false);
  assert.match(describeSiteGate('public').title, /内网公开/);
});
