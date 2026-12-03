export interface SkillBadge {
  id: string;
  name: string;
  resolved: boolean;
}

export interface SkillNameSource {
  id: string;
  name?: string | null;
  title?: string | null;
}

/**
 * 合并多来源技能名称（后端我的技能 + meta.hubSkills + 当前会话刚选/刚发过的本地技能缓存），
 * 确保消息刚发送以及落库消息替换乐观气泡的瞬间都能 0 延迟解析真实技能名，不闪烁「已删除的技能」。
 */
export function buildSkillNameMap(
  ...groups: Array<ReadonlyArray<SkillNameSource> | ReadonlyMap<string, string> | null | undefined>
): Map<string, string> {
  const map = new Map<string, string>();
  for (const g of groups) {
    if (!g) continue;
    if (!Array.isArray(g)) {
      (g as ReadonlyMap<string, string>).forEach((name, id) => {
        const clean = name?.trim();
        if (id && clean) map.set(id, clean);
      });
      continue;
    }
    for (const item of g as ReadonlyArray<SkillNameSource>) {
      const label = (item.title || item.name || '').trim();
      if (item.id && label) map.set(item.id, label);
    }
  }
  return map;
}

/** 将消息上的 skillAppIds 解析为气泡内展示的技能标签；仍在加载技能列表时避免误闪「已删除的技能」。 */
export function resolveSkillBadges(
  skillAppIds: ReadonlyArray<string> | null | undefined,
  skillNames: ReadonlyMap<string, string>,
  opts?: { loading?: boolean },
): SkillBadge[] {
  if (!skillAppIds?.length) return [];
  const seen = new Set<string>();
  const out: SkillBadge[] = [];
  for (const raw of skillAppIds) {
    const id = raw?.trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    const known = skillNames.get(id);
    if (known) {
      out.push({ id, name: known, resolved: true });
    } else if (opts?.loading) {
      out.push({ id, name: '已选技能', resolved: false });
    } else {
      out.push({ id, name: '已删除的技能', resolved: false });
    }
  }
  return out;
}
