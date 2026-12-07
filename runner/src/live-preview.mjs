// 方案 A 实时草稿预览构建器（运行在沙箱 runner 内，兼容 Local / OpenSandbox / K8s）：
// - 监听 write / edit / multi_edit 结束后以节流 + 单飞模式在后台增量构建 .zhiye/dist-live-tmp；
// - 只有退出码为 0 且产出 index.html 时才原子切换至 .zhiye/dist-live 并发出 draft_ready 事件；
// - 半成品编译失败时只清理 tmp 目录，绝不破坏上一帧可用预览；
// - verify_app / screenshot / prompt 结束 / abort / dispose 前立即终止子进程，杜绝与校验或 NFS 清理竞争。
import { existsSync, mkdirSync, readdirSync, renameSync, rmSync, cpSync } from 'node:fs'
import { spawn } from 'node:child_process'
import path from 'node:path'
import { emitEvent, log } from './util.mjs'
import { buildEnv } from './verify.mjs'

export const LIVE_DIR = '.zhiye/dist-live'
export const LIVE_TMP_DIR = '.zhiye/dist-live-tmp'
export const LIVE_OLD_DIR = '.zhiye/dist-live-old'

/** 原子替换临时构建目录 -> .zhiye/dist-live，失败时尽量恢复旧帧。 */
export function swapLiveDraftDir(cwd, tmpRel = LIVE_TMP_DIR) {
  const tmp = path.join(cwd, tmpRel)
  const live = path.join(cwd, LIVE_DIR)
  const old = path.join(cwd, LIVE_OLD_DIR)
  if (!existsSync(path.join(tmp, 'index.html'))) return false
  rmSync(old, { recursive: true, force: true })
  let movedOld = false
  try {
    if (existsSync(live)) {
      renameSync(live, old)
      movedOld = true
    }
    renameSync(tmp, live)
    rmSync(old, { recursive: true, force: true })
    return true
  } catch {
    // 跨卷或 Windows 文件锁回退：直接覆盖拷贝
    try {
      if (movedOld && !existsSync(live) && existsSync(old)) {
        try { renameSync(old, live) } catch {}
      }
      mkdirSync(live, { recursive: true })
      cpSync(tmp, live, { recursive: true, force: true })
      rmSync(tmp, { recursive: true, force: true })
      rmSync(old, { recursive: true, force: true })
      return existsSync(path.join(live, 'index.html'))
    } catch {
      return false
    }
  }
}

export class LiveDraftBuilder {
  constructor({
    cwd,
    projectKind = 'template',
    env = process.env,
    emit = emitEvent,
    throttleMs = 2500,
    timeoutMs = 25_000,
  } = {}) {
    this.cwd = cwd
    this.enabled = ['template', 'vue', 'vite'].includes(projectKind)
    this.env = env
    this.emit = emit
    this.throttleMs = throttleMs
    this.timeoutMs = timeoutMs
    this.running = false
    this.queued = false
    this.disposed = false
    this.lastStartedMs = 0
    this.timer = null
    this.child = null
    this.killTimer = null
    this.generation = 0
    this.activeTmpDirs = new Set()
  }

  cleanupStaleTmpDirs() {
    const zhiyeDir = path.join(this.cwd, '.zhiye')
    if (!existsSync(zhiyeDir)) return
    let entries = []
    try { entries = readdirSync(zhiyeDir) } catch { return }
    const baseName = path.basename(LIVE_TMP_DIR)
    for (const name of entries) {
      if (name !== baseName && !name.startsWith(baseName + '-')) continue
      const abs = path.join(zhiyeDir, name)
      if (this.activeTmpDirs.has(abs)) continue
      try { rmSync(abs, { recursive: true, force: true }) } catch {}
    }
  }

