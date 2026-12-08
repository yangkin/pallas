// Pi 会话封装：init / prompt / abort。
import { mkdirSync, writeFileSync, existsSync, readFileSync } from 'node:fs'
import path from 'node:path'
import {
  createAgentSession,
  DefaultResourceLoader,
  ModelRuntime,
  SessionManager,
  SettingsManager,
} from '@earendil-works/pi-coding-agent'
import { createGuardExtension } from './guard.mjs'
import { CLOUD_USAGE, systemPrompt } from './prompts.mjs'
import { createConfirmExtension, createScreenshotExtension, createTodoExtension, snapshotBefore, stepDetail, toolSummary, ThinkingStream } from './steps.mjs'
import { createLineNumberedReadTool, createMultiEditExtension, createSearchExtension, createServiceInspectExtension, createVerifyExtension } from './tools.mjs'
import { createBrowserTestExtension } from './browser-test.mjs'
import { createEndpointTestExtension } from './endpoint-test.mjs'
import { createCodeIntelExtension, hasSourceInspectSnapshot } from './code-intel.mjs'
import { createPackageInstallExtension } from './package-installer.mjs'
import { createBitableInspectExtension, createMcpBridgeExtension, hasBitableConnectors, readMcpCatalog } from './mcp-bridge.mjs'
import { createBoundedBashTool } from './safe-bash.mjs'
import { LiveDraftBuilder } from './live-preview.mjs'

export { toolSummary }
import { emitEvent, log, RunnerError, classifyError } from './util.mjs'

/** 默认上下文窗口上限（220k）：防止 1M 窗口迟迟不压缩导致单任务烧光周配额；可通过 ZHIYE_MODEL_CONTEXT_WINDOW 显式覆盖 */
export const DEFAULT_MAX_CONTEXT_WINDOW = 220_000

/** 计算生效上下文窗口：优先显式配置，否则把超大模型窗口自动钳制到 220k，小窗口模型保持原值 */
export function resolveEffectiveContextWindow(modelContextWindow, explicitWindow = 0, cap = DEFAULT_MAX_CONTEXT_WINDOW) {
  const exp = Number(explicitWindow || 0)
  if (Number.isFinite(exp) && exp > 0) return exp
  const base = Number(modelContextWindow || 0)
  if (!Number.isFinite(base) || base <= 0) return cap
  return Math.min(base, cap)
}

/**
 * 根据项目形态与环境上下文动态裁剪暴露给会话的工具清单，避免给静态页/技能包/无数据源项目塞入无关工具。
 */
export function selectToolsForSession({ projectKind = 'template', agentDir = '', env = process.env } = {}) {
  const isSkill = projectKind === 'skill'
  const isScript = projectKind === 'script'
  const isStatic = projectKind === 'static'
  const isService = projectKind === 'service'
  const hasMcp = Boolean(agentDir) && readMcpCatalog(agentDir).length > 0
  const hasBitable = !isSkill && Boolean(agentDir) && hasBitableConnectors(agentDir)
  const hasSources = !isSkill && Boolean(agentDir) && hasSourceInspectSnapshot(agentDir)
  const enableTypecheck = !isSkill
  const enableSymbols = !isSkill && !isScript
  const withBrowser = ['template', 'vue', 'static', 'vite', 'service'].includes(projectKind)
  const withShot = ['template', 'vue', 'static', 'vite', 'service'].includes(projectKind)
  // 网络隔离的离线沙箱（ZHIYE_ALLOW_NET=0）默认不暴露 install_package，避免反复 90s 超时卡死
  const sandboxOffline = env?.ZHIYE_ALLOW_NET === '0'
  const withPkg = !sandboxOffline && ['template', 'vue', 'vite', 'service'].includes(projectKind)
  const tools = [
    'read', 'write', 'edit', 'multi_edit', 'bash', 'todo_write', 'find_files', 'grep_files',
    ...(enableTypecheck ? ['typecheck_diagnostics'] : []),
    ...(enableSymbols ? ['code_symbols'] : []),
    ...(hasSources ? ['inspect_source'] : []),
    ...(hasBitable ? ['inspect_bitable'] : []),
    ...(hasMcp ? ['mcp_list', 'mcp_call'] : []),
    'verify_app',
    ...(isSkill ? [] : ['request_confirm']),
    ...(withBrowser ? ['browser_test'] : []),
    ...(withShot ? ['screenshot'] : []),
    ...(withPkg ? ['install_package'] : []),
    ...(isService ? ['test_endpoint', 'service_runtime_inspect'] : []),
  ]
  return {
    tools,
    flags: { isSkill, isScript, isStatic, isService, hasMcp, hasBitable, hasSources, enableTypecheck, enableSymbols, withBrowser, withShot, withPkg },
  }
}

