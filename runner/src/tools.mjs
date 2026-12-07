// 织页扩展编码工具：结构化文件定位（find_files）、内容搜索（grep_files）、原子批量修改（multi_edit）、主动自检（verify_app）与全栈运行态只读探针（service_runtime_inspect）。
import { existsSync, lstatSync, readdirSync, readFileSync, realpathSync, statSync, writeFileSync } from 'node:fs'
import path from 'node:path'
import { createReadToolDefinition } from '@earendil-works/pi-coding-agent'
import { Type } from 'typebox'
import { checkWritePath } from './guard.mjs'
import { verify } from './verify.mjs'

const SKIP_DIRS = new Set(['.git', 'node_modules', '.zhiye', '.pi', 'dist', 'build', 'target', '__pycache__'])
const MAX_FILE_SIZE = 512 * 1024
const MAX_OUTPUT_BYTES = 14 * 1024

function isInside(root, target) {
  const rel = path.relative(root, target)
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel))
}

function resolveDir(cwd, dir) {
  const root = path.resolve(cwd)
  const raw = String(dir || '').trim().replace(/^@/, '')
  if (!raw || raw === '.') return root
  const abs = path.resolve(root, raw)
  if (!isInside(root, abs)) throw new Error(`不允许访问工作区以外的目录：${raw}`)
  if (!existsSync(abs)) throw new Error(`目录不存在：${raw}`)
  const realRoot = realpathSync(root)
  const realAbs = realpathSync(abs)
  if (!isInside(realRoot, realAbs)) throw new Error(`不允许通过符号链接访问工作区以外的目录：${raw}`)
  if (!statSync(abs).isDirectory()) throw new Error(`不是目录：${raw}`)
  return abs
}

/** 轻量 glob 转正则：支持 **、*、? */
export function globToRegExp(pattern) {
  const p = String(pattern || '').trim().replace(/\\/g, '/')
  if (!p) return null
  let out = '^'
  for (let i = 0; i < p.length; i++) {
    const c = p[i]
    if (c === '*' && p[i + 1] === '*') {
      if (p[i + 2] === '/') { out += '(?:.*/)?'; i += 2 }
      else { out += '.*'; i += 1 }
    } else if (c === '*') {
      out += '[^/]*'
    } else if (c === '?') {
      out += '[^/]'
    } else if ('^$.|+()[]{}\\'.includes(c)) {
      out += '\\' + c
    } else {
      out += c
    }
  }
  out += '$'
  return new RegExp(out, 'i')
}

function isSecretOrProtected(rel) {
  const segs = rel.split('/')
  const base = segs[segs.length - 1] || ''
  if (/^\.env/i.test(base)) return true
  if (segs.includes('.git') || segs.includes('.pi') || segs.includes('node_modules')) return true
  return false
}

function walkWorkspace(root, startDir, onFile) {
  const stack = [startDir]
  while (stack.length) {
    const dir = stack.pop()
    let entries
    try { entries = readdirSync(dir) } catch { continue }
    entries.sort()
    for (const name of entries) {
      const abs = path.join(dir, name)
      const rel = path.relative(root, abs).split(path.sep).join('/')
      if (isSecretOrProtected(rel)) continue
      let st
      try { st = lstatSync(abs) } catch { continue }
      if (st.isSymbolicLink()) continue
      if (st.isDirectory()) {
        if (SKIP_DIRS.has(name)) continue
        stack.push(abs)
      } else if (st.isFile()) {
        if (onFile(abs, rel, st) === false) return
      }
    }
  }
}

