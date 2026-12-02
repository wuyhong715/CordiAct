import { timingSafeEqual, randomUUID } from 'node:crypto'
import { execFile } from 'node:child_process'
import { realpath, stat, readFile, writeFile, rename } from 'node:fs/promises'
import { createServer } from 'node:https'
import { promisify } from 'node:util'

const run = promisify(execFile)
const uuid = /^[\da-f]{8}(?:-[\da-f]{4}){3}-[\da-f]{12}$/i
const limit = 32000

class RequestError extends Error {
  constructor(status, message) {
    super(message)
    this.status = status
  }
}

function excerpt(value) {
  return String(value ?? '').slice(0, limit)
}

function toolInput(value) {
  return excerpt(JSON.stringify(value))
}

function transcriptItems(entry) {
  const content = entry.message?.content
  const blocks = typeof content === 'string' ? [{ type: 'text', text: content }] : content
  if (!Array.isArray(blocks)) return []
  return blocks.flatMap((block, index) => {
    const id = entry.uuid + ':' + index
    if (block.type === 'text') return [{ id, kind: entry.type.toUpperCase(), text: excerpt(block.text) }]
    if (block.type === 'tool_use') return [{ id, kind: 'TOOL', text: excerpt(block.name + ' ' + toolInput(block.input)) }]
    if (block.type === 'tool_result') return [{ id, kind: 'TOOL', text: toolInput(block.content) }]
    return []
  })
}