/** 统一判定工具调用是否成功：覆盖 isError 以及 detail.ok / result.details.ok 显式返回 false 的自检/测试工具。 */
export function computeToolOk(isError, detail, result) {
  if (isError) return false
  if (detail && typeof detail.ok === 'boolean' && !detail.ok) return false
  if (typeof result?.details?.ok === 'boolean' && !result.details.ok) return false
  return true
}

export const THINKING = {
  off: 'off',
  minimal: 'minimal',
  low: 'low',
  medium: 'medium',
  high: 'high',
  xhigh: 'high',
  max: 'high',
}

/** 计算生效思考档位：保留 medium 不再错误拉高到 high；MODIFY 精确修改在 medium 下使用 low 以提速。 */
export function resolveThinkingLevel(requested, { isModify = false } = {}) {
  const key = String(requested || '').trim().toLowerCase()
  const mapped = THINKING[key] || 'low'
  if (isModify && key === 'medium') return 'low'
  return mapped
}

export const PRUNED_IMAGE_PLACEHOLDER = '[早期截图已省略以节省上下文]'

function isImageContentPart(part) {
  return Boolean(part && typeof part === 'object' && (part.type === 'image' || part.type === 'image_url'))
}

/**
 * 裁剪对话上下文中的早期 base64 截图：
 * - 仅保留最近 keepLatest 条非用户消息（toolResult / tool / assistant）里的图片块；
 * - 更早的图片块替换为紧凑文本占位 `[早期截图已省略以节省上下文]`；
 * - 用户上传的图片（role === 'user'）保持原样不被删除。
 * 纯函数，不修改入参数组及消息对象。
 */
export function pruneOldImages(messages, keepLatest = 2) {
  if (!Array.isArray(messages) || messages.length === 0) return messages
  const keep = Math.max(0, Number.isFinite(Number(keepLatest)) ? Math.floor(Number(keepLatest)) : 2)
  const candidateIndices = []
  for (let i = 0; i < messages.length; i++) {
    const msg = messages[i]
    if (!msg || msg.role === 'user' || !Array.isArray(msg.content)) continue
    if (msg.content.some(isImageContentPart)) candidateIndices.push(i)
  }
  if (candidateIndices.length <= keep) return messages
  const keepSet = new Set(keep > 0 ? candidateIndices.slice(-keep) : [])
  let changed = false
  const out = messages.map((msg, idx) => {
    if (keepSet.has(idx) || !msg || msg.role === 'user' || !Array.isArray(msg.content)) return msg
    if (!msg.content.some(isImageContentPart)) return msg
    changed = true
    const nextContent = msg.content.map((part) => (
      isImageContentPart(part)
        ? { type: 'text', text: PRUNED_IMAGE_PLACEHOLDER }
        : part
    ))
    return { ...msg, content: nextContent }
  })
  return changed ? out : messages
}

/** Pi 内联扩展：每次请求模型前通过 context 事件剥离早期工具截图，避免上下文被旧 base64 图片撑爆。 */
export function createContextPruneExtension({ keepLatest = 2 } = {}) {
  return (pi) => {
    pi.on('context', (event) => {
      const pruned = pruneOldImages(event.messages, keepLatest)
      if (pruned !== event.messages) return { messages: pruned }
      return undefined
    })
  }
}

