// 安全守卫：在 Pi 执行工具之前检查调用，违规时返回中文原因（Pi 会把原因交回模型）。
// 这是第二道防线；第一道是 Seatbelt / 容器沙箱。
import path from 'node:path'
import { existsSync, realpathSync } from 'node:fs'

const LOCK_FILES = new Set(['package-lock.json', 'npm-shrinkwrap.json', 'pnpm-lock.yaml', 'yarn.lock', 'bun.lockb', 'bun.lock'])
const PROTECTED_DIRS = ['node_modules', '.git', '.zhiye', '.pi']
// 模板项目允许写入的位置：src/、public/、index.html，以及「开发skill」的 skill/、「技术文档」的 docs/
const TEMPLATE_DIRS = ['src', 'public', 'skill', 'docs']
// 云服务的 schema.sql 和 policies.json 允许写（只有 SQL / 规则，不能借 cloud/ 放服务端代码）
const CLOUD_SCHEMA = (rel) => rel === 'cloud/schema.sql' || rel === 'cloud/policies.json' || (rel.startsWith('cloud/') && rel.endsWith('.sql'))
// 云函数：functions/{name}.ts（单层，由平台的函数运行服务执行），以及类型定义和 tsconfig
const FUNCTIONS = (rel) => /^functions\/[a-z][a-z0-9_-]{0,47}\.ts$/.test(rel) || rel === 'functions/tsconfig.json' || rel === 'functions/zhiye-fn.d.ts'
const TEMPLATE_WRITABLE = (rel) => rel === 'index.html' || rel === 'zhiye.yaml' || rel === 'zhiye.yml' || TEMPLATE_DIRS.some((d) => rel === d || rel.startsWith(d + '/')) || CLOUD_SCHEMA(rel) || FUNCTIONS(rel)

function isInside(root, p) {
  const rel = path.relative(root, p)
  return rel === '' || (!rel.startsWith('..') && !path.isAbsolute(rel))
}

/** 把工具里的路径解析成绝对路径（Pi 允许以 @ 开头、~ 开头）。 */
export function resolveToolPath(cwd, raw) {
  let p = String(raw ?? '').trim()
  if (p.startsWith('@')) p = p.slice(1)
  if (p === '~' || p.startsWith('~/')) return path.join('/__home__', p.slice(1)) // 视为工作区外
  return path.resolve(cwd, p)
}

/** 最近的已存在祖先目录的真实路径 + 余下部分（防止通过符号链接写到工作区外）。 */
function realResolve(abs) {
  let cur = abs
  const rest = []
  while (!existsSync(cur)) {
    const parent = path.dirname(cur)
    if (parent === cur) break
    rest.unshift(path.basename(cur))
    cur = parent
  }
  try { return path.join(realpathSync(cur), ...rest) } catch { return abs }
}

/** 检查写入目标，返回原因或 null。 */
const SCRIPT_WRITABLE = (rel) => {
  const segs = rel.split('/')
  if (['package.json', 'package-lock.json', 'tsconfig.json', 'jsconfig.json'].includes(rel)) return false
  if (segs.length === 1) return ['scripts', 'examples', 'docs', 'tmp', 'lib', 'utils', 'data', 'tests'].includes(rel) || /\.(py|js|mjs|cjs|sh|md|txt|json|csv|yaml|yml|sql|ini)$/i.test(rel)
  return ['scripts', 'examples', 'docs', 'tmp', 'lib', 'utils', 'data', 'tests'].includes(segs[0])
}

export function checkWritePath(cwd, raw, { projectKind = 'template' } = {}) {
  if (!raw || typeof raw !== 'string') return '缺少文件路径'
  const root = realResolve(path.resolve(cwd))
  const abs = resolveToolPath(cwd, raw)
  if (!isInside(path.resolve(cwd), abs)) return `不允许写工作区以外的路径：${raw}`
  const rel = path.relative(path.resolve(cwd), abs).split(path.sep).join('/')
  if (rel === '') return '不允许写工作区根目录本身'
  const segs = rel.split('/')
  for (const d of PROTECTED_DIRS) if (segs.includes(d)) return `不允许修改 ${d}/ 目录下的文件：${rel}`
  const base = segs[segs.length - 1]
  if (/^\.env/i.test(base)) return `不允许修改环境变量文件：${rel}`
  if (LOCK_FILES.has(base)) return `不允许修改锁文件：${rel}`
  const templated = projectKind === 'template' || projectKind === 'vue'
  if (templated && base === 'package.json') return '不允许修改 package.json：模板项目的依赖是固定的，请只使用已安装的依赖'
  if (templated && !TEMPLATE_WRITABLE(rel)) return `模板项目只能修改 src/、public/、index.html、skill/、docs/、cloud/schema.sql、cloud/policies.json、functions/*.ts：${rel}`
  // 脚本项目：根目录的脚本/README，加上 scripts/、examples/、docs/
  if (projectKind === 'script' && !SCRIPT_WRITABLE(rel)) return `脚本项目只能写根目录的脚本和 README，以及 scripts/、examples/、docs/：${rel}`
  // 符号链接逃逸
  const real = realResolve(abs)
  if (!isInside(root, real)) return `不允许通过符号链接写到工作区以外：${rel}`
  const realRel = path.relative(root, real).split(path.sep)
  for (const d of PROTECTED_DIRS) if (realRel.includes(d)) return `不允许修改 ${d}/ 目录下的文件：${rel}`
  return null
}