export async function createClaudeHost({ projects, token, sdk, tls, approvalsMs = 120000, modelIds = [], stateFile }) {
  if (typeof token !== 'string' || token.length < 32) throw new Error('Set a connection token of at least 32 characters')
  const agentEnvironment = { ...process.env }
  delete agentEnvironment.CORDIACT_CLAUDE_TOKEN
  const expected = Buffer.from('Bearer ' + token)
  const allowed = new Map()
  for (const project of projects) {
    const directory = await realpath(project.directory)
    if (!(await stat(directory)).isDirectory()) throw new Error('Invalid Claude project directory')
    const handedOff = new Set(project.handedOff ?? [])
    if ([...handedOff].some(id => !uuid.test(id))) throw new Error('Invalid Claude session ID in handoff list')
    if (allowed.has(directory)) throw new Error('Duplicate Claude project directory')
    allowed.set(directory, handedOff)
  }
  if (!allowed.size) throw new Error('Configure at least one project')
  const sessions = new Map()
  const optionsByProject = new Map()
  const pending = new Map()
  let saveChain = Promise.resolve()

  if (stateFile) {
    const saved = await readFile(stateFile, 'utf8').then(JSON.parse, error => {
      if (error.code === 'ENOENT') return []
      throw error
    })
    for (const entry of saved) {
      if (uuid.test(entry.id) && allowed.has(entry.directory)) {
        Object.assign(register(entry.id, entry.directory, entry.title, true, entry.saved),
          { managed: true, model: entry.model, plan: Boolean(entry.plan) })
      }
    }
  }

  function persist() {
    if (!stateFile) return Promise.resolve()
    const save = saveChain.catch(() => {}).then(async () => {
      const records = [...sessions.values()].filter(state => state.managed).map(state => ({
        id: state.id, directory: state.directory, title: state.title, saved: state.saved,
        model: state.model, plan: state.plan,
      }))
      const temporary = stateFile + '.' + randomUUID()
      await writeFile(temporary, JSON.stringify(records), { mode: 0o600, flag: 'wx' })
      await rename(temporary, stateFile)
    })
    saveChain = save
    return save
  }

  function register(id, directory, title, writable, saved = false) {
    const previous = sessions.get(id)
    if (previous) {
      if (previous.directory !== directory) throw new RequestError(409, 'Session belongs to another project')
      previous.saved ||= saved
      return previous
    }
    const state = { id, directory, title, writable, saved, items: new Map(), active: null, plan: false }
    sessions.set(id, state)
    return state
  }

  async function list() {
    const registered = new Set()
    for (const [dir, handedOff] of allowed) {
      for (const entry of await sdk.listSessions({ dir, limit: 100, includeWorktrees: false })) {
        if (!uuid.test(entry.sessionId) || entry.cwd !== dir || entry.archived) continue
        if (registered.has(entry.sessionId)) continue
        register(entry.sessionId, dir, entry.customTitle || entry.summary || 'Claude Code', handedOff.has(entry.sessionId), true)
        registered.add(entry.sessionId)
      }
    }
    return [...sessions.values()].map(state => metadata(state))
  }

  function metadata(state) {
    return { id: state.id, title: state.title, directory: state.directory, writable: state.writable, active: Boolean(state.active) }
  }

  async function snapshot(state) {
    const stored = state.history ?? (state.saved ? await sdk.getSessionMessages(state.id, { dir: state.directory }) : [])
    if (state.managed && state.history === undefined) state.history = stored.slice(-100)
    const items = new Map(stored.slice(-100).flatMap(transcriptItems).map(item => [item.id, item]))
    for (const [id, item] of state.items) items.set(id, item)
    const prompts = [...pending.values()].filter(entry => entry.state === state).map(entry => entry.card)
    return { session: { ...metadata(state), transcript: [...items.values()].slice(-120), pendingInteractions: prompts.length }, prompts }
  }

  function remember(state, item) {
    state.items.set(item.id, item)
    while (state.items.size > 120) state.items.delete(state.items.keys().next().value)
  }

  function settle(id, result) {
    const interaction = pending.get(id)
    if (!interaction) return
    pending.delete(id)
    clearTimeout(interaction.timer)
    interaction.signal.removeEventListener('abort', interaction.abort)
    interaction.resolve(result)
  }

  function ask(state, turn, name, input, options) {
    const denial = { behavior: 'deny', message: 'The approval ended on the host' }
    if (options.signal.aborted || state.active !== turn) return denial
    if (turn.plan && name !== 'AskUserQuestion') return denial
    const questions = name === 'AskUserQuestion' ? input.questions : undefined
    if (name === 'AskUserQuestion' && (!Array.isArray(questions) || !questions.length ||
      questions.some(q => typeof q.question !== 'string' || !Array.isArray(q.options)))) return denial
    const raw = JSON.stringify(input)
    if (raw.length > limit) return denial
    const id = randomUUID()
    const card = {
      id, title: excerpt(name), details: raw, canApprove: !questions,
      questions: questions?.map((q, i) => ({
        id: String(i), text: excerpt(q.question), options: q.options.map(option => excerpt(option.label)),
        multiple: Boolean(q.multiSelect),
      })) ?? [],
    }
    return new Promise(resolve => {
      const abort = () => settle(id, denial)
      const timer = setTimeout(abort, approvalsMs)
      pending.set(id, { state, turn, card, input, resolve, abort, timer, signal: options.signal })
      options.signal.addEventListener('abort', abort, { once: true })
    })
  }

  function start(state, text) {
    if (state.active) throw new RequestError(409, 'A Claude turn is already active')
    const controller = new AbortController()
    const turn = { controller, plan: state.plan }
    state.active = turn
    const query = sdk.query({
      prompt: text,
      options: {
        cwd: state.directory,
        env: agentEnvironment,
        ...(state.saved ? { resume: state.id } : { sessionId: state.id }),
        ...(state.model ? { model: state.model } : {}),
        persistSession: true,
        includePartialMessages: true,
        tools: { type: 'preset', preset: 'claude_code' },
        permissionMode: state.plan ? 'plan' : 'default',
        settingSources: [],
        abortController: controller,
        canUseTool: (name, input, options) => ask(state, turn, name, input, options),
      },
    })
    turn.query = query
    void (async () => {
      const parts = new Map()
      const partialId = randomUUID()
      try {
        if (typeof query.supportedModels === 'function') {
          void query.supportedModels().then(models => optionsByProject.set(state.directory, models
            .filter(model => typeof model.value === 'string')
            .map(model => ({ id: model.value, title: model.displayName || model.value })))).catch(() => {})
        }
        for await (const event of query) {
          if (event.session_id && event.session_id !== state.id) throw new Error('Unexpected SDK session')
          if (event.type === 'stream_event' && !event.parent_tool_use_id) {
            const frame = event.event
            if (frame.type === 'message_start') parts.clear()
            if (frame.type === 'content_block_start' && frame.content_block.type === 'text') {
              parts.set(frame.index, excerpt(frame.content_block.text))
            }
            if (frame.type === 'content_block_delta' && frame.delta.type === 'text_delta') {
              parts.set(frame.index, excerpt((parts.get(frame.index) ?? '') + frame.delta.text))
              remember(state, { id: partialId, kind: 'ASSISTANT', text: excerpt([...parts.values()].join('')) })
            }
          }
          if (event.type === 'assistant' || event.type === 'user') {
            if (event.type === 'assistant' && !event.parent_tool_use_id) state.items.delete(partialId)
            state.saved = true
            transcriptItems(event).forEach(item => remember(state, item))
          }
          if (event.type === 'result') {
            state.saved = true
            remember(state, { id: event.uuid, kind: 'STATUS', text: event.is_error ? 'Claude 回合失败' : 'Claude 回合已结束' })
          }
        }
      } catch {
        remember(state, { id: randomUUID(), kind: 'STATUS', text: controller.signal.aborted ? 'Claude 回合已中断' : 'Claude 回合失败，宿主未返回完整结果' })
      } finally {
        state.items.delete(partialId)
        query.close?.()
        for (const [id, entry] of pending) if (entry.turn === turn) entry.abort()
        state.active = null
        await persist().catch(() => {})
      }
    })()
  }

  async function body(request) {
    let size = 0
    const chunks = []
    for await (const chunk of request) {
      size += chunk.length
      if (size > 131072) throw new RequestError(413, 'Request too large')
      chunks.push(chunk)
    }
    try { return JSON.parse(Buffer.concat(chunks).toString()) }
    catch { throw new RequestError(400, 'Invalid JSON') }
  }

  async function dispatch(request) {
    const actual = Buffer.from(request.headers.authorization ?? '')
    if (actual.length !== expected.length || !timingSafeEqual(actual, expected)) throw new RequestError(401, 'Authentication required')
    const [path, id, action, extra] = (request.url ?? '').split('/').slice(1)
    if (path === 'health' && !id && request.method === 'GET') return { version: 1 }
    if (path !== 'sessions' || extra || (id && !uuid.test(id))) throw new RequestError(404, 'Unknown route')
    if (!id && request.method === 'GET') return { sessions: await list() }
    if (!id && request.method === 'POST') {
      const { directory } = await body(request)
      const dir = directory || (allowed.size === 1 ? allowed.keys().next().value : null)
      if (typeof dir !== 'string' || !allowed.has(dir)) throw new RequestError(403, 'Choose a configured project directory')
      const state = register(randomUUID(), dir, 'Claude Code', true)
      state.managed = true
      try { await persist() } catch (error) { sessions.delete(state.id); throw error }
      return metadata(state)
    }
    const state = sessions.get(id)
    if (!state) throw new RequestError(404, 'Unknown session')
    if (request.method === 'GET') {
      if (!action) return snapshot(state)
      if (action === 'models') return { models: optionsByProject.get(state.directory) ?? modelIds.map(id => ({ id, title: id })) }
      if (action === 'diff') {
        try {
          const { stdout } = await run('/usr/bin/git', ['--no-optional-locks', '-c', 'core.fsmonitor=false', 'diff', '--no-ext-diff', '--no-textconv', 'HEAD', '--', '.'], {
            cwd: state.directory, maxBuffer: 128 * 1024, timeout: 10000,
          })
          return { diff: excerpt(stdout) || '宿主 Git 未报告已跟踪文件的改动' }
        } catch { throw new RequestError(409, '宿主无法读取此项目的 Git 差异') }
      }
    }
    if (request.method !== 'POST' || !state.writable) throw new RequestError(403, 'This session is read-only')
    const input = await body(request)
    if (action === 'send') {
      if (typeof input.text !== 'string' || !input.text.trim() || input.text.length > limit) throw new RequestError(400, 'Invalid message')
      try { start(state, input.text) } catch (error) {
        if (!(error instanceof RequestError)) state.active = null
        throw error
      }
      return {}
    }
    if (action === 'stop') {
      if (!state.active) throw new RequestError(409, 'No active turn')
      state.active.controller.abort()
      return {}
    }
    if (action === 'fork') {
      const forked = await sdk.forkSession(state.id, { dir: state.directory })
      const child = register(forked.sessionId, state.directory, `${state.title} (fork)`, true, true)
      child.managed = true
      await persist()
      return metadata(child)
    }
    if (action === 'reply') {
      const interaction = pending.get(input.id)
      if (!interaction || interaction.state !== state || interaction.turn !== state.active) throw new RequestError(409, 'Interaction expired')
      const { card, input: args } = interaction
      if (card.questions.length) {
        const answers = {}
        for (const q of card.questions) {
          const values = input.answers?.[q.id]
          if (!Array.isArray(values) || !values.length || (!q.multiple && values.length !== 1) ||
            values.some(value => typeof value !== 'string' || !value.trim() || value.length > 4096)) throw new RequestError(400, 'Answer all questions')
          answers[q.text] = values.join(', ')
        }
        settle(input.id, { behavior: 'allow', updatedInput: { ...args, answers } })
      } else {
        if (typeof input.allow !== 'boolean') throw new RequestError(400, 'Approval decision is required')
        settle(input.id, input.allow ? { behavior: 'allow', updatedInput: args } : { behavior: 'deny', message: 'User declined' })
      }
      return {}
    }
    if (state.active) throw new RequestError(409, 'Wait for the active turn')
    if (action === 'plan' && typeof input.enabled === 'boolean') {
      state.plan = input.enabled
      await persist()
      return { plan: state.plan }
    }
    if (action === 'model') {
      const known = optionsByProject.get(state.directory)?.map(model => model.id) ?? modelIds
      if (!known.includes(input.model)) throw new RequestError(400, 'Choose a model offered by the host')
      state.model = input.model
      await persist()
      return {}
    }
    throw new RequestError(404, 'Unknown session action')
  }

  return createServer(tls, (request, response) => {
    void dispatch(request).then(value => {
      response.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      response.end(JSON.stringify(value))
    }, error => {
      const status = error instanceof RequestError ? error.status : 500
      response.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' })
      response.end(JSON.stringify({ error: status === 500 ? 'Claude host request failed' : error.message }))
    })
  })
}