export function findFiles(cwd, { pattern = '', dir = '', maxResults = 150 } = {}) {
  const root = path.resolve(cwd)
  const start = resolveDir(cwd, dir)
  const limit = Math.max(1, Math.min(300, Number(maxResults) || 150))
  const trimmed = String(pattern || '').trim()
  const isGlob = /[*?]/.test(trimmed)
  const re = isGlob ? globToRegExp(trimmed) : null
  const needle = trimmed.toLowerCase()
  const hits = []
  let truncated = false

  walkWorkspace(root, start, (_abs, rel) => {
    if (trimmed) {
      const matched = re ? (re.test(rel) || re.test(path.basename(rel))) : rel.toLowerCase().includes(needle)
      if (!matched) return true
    }
    if (hits.length >= limit) { truncated = true; return false }
    hits.push(rel)
    return true
  })

  hits.sort()
  return { files: hits, truncated }
}

export function grepFiles(cwd, {
  query = '',
  dir = '',
  filePattern = '',
  isRegex = false,
  caseSensitive = false,
  maxMatches = 80,
  context_lines = 0,
  contextLines = 0,
} = {}) {
  const q = String(query ?? '')
  if (!q.trim()) throw new Error('缺少搜索内容 query')
  const root = path.resolve(cwd)
  const start = resolveDir(cwd, dir)
  const limit = Math.max(1, Math.min(200, Number(maxMatches) || 80))
  const ctxLines = Math.max(0, Math.min(5, Math.floor(Number(context_lines ?? contextLines ?? 0) || 0)))
  const fileRe = filePattern && String(filePattern).trim() ? globToRegExp(String(filePattern).trim()) : null
  let re
  if (isRegex) {
    try { re = new RegExp(q, caseSensitive ? '' : 'i') } catch (e) { throw new Error(`正则表达式无效：${e.message}`) }
  } else {
    const escaped = q.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
    re = new RegExp(escaped, caseSensitive ? '' : 'i')
  }

  const matches = []
  let matchCount = 0
  let truncated = false
  let bytes = 0

  walkWorkspace(root, start, (abs, rel, st) => {
    if (st.size > MAX_FILE_SIZE) return true
    if (rel === 'package-lock.json' || rel.endsWith('.lock')) return true
    if (fileRe && !fileRe.test(rel) && !fileRe.test(path.basename(rel))) return true
    let buf
    try { buf = readFileSync(abs) } catch { return true }
    if (buf.includes(0)) return true // 跳过二进制文件
    const lines = buf.toString('utf8').split(/\r?\n/)
    if (ctxLines === 0) {
      for (let i = 0; i < lines.length; i++) {
        if (!re.test(lines[i])) continue
        const lineText = lines[i].length > 260 ? lines[i].slice(0, 260) + '…' : lines[i]
        const entry = `${rel}:${i + 1}: ${lineText}`
        if (matchCount >= limit || bytes + Buffer.byteLength(entry) > MAX_OUTPUT_BYTES) {
          truncated = true
          return false
        }
        matches.push(entry)
        matchCount++
        bytes += Buffer.byteLength(entry) + 1
      }
      return true
    }

    // 带前后上下文（-C）模式：合并重叠窗口，匹配行用 ":"，上下文行用 "-"
    const hitIndices = []
    for (let i = 0; i < lines.length; i++) {
      if (re.test(lines[i])) hitIndices.push(i)
    }
    if (!hitIndices.length) return true
    const hitSet = new Set(hitIndices)
    const ranges = []
    for (const idx of hitIndices) {
      const s = Math.max(0, idx - ctxLines)
      const e = Math.min(lines.length - 1, idx + ctxLines)
      const prev = ranges[ranges.length - 1]
      if (prev && s <= prev[1] + 1) prev[1] = Math.max(prev[1], e)
      else ranges.push([s, e])
    }
    for (const [s, e] of ranges) {
      if (matches.length > 0) {
        if (bytes + 3 > MAX_OUTPUT_BYTES) { truncated = true; return false }
        matches.push('--')
        bytes += 3
      }
      for (let ln = s; ln <= e; ln++) {
        const isHit = hitSet.has(ln)
        if (isHit && matchCount >= limit) {
          truncated = true
          return false
        }
        const lineText = lines[ln].length > 260 ? lines[ln].slice(0, 260) + '…' : lines[ln]
        const sep = isHit ? ':' : '-'
        const entry = `${rel}${sep}${ln + 1}${sep} ${lineText}`
        if (bytes + Buffer.byteLength(entry) > MAX_OUTPUT_BYTES) {
          truncated = true
          return false
        }
        matches.push(entry)
        if (isHit) matchCount++
        bytes += Buffer.byteLength(entry) + 1
      }
    }
    return true
  })

  return { matches, matchCount, truncated }
}