/**
 * 写 agentDir/models.json：把 provider 的 baseUrl 改为网关地址（保留已有内容）。
 * model 传入时整条覆盖内置模型定义（用于改 contextWindow），所以必须是完整定义，缺字段会退回默认值。
 */
export function writeModelsJson(agentDir, provider, baseUrl, model) {
  const file = path.join(agentDir, 'models.json')
  let cfg = {}
  try { cfg = JSON.parse(readFileSync(file, 'utf8')) } catch {}
  cfg.providers = cfg.providers || {}
  cfg.providers[provider] = { ...(cfg.providers[provider] || {}), baseUrl }
  if (model) cfg.providers[provider].models = [model]
  writeFileSync(file, JSON.stringify(cfg, null, 2))
}

/**
 * 模型定义里的运行时字段（provider / baseUrl）写进 models.json 会互相打架，剥掉后再落盘。
 * 深拷贝一份，避免改动传入的内置定义。
 */
export function stripRuntimeFields(model) {
  const { provider: _provider, baseUrl: _baseUrl, ...definition } = JSON.parse(JSON.stringify(model))
  return definition
}

/**
 * 解析 ZHIYE_MODEL_DEF：一整条自定义模型定义（JSON），用于上游模型不在 Pi 内置清单里的情况
 * （例如公司中转的 Coding-Infra-pd-router/... 路由名）。未配置时返回 null；配置但不合法直接报错，
 * 防止悄悄退回内置默认定义（maxTokens / reasoning 静默丢失）。
 */
export function modelDefFromEnv(raw) {
  if (!raw || !raw.trim()) return null
  let def
  try { def = JSON.parse(raw) } catch {
    throw new RunnerError('BAD_REQUEST', 'ZHIYE_MODEL_DEF 不是合法 JSON')
  }
  if (!def || typeof def.id !== 'string' || typeof def.api !== 'string')
    throw new RunnerError('BAD_REQUEST', 'ZHIYE_MODEL_DEF 必须是含 id / api 的模型定义')
  return stripRuntimeFields(def)
}

/**
 * 把模型定义里的 contextWindow 改成 want。
 * models.json 的自定义条目会整体替换内置定义，所以先拷一份内置定义再改这一个字段，
 * 否则 reasoning / maxTokens / thinkingLevelMap 会退回默认值（推理和思考档位会一起丢）。
 */
export function contextWindowOverride(model, want) {
  return { ...stripRuntimeFields(model), contextWindow: want }
}

function extractUserMessageText(message) {
  if (!message) return ''
  if (typeof message.content === 'string') return message.content
  if (Array.isArray(message.content)) {
    return message.content
      .filter((c) => c && c.type === 'text' && typeof c.text === 'string')
      .map((c) => c.text)
      .join('')
  }
  return ''
}

export class Agent {
  constructor() {
    this.toolState = new Map()
    this.session = null
    this.running = null
    this.abortRequested = false
    this.confirmWaiters = new Map()
    this.livePreview = null
    this.pendingSteers = []
  }

