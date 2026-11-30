import { useCallback, useEffect, useMemo, useRef, useState, type MouseEvent } from 'react';
import { Link, useNavigate, useParams } from 'react-router-dom';
import { useQuery } from '@tanstack/react-query';
import { helpApi } from '../api/help';
import { HelpPanel } from '../components/HelpPanel';
import { PallasWordmark } from '../components/PallasBrand';
import {
  buildHelpCatalog,
  getArticleBySlug,
  getArticlesByCategory,
  getPrevNextArticle,
  HOT_SEARCH_TERMS,
  searchHelpArticles,
} from '../help/data';
import { renderHelpDoc } from '../help/renderDoc';
import { copyText } from '../lib/format';
import { Icon } from '../lib/icons';
import { toast, useUi } from '../lib/store';
import '../styles/help-center.css';

export function HelpCenterPage() {
  const { categoryId, slug } = useParams<{ categoryId?: string; slug?: string }>();
  const navigate = useNavigate();
  const openHelp = useUi((s) => s.openHelp);

  const { data: remoteDocs } = useQuery({
    queryKey: ['help-docs'],
    queryFn: helpApi.docs,
    staleTime: 60_000,
    retry: false,
  });

  const { categories, articles } = useMemo(() => buildHelpCatalog(remoteDocs?.items), [remoteDocs]);

  const isHome = !categoryId;
  const activeCategory = useMemo(
    () => (categoryId ? categories.find((c) => c.id === categoryId) ?? categories[0] : null),
    [categories, categoryId],
  );
  const activeArticle = useMemo(() => {
    if (!slug) return null;
    return getArticleBySlug(articles, slug) ?? null;
  }, [articles, slug]);

  // 左侧折叠分类状态：默认展开当前阅读分类
  const [openCats, setOpenCats] = useState<Record<string, boolean>>(() => ({
    [categoryId || 'getting-started']: true,
  }));
  const [mobileNavOpen, setMobileNavOpen] = useState(false);

  useEffect(() => {
    if (!activeCategory) return;
    setOpenCats((prev) => (prev[activeCategory.id] ? prev : { ...prev, [activeCategory.id]: true }));
  }, [activeCategory]);

  // 全局搜索状态
  const [query, setQuery] = useState('');
  const [searchFocused, setSearchFocused] = useState(false);
  const searchWrapRef = useRef<HTMLDivElement>(null);
  const searchInputRef = useRef<HTMLInputElement>(null);

  const searchHits = useMemo(() => searchHelpArticles(articles, categories, query), [articles, categories, query]);
  const showSearchPop = searchFocused && query.trim().length > 0;

  useEffect(() => {
    const onDocDown = (e: globalThis.MouseEvent) => {
      if (searchWrapRef.current && !searchWrapRef.current.contains(e.target as Node)) {
        setSearchFocused(false);
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === '/' && document.activeElement?.tagName !== 'INPUT' && document.activeElement?.tagName !== 'TEXTAREA') {
        e.preventDefault();
        searchInputRef.current?.focus();
      } else if (e.key === 'Escape' && searchFocused) {
        setSearchFocused(false);
        searchInputRef.current?.blur();
      }
    };
    document.addEventListener('mousedown', onDocDown);
    window.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDocDown);
      window.removeEventListener('keydown', onKey);
    };
  }, [searchFocused]);

  // 页面标题与切换回顶部；离开帮助中心时恢复主站标题
  useEffect(() => {
    if (activeArticle) {
      document.title = `${activeArticle.title} · Pallas 帮助中心`;
    } else if (activeCategory) {
      document.title = `${activeCategory.title} · Pallas 帮助中心`;
    } else {
      document.title = 'Pallas 帮助中心 · 从入门到上线';
    }
    window.scrollTo({ top: 0, behavior: 'auto' });
    setMobileNavOpen(false);
    return () => {
      document.title = 'Pallas · 让灵感落成页面';
    };
  }, [activeCategory, activeArticle]);

  // 渲染文章 Markdown 与目录
  const rendered = useMemo(
    () => (activeArticle ? renderHelpDoc(activeArticle.contentMd) : { html: '', headings: [] }),
    [activeArticle],
  );

  // 右侧本文目录 Scroll-Spy
  const [activeHeadingId, setActiveHeadingId] = useState<string>('');
  useEffect(() => {
    if (!rendered.headings.length) {
      setActiveHeadingId('');
      return;
    }
    setActiveHeadingId(rendered.headings[0].id);
    const onScroll = () => {
      const offset = 110;
      let current = rendered.headings[0].id;
      for (const h of rendered.headings) {
        const el = document.getElementById(h.id);
        if (el && el.getBoundingClientRect().top <= offset) {
          current = h.id;
        }
      }
      setActiveHeadingId(current);
    };
    window.addEventListener('scroll', onScroll, { passive: true });
    return () => window.removeEventListener('scroll', onScroll);
  }, [rendered.headings]);

  // 正文区事件代理：拦截 /help/... 内部跳转与代码块一键复制
  const onProseClick = useCallback(
    (e: MouseEvent<HTMLDivElement>) => {
      const target = e.target as HTMLElement | null;
      if (!target) return;

      const copyBtn = target.closest<HTMLButtonElement>('.hc-code-copy');
      if (copyBtn) {
        const codeEl = copyBtn.closest('.hc-code-block')?.querySelector('pre code');
        const text = codeEl?.textContent || '';
        if (text) {
          void copyText(text).then((ok) => {
            if (ok) {
              copyBtn.textContent = '已复制';
              toast('代码已复制到剪贴板', 'ok');
              window.setTimeout(() => {
                copyBtn.textContent = '复制';
              }, 1600);
            }
          });
        }
        return;
      }

      const anchor = target.closest<HTMLAnchorElement>('a[href]');
      if (anchor) {
        const href = anchor.getAttribute('href') || '';
        if (href.startsWith('/help')) {
          e.preventDefault();
          navigate(href);
        }
      }
    },
    [navigate],
  );

  const goSearchHit = (catId: string, artSlug: string) => {
    setQuery('');
    setSearchFocused(false);
    navigate(`/help/${catId}/${artSlug}`);
  };

  const toggleCategory = (catId: string) => {
    setOpenCats((prev) => ({ ...prev, [catId]: !prev[catId] }));
  };

  const handleAskPallas = (prompt?: string) => {
    openHelp('chat', prompt);
  };

  const handleExportPdf = () => {
    window.print();
  };

  const prevNext = useMemo(
    () => (activeArticle ? getPrevNextArticle(articles, activeArticle.slug) : { prev: null, next: null }),
    [articles, activeArticle],
  );

  const categoryArticles = useMemo(
    () => (activeCategory ? getArticlesByCategory(articles, activeCategory.id) : []),
    [articles, activeCategory],
  );

  const renderSearchPopover = () => {
    if (!showSearchPop) return null;
    return (
      <div className="hc-search-pop" role="listbox" aria-label="帮助文章搜索结果">
        <div className="hc-search-pop-head">
          <span>找到 {searchHits.length} 篇相关文章</span>
          <span>按 Esc 关闭</span>
        </div>
        {searchHits.length === 0 ? (
          <div className="hc-search-empty">
            <span>没有找到包含「{query.trim()}」的文档条目</span>
            <button
              type="button"
              className="hc-btn-primary"
              onClick={() => {
                const q = query.trim();
                setSearchFocused(false);
                handleAskPallas(q);
              }}
            >
              <Icon name="spark" /> 直接问 Pallas
            </button>
          </div>
        ) : (
          searchHits.slice(0, 12).map((hit) => (
            <button
              key={hit.article.slug}
              type="button"
              className="hc-search-hit"
              onMouseDown={(e) => {
                e.preventDefault();
                goSearchHit(hit.category.id, hit.article.slug);
              }}
            >
              <div className="hc-search-hit-top">
                <span className="hc-search-hit-cat">{hit.category.title}</span>
                <span className="hc-search-hit-title">{hit.article.title}</span>
              </div>
              <span className="hc-search-hit-snippet">{hit.snippet}</span>
            </button>
          ))
        )}
      </div>
    );
  };

  return (
    <div className="hc-root">
      {/* 顶部栏 */}
      <header className="hc-header">
        <div className="hc-header-left">
          {!isHome ? (
            <button
              type="button"
              className="hc-mobile-menu"
              aria-label="展开文档目录"
              onClick={() => setMobileNavOpen((v) => !v)}
            >
              <Icon name="menu" />
            </button>
          ) : null}

          <Link to="/help" className="hc-brand" aria-label="Pallas 帮助中心首页">
            <img src="/brand.svg" alt="Pallas" />
            <PallasWordmark className="hc-brand-wordmark" />
            <span className="hc-brand-sep" aria-hidden="true" />
            <span className="hc-brand-sub">帮助中心</span>
          </Link>

          {!isHome ? (
            <div className="hc-header-search" ref={searchWrapRef}>
              <div className="hc-search-box">
                <Icon name="search" />
                <input
                  ref={searchInputRef}
                  type="text"
                  value={query}
                  onFocus={() => setSearchFocused(true)}
                  onChange={(e) => setQuery(e.target.value)}
                  placeholder="搜索帮助文章，如：Excel 看板、1C 1G、飞书、预检…"
                  aria-label="搜索帮助文章"
                />
                {query ? (
                  <button type="button" className="hc-search-clear" aria-label="清空搜索" onClick={() => setQuery('')}>
                    <Icon name="close" />
                  </button>
                ) : (
                  <span className="hc-search-kbd">/</span>
                )}
              </div>
              {renderSearchPopover()}
            </div>
          ) : null}
        </div>

        <div className="hc-header-right">
          <button type="button" className="hc-btn-ghost" onClick={() => handleAskPallas()}>
            <Icon name="spark" />
            <span>问 Pallas</span>
          </button>
          <Link to="/create" className="hc-btn-primary">
            进入工作台
          </Link>
        </div>
      </header>

      {/* 视图 A：帮助中心首页 */}
      {isHome ? (
        <>
          <section className="hc-hero">
            <div className="hc-hero-inner">
              <h1>你好，有什么可以帮你？</h1>
              <p className="hc-hero-sub">
                从快速入门、对话创造、共享云服务与全栈托管到企业生态集成与平台运维，共 {articles.length} 篇文章
              </p>

              <div className="hc-hero-search-wrap" ref={searchWrapRef}>
                <div className="hc-search-box hc-hero-search">
                  <Icon name="search" />
                  <input
                    ref={searchInputRef}
                    type="text"
                    value={query}
                    onFocus={() => setSearchFocused(true)}
                    onChange={(e) => setQuery(e.target.value)}
                    placeholder="搜索帮助文章，如：Excel 看板、飞书多维表格、1C 1G、预检规范、AGW…"
                    aria-label="搜索帮助文章"
                  />
                  {query ? (
                    <button type="button" className="hc-search-clear" aria-label="清空搜索" onClick={() => setQuery('')}>
                      <Icon name="close" />
                    </button>
                  ) : null}
                </div>
                {renderSearchPopover()}
              </div>

              <div className="hc-hot-row">
                <span className="hc-hot-label">热门搜索：</span>
                {HOT_SEARCH_TERMS.map((item) => (
                  <button
                    key={item.label}
                    type="button"
                    className="hc-hot-chip"
                    onClick={() => {
                      if (item.path) navigate(item.path);
                      else if (item.query) {
                        setQuery(item.query);
                        setSearchFocused(true);
                        searchInputRef.current?.focus();
                      }
                    }}
                  >
                    {item.label}
                  </button>
                ))}
              </div>
            </div>
          </section>

          <main className="hc-home-body">
            <div className="hc-home-inner">
              <div className="hc-section-head">
                <h2>按分类浏览</h2>
              </div>

              <div className="hc-cat-grid">
                {categories.map((cat) => {
                  const list = getArticlesByCategory(articles, cat.id);
                  return (
                    <article key={cat.id} className="hc-cat-card">
                      <div className="hc-cat-head">
                        <span className="hc-cat-icon" aria-hidden="true">
                          <Icon name={cat.icon} />
                        </span>
                        <div className="hc-cat-meta">
                          <h3>{cat.title}</h3>
                          <p>{cat.description}</p>
                        </div>
                      </div>

                      <ul className="hc-cat-links">
                        {list.slice(0, 3).map((art) => (
                          <li key={art.slug}>
                            <Link to={`/help/${cat.id}/${art.slug}`}>{art.title}</Link>
                          </li>
                        ))}
                      </ul>

                      <Link to={`/help/${cat.id}`} className="hc-cat-more">
                        <span>查看全部 {list.length} 篇</span>
                        <Icon name="chevron" />
                      </Link>
                    </article>
                  );
                })}
              </div>
            </div>
          </main>
        </>
      ) : (
        /* 视图 B：三栏文档阅读 / 分类概览 */
        <div className={`hc-doc-shell ${!activeArticle || rendered.headings.length === 0 ? 'no-toc' : ''}`}>
          {mobileNavOpen ? (
            <div className="hc-mobile-scrim" aria-hidden="true" onClick={() => setMobileNavOpen(false)} />
          ) : null}

          {/* 左侧目录树 */}
          <aside className={`hc-sidebar ${mobileNavOpen ? 'is-mobile-open' : ''}`} aria-label="帮助文档目录">
            {categories.map((cat) => {
              const isOpen = Boolean(openCats[cat.id]);
              const isCurCat = activeCategory?.id === cat.id;
              const list = getArticlesByCategory(articles, cat.id);
              return (
                <div key={cat.id} className={`hc-tree-group ${isOpen ? 'is-open' : ''}`}>
                  <button
                    type="button"
                    className={`hc-tree-trigger ${isCurCat ? 'is-active-cat' : ''}`}
                    aria-expanded={isOpen}
                    onClick={() => toggleCategory(cat.id)}
                  >
                    <Icon name={cat.icon} />
                    <span>{cat.title}</span>
                    <Icon name="chevron" className="hc-tree-chevron" />
                  </button>
                  {isOpen ? (
                    <ul className="hc-tree-children">
                      <li>
                        <Link
                          to={`/help/${cat.id}`}
                          className={isCurCat && !activeArticle ? 'is-active' : ''}
                        >
                          分类概览
                        </Link>
                      </li>
                      {list.map((art) => (
                        <li key={art.slug}>
                          <Link
                            to={`/help/${cat.id}/${art.slug}`}
                            className={activeArticle?.slug === art.slug ? 'is-active' : ''}
                          >
                            {art.title}
                          </Link>
                        </li>
                      ))}
                    </ul>
                  ) : null}
                </div>
              );
            })}
          </aside>

          {/* 中间正文 / 分类概览 */}
          <main className="hc-main">
            {activeArticle && activeCategory ? (
              <>
                <nav className="hc-breadcrumb" aria-label="面包屑导航">
                  <Link to="/help">帮助中心</Link>
                  <span>/</span>
                  <Link to={`/help/${activeCategory.id}`}>{activeCategory.title}</Link>
                  <span>/</span>
                  <span aria-current="page">{activeArticle.title}</span>
                </nav>

                <div className="hc-article-head">
                  <h1>{activeArticle.title}</h1>
                  <button type="button" className="hc-export-btn" onClick={handleExportPdf} title="打印或另存为 PDF 文档">
                    <Icon name="file" />
                    <span>导出 PDF</span>
                  </button>
                </div>

                <div className="hc-article-meta">
                  <span>{activeCategory.title}</span>
                  <span className="hc-article-meta-dot">·</span>
                  <span>更新于 {activeArticle.updatedAt}</span>
                  <span className="hc-article-meta-dot">·</span>
                  <span>阅读约 {activeArticle.readMinutes} 分钟</span>
                  {activeArticle.isDynamic ? <span className="hc-dynamic-tag">平台动态知识库</span> : null}
                </div>

                <div className="hc-summary-box">{activeArticle.summary}</div>

                <div
                  className="hc-prose"
                  onClick={onProseClick}
                  dangerouslySetInnerHTML={{ __html: rendered.html }}
                />

                <div className="hc-ask-card">
                  <div>
                    <h4>对本文仍有疑问，或想针对具体业务场景咨询？</h4>
                    <p>直接唤起 Pallas AI 帮助助手，支持自然语言追问、上传报错截图或一键提交问题给管理员。</p>
                  </div>
                  <button
                    type="button"
                    className="hc-btn-primary"
                    onClick={() => handleAskPallas(activeArticle.askPrompt)}
                  >
                    <Icon name="spark" />
                    <span>问 Pallas</span>
                  </button>
                </div>

                {prevNext.prev || prevNext.next ? (
                  <nav className="hc-prev-next" aria-label="上下篇导航">
                    {prevNext.prev ? (
                      <Link to={`/help/${prevNext.prev.categoryId}/${prevNext.prev.slug}`} className="hc-pn-card">
                        <small>← 上一篇</small>
                        <b>{prevNext.prev.title}</b>
                      </Link>
                    ) : (
                      <span />
                    )}
                    {prevNext.next ? (
                      <Link
                        to={`/help/${prevNext.next.categoryId}/${prevNext.next.slug}`}
                        className="hc-pn-card is-next"
                      >
                        <small>下一篇 →</small>
                        <b>{prevNext.next.title}</b>
                      </Link>
                    ) : null}
                  </nav>
                ) : null}
              </>
            ) : activeCategory ? (
              <>
                <nav className="hc-breadcrumb" aria-label="面包屑导航">
                  <Link to="/help">帮助中心</Link>
                  <span>/</span>
                  <span aria-current="page">{activeCategory.title}</span>
                </nav>

                <div className="hc-overview-head">
                  <span className="hc-cat-icon" aria-hidden="true">
                    <Icon name={activeCategory.icon} />
                  </span>
                  <div>
                    <h1>{activeCategory.title}</h1>
                    <p>{activeCategory.description}（共 {categoryArticles.length} 篇）</p>
                  </div>
                </div>

                <div className="hc-overview-grid">
                  {categoryArticles.map((art) => (
                    <Link key={art.slug} to={`/help/${activeCategory.id}/${art.slug}`} className="hc-overview-card">
                      <h3>{art.title}</h3>
                      <p>{art.summary}</p>
                      <div className="hc-overview-foot">
                        <span>阅读约 {art.readMinutes} 分钟 · {art.updatedAt}</span>
                        <b>阅读全文 →</b>
                      </div>
                    </Link>
                  ))}
                </div>
              </>
            ) : null}
          </main>

          {/* 右侧本文目录 */}
          {activeArticle && rendered.headings.length > 0 ? (
            <aside className="hc-toc" aria-label="本文目录">
              <div className="hc-toc-title">本文目录</div>
              <ul className="hc-toc-list">
                {rendered.headings.map((h) => (
                  <li key={h.id}>
                    <a
                      href={`#${h.id}`}
                      className={`${h.level === 3 ? 'is-h3' : ''} ${activeHeadingId === h.id ? 'is-active' : ''}`.trim()}
                      onClick={(e) => {
                        e.preventDefault();
                        const el = document.getElementById(h.id);
                        if (el) {
                          el.scrollIntoView({ behavior: 'smooth', block: 'start' });
                          setActiveHeadingId(h.id);
                        }
                      }}
                    >
                      {h.text}
                    </a>
                  </li>
                ))}
              </ul>
            </aside>
          ) : null}
        </div>
      )}

      {/* 保留并复用现有「问 Pallas」AI 问答与问题上报抽屉 */}
      <HelpPanel />
    </div>
  );
}