/** 结构化文件定位 + 内容搜索扩展 */
export function createSearchExtension({ cwd }) {
  return (pi) => {
    pi.registerTool({
      name: 'find_files',
      label: '查找文件',
      description: '按路径关键字或 glob（如 *.tsx、src/**/Table*）快速列出工作区文件，自动忽略 node_modules/.git/构建产物。比 bash find 更快更安全。',
      parameters: Type.Object({
        pattern: Type.Optional(Type.String({ description: '文件名/路径子串或 glob（支持 *、**、?）；留空列出全部源码文件' })),
        dir: Type.Optional(Type.String({ description: '限制在某个相对子目录内查找，例如 src 或 server' })),
        maxResults: Type.Optional(Type.Integer({ description: '最多返回多少条（默认 150，最大 300）' })),
      }),
      async execute(_id, params) {
        const r = findFiles(cwd, params || {})
        if (!r.files.length) return { content: [{ type: 'text', text: '没有找到匹配的文件。' }], details: { count: 0 } }
        const text = `找到 ${r.files.length} 个文件${r.truncated ? '（已截断，可缩小 dir 或 pattern）' : ''}：\n${r.files.join('\n')}`
        return { content: [{ type: 'text', text }], details: { count: r.files.length, truncated: r.truncated } }
      },
    })

    pi.registerTool({
      name: 'grep_files',
      label: '搜索代码',
      description: '在工作区源码中按关键字或正则快速搜索匹配行（返回 路径:行号: 内容，可通过 context_lines 附带前后最多 5 行上下文），自动跳过二进制、node_modules、.env*。定位定义与调用时优先使用。',
      parameters: Type.Object({
        query: Type.String({ description: '要搜索的关键字或正则表达式' }),
        dir: Type.Optional(Type.String({ description: '只在某个相对子目录内搜索，例如 src 或 server' })),
        filePattern: Type.Optional(Type.String({ description: '只搜匹配该 glob 的文件，例如 *.tsx 或 *.mjs' })),
        isRegex: Type.Optional(Type.Boolean({ description: '是否按正则表达式匹配（默认 false 按字面量搜索）' })),
        caseSensitive: Type.Optional(Type.Boolean({ description: '是否区分大小写（默认 false）' })),
        maxMatches: Type.Optional(Type.Integer({ description: '最多返回匹配行数（默认 80）' })),
        context_lines: Type.Optional(Type.Integer({ description: '每个匹配行前后附带的上下文行数（类似 grep -C，默认 0，最大 5）' })),
      }),
      async execute(_id, params) {
        const r = grepFiles(cwd, params || {})
        if (!r.matches.length) return { content: [{ type: 'text', text: `未找到匹配「${params?.query || ''}」的代码行。` }], details: { count: 0 } }
        const hitCount = r.matchCount ?? r.matches.length
        const text = `共找到 ${hitCount} 处匹配${r.truncated ? '（结果已截断）' : ''}：\n${r.matches.join('\n')}`
        return { content: [{ type: 'text', text }], details: { count: hitCount, truncated: r.truncated } }
      },
    })
  }
}

