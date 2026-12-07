// 截图自查：构建一份不带编辑桥的产物（静态项目直接用工作区），本地静态服务器 + 无头 Chrome 打开，
// 返回截图和页面文字摘要（标题、按钮、可见文字、横向溢出 / 文字被截断等布局问题、控制台报错）。
import { existsSync, mkdirSync, mkdtempSync, realpathSync, rmSync } from 'node:fs'
import path from 'node:path'
import os from 'node:os'
import { pathToFileURL } from 'node:url'
import { startStaticServer } from './smoke.mjs'
import { buildEnv, prepareServiceFrontend, viteBuild } from './verify.mjs'

export const SHOT_DIR = '.zhiye/dist-shot'
export const DEVICES = {
  desktop: { viewport: { width: 1280, height: 800 }, label: '桌面 1280×800' },
  wide: { viewport: { width: 1920, height: 1080 }, label: '宽屏 1920×1080' },
}

/** 计算 Vite Dev Server 的 server.fs.allow 列表：包含 cwd、realpath(cwd) 及符号链接的 node_modules 真实路径。 */
export function resolveViteFsAllow(cwd) {
  const dirs = new Set([path.resolve(cwd)])
  try { dirs.add(realpathSync(cwd)) } catch {}
  const nm = path.join(cwd, 'node_modules')
  if (existsSync(nm)) {
    dirs.add(nm)
    try {
      const realNm = realpathSync(nm)
      dirs.add(realNm)
      dirs.add(path.dirname(realNm))
    } catch {}
  }
  return [...dirs]
}

export async function startViteDevServer(cwd) {
  const viteEntry = path.join(cwd, 'node_modules', 'vite', 'dist', 'node', 'index.js')
  if (!existsSync(viteEntry)) return null
  let server = null
  try {
    // 将 Vite 依赖预打包缓存写到工作区可写的 .zhiye/vite-cache，避免只读符号链接 node_modules/.vite 报 EACCES 退回慢速全量构建
    const cacheDir = path.join(cwd, '.zhiye', 'vite-cache')
    mkdirSync(cacheDir, { recursive: true })
    const { createServer } = await import(pathToFileURL(viteEntry).href)
    server = await createServer({
      root: cwd,
      mode: 'development',
      cacheDir,
      clearScreen: false,
      logLevel: 'silent',
      optimizeDeps: { holdUntilCrawlEnd: false },
      server: {
        host: '127.0.0.1',
        port: 0,
        strictPort: false,
        hmr: false,
        fs: { allow: resolveViteFsAllow(cwd) },
      },
    })
    await server.listen()
    const addr = server.httpServer?.address()
    if (!addr || typeof addr !== 'object') { await server.close().catch(() => {}); return null }
    return { port: addr.port, origin: `http://127.0.0.1:${addr.port}`, close: () => server.close().catch(() => {}) }
  } catch {
    await server?.close().catch(() => {})
    return null
  }
}

/**
 * 宽屏（>=1600px）居中窄容器检测（在页面上下文中执行）：
 * 1. Pattern A：外层布局壳（含侧边栏 + 主区）整体套了 max-w-[1440px] mx-auto，导致左右两侧大片留白；
 * 2. Pattern B：左侧导航栏贴边，但右侧主工作区（<main> 或其内部包裹层）套了 max-w-5xl/6xl mx-auto，导致主区左右大片留白。
 * 仅对存在可见 <aside> 或 <table> 的后台/看板/台账类应用生效，不误报单列登录页或小型计算器。
 */
