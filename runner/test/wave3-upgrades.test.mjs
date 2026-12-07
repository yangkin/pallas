import test from 'node:test'
import assert from 'node:assert/strict'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, realpathSync, rmSync, symlinkSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'

import { MODIFY_DISCIPLINE, systemPrompt } from '../src/prompts.mjs'
import {
  PRUNED_IMAGE_PLACEHOLDER,
  THINKING,
  createContextPruneExtension,
  pruneOldImages,
  resolveThinkingLevel,
  selectToolsForSession,
} from '../src/agent.mjs'
import { LIVE_DIR, LiveDraftBuilder } from '../src/live-preview.mjs'
import {
  applyMultiEdit,
  createLineNumberedReadTool,
  createVerifyExtension,
  formatLinesWithNumbers,
  grepFiles,
} from '../src/tools.mjs'
import { checkBash } from '../src/guard.mjs'
import { analyzeWorkspaceCode, runTypecheckDiagnostics } from '../src/code-intel.mjs'
import {
  MAX_BROWSER_TEST_CALLS,
  createBrowserTestExtension,
  installZhiyeMockStubInPage,
  runBrowserTest,
  workspaceReferencesZhiyeRuntime,
} from '../src/browser-test.mjs'
import { resolveViteFsAllow, startViteDevServer } from '../src/screenshot.mjs'
import {
  PUBLISH_DIR,
  PREVIEW_DIR,
  findStrayJunkFiles,
  isJunkPublishPath,
  serviceLiveSmoke,
  verify,
  verifyProject,
} from '../src/verify.mjs'
import { smokeTest } from '../src/smoke.mjs'

const CHROME = process.env.ZHIYE_CHROME_PATH || '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome'
const HAS_CHROME = existsSync(CHROME)

function makeTmp(prefix = 'zhiye-w3-') {
  return mkdtempSync(path.join(os.tmpdir(), prefix))
}

// ---------------- 1. MODIFY Surgical Prompt ----------------

test('systemPrompt injects MODIFY surgical discipline only when isModify=true', () => {
  const createPrompt = systemPrompt('template', false)
  assert.doesNotMatch(createPrompt, /MODIFY 精确修改纪律/)

  const modifyPrompt = systemPrompt('template', false, true)
  assert.match(modifyPrompt, /MODIFY 精确修改纪律/)
  assert.match(modifyPrompt, /Minimal Surgical Diff|最小外科式改动/)
  assert.match(modifyPrompt, /调试面板|mock/)
  assert.match(modifyPrompt, /真实运行态/)
  assert.match(modifyPrompt, /multi_edit/)
  assert.match(modifyPrompt, /browser_test/)
  assert.ok(MODIFY_DISCIPLINE.includes('MODIFY 精确修改纪律'))

  // Also works across project kinds without affecting isModify=false
  assert.match(systemPrompt('vue', true, true), /MODIFY 精确修改纪律/)
  assert.match(systemPrompt('service', false, true), /MODIFY 精确修改纪律/)
  assert.match(systemPrompt('static', false, true), /MODIFY 精确修改纪律/)
  assert.doesNotMatch(systemPrompt('script', false, false), /MODIFY 精确修改纪律/)
})

// ---------------- 2. Thinking Level, Image Pruning, Static code_symbols, LivePreview Race ----------------

test('THINKING map preserves medium and resolveThinkingLevel handles isModify cleanly', () => {
  assert.equal(THINKING.off, 'off')
  assert.equal(THINKING.minimal, 'minimal')
  assert.equal(THINKING.low, 'low')
  assert.equal(THINKING.medium, 'medium')
  assert.equal(THINKING.high, 'high')
  assert.equal(THINKING.xhigh, 'high')

  assert.equal(resolveThinkingLevel('medium', { isModify: false }), 'medium')
  assert.equal(resolveThinkingLevel('medium', { isModify: true }), 'low')
  assert.equal(resolveThinkingLevel('high', { isModify: true }), 'high')
  assert.equal(resolveThinkingLevel('off', { isModify: false }), 'off')
  assert.equal(resolveThinkingLevel(undefined, { isModify: false }), 'low')
})