/** 主动校验工具（verify_app）：让模型在交付总结前自己执行完整构建、类型检查、冒烟与全栈起服探活。 */
export function createVerifyExtension({ cwd, projectKind, env = process.env, runVerify = verify }) {
  return (pi) => {
    pi.registerTool({
      name: 'verify_app',
      label: '工程自检',
      description: '立即运行平台同款完整校验（类型检查、构建、页面冒烟测试；全栈应用还会临时拉起后端验证 /api/health 与首屏渲染）。写完代码或修完问题后、输出最终总结前务必调用一次，确认全部通过再交付。',
      parameters: Type.Object({}),
      async execute(_id, _params, _signal, _onUpdate, ctx) {
        // Agent 中间自检跳过 dist-publish 压缩打包以提速 2x；最终交付时平台 verify 再补齐发布版产物
        const res = await runVerify(cwd, { projectKind, skipPublishBuild: true }, env)
        const lines = []
        let shot = null
        for (const c of res.checks || []) {
          const mark = c.skipped ? '○' : c.ok ? '✓' : '✗'
          const head = `${mark} ${c.name}${c.durationMs !== undefined ? ` (${c.durationMs}ms)` : ''}`
          lines.push(c.detail ? `${head}\n${String(c.detail).slice(0, 3000)}` : head)
          if (!shot && typeof c.screenshot === 'string' && c.screenshot) shot = c.screenshot
        }
        if (Array.isArray(res.notes) && res.notes.length) {
          lines.push(`提示：\n${res.notes.map((n) => `- ${n}`).join('\n')}`)
        }
        const header = res.ok
          ? '工程自检全部通过！可以放心收尾总结。'
          : '工程自检未通过，请根据下面的具体报错修复后再次调用 verify_app 复检：'
        const content = [{ type: 'text', text: `${header}\n\n${lines.join('\n\n')}` }]
        const vision = Array.isArray(ctx?.model?.input) ? ctx.model.input.includes('image') : true
        if (shot && vision && res.ok) content.push({ type: 'image', data: shot, mimeType: 'image/jpeg' })
        const compactChecks = (res.checks || []).map(({ name, ok, skipped, detail }) => ({
          name,
          ok: !!ok,
          ...(skipped ? { skipped: true } : {}),
          ...(detail ? { detail: String(detail).slice(0, 1000) } : {}),
        }))
        return {
          content,
          details: {
            ok: !!res.ok,
            checks: compactChecks,
            ...(shot ? { screenshotBase64: shot, screenshotMime: 'image/jpeg' } : {}),
          },
        }
      },
    })
  }
}

/** 全栈/单体运行态只读诊断工具：读取服务端在任务启动前写入的脱敏快照（运行状态、最近日志、环境变量键名、PG 表结构）。 */
export function readServiceRuntimeSnapshot(agentDir, section = 'all') {
  const file = path.join(agentDir, 'runtime-inspect.json')
  if (!existsSync(file)) {
    return '当前全栈服务尚未首次部署，暂无运行态日志或数据库表结构信息。'
  }
  let data
  try { data = JSON.parse(readFileSync(file, 'utf8')) } catch {
    return '无法解析运行态诊断快照。'
  }
  const sec = String(section || 'all').toLowerCase()
  const parts = []
  if (sec === 'all' || sec === 'config') {
    const cfg = data.service || {}
    parts.push([
      '### 服务运行配置',
      `- 状态：${cfg.status || 'unknown'}`,
      `- 运行时 / 框架：${cfg.runtime || '-'} / ${cfg.framework || '-'}`,
      `- 健康检查路径：${cfg.healthPath || '/api/health'}`,
      cfg.buildCommand ? `- 构建命令：${cfg.buildCommand}` : null,
      cfg.startCommand ? `- 启动命令：${cfg.startCommand}` : null,
      cfg.lastError ? `- 最近部署错误：${cfg.lastError}` : null,
    ].filter(Boolean).join('\n'))
  }
  if (sec === 'all' || sec === 'env') {
    const keys = Array.isArray(data.envKeys) ? data.envKeys : []
    parts.push(`### 已配置环境变量键名（值已脱敏隐藏）\n${keys.length ? keys.map((k) => `- ${k}`).join('\n') : '（暂未配置自定义环境变量）'}`)
  }
  if (sec === 'all' || sec === 'database') {
    const db = data.database || {}
    if (!db.enabled) {
      parts.push('### 独立 PostgreSQL 数据库\n未启用（默认使用 DATA_DIR 持久化目录；用户可在「服务托管」一键开通）')
    } else {
      const tables = Array.isArray(db.tables) ? db.tables : []
      const tLines = tables.length
        ? tables.map((t) => `- ${t.name}（列：${(t.columns || []).join(', ') || '-'}）`).join('\n')
        : '（Schema 已开通，暂无业务表）'
      parts.push(`### 独立 PostgreSQL 数据库（Schema: ${db.schemaName || '-'}）\n${tLines}`)
    }
  }
  if (sec === 'all' || sec === 'logs') {
    const logs = String(data.recentLogs || '').trim()
    parts.push(`### 最近运行日志（已脱敏）\n\`\`\`\n${logs ? logs.slice(-5000) : '（暂无运行日志）'}\n\`\`\``)
  }
  return parts.join('\n\n')
}

