import assert from 'node:assert/strict'
import { once } from 'node:events'
import { mkdtemp, rm } from 'node:fs/promises'
import { createServer } from 'node:http'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import * as sdk from '@anthropic-ai/claude-agent-sdk'

test('pinned Claude SDK streams and resumes a saved session', { timeout: 40000 }, async () => {
  const directory = await mkdtemp(join(tmpdir(), 'cordiact-claude-sdk-'))
  const sessionId = '56479967-3f64-4489-aaf8-8e87bc896e76'
  const prompts = []
  const model = createServer(async (request, response) => {
    if (request.method !== 'POST' || !request.url.startsWith('/v1/messages')) {
      response.writeHead(404).end()
      return
    }
    let body = ''
    for await (const chunk of request) body += chunk
    const { messages, model: modelId } = JSON.parse(body)
    prompts.push(JSON.stringify(messages))
    const events = [
      { type: 'message_start', message: { id: 'msg_fixture', type: 'message', role: 'assistant', content: [],
        model: modelId, stop_reason: null, stop_sequence: null, usage: { input_tokens: 10, output_tokens: 0 } } },
      { type: 'content_block_start', index: 0, content_block: { type: 'text', text: '' } },
      { type: 'content_block_delta', index: 0, delta: { type: 'text_delta', text: 'fixture completed' } },
      { type: 'content_block_stop', index: 0 },
      { type: 'message_delta', delta: { stop_reason: 'end_turn', stop_sequence: null }, usage: { output_tokens: 3 } },
      { type: 'message_stop' },
    ]
    response.writeHead(200, { 'Content-Type': 'text/event-stream' })
    response.end(events.map(event => 'event: ' + event.type + '\ndata: ' + JSON.stringify(event) + '\n\n').join(''))
  })
  model.listen(0, '127.0.0.1')
  await once(model, 'listening')
  const configDir = join(directory, 'config')
  const options = {
    cwd: directory, settingSources: [], includePartialMessages: true, tools: [],
    model: 'claude-sonnet-4-6',
    env: {
      PATH: process.env.PATH,
      CLAUDE_CONFIG_DIR: configDir,
      ANTHROPIC_BASE_URL: 'http://127.0.0.1:' + model.address().port,
      ANTHROPIC_API_KEY: 'fixture-local-key',
      DISABLE_TELEMETRY: '1',
      CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: '1',
    },
  }
  async function query(prompt, session) {
    const result = []
    const stream = sdk.query({ prompt, options: { ...options, ...session } })
    try { for await (const item of stream) result.push(item) }
    finally { stream.close() }
    assert(result.some(item => item.type === 'stream_event' && item.event.type === 'content_block_delta'))
    assert(result.some(item => item.type === 'result' && !item.is_error))
    assert(result.filter(item => item.session_id).every(item => item.session_id === sessionId))
  }
  try {
    await query('first fixture turn', { sessionId })
    const oldDir = process.env.CLAUDE_CONFIG_DIR
    process.env.CLAUDE_CONFIG_DIR = configDir
    try {
      assert((await sdk.listSessions({ dir: directory })).some(session => session.sessionId === sessionId))
      assert((await sdk.getSessionMessages(sessionId, { dir: directory })).some(entry => entry.type === 'assistant'))
    } finally {
      if (oldDir === undefined) delete process.env.CLAUDE_CONFIG_DIR
      else process.env.CLAUDE_CONFIG_DIR = oldDir
    }
    await query('second fixture turn', { resume: sessionId })
    assert(prompts.some(prompt => prompt.includes('first fixture turn') && prompt.includes('second fixture turn')))
  } finally {
    await new Promise(resolve => model.close(resolve))
    await rm(directory, { recursive: true, force: true })
  }
})
