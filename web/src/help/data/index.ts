import type { HelpKnowledgeArticle } from '../../api/types';
import type { HelpArticle, HelpCategory } from '../types';
import { GETTING_STARTED_AND_CREATE_ARTICLES } from './gettingStarted';
import { WORKBENCH_AND_CLOUD_ARTICLES } from './workbenchAndCloud';
import { ECOSYSTEM_AND_COMMUNITY_ARTICLES } from './ecosystemAndCommunity';
import { OPS_AND_REFERENCE_ARTICLES } from './opsAndReference';

export const HELP_CATEGORIES: HelpCategory[] = [
  {
    id: 'getting-started',
    title: '快速入门',
    description: '认识 Pallas，5 分钟完成第一个应用从想法到正式上线',
    icon: 'spark',
  },
  {
    id: 'create',
    title: '创造与场景模板',
    description: '掌握六大应用形态、61+ 华星场景模板、Excel 看板与提示词技巧',
    icon: 'grid',
  },
  {
    id: 'workbench',
    title: '工作台与微调',
    description: '对话修改、可视化手动微调、版本按日期检索回滚与源码导出',
    icon: 'edit',
  },
  {
    id: 'cloud',
    title: '共享云服务',
    description: '独立 PG 数据表、6 大权限预设、云文件、Deno 云函数、应用内 AI 与自动化',
    icon: 'cloud',
  },
  {
    id: 'hosting',
    title: '全栈托管与代码导入',
    description: '1C 1G 独立容器托管、2 天自动休眠、持久化卷与外部 Agent 预检规范',
    icon: 'folder',
  },
  {
    id: 'ecosystem',
    title: '企业生态集成',
    description: '飞书群机器人与多维表格、AGW 企业只读接口、知识库 MCP 与应用 AI 助手',
    icon: 'globe',
  },
  {
    id: 'skills',
    title: '技能与个人记忆',
    description: '使用内置与 SkillHub 技能包、开发发布 Skill 及跨应用个人记忆',
    icon: 'skill',
  },
  {
    id: 'publish',
    title: '发布审核与社区',
    description: '应用登记表审核、三级站点访问门禁与灵感社区只读预览复刻',
    icon: 'community',
  },
  {
    id: 'security',
    title: '配额、安全与边界',
    description: '全量资源配额红线、多员工隔离安全架构与平台能力边界替代方案',
    icon: 'lock',
  },
  {
    id: 'admin',
    title: '平台管理与运维',
    description: '发布审核治理、人员白名单、离职交接、监控看板与 K8s 内网部署参考',
    icon: 'settings',
  },
  {
    id: 'cases',
    title: '实践案例与技巧',
    description: '贴合华星真实场景：良率飞书告警、审批台账与 CodeBuddy 全栈托管',
    icon: 'book',
  },
  {
    id: 'faq',
    title: '常见问题',
    description: '构建续跑、休眠唤醒、代码导入排错、白名单与数据找回速查手册',
    icon: 'help',
  },
];

export const BUILTIN_HELP_ARTICLES: HelpArticle[] = [
  ...GETTING_STARTED_AND_CREATE_ARTICLES,
  ...WORKBENCH_AND_CLOUD_ARTICLES,
  ...ECOSYSTEM_AND_COMMUNITY_ARTICLES,
  ...OPS_AND_REFERENCE_ARTICLES,
];

export const HOT_SEARCH_TERMS: { label: string; query?: string; path?: string }[] = [
  { label: '5 分钟上手', path: '/help/getting-started/quickstart' },
  { label: 'Excel 看板', path: '/help/create/excel-dashboard' },
  { label: '共享云服务', path: '/help/cloud/cloud-overview' },
  { label: '1C 1G 与休眠', path: '/help/hosting/scale-to-zero' },
  { label: '预检规范', path: '/help/hosting/preflight-skill' },
  { label: '飞书多维表格', path: '/help/ecosystem/feishu-integration' },
  { label: 'AGW 数据源', path: '/help/ecosystem/agw-datasources' },
  { label: '应用 AI 助手', path: '/help/ecosystem/app-assistant' },
  { label: '资源配额', path: '/help/security/quotas-and-limits' },
];

/** 默认内置于后端数据库的旧版 5 条种子 slug（已被更详尽的 47 篇体系完整覆盖；仅合并管理员新加的自定义文档） */
const LEGACY_SEED_SLUGS = new Set(['workflow', 'limits', 'monolith', 'preflight', 'ecosystem', 'cloud', 'faq']);

const REMOTE_CAT_MAP: Record<string, string> = {
  guide: 'getting-started',
  limits: 'security',
  monolith: 'hosting',
  preflight: 'hosting',
  cloud: 'cloud',
  faq: 'faq',
};