  async init(cmd, { cwd, env = process.env }) {
    if (this.session) throw new RunnerError('BAD_STATE', '会话已经初始化')
    const agentDir = cmd.agentDir
    if (!agentDir || typeof agentDir !== 'string') throw new RunnerError('BAD_REQUEST', '缺少 agentDir')
    const provider = cmd.model?.provider || 'kimi-coding'
    const modelId = cmd.model?.id || 'kimi-for-coding'
    this.projectKind = cmd.projectKind || 'template'
    this.isModify = Boolean(cmd.isModify)
    this.maxTurns = Number(cmd.maxTurns) > 0 ? Number(cmd.maxTurns) : 60
    this.cwd = cwd
    this.thinking = new ThinkingStream({ cwd, emit: emitEvent })
    this.livePreview = new LiveDraftBuilder({ cwd, projectKind: this.projectKind, env, emit: emitEvent })
    const gateway = env.ZHIYE_GATEWAY_URL
    const token = env.ZHIYE_TASK_TOKEN
    if (!gateway) throw new RunnerError('BAD_REQUEST', '缺少环境变量 ZHIYE_GATEWAY_URL')
    if (!token) throw new RunnerError('BAD_REQUEST', '缺少环境变量 ZHIYE_TASK_TOKEN')

    mkdirSync(agentDir, { recursive: true })
    const sessionsDir = path.join(agentDir, 'sessions')
    mkdirSync(sessionsDir, { recursive: true })
    writeModelsJson(agentDir, provider, gateway)
    // 自定义模型定义（ZHIYE_MODEL_DEF）：上游模型名不在 Pi 内置清单时整条覆写 providers[provider].models
    const customDef = modelDefFromEnv(env.ZHIYE_MODEL_DEF)
    if (customDef) writeModelsJson(agentDir, provider, gateway, customDef)

    const createRuntime = () => ModelRuntime.create({ authPath: path.join(agentDir, 'auth.json'), modelsPath: path.join(agentDir, 'models.json') })
    let modelRuntime = await createRuntime()
    await modelRuntime.setRuntimeApiKey(provider, token)
    let model = modelRuntime.getModel(provider, modelId)
    if (!model) throw new RunnerError('BAD_REQUEST', `找不到模型 ${provider}/${modelId}`)
    // 默认将超大上下文窗口（如 1M）自动压缩到 220k，让 Pi 更早触发上下文压缩控制单任务 Token 消耗；
    // 仍支持通过 ZHIYE_MODEL_CONTEXT_WINDOW 或 init 命令里的 model.contextWindow 显式覆盖
    const explicitContext = Number(cmd.model?.contextWindow || env.ZHIYE_MODEL_CONTEXT_WINDOW || 0)
    const wantContext = resolveEffectiveContextWindow(model.contextWindow, explicitContext)
    if (wantContext > 0 && wantContext !== model.contextWindow) {
      writeModelsJson(agentDir, provider, gateway, contextWindowOverride(model, wantContext))
      modelRuntime = await createRuntime()
      await modelRuntime.setRuntimeApiKey(provider, token)
      model = modelRuntime.getModel(provider, modelId)
      if (!model) throw new RunnerError('INTERNAL', `改上下文窗口后找不到模型 ${provider}/${modelId}`)
    }
    log(`model ${model.provider}/${model.id} api=${model.api} baseUrl=${model.baseUrl} context=${model.contextWindow} maxTokens=${model.maxTokens}`)

    const settingsManager = SettingsManager.inMemory({
      compaction: { enabled: true },
      retry: { enabled: true, maxRetries: 3 },
      enableInstallTelemetry: false,
      enableAnalytics: false,
      cacheWarming: 'off',
      quietStartup: true,
    })
    const { tools: activeTools, flags } = selectToolsForSession({ projectKind: this.projectKind, agentDir, env })
    const { isService, hasMcp, hasBitable, hasSources, enableTypecheck, enableSymbols, withBrowser, withShot, withPkg } = flags
    const needCodeIntel = enableTypecheck || enableSymbols || hasSources
    const extensionFactories = [
      { name: 'zhiye-guard', factory: createGuardExtension({ cwd, projectKind: this.projectKind, agentDir, log }) },
      { name: 'zhiye-context-prune', factory: createContextPruneExtension({ keepLatest: 2 }) },
      { name: 'zhiye-todo', factory: createTodoExtension({ cwd, onTodo: (items) => this.onTodo(items) }) },
      { name: 'zhiye-confirm', factory: createConfirmExtension({ emit: emitEvent, waiters: this.confirmWaiters, projectKind: this.projectKind, onAccepted: () => '云服务用法：\n' + CLOUD_USAGE }) },
      { name: 'zhiye-search', factory: createSearchExtension({ cwd }) },
      { name: 'zhiye-multi-edit', factory: createMultiEditExtension({ cwd, projectKind: this.projectKind, agentDir }) },
      ...(needCodeIntel ? [{
        name: 'zhiye-code-intel',
        factory: createCodeIntelExtension({
          cwd,
          projectKind: this.projectKind,
          agentDir,
          env,
          enableTypecheck,
          enableSymbols,
          enableInspectSource: hasSources,
        }),
      }] : []),
      ...(hasBitable ? [{ name: 'zhiye-bitable', factory: createBitableInspectExtension({ agentDir, env }) }] : []),
      ...(hasMcp ? [{ name: 'zhiye-mcp', factory: createMcpBridgeExtension({ agentDir, env }) }] : []),
      { name: 'zhiye-verify', factory: createVerifyExtension({ cwd, projectKind: this.projectKind, env }) },
      ...(withBrowser ? [{ name: 'zhiye-browser-test', factory: createBrowserTestExtension({ cwd, projectKind: this.projectKind, env }) }] : []),
      ...(withShot ? [{ name: 'zhiye-screenshot', factory: createScreenshotExtension({ cwd, projectKind: this.projectKind, env }) }] : []),
      ...(withPkg ? [{ name: 'zhiye-pkg-install', factory: createPackageInstallExtension({ cwd, projectKind: this.projectKind, env }) }] : []),
      ...(isService ? [
        { name: 'zhiye-endpoint-test', factory: createEndpointTestExtension({ cwd, projectKind: this.projectKind, env }) },
        { name: 'zhiye-service-inspect', factory: createServiceInspectExtension({ agentDir }) },
      ] : []),
    ]
    const allowedExtPaths = new Set(extensionFactories.map((e) => `<inline:${e.name}>`))
    const resourceLoader = new DefaultResourceLoader({
      cwd,
      agentDir,
      settingsManager,
      noExtensions: true,
      noSkills: true,
      noPromptTemplates: true,
      noThemes: true,
      noContextFiles: true,
      disabledBuiltinExtensions: ['mcp'],
      systemPrompt: systemPrompt(this.projectKind, cmd.cloudEnabled, this.isModify),
      extensionFactories,
      // 只保留织页自己的内联扩展，防止任何发现机制带进别的扩展
      extensionsOverride: (base) => ({ ...base, extensions: base.extensions.filter((e) => allowedExtPaths.has(e.path)) }),
      skillsOverride: () => ({ skills: [], diagnostics: [] }),
      promptsOverride: () => ({ prompts: [], diagnostics: [] }),
      agentsFilesOverride: () => ({ agentsFiles: [] }),
      appendSystemPromptOverride: () => [],
    })
    await resourceLoader.reload()
    const exts = resourceLoader.getExtensions()
    if (exts.errors.length) log('extension errors', exts.errors)
    if (exts.extensions.length !== extensionFactories.length) throw new RunnerError('INTERNAL', `Pallas 扩展加载失败（${exts.extensions.length}/${extensionFactories.length}）`)

    let sessionManager
    if (cmd.sessionFile) {
      if (!existsSync(cmd.sessionFile)) throw new RunnerError('BAD_REQUEST', `会话文件不存在：${cmd.sessionFile}`)
      sessionManager = SessionManager.open(cmd.sessionFile, sessionsDir, cwd)
    } else {
      sessionManager = SessionManager.create(cwd, sessionsDir)
    }

    const { session } = await createAgentSession({
      cwd,
      agentDir,
      model,
      thinkingLevel: resolveThinkingLevel(cmd.thinking, { isModify: this.isModify }),
      modelRuntime,
      resourceLoader,
      customTools: [createBoundedBashTool(cwd, { env }), createLineNumberedReadTool(cwd)],
      tools: activeTools,
      sessionManager,
      settingsManager,
    })
    this.session = session
    session.subscribe((e) => this.onEvent(e))
    log(`session ${session.sessionId} file=${session.sessionFile} tools=${session.getActiveToolNames().join(',')}`)
    return { sessionFile: session.sessionFile }
  }