  trigger() {
    if (!this.enabled || this.disposed) return
    const viteBin = path.join(this.cwd, 'node_modules', 'vite', 'bin', 'vite.js')
    if (!existsSync(viteBin)) return
    if (this.running) {
      this.queued = true
      return
    }
    const elapsed = Date.now() - this.lastStartedMs
    if (this.lastStartedMs > 0 && elapsed < this.throttleMs) {
      if (!this.timer) {
        this.timer = setTimeout(() => {
          this.timer = null
          this.trigger()
        }, this.throttleMs - elapsed)
        this.timer.unref?.()
      }
      return
    }
    this.startBuild(viteBin)
  }

  startBuild(viteBin) {
    if (this.disposed || this.running) return
    this.running = true
    this.queued = false
    this.lastStartedMs = Date.now()
    const gen = ++this.generation
    const tmpRel = `${LIVE_TMP_DIR}-${gen}`
    const tmpAbs = path.join(this.cwd, tmpRel)
    this.activeTmpDirs.add(tmpAbs)
    try {
      rmSync(tmpAbs, { recursive: true, force: true })
      mkdirSync(path.dirname(tmpAbs), { recursive: true })
    } catch {}

    let child
    try {
      child = spawn(
        process.execPath,
        [
          viteBin, 'build', '--mode', 'preview', '--base', './',
          '--outDir', tmpRel, '--emptyOutDir',
          '--configLoader', 'native', '--minify', 'false', '--logLevel', 'silent',
        ],
        {
          cwd: this.cwd,
          env: buildEnv(this.env, { ZHIYE_LOC_PLUGIN: '' }),
          stdio: 'ignore',
          detached: process.platform !== 'win32',
        },
      )
    } catch {
      this.activeTmpDirs.delete(tmpAbs)
      if (gen === this.generation) this.running = false
      return
    }

    this.child = child
    let timedOut = false
    const myKillTimer = setTimeout(() => {
      timedOut = true
      this.killChild(child)
    }, this.timeoutMs)
    myKillTimer.unref?.()
    this.killTimer = myKillTimer

    let settled = false
    const finish = (code) => {
      if (settled) return
      settled = true
      clearTimeout(myKillTimer)
      if (this.killTimer === myKillTimer) this.killTimer = null
      if (this.child === child) this.child = null
      const stale = this.disposed || gen !== this.generation
      if (!stale && !timedOut && code === 0 && swapLiveDraftDir(this.cwd, tmpRel)) {
        try { this.emit({ type: 'draft_ready' }) } catch {}
      } else {
        try { rmSync(tmpAbs, { recursive: true, force: true }) } catch {}
      }
      this.activeTmpDirs.delete(tmpAbs)
      // 仅当当前仍是本代构建时才重置 running 并拉起排队任务，防止过期子进程退出误覆盖新一轮构建状态
      if (gen === this.generation) {
        this.running = false
        if (!this.disposed && this.queued) {
          this.queued = false
          this.trigger()
        }
      }
    }

    child.once('error', () => finish(-1))
    child.once('close', (code) => finish(code ?? -1))
  }

  killChild(child) {
    if (!child) return
    try {
      if (process.platform !== 'win32' && child.pid) process.kill(-child.pid, 'SIGKILL')
      else child.kill('SIGKILL')
    } catch {
      try { child.kill('SIGKILL') } catch {}
    }
  }

  /** 取消进行中与排队的实时预览构建（verify / screenshot / browser_test / typecheck / bash / prompt 收尾 / abort 时调用）。 */
  cancel() {
    this.generation++
    this.queued = false
    if (this.timer) { clearTimeout(this.timer); this.timer = null }
    if (this.killTimer) { clearTimeout(this.killTimer); this.killTimer = null }
    const hadChild = Boolean(this.child)
    if (this.child) {
      const c = this.child
      this.child = null
      this.killChild(c)
    }
    this.running = false
    // 若无活跃子进程则立即清理历史残余 tmp 目录；有被杀子进程时交由其 close 回调独立清理对应代次的 tmpAbs，避免 rmSync 并发竞争
    if (!hadChild) this.cleanupStaleTmpDirs()
  }

  dispose() {
    this.disposed = true
    this.cancel()
    this.cleanupStaleTmpDirs()
    log('live draft builder disposed')
  }
}
