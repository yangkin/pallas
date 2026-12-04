import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'

import { DEFAULT_MAX_CONTEXT_WINDOW, resolveEffectiveContextWindow, selectToolsForSession } from '../src/agent.mjs'
import { checkBash, splitCommands } from '../src/guard.mjs'
import { createPackageInstallExtension, installPackage } from '../src/package-installer.mjs'
import { classifyError } from '../src/util.mjs'

test('resolveEffectiveContextWindow clamps oversized 1M context to 220k while preserving small models and explicit overrides', () => {
  assert.equal(DEFAULT_MAX_CONTEXT_WINDOW, 220_000)
  assert.equal(resolveEffectiveContextWindow(1_048_576, 0), 220_000)
  assert.equal(resolveEffectiveContextWindow(262_144, 0), 220_000)
  assert.equal(resolveEffectiveContextWindow(128_000, 0), 128_000)
  assert.equal(resolveEffectiveContextWindow(1_048_576, 300_000), 300_000)
  assert.equal(resolveEffectiveContextWindow(1_048_576, '180000'), 180_000)
})

test('selectToolsForSession hides install_package in offline sandboxes (ZHIYE_ALLOW_NET=0)', () => {
  const offline = selectToolsForSession({ projectKind: 'template', env: { ZHIYE_ALLOW_NET: '0' } })
  assert.equal(offline.flags.withPkg, false)
  assert.ok(!offline.tools.includes('install_package'))

  const online = selectToolsForSession({ projectKind: 'template', env: { ZHIYE_ALLOW_NET: '1' } })
  assert.equal(online.flags.withPkg, true)
  assert.ok(online.tools.includes('install_package'))
})

test('installPackage fast-fails offline without hanging and lists pre-installed deps + circuit breaker', async () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-pkg-offline-'))
  try {
    writeFileSync(path.join(dir, 'package.json'), JSON.stringify({
      name: 'demo',
      dependencies: { react: '^19.0.0', echarts: '6.1.0', recharts: '3.10.1' },
    }))
    const t0 = Date.now()
    const res = await installPackage(dir, { packageName: 'zod' }, { ZHIYE_ALLOW_NET: '0' })
    const elapsed = Date.now() - t0
    assert.equal(res.ok, false)
    assert.equal(res.offline, true)
    assert.ok(elapsed < 1000, `expected instant offline fail, got ${elapsed}ms`)
    assert.match(res.text, /离线隔离模式/)
    assert.match(res.text, /echarts/)

    // Circuit breaker inside extension skips subsequent calls immediately
    let registeredTool = null
    const ext = createPackageInstallExtension({ cwd: dir, projectKind: 'template', env: { ZHIYE_ALLOW_NET: '0' } })
    ext({ registerTool: (t) => { registeredTool = t } })
    assert.ok(registeredTool)
    const first = await registeredTool.execute('1', { packageName: 'zod' })
    assert.equal(first.details.offline, true)
    const second = await registeredTool.execute('2', { packageName: 'dayjs' })
    assert.equal(second.details.offline, true)
    assert.match(second.content[0].text, /已熔断/)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('guard.mjs skips heredoc bodies so Python open(), Markdown/TS >, npm i prose, and JS & are never false-blocked', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-guard-heredoc-'))
  try {
    mkdirSync(path.join(dir, 'docs'), { recursive: true })
    mkdirSync(path.join(dir, 'src'), { recursive: true })

    // 1. Python heredoc calling open()
    const pyCmd = `cd ${dir} && python3 - <<'EOF'\nimport re\np='src/data.ts'\ns=open(p).read()\nprint(len(s))\nEOF`
    assert.equal(checkBash(dir, pyCmd, { projectKind: 'template' }), null)

    // 2. Markdown append heredoc mentioning "npm i" and ">" / "Math.min" / "Record<string, any>" / "&"
    const mdCmd = `cd ${dir} && cat >> docs/PROJECT_NOTES.md <<'MD'\n## 变更说明\n- 不需要手动 npm i，直接用预装 echarts\n- 约束：Math.min(a, b) > 0 && Record<string, any> & foo\nMD`
    assert.equal(checkBash(dir, mdCmd, { projectKind: 'template' }), null)

    // 3. Redirect target on same line AFTER <<EOF is STILL validated!
    const okRedir = `cat <<EOF > src/types.ts\nexport type Map = Record<string, number>;\nEOF`
    assert.equal(checkBash(dir, okRedir, { projectKind: 'template' }), null)

    const badRedir = `cat <<EOF > package.json\n{}\nEOF`
    assert.ok(checkBash(dir, badRedir, { projectKind: 'template' }))

    const tmpRedir = `cat <<EOF > /tmp/escape.js\nconsole.log(1)\nEOF`
    assert.ok(checkBash(dir, tmpRedir, { projectKind: 'template' }))

    // Verify segments didn't leak heredoc lines
    const segs = splitCommands(pyCmd)
    assert.ok(!segs.some((s) => s.words.some((w) => w.includes('open(p)'))))
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('guard.mjs allows cd into agentDir/skills & read-only git, while blocking /opt/zhiye script escapes', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-guard-skills-'))
  const agentDir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-agent-'))
  try {
    const skillDir = path.join(agentDir, 'skills', 'x-chart')
    mkdirSync(skillDir, { recursive: true })

    // Allowed: cd into {agentDir}/skills/x-chart
    assert.equal(checkBash(dir, `cd ${skillDir} && ls -la`, { projectKind: 'template', agentDir }), null)
    // Blocked: cd into /tmp or /opt/zhiye
    assert.ok(checkBash(dir, 'cd /tmp && ls', { projectKind: 'template', agentDir }))
    assert.ok(checkBash(dir, 'cd /opt/zhiye && ls', { projectKind: 'template', agentDir }))

    // Allowed read-only git subcommands
    assert.equal(checkBash(dir, 'git rev-list --count HEAD', { projectKind: 'template', agentDir }), null)
    assert.equal(checkBash(dir, 'git check-ignore -v src/a.ts', { projectKind: 'template', agentDir }), null)
    assert.equal(checkBash(dir, 'git stash list', { projectKind: 'template', agentDir }), null)
    // Blocked mutating git stash
    assert.ok(checkBash(dir, 'git stash pop', { projectKind: 'template', agentDir }))

    // Blocked: inline node -e trying to copy from /opt/zhiye/vue-template-cache
    const escapeCmd = `node -e "require('fs').cpSync('/opt/zhiye/vue-template-cache/node_modules/echarts', 'src/vendor', {recursive:true})"`
    const reason = checkBash(dir, escapeCmd, { projectKind: 'template', agentDir })
    assert.ok(reason && reason.includes('/opt/zhiye/'))
  } finally {
    rmSync(dir, { recursive: true, force: true })
    rmSync(agentDir, { recursive: true, force: true })
  }
})

test('classifyError maps rewritten 402 hard weekly quota errors to PROVIDER_QUOTA (not BUDGET_EXCEEDED)', () => {
  const msg = '402 quota exceeded (insufficient_quota): User-level rate limit exceeded: user token limit exceeded (60030818/60000000, resets every 1w)'
  assert.equal(classifyError(msg), 'PROVIDER_QUOTA')
})