  onEvent(e) {
    const st = this.running
    switch (e.type) {
      case 'turn_start':
        if (!st) return
        st.turns++
        emitEvent({ type: 'turn', n: st.turns })
        if (st.turns > this.maxTurns && !st.maxTurnsHit) {
          st.maxTurnsHit = true
          log(`max turns ${this.maxTurns} reached, aborting`)
          this.session.abort().catch(() => {})
        }
        break
      case 'message_start': {
        // 仅当 Pi agent-loop 真正从 steeringQueue 取出该 user 消息并即将送入模型回合时，才上报 steer_applied 消费回执
        if (st && e.message?.role === 'user') {
          if (!st.initialPromptConsumed) {
            st.initialPromptConsumed = true
            break
          }
          if (this.pendingSteers.length > 0) {
            const msgText = extractUserMessageText(e.message)
            let idx = this.pendingSteers.findIndex((p) => p.text === msgText)
            if (idx < 0 && msgText) {
              const trimmed = msgText.trim()
              idx = this.pendingSteers.findIndex((p) => p.text.trim() === trimmed)
            }
            if (idx >= 0) {
              const [consumed] = this.pendingSteers.splice(idx, 1)
              log(`steer${consumed.steerId ? `(${consumed.steerId})` : ''} consumed on turn ${st.turns}`)
              emitEvent({
                type: 'steer_applied',
                ...(consumed.steerId ? { steerId: consumed.steerId } : {}),
                text: consumed.text,
                status: 'consumed',
                deliveryStatus: 'applied_current_turn',
              })
            }
          }
        }
        break
      }
      case 'message_update': {
        const ae = e.assistantMessageEvent
        if (ae?.type === 'text_delta' && ae.delta) {
          // 正文开始前先冲刷并结束未收尾的思考块，避免延迟刷新的思考气泡把一句话截成两半
          this.thinking.end()
          emitEvent({ type: 'agent_text', delta: ae.delta })
        } else if (ae?.type === 'thinking_start') this.thinking.start()
        else if (ae?.type === 'thinking_delta') this.thinking.delta(ae.delta)
        else if (ae?.type === 'thinking_end') this.thinking.end()
        break
      }
      case 'message_end':
        this.thinking.end() // 中途出错或被停止时也收尾
        break
      case 'tool_execution_start': {
        if (
          e.toolName === 'verify_app'
          || e.toolName === 'screenshot'
          || e.toolName === 'browser_test'
          || e.toolName === 'typecheck_diagnostics'
          || e.toolName === 'bash'
        ) {
          this.livePreview?.cancel()
        }
        let snap = null
        try { snap = snapshotBefore(this.cwd, e.toolName, e.args) } catch (err) { log('snapshot failed', err) }
        this.toolState.set(e.toolCallId, { args: e.args || {}, snap })
        emitEvent({ type: 'tool', id: e.toolCallId, name: e.toolName, summary: toolSummary(this.cwd, e.toolName, e.args || {}, { created: snap ? !snap.existed : undefined }), state: 'start' })
        break
      }
      case 'tool_execution_end': {
        const ts = this.toolState.get(e.toolCallId) || { args: {}, snap: null }
        this.toolState.delete(e.toolCallId)
        let detail = null, counts = ''
        try { ({ detail, counts } = stepDetail(this.cwd, e.toolName, ts.args, ts.snap, e.result, e.isError)) } catch (err) { log('step detail failed', err) }
        const summary = toolSummary(this.cwd, e.toolName, ts.args, { created: ts.snap ? !ts.snap.existed : undefined }) + counts
        const toolOk = computeToolOk(e.isError, detail, e.result)
        emitEvent({ type: 'tool', id: e.toolCallId, name: e.toolName, summary, state: 'end', ok: toolOk, ...(detail ? { detail } : {}) })
        if (toolOk && (e.toolName === 'write' || e.toolName === 'edit' || e.toolName === 'multi_edit')) {
          this.livePreview?.trigger()
        }
        break
      }
      case 'auto_retry_start':
        log(`auto retry ${e.attempt}/${e.maxAttempts}: ${e.errorMessage}`)
        break
      case 'agent_settled':
        if (st) st.settledAborted = e.aborted
        break
      default:
    }
  }