export function createServiceInspectExtension({ agentDir }) {
  return (pi) => {
    pi.registerTool({
      name: 'service_runtime_inspect',
      label: '检查服务运行态',
      description: '只读查看当前全栈/单体服务的真实运行状态、最近运行日志（已脱敏）、已配置的环境变量键名（不含密钥值）及独立 PostgreSQL Schema 表结构。排查线上报错、接口异常或数据结构问题时先调用它，不要盲猜。',
      parameters: Type.Object({
        section: Type.Optional(Type.Union([
          Type.Literal('all'),
          Type.Literal('logs'),
          Type.Literal('config'),
          Type.Literal('env'),
          Type.Literal('database'),
        ], { description: '要查看的部分：all（全部，默认）/ logs / config / env / database' })),
      }),
      async execute(_id, params) {
        const text = readServiceRuntimeSnapshot(agentDir, params?.section || 'all')
        return { content: [{ type: 'text', text }], details: {} }
      },
    })
  }
}

const MAX_MULTI_EDITS = 30
const MAX_MULTI_EDIT_BYTES = 2 * 1024 * 1024

function normLineForFuzzy(line) {
  return line.trim().replace(/[ \t]+/g, ' ')
}

function leadingIndent(line) {
  return /^[ \t]*/.exec(line)?.[0] || ''
}

function findExactLineNumbers(text, needle) {
  const lines = []
  let pos = 0
  while (pos <= text.length) {
    const idx = text.indexOf(needle, pos)
    if (idx === -1) break
    const lineNo = text.slice(0, idx).split('\n').length
    lines.push(lineNo)
    pos = idx + needle.length
  }
  return lines
}

function reindentLines(newLines, oldLines, matchedLines) {
  const anchorIdx = oldLines.findIndex((l) => l.trim().length > 0)
  if (anchorIdx < 0 || anchorIdx >= matchedLines.length) return newLines
  const oldIndent = leadingIndent(oldLines[anchorIdx])
  const matchedIndent = leadingIndent(matchedLines[anchorIdx])
  if (oldIndent === matchedIndent) return newLines
  return newLines.map((line) => {
    if (!line.trim()) return line
    if (oldIndent === '') return matchedIndent + line
    if (line.startsWith(oldIndent)) return matchedIndent + line.slice(oldIndent.length)
    return line
  })
}

