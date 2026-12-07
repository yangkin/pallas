// 交互式无头浏览器 E2E 自测引擎（browser_test）：
// 支持在 127.0.0.1 本地预览或临时全栈服务上执行真实点击、填表、下拉选择、路由切换、刷新持久化断言、控制台与接口报错监控及关键帧截图。
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { Type } from 'typebox'
import { startStaticServer } from './smoke.mjs'
import { DEVICES, SHOT_DIR, formatWideLayoutIssue, startViteDevServer, wideLayoutCheckInPage } from './screenshot.mjs'
import { buildEnv, prepareServiceFrontend, viteBuild } from './verify.mjs'
import { startTempServiceServer } from './endpoint-test.mjs'
import { log } from './util.mjs'

export const MAX_BROWSER_TEST_CALLS = 8

const POPUP_CONTAINERS = [
  '[role="listbox"]',
  '[role="menu"]',
  '.el-select-dropdown',
  '.ant-select-dropdown',
  '[data-radix-popper-content-wrapper]',
  '[data-floating-ui-portal]',
]

const ZHIYE_REF_RE = /\bwindow\.zhiye\b|\b(?:window\.)?zhiye\.(?:cloud|ai|fn|storage|source|auth|user|feishu|bitable|assistant)\b/

/** 探测工作区源码是否引用了 window.zhiye 云服务 / AI / 云函数接口。 */
export function workspaceReferencesZhiyeRuntime(cwd) {
  if (!cwd || !existsSync(cwd)) return false
  if (existsSync(path.join(cwd, 'cloud', 'schema.sql')) || existsSync(path.join(cwd, 'functions'))) return true
  const skip = new Set(['node_modules', '.git', '.zhiye', '.pi', 'dist', 'build', 'target'])
  let checked = 0
  const stack = [cwd]
  while (stack.length && checked < 80) {
    const dir = stack.pop()
    let entries = []
    try { entries = readdirSync(dir) } catch { continue }
    for (const name of entries) {
      if (skip.has(name)) continue
      const abs = path.join(dir, name)
      let st
      try { st = statSync(abs) } catch { continue }
      if (st.isDirectory()) {
        stack.push(abs)
      } else if (st.isFile() && st.size <= 512 * 1024 && /\.(?:tsx?|jsx?|mjs|cjs|vue|html?)$/i.test(name)) {
        checked++
        try {
          const text = readFileSync(abs, 'utf8')
          if (ZHIYE_REF_RE.test(text)) return true
        } catch {}
        if (checked >= 80) break
      }
    }
  }
  return false
}

