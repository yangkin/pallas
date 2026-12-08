import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'

import { DEFAULT_MAX_CONTEXT_WINDOW, resolveEffectiveContextWindow, selectToolsForSession } from '../src/agent.mjs'
import { checkBash, splitCommands } from '../src/guard.mjs'
import { createPackageInstallExtension, installPackage } from '../src/package-installer.mjs'
import { classifyError } from '../src/util.mjs'
import { SCREENSHOT } from '../src/prompts.mjs'
import { LiveDraftBuilder, swapLiveDraftDir, LIVE_DIR, LIVE_TMP_DIR } from '../src/live-preview.mjs'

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
  assert.equal(classifyError('429 {"type":"token_limited","message":"user token limit exceeded (60036472/60000000, resets every 1w)"}'), 'PROVIDER_QUOTA')
  assert.equal(classifyError('429 token_limited: requests per minute also mentioned, resets every 1w'), 'PROVIDER_QUOTA')
  assert.equal(classifyError('402 insufficient_quota: monthly token limit reached'), 'PROVIDER_QUOTA')
  assert.equal(classifyError('insufficient_quota: token budget'), 'BUDGET_EXCEEDED')
  // Transient short-window rate limits must map to PROVIDER_RATE_LIMIT (not PROVIDER_QUOTA)
  assert.equal(classifyError('429 Too many requests per second (QPS limit exceeded)'), 'PROVIDER_RATE_LIMIT')
  assert.equal(classifyError('429 RPS exceeded, please retry'), 'PROVIDER_RATE_LIMIT')
  assert.equal(classifyError('429 concurrency limit reached'), 'PROVIDER_RATE_LIMIT')
  assert.equal(classifyError('429 tokens per minute limit (TPM) exceeded'), 'PROVIDER_RATE_LIMIT')
  assert.equal(classifyError('1429000 tokens processed ok'), 'MODEL_ERROR')
})

test('SCREENSHOT prompt aligns with verify_app without demanding duplicate screenshot calls', () => {
  assert.ok(!SCREENSHOT.includes('截图自查（必须）'))
  assert.ok(SCREENSHOT.includes('verify_app'))
  assert.ok(SCREENSHOT.includes('不要再重复调用'))
})

test('swapLiveDraftDir atomically swaps dist-live-tmp and preserves existing dist-live on failed build', () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-live-swap-'))
  try {
    const liveDir = path.join(dir, LIVE_DIR)
    const tmpDir = path.join(dir, LIVE_TMP_DIR)
    mkdirSync(liveDir, { recursive: true })
    writeFileSync(path.join(liveDir, 'index.html'), '<h1>v1</h1>')

    // Failed/empty tmp dir must NOT overwrite working v1
    mkdirSync(tmpDir, { recursive: true })
    assert.equal(swapLiveDraftDir(dir), false)
    assert.equal(readFileSync(path.join(liveDir, 'index.html'), 'utf8'), '<h1>v1</h1>')

    // Valid tmp dir atomically replaces v1 with v2
    writeFileSync(path.join(tmpDir, 'index.html'), '<h1>v2</h1>')
    assert.equal(swapLiveDraftDir(dir), true)
    assert.equal(readFileSync(path.join(liveDir, 'index.html'), 'utf8'), '<h1>v2</h1>')
    assert.equal(existsSync(tmpDir), false)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('LiveDraftBuilder builds via sandbox vite, emits draft_ready, and keeps previous frame on failure', async () => {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-live-builder-'))
  try {
    const fakeVite = path.join(dir, 'node_modules', 'vite', 'bin', 'vite.js')
    mkdirSync(path.dirname(fakeVite), { recursive: true })
    writeFileSync(
      fakeVite,
      `const fs = require('fs'); const path = require('path');
       const idx = process.argv.indexOf('--outDir');
       const outDir = idx >= 0 ? process.argv[idx + 1] : '.zhiye/dist-live-tmp';
       if (fs.existsSync(path.join(process.cwd(), 'FAIL_BUILD'))) process.exit(1);
       fs.mkdirSync(path.join(process.cwd(), outDir), { recursive: true });
       fs.writeFileSync(path.join(process.cwd(), outDir, 'index.html'), '<h1>live-frame</h1>');`,
    )
    const events = []
    const builder = new LiveDraftBuilder({ cwd: dir, projectKind: 'template', throttleMs: 50, emit: (e) => events.push(e) })
    builder.trigger()
    await new Promise((r) => setTimeout(r, 400))
    assert.equal(events.length, 1)
    assert.deepEqual(events[0], { type: 'draft_ready' })
    assert.equal(readFileSync(path.join(dir, LIVE_DIR, 'index.html'), 'utf8'), '<h1>live-frame</h1>')

    // Subsequent failing edit must preserve previous working dist-live
    writeFileSync(path.join(dir, 'FAIL_BUILD'), '1')
    builder.trigger()
    await new Promise((r) => setTimeout(r, 400))
    assert.equal(events.length, 1)
    assert.equal(readFileSync(path.join(dir, LIVE_DIR, 'index.html'), 'utf8'), '<h1>live-frame</h1>')
    builder.dispose()
  } finally {
    rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 })
  }
})
