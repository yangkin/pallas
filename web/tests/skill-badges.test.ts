import test from 'node:test';
import assert from 'node:assert/strict';
import { buildSkillNameMap, resolveSkillBadges } from '../src/lib/skillBadges.ts';

test('buildSkillNameMap merges hubSkills, mySkills, and local remembered skills for 0ms resolution', () => {
  const remembered = new Map<string, string>([['hub_xchart', '前端图表开发参考']]);
  const map = buildSkillNameMap(
    [{ id: 'hub_other', title: 'SkillHub 表格规范', name: 'table-spec' }],
    [{ id: 'app_skill_1', name: '我的自定义技能' }],
    remembered,
  );
  assert.equal(map.get('hub_xchart'), '前端图表开发参考');
  assert.equal(map.get('hub_other'), 'SkillHub 表格规范');
  assert.equal(map.get('app_skill_1'), '我的自定义技能');
});

test('resolveSkillBadges never falsely flashes 已删除的技能 while useMySkills is still loading', () => {
  const emptyMap = new Map<string, string>();
  const loadingBadges = resolveSkillBadges(['app_skill_1', 'app_skill_1'], emptyMap, { loading: true });
  assert.deepEqual(loadingBadges, [{ id: 'app_skill_1', name: '已选技能', resolved: false }]);

  const loadedMissing = resolveSkillBadges(['app_deleted'], emptyMap, { loading: false });
  assert.deepEqual(loadedMissing, [{ id: 'app_deleted', name: '已删除的技能', resolved: false }]);
});

test('resolveSkillBadges resolves remembered skill names immediately even while loading=true', () => {
  const remembered = new Map<string, string>([['app_xchart', '前端图表开发参考']]);
  const badges = resolveSkillBadges(['app_xchart'], remembered, { loading: true });
  assert.deepEqual(badges, [{ id: 'app_xchart', name: '前端图表开发参考', resolved: true }]);
});
