import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { once } from 'node:events'
import { mkdtemp, mkdir, readFile, rm } from 'node:fs/promises'
import { request } from 'node:https'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import test from 'node:test'
import { createClaudeHost } from './server.mjs'

const token = '1234567890-claude-host-test-token'
const savedId = '11111111-1111-4111-8111-111111111111'
const foreignId = '22222222-2222-4222-8222-222222222222'

test('Claude host scopes history, retains ownership across restart, and settles approvals once', async () => {
  const root = await mkdtemp(join(tmpdir(), 'cordiact-claude-'))
  const directory = join(root, 'project')
  await mkdir(directory)
  const certPath = join(root, 'cert.pem')
  const keyPath = join(root, 'key.pem')
  execFileSync('openssl', ['req', '-x509', '-newkey', 'rsa:2048', '-nodes', '-days', '1',
    '-subj', '/CN=localhost', '-addext', 'subjectAltName=DNS:localhost', '-keyout', keyPath, '-out', certPath],
  { stdio: 'ignore' })

  const decisions = []
  let queryCalls = 0
  const history = new Map([[savedId, []]])
  const sdk = {
    listSessions: async () => [
      { sessionId: savedId, cwd: directory, summary: 'Existing CLI session' },
      { sessionId: foreignId, cwd: root, summary: 'Other project' },
    ],
    getSessionMessages: async id => history.get(id) ?? [],
    query({ prompt, options }) {
      queryCalls++
      const id = options.resume ?? options.sessionId
      return (async function* () {
        const signal = options.abortController.signal
        const result = await options.canUseTool('AskUserQuestion', {
          questions: [{ question: 'Continue?', options: [{ label: 'Yes' }] }],
        }, { signal })
        decisions.push(result)
        if (signal.aborted) throw new Error('Interrupted')
        const message = { type: 'assistant', uuid: 'result', session_id: id,
          message: { content: [{ type: 'text', text: prompt }] } }
        history.set(id, [message])
        yield message
        yield { type: 'result', uuid: 'finished', session_id: id, is_error: false }
      })()
    },
  }
  const cert = await readFile(certPath)
  const config = { projects: [{ directory }], token, sdk, modelIds: ['model-test'],
    stateFile: join(root, 'state.json'), tls: { cert, key: await readFile(keyPath) } }
  let server
  async function start() {
    server = await createClaudeHost(config)
    server.listen(0, '127.0.0.1')
    await once(server, 'listening')
  }
  function call(path, body, credential = token) {
    return new Promise((resolve, reject) => {
      const req = request({
        host: '127.0.0.1', servername: 'localhost', ca: cert, port: server.address().port,
        method: body === undefined ? 'GET' : 'POST', path, headers: { Authorization: 'Bearer ' + credential },
      }, response => {
        const chunks = []
        response.on('data', chunk => chunks.push(chunk))
        response.on('end', () => resolve({ status: response.statusCode, value: JSON.parse(Buffer.concat(chunks)) }))
      })
      req.on('error', reject)
      req.end(body === undefined ? undefined : JSON.stringify(body))
    })
  }
  async function waitFor(path, accept) {
    for (let i = 0; i < 40; i++) {
      const { value } = await call(path)
      if (accept(value)) return value
      await delay(25)
    }
    assert.fail('The host did not publish the expected session state')
  }
  try {
    await start()
    assert.equal((await call('/health', undefined, 'wrong')).status, 401)
    assert.equal((await call('/sessions', { directory: root })).status, 403)
    assert.deepEqual((await call('/sessions')).value.sessions.map(session => session.id), [savedId])
    assert.equal((await call('/sessions/' + savedId + '/send', { text: 'wrong target' })).status, 403)
    assert.equal(queryCalls, 0)
    const created = await call('/sessions', { directory })
    assert.equal(created.status, 200)
    const path = '/sessions/' + created.value.id
    assert.equal((await call(path + '/send', { text: 'hello' })).status, 200)
    const { prompts: [card] } = await waitFor(path, state => state.prompts?.length)
    assert.equal((await call(path + '/send', { text: 'duplicate' })).status, 409)
    assert.equal((await call(path + '/reply', { id: card.id, answers: { 0: ['Yes'] } })).status, 200)
    assert.equal((await call(path + '/reply', { id: card.id, answers: { 0: ['Yes'] } })).status, 409)
    const { session } = await waitFor(path, state => state.session?.transcript.some(item => item.text === 'hello'))
    assert.equal(session.id, created.value.id)
    assert.deepEqual(decisions[0].updatedInput.answers, { 'Continue?': 'Yes' })
    assert.equal(queryCalls, 1)
    await call(path + '/plan', { enabled: true })
    await new Promise(resolve => server.close(resolve))
    config.projects[0].handedOff = [savedId]
    await start()
    const sessions = (await call('/sessions')).value.sessions
    assert(sessions.some(session => session.id === created.value.id && session.writable))
    assert(sessions.some(session => session.id === savedId && session.writable))
    assert.equal((await call(path + '/send', { text: 'interrupt this' })).status, 200)
    await waitFor(path, state => state.prompts?.length)
    assert.equal((await call(path + '/stop', {})).status, 200)
    await waitFor(path, state => state.session?.active === false)
    assert.equal(decisions.at(-1).behavior, 'deny')
  } finally {
    if (server?.listening) await new Promise(resolve => server.close(resolve))
    await rm(root, { recursive: true, force: true })
  }
})