export function wideLayoutCheckInPage() {
  const vw = window.innerWidth
  if (vw < 1600) return null
  const visible = (el) => {
    const b = el.getBoundingClientRect()
    const cs = getComputedStyle(el)
    return b.width > 0 && b.height > 0 && cs.visibility !== 'hidden' && cs.display !== 'none'
  }
  const aside = Array.from(document.querySelectorAll('aside, nav[class*="sidebar"], [class*="sidebar"]')).find((el) => {
    if (!visible(el)) return false
    const b = el.getBoundingClientRect()
    return b.width >= 120 && b.width <= 420 && b.height >= window.innerHeight * 0.45
  })
  const hasWideBusinessTable = Array.from(document.querySelectorAll('table')).some((el) => {
    if (!visible(el)) return false
    const rows = Array.from(el.querySelectorAll('tr')).slice(0, 3)
    const maxCols = rows.reduce((m, tr) => Math.max(m, tr.querySelectorAll('th, td').length), 0)
    return maxCols >= 5
  })
  if (!aside && !hasWideBusinessTable) return null

  const all = Array.from(document.body.querySelectorAll('*')).filter((el) => !el.closest('[data-zhiye-editor-ui]') && visible(el))
  const isContentTag = (tag) =>
    tag === 'ASIDE' || tag === 'TABLE' || tag === 'MAIN' || tag === 'HEADER' || tag === 'SECTION' ||
    tag === 'H1' || tag === 'H2' || tag === 'BUTTON' || tag === 'INPUT' || tag === 'SVG'

  // Pattern A：整页外层内容（含侧边栏）居中缩窄
  const outerNodes = all.filter((el) => {
    const tag = el.tagName
    if (tag === 'HTML' || tag === 'BODY') return false
    const b = el.getBoundingClientRect()
    return isContentTag(tag) && b.width < vw - 16 && b.width >= 40 && b.top < window.innerHeight
  })
  if (outerNodes.length >= 2) {
    let minL = vw
    let maxR = 0
    for (const el of outerNodes) {
      const b = el.getBoundingClientRect()
      if (b.left < minL) minL = b.left
      if (b.right > maxR) maxR = b.right
    }
    const leftGap = Math.round(minL)
    const rightGap = Math.round(vw - maxR)
    const usedRatio = (maxR - minL) / vw
    if (leftGap >= 100 && rightGap >= 100 && usedRatio < 0.85) {
      return { kind: 'outer', leftGap, rightGap, usedPct: Math.round(usedRatio * 100) }
    }
  }

  // Pattern B：左侧导航栏已贴边，但右侧主工作区内部内容被 max-w-* mx-auto 居中锁窄
  if (aside) {
    const ab = aside.getBoundingClientRect()
    if (ab.left < 60 && vw - ab.right >= 1100) {
      const workLeft = ab.right
      const workW = vw - workLeft
      const workNodes = all.filter((el) => {
        if (el.closest('aside')) return false
        const tag = el.tagName
        if (tag === 'HTML' || tag === 'BODY' || tag === 'MAIN') return false
        const b = el.getBoundingClientRect()
        return isContentTag(tag) && b.left >= workLeft - 2 && b.width < workW - 24 && b.width >= 36 && b.top < window.innerHeight
      })
      if (workNodes.length >= 2) {
        let minL = vw
        let maxR = workLeft
        for (const el of workNodes) {
          const b = el.getBoundingClientRect()
          if (b.left < minL) minL = b.left
          if (b.right > maxR) maxR = b.right
        }
        const leftGap = Math.round(minL - workLeft)
        const rightGap = Math.round(vw - maxR)
        const usedRatio = (maxR - minL) / workW
        if (leftGap >= 110 && rightGap >= 110 && usedRatio < 0.84) {
          return { kind: 'workspace', leftGap, rightGap, usedPct: Math.round(usedRatio * 100) }
        }
      }
    }
  }

  return null
}

export function formatWideLayoutIssue(hit) {
  if (!hit) return null
  if (hit.kind === 'workspace') {
    return `宽屏 1920px 下右侧主工作区未铺满（内容仅占主区 ${hit.usedPct}% 宽度，左空 ${hit.leftGap}px、右空 ${hit.rightGap}px），请去掉 <main> 及其内部包裹层的 max-w-* mx-auto，改为 w-full 流式铺展`
  }
  return `宽屏 1920px 下外层布局未铺满（仅占 ${hit.usedPct}% 宽度，左侧留白 ${hit.leftGap}px、右侧留白 ${hit.rightGap}px），请去掉最外层 max-w-* mx-auto 窄容器，改为 w-full 让侧边栏与主内容区贴边铺展`
}