function applyFuzzyLineEdit(working, oldText, newText, replaceAll) {
  const workLines = working.split('\n')
  const trailingNlBoth = oldText.endsWith('\n') && (newText.endsWith('\n') || newText === '')
  const rawOldLines = oldText.split('\n')
  const rawNewLines = newText.split('\n')
  const oldLines = trailingNlBoth && rawOldLines.length > 1 && rawOldLines[rawOldLines.length - 1] === ''
    ? rawOldLines.slice(0, -1)
    : rawOldLines
  const newLines = trailingNlBoth && rawNewLines.length > 1 && rawNewLines[rawNewLines.length - 1] === ''
    ? rawNewLines.slice(0, -1)
    : rawNewLines

  const oldNorm = oldLines.map(normLineForFuzzy)
  if (!oldNorm.some((l) => l.length > 0)) return { status: 'none' }

  const winLen = oldLines.length
  const hits = []
  for (let start = 0; start <= workLines.length - winLen; start++) {
    let matched = true
    for (let k = 0; k < winLen; k++) {
      if (normLineForFuzzy(workLines[start + k]) !== oldNorm[k]) {
        matched = false
        break
      }
    }
    if (matched) {
      hits.push({ start, end: start + winLen })
      start += winLen - 1 // 非重叠匹配
    }
  }
  if (hits.length === 0) return { status: 'none' }
  if (hits.length > 1 && !replaceAll) {
    return { status: 'ambiguous', lines: hits.map((h) => h.start + 1) }
  }

  // 从后往前替换，避免行号偏移
  const outLines = workLines.slice()
  for (let idx = hits.length - 1; idx >= 0; idx--) {
    const h = hits[idx]
    const matchedSlice = workLines.slice(h.start, h.end)
    const replacementLines = newText === '' && trailingNlBoth ? [] : reindentLines(newLines, oldLines, matchedSlice)
    outLines.splice(h.start, h.end - h.start, ...replacementLines)
  }
  return { status: 'ok', working: outLines.join('\n'), replacements: hits.length }
}

function buildMismatchHint(working, oldText) {
  const workLines = working.split('\n')
  if (!workLines.length) return ''
  const oldNonEmpty = oldText.split('\n').map((l) => l.trim()).filter(Boolean)
  const tokenRe = /[A-Za-z0-9_$\u4e00-\u9fa5]{2,}/g
  const tokens = new Set()
  for (const l of oldNonEmpty) {
    for (const m of l.matchAll(tokenRe)) tokens.add(m[0].toLowerCase())
  }
  const firstTrimmed = oldNonEmpty[0] || ''
  let bestIdx = -1
  let bestScore = 0
  for (let i = 0; i < workLines.length; i++) {
    const t = workLines[i].trim()
    if (!t) continue
    let score = 0
    if (oldNonEmpty.includes(t)) score += 10
    else if (firstTrimmed.length >= 4 && (t.includes(firstTrimmed) || firstTrimmed.includes(t))) score += 6
    const low = t.toLowerCase()
    for (const tok of tokens) {
      if (low.includes(tok)) score += 1
    }
    if (score > bestScore) {
      bestScore = score
      bestIdx = i
    }
  }
  const start = bestIdx >= 0 ? Math.max(0, bestIdx - 3) : 0
  const end = bestIdx >= 0 ? Math.min(workLines.length - 1, bestIdx + 3) : Math.min(workLines.length - 1, 4)
  const preview = []
  for (let ln = start; ln <= end; ln++) {
    const content = workLines[ln].length > 200 ? workLines[ln].slice(0, 200) + '…' : workLines[ln]
    preview.push(`${ln + 1}| ${content}`)
  }
  return preview.join('\n')
}

/**
 * 同一文件内原子执行多处精确替换（支持缩进/空白归一化宽松回退）：全部校验通过后才一次性落盘；任一处失败均不写入磁盘。
 */