  async prompt(cmd) {
    if (!this.session) throw new RunnerError('BAD_STATE', '请先执行 init')
    if (typeof cmd.text !== 'string' || !cmd.text.trim()) throw new RunnerError('BAD_REQUEST', '缺少指令文字 text')
    const st = { turns: 0, maxTurnsHit: false, settledAborted: false, initialPromptConsumed: false }
    this.running = st
    this.pendingSteers = []
    this.abortRequested = false
    const before = this.session.messages.length
    try {
      await this.session.prompt(cmd.text)
    } catch (e) {
      if (!this.abortRequested) throw new RunnerError(classifyError(e.message), `模型调用失败：${e.message}`)
    } finally {
      this.livePreview?.cancel()
      this.pendingSteers = []
      this.running = null
    }
    const msgs = this.session.messages.slice(before)
    const lastAssistant = [...msgs].reverse().find((m) => m.role === 'assistant')
    const aborted = this.abortRequested || (!st.maxTurnsHit && (st.settledAborted || lastAssistant?.stopReason === 'aborted'))
    if (!aborted && !st.maxTurnsHit && lastAssistant?.stopReason === 'error') {
      const m = lastAssistant.errorMessage || '未知错误'
      throw new RunnerError(classifyError(m), `模型调用失败：${m}`, { turns: st.turns })
    }
    let text = ''
    if (lastAssistant && Array.isArray(lastAssistant.content)) text = lastAssistant.content.filter((c) => c.type === 'text').map((c) => c.text).join('').trim()
    return {
      text,
      turns: st.turns,
      aborted,
      // 结构化错误码：服务端据此提示「需求太大、已保留进度」，不要当成模型故障
      error: st.maxTurnsHit ? { code: 'TURN_LIMIT', message: `超过最大轮数 ${this.maxTurns}，已停止` } : null,
    }
  }