const SAFE_ENV_TEMPLATE = /^\.env\.(example|sample|template)$/i
function isSecretEnvFile(base) {
  return /^\.env/i.test(base) && !SAFE_ENV_TEMPLATE.test(base)
}

/** 检查读取目标（允许读 node_modules 等，用于查看类型定义；同样校验符号链接防越界）。 */
export function checkReadPath(cwd, raw, { agentDir } = {}) {
  if (!raw || typeof raw !== 'string') return '缺少文件路径'
  const root = realResolve(path.resolve(cwd))
  const abs = resolveToolPath(cwd, raw)
  const real = realResolve(abs)
  // 织页放进 agent 目录的参考技能（{agentDir}/skills/**）只读开放
  if (agentDir) {
    const skillsDir = path.join(path.resolve(agentDir), 'skills')
    const realSkills = realResolve(skillsDir)
    if (isInside(skillsDir, abs) && isInside(realSkills, real) && !abs.split(path.sep).includes('..')) return null
  }
  if (!isInside(path.resolve(cwd), abs)) return `不允许读取工作区以外的路径：${raw}`
  if (!isInside(root, real)) return `不允许通过符号链接读取工作区以外的路径：${raw}`
  const rel = path.relative(path.resolve(cwd), abs).split(path.sep)
  const base = rel[rel.length - 1] || ''
  if (isSecretEnvFile(base)) return `不允许读取环境变量文件：${raw}`
  if (rel[0] === '.pi') return `不允许读取 .pi 目录：${raw}`
  const realRel = path.relative(root, real).split(path.sep)
  const realBase = realRel[realRel.length - 1] || ''
  if (isSecretEnvFile(realBase)) return `不允许通过符号链接读取环境变量文件：${raw}`
  if (realRel.includes('.pi')) return `不允许通过符号链接读取 .pi 目录：${raw}`
  return null
}

// ---------------- bash ----------------

/** 粗略的 shell 分词：按 ; && || | & 换行 $( ` 分段，每段再按空白拆词（处理引号并跳过 heredoc 正文，避免误杀 Python open() / TS 泛型 / Markdown 文本）。 */
export function splitCommands(cmd) {
  const segments = []
  let cur = []
  let word = ''
  let hasWord = false
  let quote = null
  const pendingHeredocs = []
  const pushWord = () => { if (hasWord) cur.push(word); word = ''; hasWord = false }
  const pushSeg = (sep) => { pushWord(); if (cur.length) segments.push({ words: cur, sep }); cur = [] }
  const skipPendingHeredocs = (pos) => {
    // pos 当前指向 '\n'，逐个吞掉本行声明的 heredoc 内容直到对应结束标记行
    let p = pos + 1
    while (pendingHeredocs.length && p < cmd.length) {
      const { delim, stripTabs } = pendingHeredocs.shift()
      while (p < cmd.length) {
        let nl = cmd.indexOf('\n', p)
        if (nl === -1) nl = cmd.length
        let line = cmd.slice(p, nl)
        if (line.endsWith('\r')) line = line.slice(0, -1)
        const cmp = stripTabs ? line.replace(/^\t+/, '') : line
        p = nl < cmd.length ? nl + 1 : cmd.length
        if (cmp === delim) break
      }
    }
    return p - 1
  }
  for (let i = 0; i < cmd.length; i++) {
    const c = cmd[i]
    if (quote) {
      if (c === quote) { quote = null; continue }
      if (c === '\\' && quote === '"' && i + 1 < cmd.length) { word += cmd[++i]; continue }
      if (quote === '"' && c === '$' && cmd[i + 1] === '(') { pushSeg('$(') ; i++; continue }
      if (quote === '"' && c === '`') { pushSeg('`'); continue }
      word += c; continue
    }
    if (c === "'" || c === '"') { quote = c; hasWord = true; continue }
    if (c === '\\' && i + 1 < cmd.length) { word += cmd[++i]; hasWord = true; continue }
    if (c === '#' && !hasWord && (i === 0 || /\s/.test(cmd[i - 1]))) {
      while (i < cmd.length && cmd[i] !== '\n') i++
      pushSeg('\n')
      if (i < cmd.length && cmd[i] === '\n' && pendingHeredocs.length) i = skipPendingHeredocs(i)
      continue
    }
    if (c === '\n') {
      pushSeg('\n')
      if (pendingHeredocs.length) i = skipPendingHeredocs(i)
      continue
    }
    if (c === ';') { pushSeg(c); continue }
    if (c === '&') {
      if (cmd[i + 1] === '&') { pushSeg('&&'); i++; continue }
      if (cmd[i - 1] === '>' || cmd[i + 1] === '>') { word += c; hasWord = true; continue } // 2>&1, &>
      pushSeg('&'); continue
    }
    if (c === '|') { if (cmd[i + 1] === '|') i++; pushSeg('|'); continue }
    if (c === '$' && cmd[i + 1] === '(') { pushSeg('$('); i++; continue }
    if (c === '`' || c === '(' || c === ')' || c === '{' && !hasWord || c === '}' && !hasWord) { pushSeg(c); continue }
    if (c === '<' && cmd[i + 1] === '<' && cmd[i + 2] !== '<') {
      // Heredoc：<<EOF / <<'EOF' / <<"EOF" / <<-EOF
      pushWord()
      let op = '<<'
      i += 2
      let stripTabs = false
      if (cmd[i] === '-') { op = '<<-'; stripTabs = true; i++ }
      while (i < cmd.length && (cmd[i] === ' ' || cmd[i] === '\t')) i++
      let delim = ''
      let dq = null
      while (i < cmd.length) {
        const ch = cmd[i]
        if (dq) {
          if (ch === dq) { dq = null; i++; continue }
          if (ch === '\\' && dq === '"' && i + 1 < cmd.length) { delim += cmd[i + 1]; i += 2; continue }
          delim += ch; i++; continue
        }
        if (ch === "'" || ch === '"') { dq = ch; i++; continue }
        if (ch === '\\' && i + 1 < cmd.length) { delim += cmd[i + 1]; i += 2; continue }
        if (/[\s;|&<>()\n]/.test(ch)) break
        delim += ch; i++
      }
      cur.push(op)
      if (delim) {
        cur.push(delim)
        pendingHeredocs.push({ delim, stripTabs })
      }
      i-- // 外层 for 会再 ++
      continue
    }
    if (c === '>' || c === '<') {
      let op = c
      if (hasWord && /^(\d+|&)$/.test(word)) { op = word + c; word = ''; hasWord = false } else pushWord()
      while (cmd[i + 1] === '>' || cmd[i + 1] === '&' || cmd[i + 1] === '|') op += cmd[++i]
      if (op.endsWith('&')) while (/[\d-]/.test(cmd[i + 1] ?? '')) op += cmd[++i]
      cur.push(op); continue
    }
    if (/\s/.test(c)) { pushWord(); continue }
    word += c; hasWord = true
  }
  pushSeg('')
  return segments
}