test('pruneOldImages keeps images only in latest 2 tool/assistant turns and preserves user images without mutating input', () => {
  const mkImg = (id) => ({ type: 'image', data: `BASE64_${id}`, mimeType: 'image/jpeg' })
  const messages = [
    { role: 'user', content: [{ type: 'text', text: '参考图' }, mkImg('user-1')] },
    { role: 'toolResult', content: [{ type: 'text', text: 'shot 1' }, mkImg('tool-1')] },
    { role: 'assistant', content: [{ type: 'text', text: '分析 1' }, mkImg('asst-2')] },
    { role: 'toolResult', content: [{ type: 'text', text: 'shot 3' }, mkImg('tool-3')] },
    { role: 'toolResult', content: [{ type: 'text', text: 'shot 4' }, mkImg('tool-4')] },
    { role: 'user', content: [{ type: 'text', text: '再来一张' }, mkImg('user-2')] },
  ]
  const snapshotBefore = JSON.stringify(messages)

  const pruned = pruneOldImages(messages, 2)
  assert.equal(JSON.stringify(messages), snapshotBefore, 'pruneOldImages must be pure and not mutate input')

  // User images remain intact
  assert.equal(pruned[0].content[1].type, 'image')
  assert.equal(pruned[0].content[1].data, 'BASE64_user-1')
  assert.equal(pruned[5].content[1].type, 'image')
  assert.equal(pruned[5].content[1].data, 'BASE64_user-2')

  // Older non-user images (indices 1 & 2) replaced with placeholder, text preserved
  assert.equal(pruned[1].content[0].text, 'shot 1')
  assert.deepEqual(pruned[1].content[1], { type: 'text', text: PRUNED_IMAGE_PLACEHOLDER })
  assert.equal(pruned[2].content[0].text, '分析 1')
  assert.deepEqual(pruned[2].content[1], { type: 'text', text: PRUNED_IMAGE_PLACEHOLDER })

  // Latest 2 non-user images (indices 3 & 4) kept intact
  assert.equal(pruned[3].content[1].type, 'image')
  assert.equal(pruned[3].content[1].data, 'BASE64_tool-3')
  assert.equal(pruned[4].content[1].type, 'image')
  assert.equal(pruned[4].content[1].data, 'BASE64_tool-4')

  // When <= keepLatest non-user images exist, returns same reference
  const small = [messages[0], messages[3], messages[4]]
  assert.equal(pruneOldImages(small, 2), small)

  // Extension wires into Pi's 'context' event
  let handler = null
  createContextPruneExtension({ keepLatest: 2 })({ on: (ev, fn) => { if (ev === 'context') handler = fn } })
  assert.ok(handler)
  const extRes = handler({ type: 'context', messages })
  assert.ok(extRes?.messages)
  assert.equal(extRes.messages[1].content[1].text, PRUNED_IMAGE_PLACEHOLDER)
  assert.equal(extRes.messages[4].content[1].type, 'image')
})

test('selectToolsForSession enables code_symbols for static JS projects', () => {
  const sel = selectToolsForSession({ projectKind: 'static' })
  assert.equal(sel.flags.enableSymbols, true)
  assert.ok(sel.tools.includes('code_symbols'))
})