  onTodo(items) {
    emitEvent({ type: 'todo', items })
  }

  /** 运行中追加用户要求：仅排队进入 Pi steeringQueue，绝不在入队时提前上报 steer_applied；真正消费时由 onEvent('message_start') 上报 */
  async steer(cmd) {
    if (!this.session) throw new RunnerError('BAD_STATE', '请先执行 init')
    if (typeof cmd.text !== 'string' || !cmd.text.trim()) throw new RunnerError('BAD_REQUEST', '缺少追加内容 text')
    if (!this.running) throw new RunnerError('BAD_STATE', '当前没有正在运行的 prompt')
    const steerId = typeof cmd.steerId === 'string' && cmd.steerId.trim() ? cmd.steerId.trim() : undefined
    const entry = { steerId, text: cmd.text, queuedAt: Date.now() }
    this.pendingSteers.push(entry)
    let status
    try {
      status = await this.session.steer(cmd.text)
    } catch (err) {
      const idx = this.pendingSteers.indexOf(entry)
      if (idx >= 0) this.pendingSteers.splice(idx, 1)
      throw err
    }
    log(`steer${steerId ? `(${steerId})` : ''} queued → ${status}`)
    return { status: 'received', ...(steerId ? { steerId } : {}) }
  }

  /** 平台转来的用户选择（确认卡）：{ confirmId, accept, note? }（id 字段是命令自己的编号） */
  confirm(cmd) {
    const w = this.confirmWaiters.get(cmd?.confirmId)
    if (!w) throw new RunnerError('BAD_STATE', '没有等待中的确认：' + cmd?.confirmId)
    w({ accept: !!cmd.accept, note: typeof cmd.note === 'string' ? cmd.note.slice(0, 2000) : '' })
    return {}
  }

  cancelLivePreview() {
    this.livePreview?.cancel()
  }

  async abort() {
    this.abortRequested = true
    this.livePreview?.cancel()
    if (this.session) await this.session.abort()
  }

  get busy() { return !!this.running }

  dispose() {
    try { this.livePreview?.dispose() } catch {}
    this.livePreview = null
    try { this.session?.dispose() } catch {}
    this.session = null
  }
}