/** 仅当 window.zhiye 未定义时在页面注入轻量离线内存模拟桩（cloud.db / ai / fn / auth / storage / feishu / bitable / assistant / source）。 */
export function installZhiyeMockStubInPage() {
  if (typeof window.zhiye !== 'undefined') return
  const calls = []
  const tables = Object.create(null)
  let seq = 1
  const record = (method) => {
    try { if (calls.length < 50) calls.push(method) } catch {}
  }
  const getTable = (name) => {
    const k = String(name || 'default')
    if (!tables[k]) tables[k] = []
    return tables[k]
  }
  const nowIso = () => new Date().toISOString()
  const stubUser = { id: 'stub-user', loginName: 'preview', name: '离线测试用户', email: 'preview@local', admin: true }
  const db = {
    async list(table, opts = {}) {
      record(`db.list:${table}`)
      let rows = getTable(table).slice()
      for (const [k, v] of Object.entries(opts || {})) {
        if (['limit', 'offset', 'order', 'sort'].includes(k) || v === undefined || v === null || v === '') continue
        if (k.endsWith('__like')) {
          const f = k.slice(0, -6)
          const q = String(v).toLowerCase()
          rows = rows.filter((r) => String(r?.[f] ?? '').toLowerCase().includes(q))
        } else if (k.endsWith('__in')) {
          const f = k.slice(0, -4)
          const set = new Set(String(v).split(','))
          rows = rows.filter((r) => set.has(String(r?.[f] ?? '')))
        } else if (k.endsWith('__ne')) {
          const f = k.slice(0, -4)
          rows = rows.filter((r) => r?.[f] !== v)
        } else if (k.endsWith('__gte')) {
          const f = k.slice(0, -5)
          rows = rows.filter((r) => Number(r?.[f]) >= Number(v))
        } else if (k.endsWith('__lte')) {
          const f = k.slice(0, -5)
          rows = rows.filter((r) => Number(r?.[f]) <= Number(v))
        } else if (k.endsWith('__gt')) {
          const f = k.slice(0, -4)
          rows = rows.filter((r) => Number(r?.[f]) > Number(v))
        } else if (k.endsWith('__lt')) {
          const f = k.slice(0, -4)
          rows = rows.filter((r) => Number(r?.[f]) < Number(v))
        } else {
          rows = rows.filter((r) => r?.[k] === v)
        }
      }
      const total = rows.length
      const offset = Number(opts?.offset || 0)
      const limit = Number(opts?.limit || 100)
      rows = rows.slice(offset, offset + limit)
      return { rows, total }
    },
    async get(table, id) {
      record(`db.get:${table}`)
      return getTable(table).find((r) => String(r.id) === String(id)) || null
    },
    async insert(table, data = {}) {
      record(`db.insert:${table}`)
      const ts = nowIso()
      const row = {
        id: data.id || `stub_${seq++}`,
        created_by: stubUser.id,
        created_by_name: stubUser.name,
        created_at: ts,
        updated_at: ts,
        updated_by: stubUser.id,
        ...data,
      }
      getTable(table).unshift(row)
      return row
    },
    async update(table, id, patch = {}) {
      record(`db.update:${table}`)
      const list = getTable(table)
      const idx = list.findIndex((r) => String(r.id) === String(id))
      if (idx < 0) return null
      list[idx] = { ...list[idx], ...patch, updated_at: nowIso(), updated_by: stubUser.id }
      return list[idx]
    },
    async remove(table, id) {
      record(`db.remove:${table}`)
      const list = getTable(table)
      const idx = list.findIndex((r) => String(r.id) === String(id))
      if (idx >= 0) list.splice(idx, 1)
      return { ok: true }
    },
    async increment(table, id, field, delta = 1, opts = {}) {
      record(`db.increment:${table}`)
      const list = getTable(table)
      const idx = list.findIndex((r) => String(r.id) === String(id))
      if (idx < 0) return null
      let next = Number(list[idx][field] || 0) + Number(delta || 0)
      if (typeof opts?.min === 'number' && next < opts.min) next = opts.min
      if (typeof opts?.max === 'number' && next > opts.max) next = opts.max
      list[idx] = { ...list[idx], [field]: next, updated_at: nowIso() }
      return list[idx]
    },
    async aggregate(table, opts = {}) {
      record(`db.aggregate:${table}`)
      const rows = getTable(table)
      const groups = new Map()
      const keys = Array.isArray(opts?.groupBy) ? opts.groupBy : []
      for (const r of rows) {
        const gKey = keys.map((k) => String(r?.[k] ?? '')).join('\u0000')
        if (!groups.has(gKey)) {
          const base = { count: 0 }
          for (const k of keys) base[k] = r?.[k]
          for (const s of opts?.sum || []) base[`sum_${s}`] = 0
          groups.set(gKey, base)
        }
        const acc = groups.get(gKey)
        acc.count += 1
        for (const s of opts?.sum || []) acc[`sum_${s}`] += Number(r?.[s] || 0)
      }
      return [...groups.values()]
    },
  }
  const storageMap = new Map()
  const storage = {
    async upload(p, blob) {
      record(`storage.upload:${p}`)
      const url = typeof Blob !== 'undefined' && blob instanceof Blob
        ? URL.createObjectURL(blob)
        : `blob:stub/${encodeURIComponent(String(p || 'file'))}`
      storageMap.set(String(p), url)
      return { path: String(p), url }
    },
    async uploadFile(file, p) {
      if (typeof file === 'string') return storage.upload(file, p)
      const name = p || (file && typeof file === 'object' && file.name) || 'file'
      return storage.upload(name, file)
    },
    async download(p) {
      record(`storage.download:${p}`)
      return storageMap.get(String(p)) || `blob:stub/${encodeURIComponent(String(p || 'file'))}`
    },
    async list() {
      record('storage.list')
      return []
    },
    async remove(p) {
      record(`storage.remove:${p}`)
      storageMap.delete(String(p))
      return { ok: true }
    },
  }
  const ai = {
    async chat(req) {
      record('ai.chat')
      if (req && typeof req === 'object' && req.json) return '{}'
      return '[离线 browser_test 模拟响应，非真实 AI]'
    },
  }
  const fn = {
    async call(name) {
      record(`fn.call:${name}`)
      return { ok: true, stub: true, data: {} }
    },
  }
  const auth = {
    login() { record('auth.login') },
    logout() { record('auth.logout') },
  }
  const feishu = {
    async sendCard() { record('feishu.sendCard'); return { ok: true, stub: true } },
  }
  const bitable = {
    async list() {
      record('bitable.list')
      return { records: [], fields: [], total: 0 }
    },
    async create(a, b) {
      record('bitable.create')
      const fields = b !== undefined
        ? (b || {})
        : (a && typeof a === 'object' && a.connectorId !== undefined && a.fields && typeof a.fields === 'object' ? a.fields : (a || {}))
      return { record: { id: 'stub_rec_1', fields } }
    },
    async update(a, b, c) {
      record('bitable.update')
      if (c !== undefined) return { record: { id: b, fields: c || {} } }
      if (a && typeof a === 'object' && b === undefined) {
        return { record: { id: a.recordId || 'stub_rec_1', fields: a.fields || {} } }
      }
      return { record: { id: a, fields: b || {} } }
    },
  }
  const assistant = {
    registerContext() { record('assistant.registerContext'); return () => {} },
    open() { record('assistant.open') },
    close() { record('assistant.close') },
  }
  const source = {
    async query(key) { record(`source.query:${key}`); return [] },
  }
  window.__zhiyeStubInstalled = true
  window.__zhiyeStubCalls = calls
  window.zhiye = {
    user: stubUser,
    storage,
    cloud: { appId: 'stub-app', db, storage },
    ai,
    fn,
    auth,
    feishu,
    bitable,
    assistant,
    source,
    __stub: true,
  }
}