test('LiveDraftBuilder cancel + immediate re-trigger uses per-generation tmp dirs without race corruption', async () => {
  const dir = makeTmp('zhiye-live-race-')
  try {
    const fakeVite = path.join(dir, 'node_modules', 'vite', 'bin', 'vite.js')
    mkdirSync(path.dirname(fakeVite), { recursive: true })
    writeFileSync(
      fakeVite,
      `const fs = require('fs'); const path = require('path');
       const idx = process.argv.indexOf('--outDir');
       const outDir = process.argv[idx + 1];
       const marker = fs.readFileSync(path.join(process.cwd(), 'VERSION.txt'), 'utf8').trim();
       const delay = marker === 'v1' ? 350 : 40;
       setTimeout(() => {
         fs.mkdirSync(path.join(process.cwd(), outDir), { recursive: true });
         fs.writeFileSync(path.join(process.cwd(), outDir, 'index.html'), '<h1>' + marker + '</h1>');
       }, delay);`,
    )
    const events = []
    const builder = new LiveDraftBuilder({ cwd: dir, projectKind: 'template', throttleMs: 10, emit: (e) => events.push(e) })
    writeFileSync(path.join(dir, 'VERSION.txt'), 'v1')
    builder.trigger()
    await new Promise((r) => setTimeout(r, 40))

    // Cancel slow v1 build mid-flight and immediately start fast v2 build
    builder.cancel()
    writeFileSync(path.join(dir, 'VERSION.txt'), 'v2')
    builder.lastStartedMs = 0
    builder.trigger()
    await new Promise((r) => setTimeout(r, 450))

    assert.equal(events.length, 1)
    assert.equal(readFileSync(path.join(dir, LIVE_DIR, 'index.html'), 'utf8'), '<h1>v2</h1>')
    builder.dispose()
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---------------- 3. Editing, Search, Read Line Numbers & Guard Hardening ----------------

test('applyMultiEdit supports fuzzy whitespace match, rejects ambiguous fuzzy matches with line numbers, and shows nearby context on mismatch', () => {
  const dir = makeTmp('zhiye-me-fuzzy-')
  try {
    mkdirSync(path.join(dir, 'src'), { recursive: true })
    const file = path.join(dir, 'src', 'App.tsx')
    writeFileSync(file, [
      'export function App() {',
      '    const count = 1;',
      '    if (count > 0) {',
      '        return count + 1;',
      '    }',
      '    return 0;',
      '}',
      '',
    ].join('\n'), 'utf8')

    // 1. Fuzzy match with different indentation preserves file indentation
    const res = applyMultiEdit(dir, {
      path: 'src/App.tsx',
      edits: [{
        oldText: '  if (count > 0) {\n      return count + 1;\n  }',
        newText: '  if (count > 0) {\n      return count + 2;\n  }',
      }],
    })
    assert.equal(res.fuzzyReplacements, 1)
    const after = readFileSync(file, 'utf8')
    assert.match(after, /    if \(count > 0\) \{\n        return count \+ 2;\n    \}/)

    // 2. Ambiguous fuzzy match refuses atomically and prints matching line numbers
    const dupFile = path.join(dir, 'src', 'dup.ts')
    const dupOrig = '    const x = 1;\n    const y = 2;\n        const x = 1;\n'
    writeFileSync(dupFile, dupOrig, 'utf8')
    assert.throws(() => applyMultiEdit(dir, {
      path: 'src/dup.ts',
      edits: [{ oldText: 'const x = 1;', newText: 'const x = 9;' }],
    }), /匹配到 2 处.*第 1、3 行/)
    assert.equal(readFileSync(dupFile, 'utf8'), dupOrig)

    // 3. Mismatch includes helpful nearby line-numbered context
    assert.throws(() => applyMultiEdit(dir, {
      path: 'src/App.tsx',
      edits: [{ oldText: '    if (count > 999) {\n        return count + 2;\n    }', newText: 'x' }],
    }), (err) => {
      assert.match(err.message, /第 1 处修改未找到匹配片段/)
      assert.match(err.message, /附近行参考/)
      assert.match(err.message, /3\| .*if \(count > 0\)/)
      return true
    })
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('grepFiles supports context_lines (-C, max 5) and formatLinesWithNumbers numbers lines cleanly', async () => {
  const dir = makeTmp('zhiye-grep-ctx-')
  try {
    mkdirSync(path.join(dir, 'src'), { recursive: true })
    writeFileSync(path.join(dir, 'src', 'demo.ts'), [
      'line 1',
      'line 2',
      'const TARGET = 42',
      'line 4',
      'line 5',
      'line 6',
    ].join('\n') + '\n', 'utf8')

    const r = grepFiles(dir, { query: 'TARGET', context_lines: 1 })
    assert.equal(r.matchCount, 1)
    assert.deepEqual(r.matches, [
      'src/demo.ts-2- line 2',
      'src/demo.ts:3: const TARGET = 42',
      'src/demo.ts-4- line 4',
    ])

    // camelCase contextLines MUST NOT be shadowed by default context_lines = 0
    const rCamel = grepFiles(dir, { query: 'TARGET', contextLines: 2 })
    assert.equal(rCamel.matchCount, 1)
    assert.deepEqual(rCamel.matches, [
      'src/demo.ts-1- line 1',
      'src/demo.ts-2- line 2',
      'src/demo.ts:3: const TARGET = 42',
      'src/demo.ts-4- line 4',
      'src/demo.ts-5- line 5',
    ])
    const rZeroOverride = grepFiles(dir, { query: 'TARGET', context_lines: 0, contextLines: 2 })
    assert.deepEqual(rZeroOverride.matches, ['src/demo.ts:3: const TARGET = 42'])

    // Line-numbered read formatter preserves offset & continuation notices
    const numbered = formatLinesWithNumbers('alpha\nbeta\n\n[Showing lines 10-11 of 50. Use offset=12 to continue.]', 10)
    assert.equal(numbered, '10| alpha\n11| beta\n\n[Showing lines 10-11 of 50. Use offset=12 to continue.]')

    // Wrapped read tool prefixes lines with 1-indexed numbers
    const readTool = createLineNumberedReadTool(dir)
    const out = await readTool.execute('r1', { path: 'src/demo.ts', offset: 2, limit: 2 })
    assert.match(out.content[0].text, /^2\| line 2\n3\| const TARGET = 42/)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('guard hardens against python3 -c / node -e writing protected files or rewriting source files', () => {
  const dir = makeTmp('zhiye-guard-inline-')
  try {
    mkdirSync(path.join(dir, 'src'), { recursive: true })
    // Protected file writes via inline scripts MUST be blocked
    assert.ok(checkBash(dir, `python3 -c "open('.git/config', 'w').write('x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `node -e "require('fs').writeFileSync('node_modules/pkg.js', 'x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `node -e "require('fs').writeFileSync('.zhiye/hack.txt', '1')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `node -e "require('fs').writeFileSync('package-lock.json', '{}')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "open('.env', 'w').write('A=1')"`, { projectKind: 'template' }))

    // Rewriting source files via inline python3/node script MUST emit edit/multi_edit hint
    const rewriteHint = checkBash(dir, `python3 -c "open('src/App.tsx', 'w').write('export default function App() { return null }')"`, { projectKind: 'template' })
    assert.ok(rewriteHint)
    assert.match(rewriteHint, /edit \/ multi_edit/)

    // Harmless read-only or test scripts MUST stay allowed
    assert.equal(checkBash(dir, `node -e "console.log(1 + 1)"`, { projectKind: 'template' }), null)
    assert.equal(checkBash(dir, `python3 -c "assert 1 + 1 == 2"`, { projectKind: 'service' }), null)
    assert.equal(checkBash(dir, `python3 -c "print(len(open('src/App.tsx').read()))"`, { projectKind: 'template' }), null)

    // P0 #3: No false positives on str.replace, URL literals in write payloads, read+write temp files, or cd "$(pwd)"
    assert.equal(
      checkBash(dir, `python3 -c "import pathlib; s = pathlib.Path('src/App.tsx').read_text(); print(s.replace('a','b'))"`, { projectKind: 'template' }),
      null,
    )
    assert.equal(
      checkBash(dir, `python3 -c "s = '/api/users'.replace('users', 'orders'); print(s)"`, { projectKind: 'template' }),
      null,
    )
    assert.equal(
      checkBash(dir, `node -e "const fs=require('fs'); fs.writeFileSync('seed.json', JSON.stringify({url:'/api/orders'}))"`, { projectKind: 'template' }),
      null,
    )
    assert.equal(
      checkBash(dir, `python3 -c "h=open('index.html').read(); open('tmp/out.txt','w').write(str(len(h)))"`, { projectKind: 'template' }),
      null,
    )
    assert.equal(
      checkBash(dir, `node -e "const arr = { copy: () => 'ok', rename: () => 'ok' }; console.log(arr.copy('/api/x'), arr.rename('src/App.tsx'))"`, { projectKind: 'template' }),
      null,
    )
    assert.equal(checkBash(dir, `cd "$(pwd)" && python3 -m py_compile app.py`, { projectKind: 'service' }), null)
    assert.equal(checkBash(dir, `cd $(pwd) && ls`, { projectKind: 'service' }), null)
    assert.equal(checkBash(dir, `cd "$PWD" && ls`, { projectKind: 'service' }), null)
    assert.equal(checkBash(dir, `cd "\${PWD}" && ls`, { projectKind: 'service' }), null)
    assert.equal(checkBash(dir, `cd "$(pwd)/src" && ls`, { projectKind: 'template' }), null)
    assert.equal(checkBash(dir, `cd . && ls`, { projectKind: 'template' }), null)

    // Real malicious inline writes and cd escapes MUST STILL be blocked
    assert.ok(checkBash(dir, `node -e "const fs=require('fs'); fs.writeFileSync('.git/HEAD', 'ref: x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `node -e "const fs=require('fs'); fs.unlinkSync('.git/HEAD')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `node -e "const { writeFile } = require('fs/promises'); writeFile('.pi/cfg.json', '{}')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "open('../escape.txt', 'w').write('x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "open('/etc/passwd', 'w').write('x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "print(open('.git/HEAD', 'w').write('x'))"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "print(open('src/App.tsx', 'w').write('x'))"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "from pathlib import Path; Path('src/App.tsx').write_text('x')"`, { projectKind: 'template' }))
    assert.ok(checkBash(dir, `python3 -c "import os; os.replace('tmp/a.tsx', 'src/App.tsx')"`, { projectKind: 'template' }))
    const nodeRewriteHint = checkBash(dir, `node -e "const fs=require('fs'); fs.writeFileSync('src/App.tsx', 'export default () => null')"`, { projectKind: 'template' })
    assert.ok(nodeRewriteHint && /edit \/ multi_edit/.test(nodeRewriteHint))
    assert.ok(checkBash(dir, `cd`, { projectKind: 'service' }))
    assert.ok(checkBash(dir, `cd "$(pwd)/../outside" && ls`, { projectKind: 'service' }))
    assert.ok(checkBash(dir, `cd "$PWD/../outside" && ls`, { projectKind: 'service' }))
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---------------- 4. Code Intel Upgrades ----------------

test('code-intel filters code extensions before 120-file cap, skips assets/dist, fixes .vue script line offsets, checks ESM .js, and avoids __pycache__', async () => {
  const dir = makeTmp('zhiye-ci-w3-')
  try {
    mkdirSync(path.join(dir, 'assets'), { recursive: true })
    mkdirSync(path.join(dir, 'public', 'assets'), { recursive: true })
    mkdirSync(path.join(dir, 'dist-preview'), { recursive: true })
    mkdirSync(path.join(dir, 'src'), { recursive: true })

    // Create 140 non-code files + noisy assets/dist files that would previously fill the 120 cap
    for (let i = 0; i < 130; i++) {
      writeFileSync(path.join(dir, 'public', `a_${String(i).padStart(3, '0')}.png`), 'fake-png')
    }
    writeFileSync(path.join(dir, 'assets', 'ignored.js'), 'export function ShouldIgnoreAsset() {}')
    writeFileSync(path.join(dir, 'public', 'assets', 'ignored2.js'), 'export function ShouldIgnorePublicAsset() {}')
    writeFileSync(path.join(dir, 'dist-preview', 'bundle.js'), 'export function ShouldIgnoreDist() {}')

    // Real code file alphabetically AFTER the 130 pngs
    writeFileSync(path.join(dir, 'src', 'z_real.ts'), 'export function RealTargetFn() { return 1 }\n')

    // Vue SFC where <script setup> starts at line 6
    writeFileSync(path.join(dir, 'src', 'Panel.vue'), [
      '<template>',
      '  <div>',
      '    <h1>Hello</h1>',
      '  </div>',
      '</template>',
      '<script setup lang="ts">',
      'export interface PanelRow { id: string }',
      'export function formatRow(r: PanelRow) { return r.id }',
      '</script>',
    ].join('\n') + '\n')

    const info = analyzeWorkspaceCode(dir)
    assert.ok(info.symbols.some((s) => s.name === 'RealTargetFn'), 'real .ts file must not be crowded out by 130 pngs')
    assert.ok(!info.symbols.some((s) => s.name.startsWith('ShouldIgnore')), 'assets/ and dist-preview/ must be skipped')

    const iface = info.symbols.find((s) => s.file === 'src/Panel.vue' && s.name === 'PanelRow')
    const fn = info.symbols.find((s) => s.file === 'src/Panel.vue' && s.name === 'formatRow')
    assert.ok(iface && fn)
    assert.equal(iface.line, 7, 'PanelRow is on line 7 of Panel.vue')
    assert.equal(fn.line, 8, 'formatRow is on line 8 of Panel.vue')

    // ESM .js file without "type": "module" in static project
    const esmDir = makeTmp('zhiye-esm-static-')
    try {
      writeFileSync(path.join(esmDir, 'index.html'), '<script type="module" src="./app.js"></script>')
      writeFileSync(path.join(esmDir, 'app.js'), 'import { helper } from "./util.js";\nexport const answer = helper();\n')
      writeFileSync(path.join(esmDir, 'util.js'), 'export function helper() { return 42; }\n')
      const okDiag = await runTypecheckDiagnostics(esmDir, { projectKind: 'static' })
      assert.equal(okDiag.ok, true, okDiag.text)

      writeFileSync(path.join(esmDir, 'app.js'), 'import { helper } from "./util.js";\nexport const broken = ;\n')
      const badDiag = await runTypecheckDiagnostics(esmDir, { projectKind: 'static' })
      assert.equal(badDiag.ok, false)
      assert.equal(badDiag.diagnostics[0].code, 'JS_SYNTAX')
      assert.equal(badDiag.diagnostics[0].line, 2)
    } finally {
      rmSync(esmDir, { recursive: true, force: true })
    }

    // Python syntax check must NOT dirty workspace with __pycache__
    const pyDir = makeTmp('zhiye-py-clean-')
    try {
      writeFileSync(path.join(pyDir, 'main.py'), 'def add(a, b):\n    return a + b\n')
      const pyDiag = await runTypecheckDiagnostics(pyDir, { projectKind: 'script' })
      assert.equal(pyDiag.ok, true, pyDiag.text)
      assert.equal(existsSync(path.join(pyDir, '__pycache__')), false, 'must not create __pycache__ in workspace')
    } finally {
      rmSync(pyDir, { recursive: true, force: true })
    }
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---------------- 5. Verify Short-Circuit, skipPublishBuild, publishOnly & Static Cleanliness/JS ----------------

test('verify short-circuits template build on tsc failure without invoking vite, and supports skipPublishBuild & publishOnly', async () => {
  const dir = makeTmp('zhiye-verify-opts-')
  try {
    mkdirSync(path.join(dir, 'node_modules', 'typescript', 'bin'), { recursive: true })
    mkdirSync(path.join(dir, 'node_modules', 'vite', 'bin'), { recursive: true })
    mkdirSync(path.join(dir, 'src'), { recursive: true })
    writeFileSync(path.join(dir, 'tsconfig.json'), '{}')
    writeFileSync(path.join(dir, 'src', 'App.tsx'), 'export default function App() { return null }')

    // Fake tsc that fails when FAIL_TSC exists, and logs invocations
    writeFileSync(
      path.join(dir, 'node_modules', 'typescript', 'bin', 'tsc'),
      `const fs = require('fs');
       fs.appendFileSync('invocations.log', 'tsc\\n');
       if (fs.existsSync('FAIL_TSC')) { console.error('src/App.tsx(1,1): error TS2322: bad'); process.exit(2); }`,
    )
    // Fake vite that records outDir invocations and writes index.html
    writeFileSync(
      path.join(dir, 'node_modules', 'vite', 'bin', 'vite.js'),
      `const fs = require('fs'); const path = require('path');
       const idx = process.argv.indexOf('--outDir');
       const outDir = process.argv[idx + 1];
       fs.appendFileSync('invocations.log', 'vite:' + outDir + '\\n');
       fs.mkdirSync(outDir, { recursive: true });
       const body = outDir.includes('preview') ? '<div data-zhiye-editor-ui></div><div id="root">ok</div>' : '<div id="root">ok</div>';
       fs.writeFileSync(path.join(outDir, 'index.html'), body);`,
    )

    // 1. tsc failure MUST short-circuit before viteBuild
    writeFileSync(path.join(dir, 'FAIL_TSC'), '1')
    const failRes = await verifyProject(dir, { projectKind: 'template' }, { ...process.env, ZHIYE_CHROME_PATH: '' })
    assert.equal(failRes.ok, false)
    assert.equal(failRes.checks.find((c) => c.name === '类型检查')?.ok, false)
    assert.equal(failRes.checks.find((c) => c.name === '构建预览版')?.skipped, true)
    assert.equal(failRes.checks.find((c) => c.name === '构建发布版')?.skipped, true)
    assert.equal(failRes.checks.find((c) => c.name === '冒烟测试')?.skipped, true)
    const log1 = readFileSync(path.join(dir, 'invocations.log'), 'utf8')
    assert.doesNotMatch(log1, /vite:/, 'vite must NOT run when tsc fails')

    // 2. skipPublishBuild builds ONLY dist-preview and still returns ok=true
    rmSync(path.join(dir, 'FAIL_TSC'))
    writeFileSync(path.join(dir, 'invocations.log'), '')
    const fastRes = await verify(dir, { projectKind: 'template', skipPublishBuild: true }, { ...process.env, ZHIYE_CHROME_PATH: '' })
    assert.equal(fastRes.ok, true, JSON.stringify(fastRes.checks))
    assert.equal(existsSync(path.join(dir, PREVIEW_DIR, 'index.html')), true)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'index.html')), false)
    const log2 = readFileSync(path.join(dir, 'invocations.log'), 'utf8')
    assert.match(log2, /tsc/)
    assert.match(log2, /vite:\.zhiye\/dist-preview/)
    assert.doesNotMatch(log2, /vite:\.zhiye\/dist-publish/)

    // 3. publishOnly builds ONLY dist-publish when dist-preview/index.html already exists
    writeFileSync(path.join(dir, 'invocations.log'), '')
    const pubRes = await verify(dir, { projectKind: 'template', publishOnly: true }, { ...process.env, ZHIYE_CHROME_PATH: '' })
    assert.equal(pubRes.ok, true, JSON.stringify(pubRes.checks))
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'index.html')), true)
    const log3 = readFileSync(path.join(dir, 'invocations.log'), 'utf8')
    assert.doesNotMatch(log3, /tsc/, 'publishOnly must not re-run tsc')
    assert.doesNotMatch(log3, /vite:\.zhiye\/dist-preview/, 'publishOnly must not rebuild dist-preview')
    assert.match(log3, /vite:\.zhiye\/dist-publish/)

    // 4. createVerifyExtension passes skipPublishBuild: true by default
    let capturedOpts = null
    let vTool = null
    createVerifyExtension({
      cwd: dir,
      projectKind: 'template',
      runVerify: async (_cwd, opts) => { capturedOpts = opts; return { ok: true, checks: [] } },
    })({ registerTool: (t) => { vTool = t } })
    await vTool.execute('v1', {}, null, null, { model: { input: ['text'] } })
    assert.equal(capturedOpts?.skipPublishBuild, true)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('static verify checks inline <script> & ESM .js syntax, flags stray junk files and excludes them from dist-publish', async () => {
  const dir = makeTmp('zhiye-static-w3-')
  try {
    mkdirSync(path.join(dir, 'tests'), { recursive: true })
    writeFileSync(path.join(dir, 'index.html'), `<!doctype html><html><body>
<h1>静态页</h1>
<script type="module">
import { label } from './lib.js';
document.querySelector('h1').textContent = label;
</script>
</body></html>`)
    writeFileSync(path.join(dir, 'lib.js'), 'export const label = "正常标题";\n')
    // Stray junk files
    writeFileSync(path.join(dir, 'debug-seed.html'), '<h1>debug</h1>')
    writeFileSync(path.join(dir, 'lib.js.bak'), 'old')
    writeFileSync(path.join(dir, 'scratch.tmp'), 'tmp')
    writeFileSync(path.join(dir, 'index.html.orig'), 'orig')
    writeFileSync(path.join(dir, 'tests', 'app.mock.test.js'), 'console.log(1)')

    assert.equal(isJunkPublishPath('debug-seed.html'), true)
    assert.equal(isJunkPublishPath('tests/app.mock.test.js'), true)
    assert.equal(isJunkPublishPath('lib.js'), false)
    const stray = findStrayJunkFiles(dir)
    assert.ok(stray.includes('debug-seed.html'))
    assert.ok(stray.includes('lib.js.bak'))
    assert.ok(stray.includes('scratch.tmp'))
    assert.ok(stray.includes('index.html.orig'))
    assert.ok(stray.includes('tests/app.mock.test.js'))

    const okRes = await verify(dir, { projectKind: 'static' }, { ...process.env, ZHIYE_CHROME_PATH: '' })
    assert.equal(okRes.ok, true, JSON.stringify(okRes.checks))
    assert.ok(okRes.notes?.some((n) => n.includes('debug-seed.html')), 'stray junk files should be flagged in notes')
    // Must be excluded from dist-publish!
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'index.html')), true)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'debug-seed.html')), false)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'lib.js.bak')), false)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'scratch.tmp')), false)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'index.html.orig')), false)
    assert.equal(existsSync(path.join(dir, PUBLISH_DIR, 'tests', 'app.mock.test.js')), false)

    // Broken inline <script> must fail JS syntax check with exact HTML line number and short-circuit!
    writeFileSync(path.join(dir, 'index.html'), '<!doctype html><html><body><script>\nconst oops = ;\n</script></body></html>')
    const badRes = await verify(dir, { projectKind: 'static' }, { ...process.env, ZHIYE_CHROME_PATH: '' })
    assert.equal(badRes.ok, false)
    const jsCheck = badRes.checks.find((c) => c.name === '脚本语法检查')
    assert.equal(jsCheck?.ok, false)
    assert.match(jsCheck?.detail, /index\.html:2:/)
    assert.equal(badRes.checks.find((c) => c.name === '生成预览版')?.skipped, true)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

// ---------------- 6. Browser Test Call Cap, captureFinal Default False, Stub, Dropdown & Visibility ----------------

test('browser_test enforces MAX_BROWSER_TEST_CALLS hard cap per session and resolveViteFsAllow includes realpaths', async () => {
  assert.equal(MAX_BROWSER_TEST_CALLS, 8)
  let tool = null
  let runs = 0
  createBrowserTestExtension({
    cwd: '/tmp',
    projectKind: 'template',
    maxCalls: 2,
    runTest: async () => {
      runs++
      return { ok: true, text: 'ok', stepsResults: [{ ok: true }], consoleErrors: [], failedRequests: [], zhiyeStubUsed: false, image: null }
    },
  })({ registerTool: (t) => { tool = t } })

  const r1 = await tool.execute('1', { steps: [{ action: 'wait' }] })
  const r2 = await tool.execute('2', { steps: [{ action: 'wait' }] })
  const r3 = await tool.execute('3', { steps: [{ action: 'wait' }] })
  assert.equal(runs, 2)
  assert.equal(r1.details.ok, true)
  assert.equal(r2.details.ok, true)
  assert.equal(r3.details.capped, true)
  assert.match(r3.content[0].text, /调用上限/)

  // resolveViteFsAllow includes realpath of cwd and symlinked node_modules target
  const root = makeTmp('zhiye-vite-allow-')
  const cache = path.join(root, 'shared-cache', 'node_modules')
  const ws = path.join(root, 'ws')
  try {
    mkdirSync(cache, { recursive: true })
    mkdirSync(ws, { recursive: true })
    symlinkSync(cache, path.join(ws, 'node_modules'))
    const allow = resolveViteFsAllow(ws)
    assert.ok(allow.includes(realpathSync(ws)))
    assert.ok(allow.includes(realpathSync(cache)))
  } finally {
    rmSync(root, { recursive: true, force: true })
  }
})

test('browser-test window.zhiye offline stub matches web/public/cloud/sdk.js 1:1 and detects bitable/assistant refs', async () => {
  // 1. ZHIYE_REF_RE detects zhiye.bitable and zhiye.assistant
  for (const snippet of ['zhiye.bitable.list()', 'window.zhiye.assistant.registerContext(() => ({}))']) {
    const dir = makeTmp('zhiye-ref-')
    try {
      mkdirSync(path.join(dir, 'src'), { recursive: true })
      writeFileSync(path.join(dir, 'src', 'App.tsx'), `export const run = () => ${snippet}\n`, 'utf8')
      assert.equal(workspaceReferencesZhiyeRuntime(dir), true, `should detect ${snippet}`)
    } finally {
      rmSync(dir, { recursive: true, force: true })
    }
  }

  // 2. Verify exact window.zhiye stub API parity with web/public/cloud/sdk.js
  const prevWindow = globalThis.window
  try {
    globalThis.window = {}
    installZhiyeMockStubInPage()
    const z = globalThis.window.zhiye
    assert.ok(z && z.__stub === true)
    assert.equal(z.db, undefined, 'real sdk.js does NOT expose top-level window.zhiye.db')
    assert.ok(z.cloud && z.cloud.db, 'window.zhiye.cloud.db must exist')
    assert.equal(z.cloud.storage, z.storage)

    // source.query returns [] (unwrapped data, not { ok, stub, data })
    const rows = await z.source.query('orders')
    assert.ok(Array.isArray(rows))
    assert.deepEqual(rows, [])

    // auth matches sdk.js { login, logout }
    assert.equal(typeof z.auth.login, 'function')
    assert.equal(typeof z.auth.logout, 'function')
    assert.equal(z.auth.getUser, undefined)
    assert.equal(z.auth.currentUser, undefined)
    z.auth.login()
    z.auth.logout()

    // bitable namespace
    assert.deepEqual(await z.bitable.list(), { records: [], fields: [], total: 0 })
    assert.deepEqual(await z.bitable.create({ title: '工单1' }), { record: { id: 'stub_rec_1', fields: { title: '工单1' } } })
    assert.deepEqual(await z.bitable.update('rec_9', { title: '工单2' }), { record: { id: 'rec_9', fields: { title: '工单2' } } })

    // assistant namespace
    const unsub = z.assistant.registerContext(() => ({ page: 'home' }))
    assert.equal(typeof unsub, 'function')
    unsub()
    z.assistant.open()
    z.assistant.close()

    // storage uploadFile & list on both zhiye.storage and zhiye.cloud.storage
    assert.equal(typeof z.storage.uploadFile, 'function')
    assert.equal(typeof z.cloud.storage.uploadFile, 'function')
    assert.deepEqual(await z.storage.list(), [])
    assert.deepEqual(await z.cloud.storage.list(), [])
    const up = await z.storage.uploadFile('demo.txt', 'hello')
    assert.equal(up.path, 'demo.txt')
    assert.match(up.url, /^blob:/)
  } finally {
    if (prevWindow === undefined) delete globalThis.window
    else globalThis.window = prevWindow
  }
})

test('startViteDevServer closes partially created server if listen() throws', async () => {
  const dir = makeTmp('zhiye-vite-leak-')
  try {
    const viteEntry = path.join(dir, 'node_modules', 'vite', 'dist', 'node', 'index.js')
    const closedMarker = path.join(dir, 'server-closed.txt')
    mkdirSync(path.dirname(viteEntry), { recursive: true })
    writeFileSync(
      viteEntry,
      `import { writeFileSync } from 'node:fs'
       export async function createServer() {
         return {
           async listen() { throw new Error('simulated listen failure') },
           async close() { writeFileSync(${JSON.stringify(closedMarker)}, 'closed') },
         }
       }\n`,
      'utf8',
    )
    const srv = await startViteDevServer(dir)
    assert.equal(srv, null)
    assert.equal(existsSync(closedMarker), true, 'server.close() must be called when listen() throws')
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('browser_test defaults captureFinal=false, resolves visible target, clicks scoped dropdown option, auto-waits assertions, and injects window.zhiye stub', { skip: !HAS_CHROME && '没有本地 Chrome' }, async () => {
  const dir = makeTmp('zhiye-bt-w3-')
  try {
    writeFileSync(path.join(dir, 'index.html'), `<!doctype html><html><body>
<h1>任务看板</h1>
<!-- Hidden duplicate button before visible button -->
<button style="display:none" onclick="document.getElementById('out').textContent='WRONG_HIDDEN'">执行操作</button>
<button onclick="setTimeout(() => { document.getElementById('out').textContent = 'ASYNC_READY'; }, 350)">执行操作</button>
<!-- Table cell containing option text before dropdown popup -->
<table><tr><td>已驳回</td></tr></table>
<button type="button" role="combobox" aria-label="状态筛选" onclick="document.getElementById('menu').style.display='block'">全部状态</button>
<ul id="menu" role="listbox" style="display:none;position:fixed;left:10px;top:10px">
  <li role="option" onclick="document.getElementById('picked').textContent='SELECTED:已驳回';document.getElementById('menu').style.display='none'">已驳回</li>
</ul>
<div id="out"></div>
<div id="picked"></div>
<div id="cloud-status"></div>
<script>
  (async () => {
    const row = await window.zhiye.cloud.db.insert('items', { name: 'stub-item' });
    const list = await window.zhiye.cloud.db.list('items');
    document.getElementById('cloud-status').textContent = 'CLOUD_OK:' + list.total + ':' + row.name;
  })();
</script>
</body></html>`)

    assert.equal(workspaceReferencesZhiyeRuntime(dir), true)

    const res = await runBrowserTest(dir, {
      device: 'desktop',
      steps: [
        { action: 'assert_text', expected: 'CLOUD_OK:1:stub-item' },
        { action: 'click', text: '执行操作' },
        { action: 'assert_text', expected: 'ASYNC_READY' },
        { action: 'select', text: '状态筛选', value: '已驳回' },
        { action: 'assert_text', selector: '#picked', expected: 'SELECTED:已驳回' },
      ],
    }, { projectKind: 'static', env: { ...process.env, ZHIYE_CHROME_PATH: CHROME } })

    assert.equal(res.ok, true, res.text)
    assert.equal(res.image, null, 'captureFinal should default to false on passing runs')
    assert.equal(res.zhiyeStubUsed, true)
    assert.match(res.text, /zhiyeStubUsed=true/)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test('static smoke checks overflow/routes/1920px layout without requiring #root, and serviceLiveSmoke flags HTTP 4xx on /api', { skip: !HAS_CHROME && '没有本地 Chrome' }, async () => {
  // 1. Static app with no #root but horizontal overflow -> caught when checkLayout=true
  const overflowDir = makeTmp('zhiye-static-ov-')
  try {
    writeFileSync(path.join(overflowDir, 'index.html'), `<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head><body style="margin:0"><div style="width:1900px;height:60px">超宽静态页</div></body></html>`)
    const r = await smokeTest(overflowDir, { requireRoot: false, checkLayout: true, checkRoutes: true, chromePath: CHROME })
    assert.equal(r.ok, false)
    assert.match(r.detail, /横向溢出/)
  } finally {
    rmSync(overflowDir, { recursive: true, force: true })
  }

  // 2. serviceLiveSmoke flags HTTP 404 on /api/orders fetched by homepage
  const svcDir = makeTmp('zhiye-svc-4xx-')
  try {
    mkdirSync(path.join(svcDir, 'server'), { recursive: true })
    mkdirSync(path.join(svcDir, 'dist'), { recursive: true })
    writeFileSync(path.join(svcDir, 'dist', 'index.html'), '<!doctype html><html><body><div id="root">首页</div><script>fetch("/api/orders")</script></body></html>')
    writeFileSync(path.join(svcDir, 'server', 'index.mjs'), `
      import http from 'node:http'
      import { readFileSync } from 'node:fs'
      const html = readFileSync('dist/index.html', 'utf8')
      http.createServer((req, res) => {
        if (req.url === '/api/health') { res.writeHead(200); return res.end('{"ok":true}') }
        if (req.url === '/api/orders') { res.writeHead(404); return res.end('{"error":"missing"}') }
        res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' })
        res.end(html)
      }).listen(Number(process.env.PORT || 8080), '127.0.0.1')
    `)
    const r = await serviceLiveSmoke(svcDir, { ...process.env, ZHIYE_CHROME_PATH: CHROME })
    assert.equal(r.ok, false)
    assert.match(r.detail, /HTTP 404.*\/api\/orders/)
  } finally {
    rmSync(svcDir, { recursive: true, force: true })
  }

  // 3. smokeTest reports blocked/intercepted clicks instead of silently swallowing them
  const blockedClickDir = makeTmp('zhiye-smoke-click-')
  try {
    writeFileSync(path.join(blockedClickDir, 'index.html'), `<!doctype html><html><body style="margin:0">
<div id="root">
  <nav style="position:relative;width:200px;height:50px">
    <button role="tab" style="width:120px;height:40px">切换概览</button>
    <div style="position:fixed;inset:0;z-index:9999;background:rgba(0,0,0,0.01)"></div>
  </nav>
  <main>首页正文</main>
</div>
</body></html>`)
    const r = await smokeTest(blockedClickDir, { requireRoot: true, chromePath: CHROME })
    assert.equal(r.ok, false)
    assert.match(r.detail, /被遮挡无法点击|切换概览/)
  } finally {
    rmSync(blockedClickDir, { recursive: true, force: true })
  }
})