export function applyMultiEdit(cwd, { path: filePath, edits } = {}, { projectKind = 'template', agentDir } = {}) {
  const rawPath = String(filePath || '').trim()
  if (!rawPath) throw new Error('缺少文件路径 path')
  const blocked = checkWritePath(cwd, rawPath, { projectKind, agentDir })
  if (blocked) throw new Error(`安全守卫拦截：${blocked}`)
  if (!Array.isArray(edits) || edits.length === 0) throw new Error('edits 必须是非空数组（至少包含 1 处修改）')
  if (edits.length > MAX_MULTI_EDITS) throw new Error(`单次 multi_edit 最多支持 ${MAX_MULTI_EDITS} 处修改，当前传入 ${edits.length} 处`)

  const root = path.resolve(cwd)
  const abs = path.resolve(root, rawPath.replace(/^@/, ''))
  if (!existsSync(abs)) throw new Error(`文件不存在：${rawPath}`)
  const st = statSync(abs)
  if (!st.isFile()) throw new Error(`目标不是普通文件：${rawPath}`)
  if (st.size > MAX_MULTI_EDIT_BYTES) throw new Error(`文件超过 2MB，不支持 multi_edit：${rawPath}`)

  const original = readFileSync(abs, 'utf8')
  const hasCrlf = original.includes('\r\n')
  let working = hasCrlf ? original.replace(/\r\n/g, '\n') : original
  const beforeLines = working ? working.split('\n').length : 0
  let totalReplacements = 0
  let fuzzyReplacements = 0

  for (let i = 0; i < edits.length; i++) {
    const item = edits[i]
    const rawOld = item?.oldText
    const rawNew = item?.newText
    const replaceAll = Boolean(item?.replaceAll)
    if (typeof rawOld !== 'string' || rawOld.length === 0) {
      throw new Error(`第 ${i + 1} 处修改缺少非空 oldText，已中止全部修改（文件未写入）`)
    }
    if (typeof rawNew !== 'string') {
      throw new Error(`第 ${i + 1} 处修改缺少字符串 newText，已中止全部修改（文件未写入）`)
    }
    const oldText = hasCrlf ? rawOld.replace(/\r\n/g, '\n') : rawOld
    const newText = hasCrlf ? rawNew.replace(/\r\n/g, '\n') : rawNew
    if (oldText === newText) {
      throw new Error(`第 ${i + 1} 处修改的 oldText 与 newText 完全相同，已中止全部修改（文件未写入）`)
    }
    const exactLineNums = findExactLineNumbers(working, oldText)
    const occurrences = exactLineNums.length
    if (occurrences > 1 && !replaceAll) {
      throw new Error(`第 ${i + 1} 处修改在文件中匹配到 ${occurrences} 处（第 ${exactLineNums.slice(0, 8).join('、')} 行），无法确定唯一位置，已中止全部修改（文件未写入）。请补充更多上下文或设置 replaceAll: true。`)
    }
    if (occurrences >= 1) {
      working = working.split(oldText).join(newText)
      totalReplacements += occurrences
    } else {
      const fuzzy = applyFuzzyLineEdit(working, oldText, newText, replaceAll)
      if (fuzzy.status === 'ambiguous') {
        throw new Error(`第 ${i + 1} 处修改（缩进/空白宽松匹配）在文件中匹配到 ${fuzzy.lines.length} 处（第 ${fuzzy.lines.slice(0, 8).join('、')} 行），无法确定唯一位置，已中止全部修改（文件未写入）。请补充更多上下文或设置 replaceAll: true。`)
      }
      if (fuzzy.status === 'none') {
        const hint = buildMismatchHint(working, oldText)
        throw new Error(`第 ${i + 1} 处修改未找到匹配片段，已中止全部修改（文件未写入）。请先用 read 核对最新内容。${hint ? `\n附近行参考：\n${hint}` : ''}`)
      }
      working = fuzzy.working
      totalReplacements += fuzzy.replacements
      fuzzyReplacements += fuzzy.replacements
    }
  }

  const afterLines = working ? working.split('\n').length : 0
  const finalText = hasCrlf ? working.replace(/\n/g, '\r\n') : working
  writeFileSync(abs, finalText, 'utf8')
  const rel = path.relative(root, abs).split(path.sep).join('/')
  return {
    path: rel,
    editCount: edits.length,
    replacements: totalReplacements,
    beforeLines,
    afterLines,
    ...(fuzzyReplacements > 0 ? { fuzzyReplacements } : {}),
  }
}

