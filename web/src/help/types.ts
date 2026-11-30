import type { IconName } from '../lib/icons';

export interface HelpCategory {
  id: string;
  title: string;
  description: string;
  icon: IconName;
  badge?: string;
}

export interface HelpArticle {
  slug: string;
  categoryId: string;
  title: string;
  summary: string;
  updatedAt: string;
  readMinutes: number;
  keywords: string[];
  askPrompt: string;
  contentMd: string;
  /** 动态来自后台知识库管理面板的条目标记 */
  isDynamic?: boolean;
}

export interface HelpTocHeading {
  id: string;
  text: string;
  level: 2 | 3;
}