const NET_CMDS = new Set(['curl', 'wget', 'nc', 'ncat', 'netcat', 'ssh', 'scp', 'sftp', 'rsync', 'ftp', 'telnet', 'aria2c', 'httpie', 'http', 'https'])
const PKG_MANAGERS = new Set(['pnpm', 'yarn', 'bun', 'bunx', 'pip', 'pip3', 'pipx', 'brew', 'apt', 'apt-get', 'yum', 'dnf', 'apk', 'gem', 'corepack', 'volta', 'nvm'])
const GO_ALLOWED = new Set(['build', 'test', 'vet', 'fmt', 'version', 'env', 'list', 'doc', 'run'])
const CARGO_ALLOWED = new Set(['check', 'build', 'test', 'clippy', 'fmt', 'version', '-V', '--version'])
const DENO_ALLOWED = new Set(['check', 'test', 'fmt', 'lint', 'eval', 'version', '-V', '--version'])
const PRIV_CMDS = new Set(['sudo', 'su', 'doas', 'chown', 'chroot', 'launchctl', 'systemctl', 'osascript', 'open'])
const SERVER_CMDS = new Set(['serve', 'http-server', 'live-server', 'nodemon', 'pm2', 'forever', 'nohup', 'screen', 'tmux', 'webpack-dev-server', 'next', 'nuxt'])
const GIT_READONLY = new Set(['status', 'diff', 'log', 'show', 'ls-files', 'grep', 'blame', 'rev-parse', 'rev-list', 'check-ignore', 'branch', 'describe', 'shortlog', 'cat-file', 'ls-tree'])
const FORBIDDEN_HOST_PATHS = /(?:^|[\s'"`=(:,])(\/opt\/zhiye(?:\/|\b)|\/var\/lib\/zhiye(?:\/|\b)|\/etc\/(?:passwd|shadow|hosts)\b|\/proc\/1\/environ\b)/
const NPM_ALLOWED = new Set(['run', 'run-script', 'test', 't', 'ls', 'list', 'view', 'version', '-v', '--version', 'help', 'config', 'pkg', 'explain', 'why', 'outdated', 'prefix', 'root', 'bin'])
const DEV_SCRIPTS = new Set(['dev', 'start', 'serve', 'preview', 'watch'])
const WRAPPERS = new Set(['env', 'time', 'command', 'exec', 'xargs', 'nice', 'timeout', 'stdbuf', 'builtin'])

function stripEnvAssignments(words) {
  let i = 0
  while (i < words.length && /^[A-Za-z_][A-Za-z0-9_]*=/.test(words[i])) i++
  return words.slice(i)
}

function unwrap(words) {
  let w = stripEnvAssignments(words)
  for (let guard = 0; guard < 5 && w.length; guard++) {
    const name = path.basename(w[0])
    if (!WRAPPERS.has(name)) break
    w = w.slice(1)
    // 跳过 wrapper 的选项和参数（timeout 30 / env -i / xargs -n1）
    while (w.length && (w[0].startsWith('-') || (name === 'timeout' && /^\d/.test(w[0])))) w = w.slice(1)
    w = stripEnvAssignments(w)
  }
  return w
}

const SEARCH_CMDS = new Set(['grep', 'egrep', 'fgrep', 'rg', 'ag', 'ack'])
const WALK_AND_READ_CMDS = new Set(['find', 'fd', 'fdfind', 'locate', 'tree', 'du', 'ls', 'stat', 'file', 'wc', 'cat', 'head', 'tail', 'less', 'more', 'strings', 'realpath', 'readlink'])
const GREP_VALUE_FLAGS = new Set(['-e', '-f', '-m', '-A', '-B', '-C', '-d', '-D', '--regexp', '--file', '--max-count', '--after-context', '--before-context', '--context', '--include', '--exclude', '--exclude-dir', '--include-dir', '--glob', '-g', '-t', '--type', '-T', '--type-not', '--color', '--colour', '--label', '--binary-files', '--devices', '--directories', '--max-depth', '--max-filesize', '-j', '--threads'])
const READ_VALUE_FLAGS = new Set(['-n', '-c', '-q', '-s', '-d', '-L', '-I', '-P', '-t', '-f', '-o', '--lines', '--bytes', '--max-depth', '--maxdepth', '--mindepth', '--exclude', '--ignore', '--format', '--block-size'])

function isAllowedReadTarget(cwd, raw, opts = {}) {
  if (!raw || raw === '-' || raw === '/dev/null') return true
  const root = realResolve(path.resolve(cwd))
  const abs = resolveToolPath(cwd, raw)
  const real = realResolve(abs)
  if (opts.agentDir) {
    const skillsDir = path.join(path.resolve(opts.agentDir), 'skills')
    if (isInside(skillsDir, abs) && isInside(realResolve(skillsDir), real) && !abs.split(path.sep).includes('..')) {
      return true
    }
  }
  if (!isInside(path.resolve(cwd), abs) || !isInside(root, real)) return false
  const rel = path.relative(path.resolve(cwd), abs).split(path.sep)
  const base = rel[rel.length - 1] || ''
  if (isSecretEnvFile(base) || rel.includes('.pi')) return false
  const realRel = path.relative(root, real).split(path.sep)
  const realBase = realRel[realRel.length - 1] || ''
  if (isSecretEnvFile(realBase) || realRel.includes('.pi')) return false
  return true
}

function checkSearchAndWalkPaths(cwd, name, args, opts = {}) {
  if (name === 'locate') return '不允许执行全盘检索命令 locate（请改用 find_files / grep_files）'
  if (SEARCH_CMDS.has(name)) {
    let hasExplicitPattern = false
    let seenDoubleDash = false
    const positionals = []
    for (let i = 0; i < args.length; i++) {
      const a = args[i]
      if (a === '--' && !seenDoubleDash) { seenDoubleDash = true; continue }
      if (!seenDoubleDash && a.startsWith('-') && a.length > 1) {
        if (a === '-e' || a === '-f' || a === '--regexp' || a === '--file') hasExplicitPattern = true
        if (a.startsWith('--regexp=') || a.startsWith('--file=')) {
          hasExplicitPattern = true
          if (a.startsWith('--file=')) {
            const fp = a.slice('--file='.length)
            if (!isAllowedReadTarget(cwd, fp, opts)) return `不允许读取或搜索工作区以外的路径：${fp}（请改用 find_files / grep_files，或仅在当前工作区 . 内搜索）`
          }
          continue
        }
        if (GREP_VALUE_FLAGS.has(a)) {
          const val = args[++i]
          if ((a === '-f' || a === '--file') && val && !isAllowedReadTarget(cwd, val, opts)) {
            return `不允许读取或搜索工作区以外的路径：${val}（请改用 find_files / grep_files，或仅在当前工作区 . 内搜索）`
          }
          continue
        }
        // 合并短选项如 -rln / -Eef（如果末尾是 e 或 f 且紧跟值）
        if (/^-[A-Za-z]+[ef]$/.test(a)) {
          hasExplicitPattern = true
          const val = args[++i]
          if (a.endsWith('f') && val && !isAllowedReadTarget(cwd, val, opts)) {
            return `不允许读取或搜索工作区以外的路径：${val}（请改用 find_files / grep_files，或仅在当前工作区 . 内搜索）`
          }
        }
        continue
      }
      positionals.push(a)
    }
    const paths = hasExplicitPattern ? positionals : positionals.slice(1)
    for (const target of paths) {
      if (!isAllowedReadTarget(cwd, target, opts)) {
        return `不允许在工作区以外执行全盘或越界搜索：${target}（请改用 find_files / grep_files，或仅在当前工作区 . 内搜索）`
      }
    }
    return null
  }
  if (name === 'find') {
    for (let i = 0; i < args.length; i++) {
      const a = args[i]
      if (a === '-H' || a === '-L' || a === '-P' || a === '-E') continue
      if (a.startsWith('-') || a === '!' || a === '(' || a === ',') break
      if (!isAllowedReadTarget(cwd, a, opts)) {
        return `不允许在工作区以外执行全盘或越界遍历：${a}（请改用 find_files，或仅在当前工作区 . 内查找）`
      }
    }
    return null
  }
  if (name === 'fd' || name === 'fdfind') {
    let seenDoubleDash = false
    const positionals = []
    for (let i = 0; i < args.length; i++) {
      const a = args[i]
      if (a === '--' && !seenDoubleDash) { seenDoubleDash = true; continue }
      if (!seenDoubleDash && a.startsWith('-') && a.length > 1) {
        if (a === '--search-path' || a === '-d' || a === '--max-depth' || a === '-e' || a === '--extension' || a === '-E' || a === '--exclude' || a === '-t' || a === '--type') {
          const val = args[++i]
          if (a === '--search-path' && val && !isAllowedReadTarget(cwd, val, opts)) {
            return `不允许在工作区以外执行全盘或越界遍历：${val}（请改用 find_files，或仅在当前工作区 . 内查找）`
          }
        } else if (a.startsWith('--search-path=')) {
          const val = a.slice('--search-path='.length)
          if (!isAllowedReadTarget(cwd, val, opts)) {
            return `不允许在工作区以外执行全盘或越界遍历：${val}（请改用 find_files，或仅在当前工作区 . 内查找）`
          }
        }
        continue
      }
      positionals.push(a)
    }
    for (const target of positionals.slice(1)) {
      if (!isAllowedReadTarget(cwd, target, opts)) {
        return `不允许在工作区以外执行全盘或越界遍历：${target}（请改用 find_files，或仅在当前工作区 . 内查找）`
      }
    }
    return null
  }
  if (WALK_AND_READ_CMDS.has(name)) {
    let seenDoubleDash = false
    for (let i = 0; i < args.length; i++) {
      const a = args[i]
      if (a === '--' && !seenDoubleDash) { seenDoubleDash = true; continue }
      if (!seenDoubleDash && a.startsWith('-') && a.length > 1) {
        if (READ_VALUE_FLAGS.has(a)) i++
        continue
      }
      if (!isAllowedReadTarget(cwd, a, opts)) {
        return `不允许读取或遍历工作区以外的路径：${a}（请仅访问当前工作区内的文件）`
      }
    }
  }
  return null
}

function checkRm(cwd, args) {
  const targets = args.filter((a) => !a.startsWith('-'))
  for (const t of targets) {
    if (t === '/' || t === '/*' || t === '~' || t.startsWith('~/')) return `不允许删除工作区以外的路径：${t}`
    const abs = resolveToolPath(cwd, t)
    if (!isInside(path.resolve(cwd), abs)) return `不允许删除工作区以外的路径：${t}`
    const rel = path.relative(path.resolve(cwd), abs).split(path.sep)
    if (rel.length === 1 && rel[0] === '') return '不允许删除整个工作区'
    if (PROTECTED_DIRS.includes(rel[0])) return `不允许删除 ${rel[0]}/`
    if (/[$`]/.test(t)) return `不允许删除由变量拼出的路径：${t}`
  }
  return null
}

function checkRedirects(cwd, words, opts) {
  for (let i = 0; i < words.length; i++) {
    const w = words[i]
    if (/^\d*>{1,2}\|?$|^&>{1,2}$/.test(w)) {
      const target = words[i + 1]
      if (!target || /^&\d$/.test(target) || target === '/dev/null' || target === '/dev/stdout' || target === '/dev/stderr') continue
      const r = checkWritePath(cwd, target, opts)
      if (r) return r
    }
  }
  return null
}

function dropRedirects(words) {
  const out = []
  for (let i = 0; i < words.length; i++) {
    if (/^(\d*|&)[<>]/.test(words[i])) { if (!/[<>]&\d*$/.test(words[i]) && !/^\d*>&\d+$/.test(words[i])) i++; continue }
    out.push(words[i])
  }
  return out
}

const SOURCE_REWRITE_EXT_RE = /\.(?:tsx|ts|jsx|js|mjs|cjs|vue|css|scss|html)$/i
const PY_WRITE_RE = /\bopen\s*\([^)]*,\s*(?:mode\s*=\s*)?['"][^'"]*[wax+][^'"]*['"]|\.(?:write_text|write_bytes|unlink|rmdir|rename|replace)\s*\(|\b(?:os\.(?:remove|unlink|rename|replace|chmod)|shutil\.(?:copy|copy2|copyfile|copytree|move|rmtree))\s*\(/i
const NODE_WRITE_RE = /\b(?:writeFileSync|writeFile|appendFileSync|appendFile|copyFileSync|copyFile|cpSync|cp|renameSync|rename|rmSync|rm|unlinkSync|unlink|truncateSync|truncate|createWriteStream)\s*\(/
const INLINE_PROTECTED_PATH_RE = /(?:^|['"`/\\(\s])(?:\.git|\.zhiye|\.pi|node_modules)[/\\]|['"`](?:package-lock\.json|npm-shrinkwrap\.json|pnpm-lock\.yaml|yarn\.lock|bun\.lockb?|\.env(?:\.[A-Za-z0-9_-]+)?)['"`]/i

function extractHeredocBodies(command) {
  const bodies = []
  const lines = String(command || '').split(/\r?\n/)
  for (let i = 0; i < lines.length; i++) {
    const m = /<<(-?)\s*(['"]?)([A-Za-z0-9_]+)\2/.exec(lines[i])
    if (!m) continue
    const stripTabs = m[1] === '-'
    const delim = m[3]
    const chunk = []
    for (i = i + 1; i < lines.length; i++) {
      const cmp = stripTabs ? lines[i].replace(/^\t+/, '') : lines[i]
      if (cmp === delim) break
      chunk.push(lines[i])
    }
    if (chunk.length) bodies.push(chunk.join('\n'))
  }
  return bodies.join('\n')
}

function checkInlineScriptWrites(cwd, name, args, rawCommand, opts = {}) {
  const isPython = /^python(3(\.\d+)?)?$/.test(name)
  const isNode = name === 'node'
  if (!isPython && !isNode) return null

  const chunks = []
  if (isPython) {
    for (let i = 0; i < args.length; i++) {
      if (args[i] === '-c' && args[i + 1]) chunks.push(args[i + 1])
      else if (args[i].startsWith('-c') && args[i].length > 2) chunks.push(args[i].slice(2))
    }
    if (args.includes('-') || /<<-?\s*['"]?[A-Za-z0-9_]+['"]?/.test(rawCommand)) {
      const hd = extractHeredocBodies(rawCommand)
      if (hd) chunks.push(hd)
    }
  } else {
    for (let i = 0; i < args.length; i++) {
      if ((args[i] === '-e' || args[i] === '--eval' || args[i] === '-p' || args[i] === '--print') && args[i + 1]) {
        chunks.push(args[i + 1])
      } else if (args[i].startsWith('--eval=')) {
        chunks.push(args[i].slice('--eval='.length))
      }
    }
    if (/<<-?\s*['"]?[A-Za-z0-9_]+['"]?/.test(rawCommand)) {
      const hd = extractHeredocBodies(rawCommand)
      if (hd) chunks.push(hd)
    }
  }

  const script = chunks.join('\n').trim()
  if (!script) return null
  const hasWrite = isPython ? PY_WRITE_RE.test(script) : NODE_WRITE_RE.test(script)
  if (!hasWrite) return null

  // 1. 拦截通过 python3 -c / node -e 写入受保护目录、锁文件、.env 或工作区外路径
  if (INLINE_PROTECTED_PATH_RE.test(script)) {
    return `不允许在 ${name} 内联脚本中修改受保护目录或锁/环境变量文件（.git / node_modules / .zhiye / .pi / lockfile / .env）`
  }

  const literals = [...script.matchAll(/(['"`])([^'"`\r\n]{1,260})\1/g)].map((m) => m[2].trim())
  let sourceRewriteTarget = null
  for (const lit of literals) {
    if (!lit || /[\s;{}()=<>]/.test(lit)) continue
    const looksLikePath = lit.includes('/') || lit.includes('\\') || lit.startsWith('.') || lit.startsWith('~') || /\.[A-Za-z0-9]{1,8}$/.test(lit)
    if (!looksLikePath) continue
    const norm = lit.replace(/\\/g, '/')
    const segs = norm.split('/')
    const base = segs[segs.length - 1] || ''
    const isSensitiveTarget = segs.some((s) => PROTECTED_DIRS.includes(s))
      || LOCK_FILES.has(base)
      || /^\.env/i.test(base)
      || norm.startsWith('..')
      || norm.startsWith('/')
      || norm.startsWith('~')
      || ((opts.projectKind === 'template' || opts.projectKind === 'vue') && ['package.json', 'vite.config.ts', 'tsconfig.json'].includes(norm))
    if (isSensitiveTarget) {
      const reason = checkWritePath(cwd, lit, opts)
      if (reason) return `不允许在 ${name} 内联脚本中修改受保护或越界文件：${lit}（${reason}）`
    }
    if (
      opts.projectKind !== 'script'
      && SOURCE_REWRITE_EXT_RE.test(norm)
      && !/^(?:tmp|temp|tests?|__tests__|examples)\//.test(norm)
      && (norm.startsWith('src/') || norm === 'index.html' || script.length >= 260)
    ) {
      sourceRewriteTarget = sourceRewriteTarget || norm
    }
  }

  // 2. 阻止用内联 python3/node 脚本改写业务源码文件，引导使用 edit / multi_edit / write
  if (sourceRewriteTarget) {
    return `请使用 edit / multi_edit / write 工具修改源码文件（${sourceRewriteTarget}），不要用 ${name} 内联脚本重写源文件（multi_edit 支持缩进宽松匹配与原子多处替换）`
  }
  return null
}

/** 检查一条 bash 命令，返回原因或 null。 */
export function checkBash(cwd, command, opts = {}) {
  if (typeof command !== 'string' || !command.trim()) return '命令为空'
  const hostPathHit = FORBIDDEN_HOST_PATHS.exec(command)
  if (hostPathHit && !isAllowedReadTarget(cwd, hostPathHit[1], opts)) {
    return `不允许访问沙箱或宿主机内部路径：${hostPathHit[1]}（请仅访问当前工作区内的文件与已预装依赖）`
  }
  const segments = splitCommands(command)
  for (let si = 0; si < segments.length; si++) {
    const seg = segments[si]
    if (seg.sep === '&') {
      return '不允许在后台运行命令（不要启动长期运行的服务）'
    }
    const r = checkRedirects(cwd, seg.words, opts)
    if (r) return r
    const words = unwrap(dropRedirects(seg.words))
    if (!words.length) continue
    const name = path.basename(words[0])
    const args = words.slice(1)
    const sub = args.find((a) => !a.startsWith('-'))
    if (PRIV_CMDS.has(name)) return `不允许执行 ${name}`
    if (NET_CMDS.has(name)) return `不允许联网：${name}（沙箱内没有外网，也不需要下载任何东西）`
    if (PKG_MANAGERS.has(name)) return `不允许安装依赖或使用 ${name}：请只使用已安装的依赖`
    if (name === 'go') {
      if (!sub || !GO_ALLOWED.has(sub)) return `不允许执行 go ${sub ?? ''}：沙箱内仅开放离线编译/测试命令（build/test/vet/fmt/run）`.trim()
    }
    if (name === 'cargo') {
      if (!sub || !CARGO_ALLOWED.has(sub)) return `不允许执行 cargo ${sub ?? ''}：沙箱内仅开放离线编译/测试命令（check/build/test/clippy/fmt）`.trim()
    }
    if (name === 'deno') {
      if (!sub || !DENO_ALLOWED.has(sub)) return `不允许执行 deno ${sub ?? ''}：沙箱内仅开放离线检查/测试命令（check/test/fmt/lint）`.trim()
    }
    if (SERVER_CMDS.has(name)) return `不允许启动长期运行的服务：${name}`
    if (name === 'git') {
      const nonFlags = args.filter((a) => !a.startsWith('-'))
      const gsub = nonFlags[0]
      const stashReadonly = gsub === 'stash' && (nonFlags[1] === 'list' || nonFlags[1] === 'show')
      if (!gsub || (!GIT_READONLY.has(gsub) && !stashReadonly)) return `不允许执行 git ${gsub ?? ''}：版本由 Pallas 管理，只能用只读的 git 命令（status/diff/log/show）`.replace(/\s+：/, '：')
      if (gsub === 'branch' && args.some((a) => a !== 'branch' && !a.startsWith('--list') && a !== '-a' && a !== '-v' && a !== '--show-current')) return '不允许修改 git 分支'
    }
    if (name === 'npm') {
      if (!sub || !NPM_ALLOWED.has(sub)) return `不允许执行 npm ${sub ?? ''}：不要安装或修改依赖`.trim()
      if (sub === 'run' || sub === 'run-script') {
        const script = args.filter((a) => !a.startsWith('-'))[1]
        if (script && DEV_SCRIPTS.has(script)) return `不允许启动长期运行的服务：npm run ${script}`
      }
      if (sub === 'config' && args.includes('set')) return '不允许修改 npm 配置'
    }
    if (name === 'npx') {
      const bin = args.find((a) => !a.startsWith('-'))
      const npxFlags = bin ? args.slice(0, args.indexOf(bin)) : args
      if (npxFlags.some((a) => a === '-y' || a === '--yes' || a === '-p' || a.startsWith('--package') || a === '-c' || a === '--call')) return '不允许用 npx 下载软件包'
      if (!bin) return 'npx 缺少命令'
      if (!/^[A-Za-z0-9_.@/-]+$/.test(bin) || bin.includes('@') && !bin.startsWith('@')) return `不允许用 npx 下载软件包：${bin}`
      const binBase = path.basename(bin)
      const localCandidates = [
        path.join(cwd, 'node_modules', '.bin', binBase),
        path.join(cwd, 'frontend', 'node_modules', '.bin', binBase),
        path.join(cwd, 'web', 'node_modules', '.bin', binBase),
        path.join(cwd, 'client', 'node_modules', '.bin', binBase),
      ]
      if (!localCandidates.some((p) => existsSync(p))) return `不允许用 npx 下载软件包：${bin} 没有安装在项目里`
      const rest = args.slice(args.indexOf(bin) + 1)
      const r2 = checkViteLike(path.basename(bin), rest)
      if (r2) return r2
    }
    const r3 = checkViteLike(name, args)
    if (r3) return r3
    if (name === 'node' && args.some((a) => /(^|\/)(vite|server|serve)(\.m?js)?$/.test(a)) && !args.includes('build')) return '不允许启动长期运行的服务'
    if ((name === 'python' || name === 'python3') && args.includes('http.server')) return '不允许启动长期运行的服务：http.server'
    if (/^python(3(\.\d+)?)?$/.test(name) && args[0] === '-m' && ['pip', 'venv', 'ensurepip', 'virtualenv'].includes(args[1])) return `不允许安装依赖：python -m ${args[1]}`
    const rInline = checkInlineScriptWrites(cwd, name, args, command, opts)
    if (rInline) return rInline
    if (name === 'rm' || name === 'rmdir' || name === 'unlink' || name === 'shred') {
      const rr = checkRm(cwd, args)
      if (rr) return rr
    }
    if (name === 'mv' || name === 'cp' || name === 'ln' || name === 'tee' || name === 'touch' || name === 'mkdir' || name === 'install' || name === 'chmod' || name === 'truncate') {
      const targets = args.filter((a) => !a.startsWith('-'))
      const writes = name === 'mv' || name === 'cp' || name === 'ln' || name === 'install' ? targets.slice(-1).concat(name === 'mv' ? targets.slice(0, -1) : []) : name === 'chmod' ? targets.slice(1) : targets
      for (const t of writes) {
        const r = checkWritePath(cwd, t, opts)
        if (r) return r
      }
      if (name === 'ln') {
        for (const t of targets.slice(0, -1)) if (!isInside(path.resolve(cwd), resolveToolPath(cwd, t))) return `不允许创建指向工作区以外的链接：${t}`
      }
    }
    if (name === 'sed' && args.some((a) => /^-[a-zA-Z]*i/.test(a) || a === '--in-place')) {
      const hasScriptOpt = args.some((a) => a === '-e' || a === '-f' || a.startsWith('--expression') || a.startsWith('--file'))
      const nonOpt = args.filter((a, i) => a !== '' && !a.startsWith('-') && !['-e', '-f'].includes(args[i - 1]))
      const files = hasScriptOpt ? nonOpt : nonOpt.slice(1)
      for (const t of files) { const r = checkWritePath(cwd, t, opts); if (r) return r }
    }
    if (name === 'cd') {
      const t = args[0]
      if (t && t !== '.' && !isAllowedReadTarget(cwd, t, opts)) return `不允许进入工作区以外的目录：${t}`
      if (!t) return '不允许进入工作区以外的目录：~'
    }
    const rSearch = checkSearchAndWalkPaths(cwd, name, args, opts)
    if (rSearch) return rSearch
  }
  return null
}

function checkViteLike(name, args) {
  if (name === 'vite') {
    const sub = args.find((a) => !a.startsWith('-'))
    if (sub !== 'build' && sub !== 'optimize') return '不允许启动开发服务器（vite / vite preview）；Pallas 会自动构建和预览'
    if (args.includes('--watch') || args.includes('-w')) return '不允许以监听模式运行构建'
  }
  if (name === 'tsc' && (args.includes('--watch') || args.includes('-w'))) return '不允许以监听模式运行 tsc'
  return null
}

/** Pi tool_call 事件的统一检查。返回原因或 null。 */
export function checkToolCall(toolName, input, { cwd, projectKind = 'template', agentDir }) {
  const opts = { projectKind, agentDir }
  input = input || {}
  switch (toolName) {
    case 'read':
      return checkReadPath(cwd, input.path, { agentDir })
    case 'write':
    case 'edit':
    case 'multi_edit':
      return checkWritePath(cwd, input.path, opts)
    case 'bash':
      return checkBash(cwd, input.command, opts)
    case 'todo_write':
    case 'request_confirm':
    case 'screenshot':
    case 'find_files':
    case 'grep_files':
    case 'verify_app':
    case 'service_runtime_inspect':
    case 'browser_test':
    case 'test_endpoint':
    case 'typecheck_diagnostics':
    case 'code_symbols':
    case 'inspect_source':
    case 'inspect_bitable':
    case 'install_package':
    case 'mcp_list':
    case 'mcp_call':
      return null
    default:
      return `不允许使用工具 ${toolName}`
  }
}

/** Pi 扩展工厂：注册 tool_call 守卫，并把每次调用写入审计日志（stderr）。 */
export function createGuardExtension({ cwd, projectKind, agentDir, log = () => {} }) {
  return (pi) => {
    pi.on('tool_call', async (event) => {
      const reason = checkToolCall(event.toolName, event.input, { cwd, projectKind, agentDir })
      log(`[audit] tool=${event.toolName} ${reason ? 'BLOCK ' + reason : 'allow'} input=${JSON.stringify(event.input).slice(0, 300)}`)
      if (reason) return { block: true, reason: `安全守卫拦截：${reason}` }
      return undefined
    })
  }
}