async function pickVisibleFirst(locator, maxCheck = 25) {
  const count = await locator.count().catch(() => 0)
  if (count === 0) return null
  const limit = Math.min(count, maxCheck)
  for (let i = 0; i < limit; i++) {
    const item = locator.nth(i)
    const ok = await item.evaluate((el) => {
      const r = el.getBoundingClientRect()
      const cs = getComputedStyle(el)
      if (r.width <= 0 || r.height <= 0) return false
      if (cs.visibility === 'hidden' || cs.display === 'none' || Number(cs.opacity) === 0) return false
      return el.offsetParent !== null || cs.position === 'fixed' || el.tagName === 'BODY'
    }).catch(() => false)
    if (ok) return item
  }
  return null
}

async function findInOpenPopup(page, text) {
  const val = String(text ?? '').trim()
  if (!val) return null
  for (const containerSel of POPUP_CONTAINERS) {
    const containers = page.locator(containerSel)
    const cCount = Math.min(await containers.count().catch(() => 0), 8)
    for (let i = cCount - 1; i >= 0; i--) {
      const box = containers.nth(i)
      if (!(await box.isVisible().catch(() => false))) continue
      const candidates = [
        box.getByRole('option', { name: val }),
        box.getByRole('menuitem', { name: val }),
        box.locator('.el-select-dropdown__item, .ant-select-item-option').filter({ hasText: val }),
        box.getByText(val, { exact: true }),
        box.getByText(val, { exact: false }),
      ]
      for (const cand of candidates) {
        const hit = await pickVisibleFirst(cand, 15)
        if (hit) return hit
      }
    }
  }
  return null
}

