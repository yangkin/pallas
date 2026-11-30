import { marked } from 'marked';
import DOMPurify from 'dompurify';
import type { HelpTocHeading } from './types';

export interface RenderedDoc {
  html: string;
  headings: HelpTocHeading[];
}

/**
 * 将帮助中心 Markdown 渲染为安全 HTML，同时提取 h2/h3 目录、为标题注入稳定锚点、
 * 为表格外包滚动容器、为代码块注入一键复制按钮标记。
 */
export function renderHelpDoc(markdown: string): RenderedDoc {
  const rawHtml = marked.parse(markdown || '', { async: false, gfm: true, breaks: false }) as string;
  const clean = DOMPurify.sanitize(rawHtml, {
    USE_PROFILES: { html: true },
    FORBID_TAGS: ['style', 'form', 'input', 'iframe', 'script'],
    FORBID_ATTR: ['style'],
  });

  if (typeof document === 'undefined') {
    return { html: clean, headings: [] };
  }

  const root = document.createElement('div');
  root.innerHTML = clean;

  const headings: HelpTocHeading[] = [];
  let seq = 0;

  root.querySelectorAll('h2, h3').forEach((el) => {
    const text = (el.textContent || '').trim();
    if (!text) return;
    seq += 1;
    const id = `hc-sec-${seq}`;
    el.id = id;
    headings.push({
      id,
      text,
      level: el.tagName === 'H3' ? 3 : 2,
    });
  });

  // 为宽表格外包滚动容器，防止窄屏撑破正文栏
  root.querySelectorAll('table').forEach((tbl) => {
    const parent = tbl.parentElement;
    if (!parent || parent.classList.contains('hc-table-wrap')) return;
    const wrap = document.createElement('div');
    wrap.className = 'hc-table-wrap';
    parent.insertBefore(wrap, tbl);
    wrap.appendChild(tbl);
  });

  // 为代码块注入顶部语言标与一键复制按钮
  root.querySelectorAll('pre').forEach((pre) => {
    const parent = pre.parentElement;
    if (!parent || parent.classList.contains('hc-code-block')) return;
    const code = pre.querySelector('code');
    const langMatch = (code?.className || '').match(/language-([a-z0-9_-]+)/i);
    const lang = langMatch ? langMatch[1] : '';

    const wrap = document.createElement('div');
    wrap.className = 'hc-code-block';

    const bar = document.createElement('div');
    bar.className = 'hc-code-bar';

    const label = document.createElement('span');
    label.className = 'hc-code-lang';
    label.textContent = lang ? lang.toUpperCase() : 'CODE';
    bar.appendChild(label);

    const btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'hc-code-copy';
    btn.textContent = '复制';
    bar.appendChild(btn);

    parent.insertBefore(wrap, pre);
    wrap.appendChild(bar);
    wrap.appendChild(pre);
  });

  // 外部链接新标签打开；内部 /help 链接保留 SPA 拦截
  root.querySelectorAll('a[href]').forEach((a) => {
    const href = a.getAttribute('href') || '';
    if (/^https?:\/\//i.test(href)) {
      a.setAttribute('target', '_blank');
      a.setAttribute('rel', 'noopener noreferrer');
    }
  });

  return { html: root.innerHTML, headings };
}
