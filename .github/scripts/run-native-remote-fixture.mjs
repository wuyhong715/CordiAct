// Launch a pinned upstream Host with a deterministic, loopback-only model.
import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join, resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'

const [kind, executable] = process.argv.slice(2)
if (!['CODEX', 'DEEPSEEK_HARNESS'].includes(kind) || !executable) {
  throw new Error('Usage: node run-native-remote-fixture.mjs CODEX|DEEPSEEK_HARNESS <built upstream entry>')
}
const repository = process.cwd()
const binary = resolve(executable)
const root = await mkdtemp(join(tmpdir(), 'cordiact-native-remote-'))
const work = join(root, 'workspace')
const hostHome = join(root, 'host')
await Promise.all([mkdir(work), mkdir(hostHome)])

const env = { ...process.env }
for (const key of ['HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'http_proxy', 'https_proxy', 'all_proxy']) {
  delete env[key]
}
env.NO_PROXY = '127.0.0.1'

const question = { id: 'format', question: 'Which format?', options: [{ label: 'CSV' }, { label: 'JSON' }] }
const codexTool = {
  type: 'function_call', call_id: 'fixture-call', name: 'exec_command',
  arguments: JSON.stringify({
    cmd: 'printf fixture', sandbox_permissions: 'require_escalated', justification: 'Run a fixture command',
  }),
}
const assistant = { type: 'message', role: 'assistant', id: 'fixture-message',
  content: [{ type: 'output_text', text: 'fixture completed' }] }

function sse(events) {
  return events.map(event => `event: ${event.type}\ndata: ${JSON.stringify(event)}\n\n`).join('')
}

function codexStream(body) {
  const fixture = body.includes('CordiAct protocol fixture') && !body.includes('function_call_output')
  return sse([
    { type: 'response.created', response: { id: 'fixture-response' } },
    { type: 'response.output_item.done', item: fixture ? codexTool : assistant },
    { type: 'response.completed', response: { id: 'fixture-response' } },
  ])
}

function harnessStream(body) {
  const fixture = body.includes('CordiAct protocol fixture') && !body.includes('tool_result')
  const content = fixture
    ? { type: 'tool_use', id: 'fixture-question', name: 'ask_user_question', input: {} }
    : { type: 'text', text: '' }
  const delta = fixture
    ? { type: 'input_json_delta', partial_json: JSON.stringify({ questions: [question] }) }
    : { type: 'text_delta', text: 'fixture completed' }
  return sse([
    { type: 'message_start', message: { id: 'fixture-response', model: 'deepseek-v4-pro',
      usage: { input_tokens: 1, output_tokens: 0 } } },
    { type: 'content_block_start', index: 0, content_block: content },
    { type: 'content_block_delta', index: 0, delta },
    { type: 'content_block_stop', index: 0 },
    { type: 'message_delta', delta: { stop_reason: fixture ? 'tool_use' : 'end_turn' }, usage: { output_tokens: 1 } },
    { type: 'message_stop' },
  ])
}

const model = createServer((request, response) => {
  if (request.method !== 'POST' || !/\/(responses|messages)$/u.test(request.url ?? '')) {
    response.writeHead(404).end()
    return
  }
  let body = ''
  request.setEncoding('utf8')
  request.on('data', chunk => { body += chunk })
  request.on('end', () => {
    response.writeHead(200, { 'content-type': 'text/event-stream' })
    response.end(kind === 'CODEX' ? codexStream(body) : harnessStream(body))
  })
})

const listen = server => new Promise((accept, reject) => {
  server.once('error', reject)
  server.listen(0, '127.0.0.1', () => accept(server.address().port))
})
const stop = server => new Promise(accept => server.close(accept))

function start(command, args, childEnv) {
  const child = spawn(command, args, { cwd: work, env: childEnv, stdio: ['ignore', 'pipe', 'pipe'] })
  const result = {
    child,
    exited: false,
    output: '',
    closed: new Promise(resolve => child.once('close', () => resolve(true))),
  }
  for (const stream of [child.stdout, child.stderr]) {
    stream.setEncoding('utf8')
    stream.on('data', chunk => { result.output = (result.output + chunk).slice(-64 * 1024) })
  }
  child.on('exit', () => { result.exited = true })
  child.on('error', () => { result.exited = true })
  return result
}

async function waitFor(host, ready) {
  for (let attempt = 0; attempt < 350 && !host.exited; attempt++) {
    const connection = await ready(host.output)
    if (connection) return connection
    await delay(200)
  }
  throw new Error('The pinned upstream Host did not become ready')
}

async function stopProcess(result) {
  if (!result) return
  const waitForClose = () => Promise.race([result.closed, delay(5000, false, { ref: false })])
  if (!result.exited) result.child.kill()
  if (await waitForClose()) return
  if (!result.exited) result.child.kill('SIGKILL')
  if (!await waitForClose()) throw new Error('The pinned upstream Host did not stop')
}

let host
try {
  const modelPort = await listen(model)
  const modelUrl = `http://127.0.0.1:${modelPort}`
  let connection
  if (kind === 'CODEX') {
    const token = randomBytes(32).toString('hex')
    const tokenFile = join(root, 'token')
    await writeFile(tokenFile, token, { mode: 0o600 })
    await writeFile(join(hostHome, 'config.toml'), `
model = "mock-model"
model_provider = "fixture"
approval_policy = "on-request"
approvals_reviewer = "user"
sandbox_mode = "read-only"
[projects."${work}"]
trust_level = "trusted"
[features]
code_mode = false
tool_suggest = false
recommended_plugins = false
[analytics]
enabled = false
[model_providers.fixture]
name = "Local fixture"
base_url = "${modelUrl}/v1"
wire_api = "responses"
request_max_retries = 0
stream_max_retries = 0
`)
    host = start(binary, ['--listen', 'ws://127.0.0.1:0', '--ws-auth', 'capability-token',
      '--ws-token-file', tokenFile, '--disable-plugin-startup-tasks-for-tests'], {
      ...env, CODEX_HOME: hostHome, RUST_LOG: 'warn',
    })
    connection = await waitFor(host, async output => {
      const port = /ws:\/\/127\.0\.0\.1:([1-9]\d*)/u.exec(output)?.[1]
      return port && { url: `http://127.0.0.1:${port}`, token }
    })
  } else {
    const patch = join(root, 'native-tools.patch.json')
    await writeFile(patch, JSON.stringify([
      { id: 'tool-registry-native', disabled: false },
      { id: 'tool-registry-ptc', disabled: true },
    ]))
    host = start(process.execPath, [binary, '--profile', 'web', '--patch', patch, '--no-open', '--port', '0'], {
      ...env, DSH_HOME: hostHome, DSH_AGENTS_HOME: join(root, 'agents'), DSH_TELEMETRY_DISABLED: '1',
      DEEPSEEK_BASE_URL: modelUrl, DEEPSEEK_API_KEY: 'local-fixture',
    })
    connection = await waitFor(host, async output => {
      const entry = /dsh web: (https?:\/\/[^\s]+)/u.exec(output)?.[1]
      if (!entry) return undefined
      const url = new URL(entry)
      const token = url.searchParams.get('token')
      return token && { url: `http://127.0.0.1:${url.port}`, token }
    })
  }
  const runner = spawn(join(repository, 'gradlew'), [
    '-p', 'verification/jvm', ':core:test', '--tests', 'com.cordiact.core.remote.NativeRemoteHostTest', '--no-daemon', '--no-parallel', '--max-workers=1',
  ], {
    cwd: repository, stdio: 'inherit',
    env: {
      ...env, CORDIACT_NATIVE_REMOTE_KIND: kind, CORDIACT_NATIVE_REMOTE_ENDPOINT: connection.url,
      CORDIACT_NATIVE_REMOTE_TOKEN: connection.token, CORDIACT_NATIVE_REMOTE_DIRECTORY: work,
    },
  })
  const code = await new Promise((accept, reject) => {
    runner.once('error', reject)
    runner.once('exit', accept)
  })
  if (code !== 0) throw new Error(`Native remote test failed (${code})`)
} finally {
  try {
    await stopProcess(host)
  } finally {
    model.closeAllConnections()
    await stop(model)
  }
  await rm(root, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 })
}