async function clickDropdownOption(page, val, timeout) {
  const want = String(val ?? '')
  // 短轮询等待 Portal 弹层挂载完成，优先在已打开下拉容器内点击目标选项，避免误点表格/页面其它同名文字
  const deadline = Date.now() + Math.min(timeout, 1500)
  while (Date.now() < deadline) {
    const hit = await findInOpenPopup(page, want)
    if (hit) {
      await hit.click({ timeout })
      return
    }
    await page.waitForTimeout(80)
  }
  const roleHit = await pickVisibleFirst(page.getByRole('option', { name: want }), 15)
    || await pickVisibleFirst(page.getByRole('menuitem', { name: want }), 15)
  if (roleHit) {
    await roleHit.click({ timeout })
    return
  }
  const visibleTxt = await pickVisibleFirst(page.getByText(want, { exact: false }), 20)
  if (visibleTxt) {
    await visibleTxt.click({ timeout })
    return
  }
  await page.getByText(want, { exact: false }).first().click({ timeout })
}

async function resolveTarget(page, step) {
  const sel = step.selector ? String(step.selector).trim() : ''
  const txt = step.text ? String(step.text).trim() : ''
  if (sel) {
    const vis = await pickVisibleFirst(page.locator(sel))
    return vis || page.locator(sel).first()
  }
  if (txt) {
    // 若当前已有打开的下拉弹层，且目标是点击选项，优先命中弹层内可见选项
    if (String(step.action || '').toLowerCase() === 'click') {
      const popupHit = await findInOpenPopup(page, txt)
      if (popupHit) return popupHit
    }
    // 优先选择可见（offsetParent / boundingBox 非零）元素，避免命中隐藏弹窗或未展开菜单中的同名节点
    const candidates = [
      page.getByRole('button', { name: txt }),
      page.getByRole('combobox', { name: txt }),
      page.getByRole('tab', { name: txt }),
      page.getByRole('link', { name: txt }),
      page.getByRole('option', { name: txt }),
      page.getByRole('menuitem', { name: txt }),
      page.getByLabel(txt),
      page.getByPlaceholder(txt),
      page.getByText(txt, { exact: false }),
    ]
    for (const loc of candidates) {
      const vis = await pickVisibleFirst(loc)
      if (vis) return vis
    }
    // 回退：若暂未可见（可能动画中），退回第一个存在节点交由 Playwright 等待超时处理
    for (const loc of candidates) {
      if (await loc.count().catch(() => 0)) return loc.first()
    }
    return page.getByText(txt, { exact: false }).first()
  }
  throw new Error('缺少 selector 或 text 定位参数')
}

async function waitUntil(checkFn, maxMs = 2500, intervalMs = 150) {
  const deadline = Date.now() + maxMs
  let last = null
  while (true) {
    last = await checkFn()
    if (last.ok) return last
    const rem = deadline - Date.now()
    if (rem <= 0) return last
    await new Promise((r) => setTimeout(r, Math.min(intervalMs, rem)))
  }
}

