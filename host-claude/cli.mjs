import { readFile } from 'node:fs/promises'
import { resolve } from 'node:path'
import * as sdk from '@anthropic-ai/claude-agent-sdk'
import { createClaudeHost } from './server.mjs'

const config = JSON.parse(await readFile(process.argv[2], 'utf8'))
const server = await createClaudeHost({
  stateFile: resolve(config.stateFile ?? process.argv[2] + '.sessions.json'),
  projects: config.projects, token: process.env.CORDIACT_CLAUDE_TOKEN, sdk, modelIds: config.modelIds,
  tls: {
    cert: await readFile(config.certificateFile),
    key: await readFile(config.privateKeyFile),
    minVersion: 'TLSv1.3',
  },
})
server.listen(config.port ?? 8443, config.bindAddress ?? '127.0.0.1')