/** 同一文件原子批量修改工具（multi_edit） */
export function createMultiEditExtension({ cwd, projectKind = 'template', agentDir } = {}) {
  return (pi) => {
    pi.registerTool({
      name: 'multi_edit',
      label: '批量修改文件',
      description: '在同一文件内按顺序原子执行多处替换（1～30 处），精确匹配失败时自动尝试缩进/空白归一化唯一匹配，失败时返回带行号的附近参考上下文。所有条目校验通过后才一次性写入磁盘；任一处未匹配或匹配不唯一则整批回滚不改文件。同一文件需改动 2 处及以上时优先使用，比连续调用多次 edit 更快更稳。',
      parameters: Type.Object({
        path: Type.String({ description: '要修改的文件相对路径' }),
        edits: Type.Array(
          Type.Object({
            oldText: Type.String({ description: '待替换的原文片段（支持精确匹配与缩进/空白宽松匹配）' }),
            newText: Type.String({ description: '替换后的新片段' }),
            replaceAll: Type.Optional(Type.Boolean({ description: '是否替换文件中所有相同片段（默认 false，要求唯一匹配）' })),
          }),
          { minItems: 1, maxItems: MAX_MULTI_EDITS, description: '按顺序依次执行的替换列表' },
        ),
      }),
      async execute(_id, params) {
        const res = applyMultiEdit(cwd, params || {}, { projectKind, agentDir })
        const delta = res.afterLines - res.beforeLines
        const deltaStr = delta === 0 ? '行数不变' : delta > 0 ? `+${delta} 行` : `${delta} 行`
        const fuzzyNote = res.fuzzyReplacements ? `，其中 ${res.fuzzyReplacements} 处经缩进宽松匹配` : ''
        const text = `已原子完成 ${res.path} 的 ${res.editCount} 处修改（共替换 ${res.replacements} 处${fuzzyNote}，${deltaStr}，当前 ${res.afterLines} 行）。`
        return { content: [{ type: 'text', text }], details: res }
      },
    })
  }
}

const READ_NOTICE_RE = /\n\n(\[(?:Showing lines \d+-\d+ of \d+|\d+ more lines in file)[^\]]*\])$/

/** 为 read 工具输出的文本按 1-indexed 加上行号前缀（<line>| <content>），不修改图片或尾部续读提示。 */
export function formatLinesWithNumbers(text, startLine = 1) {
  if (typeof text !== 'string' || !text) return text || ''
  if (/^\[Line \d+ is .+ exceeds .+ limit\./.test(text)) return text
  const m = READ_NOTICE_RE.exec(text)
  const body = m ? text.slice(0, m.index) : text
  const notice = m ? m[1] : ''
  if (!body) return text
  const hasTrailingNl = body.endsWith('\n')
  const lines = (hasTrailingNl ? body.slice(0, -1) : body).split('\n')
  const base = Math.max(1, Math.floor(Number(startLine) || 1))
  const numbered = lines.map((line, idx) => `${base + idx}| ${line}`).join('\n') + (hasTrailingNl ? '\n' : '')
  return notice ? `${numbered}\n\n${notice}` : numbered
}

/** 包装 Pi 内置 read 工具：为文本文件每行输出 1-indexed 行号，方便精准 edit / multi_edit 与行号定位。 */
export function createLineNumberedReadTool(cwd) {
  const base = createReadToolDefinition(cwd)
  return {
    ...base,
    description: `${base.description} Text output prefixes each line with "<line>| <content>" (1-indexed); do not include the "<line>| " prefix in edit/multi_edit oldText or newText.`,
    async execute(toolCallId, params, signal, onUpdate, ctx) {
      const res = await base.execute(toolCallId, params, signal, onUpdate, ctx)
      if (!res || !Array.isArray(res.content)) return res
      if (res.content.some((c) => c?.type === 'image')) return res
      const startLine = params?.offset ? Math.max(1, Math.floor(Number(params.offset))) : 1
      const content = res.content.map((block) => (
        block?.type === 'text' && typeof block.text === 'string'
          ? { ...block, text: formatLinesWithNumbers(block.text, startLine) }
          : block
      ))
      const structuredContent = typeof res.structuredContent === 'string'
        ? formatLinesWithNumbers(res.structuredContent, startLine)
        : res.structuredContent
      return { ...res, content, structuredContent }
    },
  }
}