export async function runBrowserTest(cwd, params = {}, { projectKind = 'template', env = process.env } = {}) {
  const chromePath = env.ZHIYE_CHROME_PATH
  if (!chromePath || !existsSync(chromePath)) {
    return { ok: false, text: 'browser_test 不可用：当前环境未配置 Chrome（ZHIYE_CHROME_PATH）。', stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }
  }
  const steps = Array.isArray(params.steps) ? params.steps : []
  if (steps.length > 35) return { ok: false, text: '单次 browser_test 最多 35 个步骤。', stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }

  let srv = null
  const isService = projectKind === 'service'
  const useVite = projectKind === 'template' || projectKind === 'vue' || projectKind === 'vite'
  const needsZhiyeStub = !isService && workspaceReferencesZhiyeRuntime(cwd)
  try {
    if (isService) {
      // 自动识别根目录或 frontend/web/client 子目录并构建最新 dist（Java 项目自动同步到 static/）
      const prep = await prepareServiceFrontend(cwd, env)
      if (!prep.ok) {
        return { ok: false, text: `全栈前端构建失败，无法执行浏览器自测：\n${String(prep.detail).slice(0, 3000)}`, stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }
      }
      srv = await startTempServiceServer(cwd, env, { healthPath: params.healthPath || '/api/health' })
    } else {
      if (useVite && existsSync(path.join(cwd, 'index.html'))) srv = await startViteDevServer(cwd)
      if (!srv) {
        let root = cwd
        if (useVite) {
          const b = await viteBuild(cwd, buildEnv(env, { ZHIYE_LOC_PLUGIN: '' }), { outDir: SHOT_DIR, minify: false })
          if (!b.ok) return { ok: false, text: `构建失败，无法执行浏览器自测：\n${String(b.detail).slice(0, 3000)}`, stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }
          root = path.join(cwd, SHOT_DIR)
        }
        if (!existsSync(path.join(root, 'index.html'))) return { ok: false, text: '没有 index.html，无法执行浏览器自测。', stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }
        const st = await startStaticServer(root)
        srv = { ...st, origin: `http://127.0.0.1:${st.port}` }
      }
    }
  } catch (e) {
    if (srv) await srv.close().catch(() => {})
    return { ok: false, text: `无法启动本地测试服务：${e.message}`, stepsResults: [], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false }
  }

  const dev = DEVICES[params.device] || DEVICES.desktop
  let userDataDir = null
  let browser = null
  const consoleErrors = []
  const failedRequests = []
  const stepsResults = []
  let shotImage = null
  let zhiyeStubUsed = false

  try {
    const { chromium } = await import('playwright-core')
    userDataDir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-btest-'))
    browser = await chromium.launch({
      executablePath: chromePath,
      headless: true,
      timeout: 30000,
      args: [
        '--no-sandbox', '--disable-gpu', '--no-first-run', '--no-default-browser-check',
        '--disable-extensions', '--disable-background-networking', '--disable-component-update',
        '--disable-sync', '--use-mock-keychain', '--password-store=basic', '--font-render-hinting=none',
      ],
      env: { ...process.env, HOME: process.env.HOME || userDataDir },
    })
    const origin = srv.origin
    const ctx = await browser.newContext({ viewport: dev.viewport, deviceScaleFactor: 1, locale: 'zh-CN' })
    const page = await ctx.newPage()
    if (needsZhiyeStub) {
      await page.addInitScript(installZhiyeMockStubInPage)
    }
    await page.route('**/*', (r) => {
      const u = r.request().url()
      return u.startsWith(origin) || u.startsWith('data:') || u.startsWith('blob:') ? r.continue() : r.abort('blockedbyclient')
    })
    page.on('pageerror', (e) => consoleErrors.push(`pageerror: ${e.message}`))
    page.on('console', (m) => {
      if (m.type() !== 'error') return
      const txt = m.text()
      if (/ERR_BLOCKED_BY_CLIENT|favicon/.test(txt)) return
      consoleErrors.push(`console.error: ${txt}`)
    })
    page.on('response', async (res) => {
      const u = res.url()
      if (!u.startsWith(origin) || res.status() < 400 || /\/favicon\.ico$/.test(u)) return
      let snippet = ''
      try { snippet = (await res.text()).slice(0, 180) } catch {}
      failedRequests.push(`${res.request().method()} ${u.replace(origin, '')} → HTTP ${res.status()}${snippet ? ` (${snippet})` : ''}`)
    })

    // 初始打开首页（或指定 route）
    const initRoute = String(params.route || '').trim()
    const startUrl = initRoute.startsWith('#')
      ? `${origin}/${isService ? '' : 'index.html'}${initRoute}`
      : initRoute.startsWith('/')
        ? `${origin}${initRoute}`
        : `${origin}/${isService ? '' : 'index.html'}`
    await page.goto(startUrl, { waitUntil: 'load', timeout: 25000 })
    await page.waitForTimeout(500)

    for (let i = 0; i < steps.length; i++) {
      const s = steps[i] || {}
      const action = String(s.action || '').toLowerCase()
      const timeout = Math.min(Math.max(Number(s.timeoutMs) || 6000, 500), 15000)
      const assertWaitMs = s.timeoutMs ? Math.min(Math.max(Number(s.timeoutMs), 300), 10000) : 2500
      const label = s.name || `${action}${s.selector ? ' ' + s.selector : s.text ? ' 「' + s.text + '」' : s.url ? ' ' + s.url : ''}`
      const t0 = Date.now()
      try {
        switch (action) {
          case 'goto': {
            const u = String(s.url || '/')
            if (/^https?:\/\//i.test(u)) throw new Error('禁止跳转外部域名，仅支持站内相对路径或 #/ 路由')
            const target = u.startsWith('#') ? `${origin}/${isService ? '' : 'index.html'}${u}` : `${origin}${u.startsWith('/') ? u : '/' + u}`
            await page.goto(target, { waitUntil: 'load', timeout })
            await page.waitForTimeout(300)
            break
          }
          case 'click': {
            const loc = await resolveTarget(page, s)
            await loc.click({ timeout })
            await page.waitForTimeout(250)
            break
          }
          case 'fill': {
            const loc = await resolveTarget(page, s)
            await loc.fill(String(s.value ?? ''), { timeout })
            await page.waitForTimeout(120)
            break
          }
          case 'select': {
            const loc = await resolveTarget(page, s)
            const tag = await loc.evaluate((el) => el.tagName.toLowerCase()).catch(() => '')
            if (tag === 'select') {
              await loc.selectOption(String(s.value ?? ''), { timeout })
            } else {
              await loc.click({ timeout })
              await page.waitForTimeout(120)
              await clickDropdownOption(page, s.value, timeout)
            }
            await page.waitForTimeout(200)
            break
          }
          case 'press': {
            if (s.selector || s.text) {
              const loc = await resolveTarget(page, s)
              await loc.press(String(s.key || 'Enter'), { timeout })
            } else {
              await page.keyboard.press(String(s.key || 'Enter'))
            }
            await page.waitForTimeout(200)
            break
          }
          case 'wait': {
            if (s.selector) {
              const loc = await resolveTarget(page, { selector: s.selector })
              await loc.waitFor({ state: 'visible', timeout })
            } else if (s.text) {
              await page.getByText(String(s.text), { exact: false }).first().waitFor({ state: 'visible', timeout })
            } else {
              await page.waitForTimeout(Math.min(Number(s.timeoutMs) || 600, 5000))
            }
            break
          }
          case 'assert_text': {
            const want = String(s.expected ?? s.value ?? '')
            const scope = s.selector ? page.locator(String(s.selector)).first() : page.locator('body')
            const res = await waitUntil(async () => {
              const actual = (await scope.innerText({ timeout: 1000 }).catch(() => '')) || ''
              return { ok: actual.includes(want), actual }
            }, assertWaitMs, 150)
            if (!res.ok) throw new Error(`未找到预期文本「${want}」（当前摘要：${res.actual.replace(/\s+/g, ' ').slice(0, 140)}）`)
            break
          }
          case 'assert_not_text': {
            const forbid = String(s.expected ?? s.value ?? '')
            const scope = s.selector ? page.locator(String(s.selector)).first() : page.locator('body')
            const res = await waitUntil(async () => {
              const actual = (await scope.innerText({ timeout: 1000 }).catch(() => '')) || ''
              return { ok: !actual.includes(forbid), actual }
            }, assertWaitMs, 150)
            if (!res.ok) throw new Error(`页面仍包含不应出现的文本「${forbid}」`)
            break
          }
          case 'assert_visible': {
            const loc = await resolveTarget(page, s)
            await loc.waitFor({ state: 'visible', timeout })
            break
          }
          case 'assert_count': {
            if (!s.selector) throw new Error('assert_count 需要提供 selector')
            const res = await waitUntil(async () => {
              const cnt = await page.locator(String(s.selector)).count().catch(() => 0)
              const eqOk = s.expected === undefined || cnt === Number(s.expected)
              const minOk = s.minCount === undefined || cnt >= Number(s.minCount)
              return { ok: eqOk && minOk, cnt }
            }, assertWaitMs, 150)
            if (!res.ok) {
              if (s.expected !== undefined && res.cnt !== Number(s.expected)) throw new Error(`元素数量期望 ${s.expected}，实际 ${res.cnt}`)
              if (s.minCount !== undefined && res.cnt < Number(s.minCount)) throw new Error(`元素数量期望 >= ${s.minCount}，实际 ${res.cnt}`)
            }
            break
          }
          case 'reload': {
            await page.reload({ waitUntil: 'load', timeout })
            await page.waitForTimeout(450)
            break
          }
          case 'screenshot': {
            const buf = await page.screenshot({ type: 'jpeg', quality: 80, fullPage: !!s.fullPage })
            shotImage = buf.toString('base64')
            break
          }
          default:
            throw new Error(`不支持的步骤动作：${action}`)
        }
        stepsResults.push({ index: i + 1, label, ok: true, durationMs: Date.now() - t0 })
      } catch (e) {
        stepsResults.push({ index: i + 1, label, ok: false, durationMs: Date.now() - t0, error: String(e.message || e).split('\n')[0] })
        // 失败时立即抓一张现场截图帮助 AI 诊断
        try { shotImage = (await page.screenshot({ type: 'jpeg', quality: 80 })).toString('base64') } catch {}
        break
      }
    }

    if (needsZhiyeStub) {
      zhiyeStubUsed = await page.evaluate(() => Boolean(window.__zhiyeStubInstalled)).catch(() => true)
    }

    // 额外检查宽屏布局 & 横向溢出
    const layoutIssues = []
    try {
      const overflowPx = await page.evaluate(() => Math.max(0, (document.documentElement?.scrollWidth || 0) - window.innerWidth))
      if (overflowPx > 16) layoutIssues.push(`存在横向滚动溢出（超出视口 ${overflowPx}px）`)
      if (dev.viewport.width >= 1600) {
        const wideHit = await page.evaluate(wideLayoutCheckInPage)
        const wideMsg = formatWideLayoutIssue(wideHit)
        if (wideMsg) layoutIssues.push(wideMsg)
      }
    } catch {}

    // 默认不附带终态截图（仅步骤失败、显式 screenshot 步骤或 captureFinal: true 时抓图），显著降低上下文 token 膨胀
    if (!shotImage && params.captureFinal === true) {
      try { shotImage = (await page.screenshot({ type: 'jpeg', quality: 78 })).toString('base64') } catch {}
    }

    const stepsOk = stepsResults.every((r) => r.ok)
    const ok = stepsOk && consoleErrors.length === 0 && failedRequests.length === 0 && layoutIssues.length === 0
    const lines = [
      `${ok ? '✓ 浏览器交互 E2E 自测通过' : '✗ 浏览器交互 E2E 自测发现问题'}（视口 ${dev.label}，步骤 ${stepsResults.filter((r) => r.ok).length}/${stepsResults.length}）`,
      ...stepsResults.map((r) => `${r.ok ? '✓' : '✗'} [${r.index}] ${r.label} (${r.durationMs}ms)${r.error ? ` — ${r.error}` : ''}`),
    ]
    if (consoleErrors.length) lines.push('', '控制台 / 脚本报错：', ...consoleErrors.slice(0, 10).map((e) => `- ${e}`))
    if (failedRequests.length) lines.push('', '失败的站内接口 / 资源请求：', ...failedRequests.slice(0, 10).map((e) => `- ${e}`))
    if (layoutIssues.length) lines.push('', '布局异常：', ...layoutIssues.map((e) => `- ${e}`))
    if (zhiyeStubUsed) {
      lines.push('', '（注：本次离线 browser_test 注入了 window.zhiye 内存模拟桩 [zhiyeStubUsed=true]，仅验证前端离线交互流程，不代表真实线上 AI/云服务/飞书运行态。）')
    }
    log(`browser_test ok=${ok} steps=${stepsResults.length} consoleErr=${consoleErrors.length} netErr=${failedRequests.length}${zhiyeStubUsed ? ' zhiyeStub=true' : ''}`)
    return {
      ok,
      text: lines.join('\n'),
      stepsResults,
      consoleErrors,
      failedRequests,
      layoutIssues,
      zhiyeStubUsed,
      image: shotImage,
      mimeType: shotImage ? 'image/jpeg' : undefined,
    }
  } finally {
    if (browser) await browser.close().catch(() => {})
    if (srv) await srv.close().catch(() => {})
    if (userDataDir) { try { rmSync(userDataDir, { recursive: true, force: true }) } catch {} }
  }
}

export function createBrowserTestExtension({
  cwd,
  projectKind,
  env = process.env,
  maxCalls = MAX_BROWSER_TEST_CALLS,
  runTest = runBrowserTest,
}) {
  let callCount = 0
  const cap = Number.isFinite(Number(maxCalls)) && Number(maxCalls) > 0 ? Math.floor(Number(maxCalls)) : MAX_BROWSER_TEST_CALLS
  return (pi) => {
    pi.registerTool({
      name: 'browser_test',
      label: '浏览器交互自测',
      description: '启动本地无头 Chrome 对当前应用执行真实端到端交互测试（支持点击、填表、下拉选择、路由跳转、自动等待断言文本/元素数量、刷新验证持久化、监控控制台错误和 /api 4xx/5xx 报错）。默认仅在失败或显式指定 captureFinal=true 时抓图，以节省上下文。',
      parameters: Type.Object({
        route: Type.Optional(Type.String({ description: '初始打开路径，如 / 或 #/orders' })),
        device: Type.Optional(Type.Union([Type.Literal('desktop'), Type.Literal('wide')], { description: '视口：desktop(1280×800) 或 wide(1920×1080)' })),
        healthPath: Type.Optional(Type.String({ description: '全栈项目健康检查路径，默认 /api/health' })),
        captureFinal: Type.Optional(Type.Boolean({ description: '结束后是否附带截图，默认 false（步骤失败或显式 screenshot 步骤仍会自动抓图）' })),
        steps: Type.Array(Type.Object({
          action: Type.Union([
            Type.Literal('goto'), Type.Literal('click'), Type.Literal('fill'), Type.Literal('select'),
            Type.Literal('press'), Type.Literal('wait'), Type.Literal('assert_text'), Type.Literal('assert_not_text'),
            Type.Literal('assert_visible'), Type.Literal('assert_count'), Type.Literal('reload'), Type.Literal('screenshot'),
          ]),
          name: Type.Optional(Type.String({ description: '步骤说明，如「提交新建工单」' })),
          selector: Type.Optional(Type.String({ description: 'CSS 选择器，如 button[type=submit] 或 input[name=title]' })),
          text: Type.Optional(Type.String({ description: '按按钮/页签/标签/placeholder/文本定位' })),
          value: Type.Optional(Type.String({ description: 'fill/select 的值' })),
          expected: Type.Optional(Type.Any({ description: 'assert_text/assert_not_text/assert_count 期望值' })),
          minCount: Type.Optional(Type.Integer({ description: 'assert_count 最小数量' })),
          url: Type.Optional(Type.String({ description: 'goto 的站内路径或 #/ 路由' })),
          key: Type.Optional(Type.String({ description: 'press 的按键名，如 Enter / Escape' })),
          timeoutMs: Type.Optional(Type.Integer({ description: '超时或等待毫秒数' })),
          fullPage: Type.Optional(Type.Boolean()),
        }), { minItems: 1, maxItems: 35 }),
      }),
      async execute(_id, params, _signal, _onUpdate, ctx) {
        if (callCount >= cap) {
          return {
            content: [{
              type: 'text',
              text: `本轮会话已达到 browser_test 调用上限（${cap} 次），已停止继续拉起浏览器以避免重复循环消耗额度。请直接收敛修改并调用 verify_app 完成最终校验。`,
            }],
            details: { ok: false, capped: true, callCount, maxCalls: cap },
          }
        }
        callCount++
        const r = await runTest(cwd, params || {}, { projectKind, env })
        const budgetHint = callCount > 4 ? `\n（提示：本轮已执行 ${callCount}/${cap} 次 browser_test，请把相关断言合并到单次调用中并尽快收敛验证。）` : ''
        const content = [{ type: 'text', text: r.text + budgetHint }]
        const vision = Array.isArray(ctx?.model?.input) ? ctx.model.input.includes('image') : true
        if (r.image && vision) content.push({ type: 'image', data: r.image, mimeType: r.mimeType || 'image/jpeg' })
        return {
          content,
          details: {
            ok: r.ok,
            steps: r.stepsResults.length,
            consoleErrors: r.consoleErrors.length,
            failedRequests: r.failedRequests.length,
            ...(r.zhiyeStubUsed ? { zhiyeStubUsed: true } : {}),
          },
        }
      },
    })
  }
}
