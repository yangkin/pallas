import test from 'node:test'
import assert from 'node:assert/strict'
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { applyMultiEdit } from '../src/tools.mjs'
import { checkToolCall } from '../src/guard.mjs'
import { snapshotBefore, stepDetail, toolSummary } from '../src/steps.mjs'
import { selectToolsForSession } from '../src/agent.mjs'

function makeWorkspace() {
  const dir = mkdtempSync(path.join(os.tmpdir(), 'zhiye-multi-edit-'))
  mkdirSync(path.join(dir, 'src'), { recursive: true })
  return dir
}

test('applyMultiEdit applies multiple sequential replacements atomically and preserves literal $ chars', () => {
  const cwd = makeWorkspace()
  try {
    const file = path.join(cwd, 'src/App.tsx')
    writeFileSync(file, [
      'const title = "旧标题";',
      'const price = "100";',
      'const status = "draft";',
      'const footer = "draft";',
    ].join('\n'), 'utf8')

    const res = applyMultiEdit(cwd, {
      path: 'src/App.tsx',
      edits: [
        { oldText: 'const title = "旧标题";', newText: 'const title = "新看板";' },
        { oldText: 'const price = "100";', newText: 'const price = "$&100";' },
        { oldText: '"draft"', newText: '"published"', replaceAll: true },
      ],
    })

    assert.equal(res.path, 'src/App.tsx')
    assert.equal(res.editCount, 3)
    assert.equal(res.replacements, 4)
    const after = readFileSync(file, 'utf8')
    assert.equal(after, [
      'const title = "新看板";',
      'const price = "$&100";',
      'const status = "published";',
      'const footer = "published";',
    ].join('\n'))
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
})

test('applyMultiEdit aborts atomically without touching disk when a later edit fails or is ambiguous', () => {
  const cwd = makeWorkspace()
  try {
    const file = path.join(cwd, 'src/index.ts')
    const original = 'const a = 1;\nconst b = 1;\nexport { a, b };\n'
    writeFileSync(file, original, 'utf8')

    // 第 2 处不存在：第 1 处绝不能写入磁盘
    assert.throws(() => applyMultiEdit(cwd, {
      path: 'src/index.ts',
      edits: [
        { oldText: 'const a = 1;', newText: 'const a = 2;' },
        { oldText: 'const notFound = 999;', newText: 'const ok = 1;' },
      ],
    }), /第 2 处修改未找到匹配片段/)
    assert.equal(readFileSync(file, 'utf8'), original)

    // 未开启 replaceAll 遇到重复片段：整批中止且不改磁盘
    assert.throws(() => applyMultiEdit(cwd, {
      path: 'src/index.ts',
      edits: [
        { oldText: 'export { a, b };', newText: 'export { b, a };' },
        { oldText: '= 1;', newText: '= 2;' },
      ],
    }), /匹配到 2 处/)
    assert.equal(readFileSync(file, 'utf8'), original)
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
})

test('applyMultiEdit preserves CRLF line endings', () => {
  const cwd = makeWorkspace()
  try {
    const file = path.join(cwd, 'src/win.ts')
    writeFileSync(file, 'const x = 1;\r\nconst y = 2;\r\n', 'utf8')
    applyMultiEdit(cwd, {
      path: 'src/win.ts',
      edits: [{ oldText: 'const x = 1;\nconst y = 2;', newText: 'const x = 10;\nconst y = 20;' }],
    })
    assert.equal(readFileSync(file, 'utf8'), 'const x = 10;\r\nconst y = 20;\r\n')
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
})

test('guard and applyMultiEdit block protected and out-of-workspace paths', () => {
  const cwd = makeWorkspace()
  try {
    writeFileSync(path.join(cwd, '.env'), 'SECRET=1\n', 'utf8')
    writeFileSync(path.join(cwd, 'package.json'), '{"name":"demo"}\n', 'utf8')

    assert.ok(checkToolCall('multi_edit', { path: '.env' }, { cwd, projectKind: 'template' }))
    assert.ok(checkToolCall('multi_edit', { path: 'package.json' }, { cwd, projectKind: 'template' }))
    assert.ok(checkToolCall('multi_edit', { path: '../outside.txt' }, { cwd, projectKind: 'template' }))
    assert.equal(checkToolCall('multi_edit', { path: 'src/App.tsx' }, { cwd, projectKind: 'template' }), null)

    assert.throws(() => applyMultiEdit(cwd, {
      path: '.env',
      edits: [{ oldText: 'SECRET=1', newText: 'SECRET=2' }],
    }), /安全守卫拦截/)
    assert.equal(readFileSync(path.join(cwd, '.env'), 'utf8'), 'SECRET=1\n')
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
})

test('steps snapshotBefore / stepDetail / toolSummary and selectToolsForSession support multi_edit', () => {
  const cwd = makeWorkspace()
  try {
    const file = path.join(cwd, 'src/demo.ts')
    writeFileSync(file, 'const a = 1;\nconst b = 2;\n', 'utf8')
    const args = {
      path: 'src/demo.ts',
      edits: [
        { oldText: 'const a = 1;', newText: 'const a = 10;' },
        { oldText: 'const b = 2;', newText: 'const b = 20;\nconst c = 30;' },
      ],
    }
    const snap = snapshotBefore(cwd, 'multi_edit', args)
    assert.ok(snap)
    assert.equal(snap.existed, true)

    applyMultiEdit(cwd, args)
    const { detail, counts } = stepDetail(cwd, 'multi_edit', args, snap, { content: [{ type: 'text', text: 'ok' }] }, false)
    assert.equal(detail.kind, 'edit')
    assert.equal(detail.path, 'src/demo.ts')
    assert.equal(detail.added, 3)
    assert.equal(detail.removed, 2)
    assert.match(detail.diff, /\+const c = 30;/)
    assert.equal(counts, ' +3 −2')
    assert.equal(toolSummary(cwd, 'multi_edit', args), '批量修改 src/demo.ts（2 处）')

    for (const kind of ['template', 'vue', 'service', 'script', 'skill']) {
      assert.ok(selectToolsForSession({ projectKind: kind }).tools.includes('multi_edit'), `expected multi_edit in ${kind}`)
    }
  } finally {
    rmSync(cwd, { recursive: true, force: true })
  }
})