function estimateReadMinutes(md: string): number {
  const len = md.replace(/\s+/g, '').length;
  return Math.max(1, Math.min(20, Math.round(len / 450)));
}

/** 融合内置 47 篇详尽手册与管理员在「管理 → 知识库管理」动态新增的自定义文档 */
export function buildHelpCatalog(remoteDocs?: HelpKnowledgeArticle[]): {
  categories: HelpCategory[];
  articles: HelpArticle[];
} {
  const articles: HelpArticle[] = [...BUILTIN_HELP_ARTICLES];
  const existingSlugs = new Set(articles.map((a) => a.slug));

  if (remoteDocs?.length) {
    for (const d of remoteDocs) {
      if (!d.slug || LEGACY_SEED_SLUGS.has(d.slug) || existingSlugs.has(d.slug)) continue;
      const catId = REMOTE_CAT_MAP[d.category] ?? 'getting-started';
      const updated = (d.updatedAt ?? '').slice(0, 10) || '2026-11-30';
      articles.push({
        slug: d.slug,
        categoryId: catId,
        title: d.title,
        summary: d.summary || d.title,
        updatedAt: updated,
        readMinutes: estimateReadMinutes(d.contentMd || ''),
        keywords: (d.keywords || '')
          .split(/[\s,，、]+/)
          .map((x) => x.trim())
          .filter(Boolean),
        askPrompt: d.askPrompt || `帮我详细说明一下「${d.title}」`,
        contentMd: d.contentMd || '',
        isDynamic: true,
      });
      existingSlugs.add(d.slug);
    }
  }

  return { categories: HELP_CATEGORIES, articles };
}

export function getArticlesByCategory(articles: HelpArticle[], categoryId: string): HelpArticle[] {
  return articles.filter((a) => a.categoryId === categoryId);
}

export function getArticleBySlug(articles: HelpArticle[], slug: string): HelpArticle | undefined {
  return articles.find((a) => a.slug === slug);
}

export function getPrevNextArticle(
  articles: HelpArticle[],
  currentSlug: string,
): { prev: HelpArticle | null; next: HelpArticle | null } {
  const idx = articles.findIndex((a) => a.slug === currentSlug);
  if (idx < 0) return { prev: null, next: null };
  return {
    prev: idx > 0 ? articles[idx - 1] : null,
    next: idx < articles.length - 1 ? articles[idx + 1] : null,
  };
}

export interface HelpSearchHit {
  article: HelpArticle;
  category: HelpCategory;
  snippet: string;
  score: number;
}

export function searchHelpArticles(
  articles: HelpArticle[],
  categories: HelpCategory[],
  rawQuery: string,
): HelpSearchHit[] {
  const q = rawQuery.trim().toLowerCase();
  if (!q) return [];
  const terms = q.split(/\s+/).filter(Boolean);
  const catMap = new Map(categories.map((c) => [c.id, c]));
  const hits: HelpSearchHit[] = [];

  for (const article of articles) {
    const titleLow = article.title.toLowerCase();
    const summaryLow = article.summary.toLowerCase();
    const kwLow = article.keywords.join(' ').toLowerCase();
    const bodyLow = article.contentMd.toLowerCase();

    let score = 0;
    let matchedAll = true;
    for (const t of terms) {
      let termHit = false;
      if (titleLow.includes(t)) {
        score += 40;
        termHit = true;
      }
      if (kwLow.includes(t)) {
        score += 24;
        termHit = true;
      }
      if (summaryLow.includes(t)) {
        score += 14;
        termHit = true;
      }
      if (bodyLow.includes(t)) {
        score += 6;
        termHit = true;
      }
      if (!termHit) matchedAll = false;
    }

    if (!matchedAll || score === 0) continue;

    // 截取命中的正文或摘要片段
    let snippet = article.summary;
    const plain = article.contentMd
      .replace(/```[\s\S]*?```/g, ' ')
      .replace(/[#>*`|_-]+/g, ' ')
      .replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
      .replace(/\s+/g, ' ')
      .trim();
    const idx = plain.toLowerCase().indexOf(terms[0]);
    if (idx >= 0 && !summaryLow.includes(terms[0])) {
      const start = Math.max(0, idx - 32);
      const end = Math.min(plain.length, idx + 88);
      snippet = `${start > 0 ? '…' : ''}${plain.slice(start, end)}${end < plain.length ? '…' : ''}`;
    }

    const category = catMap.get(article.categoryId);
    if (category) hits.push({ article, category, snippet, score });
  }

  return hits.sort((a, b) => b.score - a.score);
}