/** 返回 { ok, text, image?, mimeType? }；构建失败或没有浏览器时 ok=false，text 说明原因 */
export async function takeScreenshot(cwd, { projectKind = 'template', route = '', device = 'desktop', fullPage = false } = {}, env = process.env) {
  const chromePath = env.ZHIYE_CHROME_PATH
  if (!chromePath || !existsSync(chromePath)) return { ok: false, text: '截图不可用：当前环境没有浏览器，请用类型检查和构建结果自查。' }
  let root = cwd
  let srv = null
  const isService = projectKind === 'service'
  const useVite = projectKind === 'template' || projectKind === 'vue' || projectKind === 'vite'
  if (isService) {
    const prep = await prepareServiceFrontend(cwd, env)
    if (!prep.ok) return { ok: false, text: `全栈前端构建失败，先修好再截图：\n${String(prep.detail).slice(0, 3000)}` }
    try {
      const { startTempServiceServer } = await import('./endpoint-test.mjs')
      srv = await startTempServiceServer(cwd, env, { healthPath: '/api/health' })
    } catch (e) {
      return { ok: false, text: `无法启动本地全栈服务进行截图：${e.message}` }
    }
  } else {
    if (useVite && existsSync(path.join(cwd, 'index.html'))) {
      srv = await startViteDevServer(cwd)
    }
    if (!srv) {
      if (useVite) {
        const b = await viteBuild(cwd, buildEnv(env, { ZHIYE_LOC_PLUGIN: '' }), { outDir: SHOT_DIR, minify: false })
        if (!b.ok) return { ok: false, text: `构建失败，先修好再截图：\n${String(b.detail).slice(0, 3000)}` }
        root = path.join(cwd, SHOT_DIR)
      }
      if (!existsSync(path.join(root, 'index.html'))) return { ok: false, text: '没有 index.html，无法截图' }
      srv = await startStaticServer(root)
    }
  }
  const dev = DEVICES[device] || DEVICES.desktop
  let userDataDir = null
  let browser = null
  const errors = []
  try {
    const { chromium } = await import('playwright-core')
    userDataDir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-shot-'))
    browser = await chromium.launch({
      executablePath: chromePath, headless: true, timeout: 30000,
      args: ['--no-sandbox', '--disable-gpu', '--no-first-run', '--no-default-browser-check', '--disable-extensions', '--disable-background-networking',
        '--disable-component-update', '--disable-sync', '--use-mock-keychain', '--password-store=basic', '--font-render-hinting=none'],
      env: { ...process.env, HOME: process.env.HOME || userDataDir },
    })
    const origin = `http://127.0.0.1:${srv.port}`
    const ctx = await browser.newContext({ viewport: dev.viewport, isMobile: !!dev.isMobile, hasTouch: !!dev.hasTouch, deviceScaleFactor: 1, locale: 'zh-CN' })
    const page = await ctx.newPage()
    await page.route('**/*', (r) => {
      const u = r.request().url()
      return u.startsWith(origin) || u.startsWith('data:') || u.startsWith('blob:') ? r.continue() : r.abort('blockedbyclient')
    })
    page.on('pageerror', (e) => errors.push(`页面脚本错误：${e.message}`))
    page.on('console', (m) => { if (m.type() === 'error' && !/ERR_BLOCKED_BY_CLIENT|favicon/.test(m.text())) errors.push(`控制台错误：${m.text()}`) })
    const r = String(route || '').trim()
    const target = isService
      ? (r.startsWith('#') ? `${origin}/${r}` : r.startsWith('/') ? origin + r : `${origin}/`)
      : (r.startsWith('#') ? `${origin}/index.html${r}` : r.startsWith('/') && projectKind === 'static' ? origin + r : `${origin}/index.html`)
    await page.goto(target, { waitUntil: 'load', timeout: 30000 }).catch((e) => errors.push(`页面打开失败：${String(e.message).split('\n')[0]}`))
    await page.waitForTimeout(1200)
    const info = await page.evaluate(() => {
      const vw = window.innerWidth
      const visible = (el) => { const b = el.getBoundingClientRect(); const cs = getComputedStyle(el); return b.width > 0 && b.height > 0 && cs.visibility !== 'hidden' && cs.display !== 'none' }
      const desc = (el) => {
        const t = (el.innerText || el.getAttribute('aria-label') || el.getAttribute('placeholder') || '').trim().replace(/\s+/g, ' ').slice(0, 30)
        const cls = typeof el.className === 'string' && el.className ? '.' + el.className.trim().split(/\s+/).slice(0, 2).join('.') : ''
        return `<${el.tagName.toLowerCase()}${cls}>${t ? ' ' + t : ''}`
      }
      const all = Array.from(document.body.querySelectorAll('*')).filter((el) => !el.closest('[data-zhiye-editor-ui]'))
      const overflow = []
      const clipped = []
      for (const el of all) {
        if (!visible(el)) continue
        const b = el.getBoundingClientRect()
        if (b.right > vw + 2 && b.width < vw * 3 && overflow.length < 6 && !all.some((p) => p !== el && p.contains(el) && overflow.includes(desc(p)))) {
          const sx = getComputedStyle(el.parentElement || el).overflowX
          if (sx !== 'auto' && sx !== 'scroll') overflow.push(desc(el))
        }
        const cs = getComputedStyle(el)
        if (clipped.length < 6 && el.children.length === 0 && (el.innerText || '').trim() && el.scrollWidth > el.clientWidth + 2 && (cs.overflow === 'hidden' || cs.overflowX === 'hidden') && cs.textOverflow !== 'ellipsis')
          clipped.push(desc(el))
      }
      const pick = (sel, n) => Array.from(document.querySelectorAll(sel)).filter(visible).slice(0, n).map((e) => (e.innerText || e.getAttribute('aria-label') || e.getAttribute('placeholder') || '').trim().replace(/\s+/g, ' ').slice(0, 40)).filter(Boolean)
      return {
        title: document.title,
        scrollWidth: document.documentElement.scrollWidth, vw, height: document.documentElement.scrollHeight,
        hasViewport: !!document.querySelector('meta[name="viewport"]'),
        headings: pick('h1,h2,h3', 12), buttons: pick('button,a[role=button],[role=tab]', 20), inputs: pick('input,textarea,select', 12),
        text: (document.body.innerText || '').trim().replace(/\n{3,}/g, '\n\n').slice(0, 1500),
        overflow, clipped,
      }
    }).catch((e) => { errors.push(`无法读取页面：${String(e.message).split('\n')[0]}`); return null })
    const wideHit = info ? await page.evaluate(wideLayoutCheckInPage).catch(() => null) : null
    if (info && wideHit) info.narrowCentered = wideHit
    const shot = await page.screenshot({ type: 'jpeg', quality: 70, fullPage: false, ...(fullPage ? { clip: { x: 0, y: 0, width: dev.viewport.width, height: Math.min(info?.height || dev.viewport.height, 2400) }, fullPage: true } : {}) })
    await ctx.close().catch(() => {})
    const lines = [`截图（${dev.label}${r ? '，' + r : ''}）`]
    const allIssues = []
    if (info) {
      lines.push(`标题：${info.title || '（无）'}；页面高度 ${info.height}px`)
      if (info.headings.length) lines.push(`标题文字：${info.headings.join(' / ')}`)
      if (info.buttons.length) lines.push(`按钮：${info.buttons.join(' / ')}`)
      if (info.inputs.length) lines.push(`输入框：${info.inputs.join(' / ')}`)
      const issues = []
      const actualWidth = Math.max(info.scrollWidth, info.hasViewport ? info.vw : 0)
      if (actualWidth > dev.viewport.width + 2 && info.scrollWidth > info.vw + 2 || (info.hasViewport && info.vw > dev.viewport.width + 2)) {
        issues.push(`页面横向溢出 ${Math.max(info.scrollWidth, info.vw) - dev.viewport.width}px（出现横向滚动条）`)
      }
      if (info.overflow.length) issues.push(`超出屏幕右侧的元素：${info.overflow.join('，')}`)
      if (info.clipped.length) issues.push(`文字被截断（没有省略号）：${info.clipped.join('，')}`)
      if (info.narrowCentered) {
        const msg = formatWideLayoutIssue(info.narrowCentered)
        if (msg) issues.push(msg)
      }
      if (!info.text) issues.push('页面没有任何可见文字（可能是空白页）')
      allIssues.push(...issues)
      lines.push(issues.length ? `⚠ 布局问题：\n- ${issues.join('\n- ')}` : '没有检测到横向溢出或文字截断。')
      lines.push(`可见文字（前 1500 字）：\n${info.text}`)
    }
    const uniqErrors = [...new Set(errors)].slice(0, 8)
    if (uniqErrors.length) {
      allIssues.push(...uniqErrors)
      lines.push(`⚠ 报错：\n- ${uniqErrors.join('\n- ')}`)
    }
    lines.push('（本地截图里没有 Pallas 云服务、数据源和 AI——页面显示对应的空态或提示是正常的。）')
    return {
      ok: true,
      text: lines.join('\n'),
      image: shot.toString('base64'),
      mimeType: 'image/jpeg',
      device: dev.label,
      route: r,
      issues: allIssues,
    }
  } catch (e) {
    return { ok: false, text: `截图失败：${String(e.message).split('\n')[0]}` }
  } finally {
    if (browser) await browser.close().catch(() => {})
    if (srv) await srv.close().catch(() => {})
    if (userDataDir) { try { rmSync(userDataDir, { recursive: true, force: true }) } catch {} }
  }
}
