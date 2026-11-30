import assert from 'node:assert/strict'
import { mkdtemp, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { runVerification } from '../verification.mjs'

const limits = { maxVerificationOutputBytes: 1_024, verificationKillGraceMs: 50 }
const argumentsPreset = (program, args = [], timeoutMs = 4_000) => ({
  executable: process.execPath, args: ['-e', program, ...args], timeoutMs,
})

async function checkout(t) {
  const root = await mkdtemp(join(tmpdir(), 'cordiact-verify-test-'))
  t.after(() => rm(root, { recursive: true, force: true }))
  return root
}

test('uses the task checkout and the approved literal argument list with a fresh environment', async t => {
  const root = await checkout(t)
  process.env.CORDIACT_PARENT_SECRET = 'inherited test credential'
  t.after(() => { delete process.env.CORDIACT_PARENT_SECRET })
  const literal = '$(printf command) && echo unexpanded'
  const preset = {
    ...argumentsPreset(`
      const fs = require('node:fs');
      if (process.env.CORDIACT_PARENT_SECRET !== undefined) process.exit(9);
      if (process.env.SETTING !== 'fixture') process.exit(8);
      fs.writeFileSync('working-directory.txt', process.cwd());
      process.stdout.write(process.argv[1]);
    `, [literal]),
    env: { SETTING: 'fixture' },
  }
  const chunks = []
  const result = await runVerification(root, preset, limits, chunk => chunks.push(chunk))
  assert.equal(result.state, 'PASSED')
  assert.equal(result.exitCode, 0)
  assert.equal(result.signal, null)
  assert.equal(result.output, literal)
  assert.equal(result.truncated, false)
  assert.equal(result.reason, null)
  assert.equal(await readFile(join(root, 'working-directory.txt'), 'utf8'), root)
  assert.deepEqual(chunks, [{ stream: 'stdout', text: literal }])
})

test('retains the actual nonzero exit status with bounded combined UTF-8 logs', async t => {
  const root = await checkout(t)
  const preset = argumentsPreset(`
    process.stdout.write(Buffer.from([0xe4, 0xbd]));
    setTimeout(() => {
      process.stdout.write(Buffer.from([0xa0]));
    }, 30);
    setTimeout(() => {
      process.stderr.write('x'.repeat(16_384));
      process.exitCode = 7;
    }, 100);
  `)
  const chunks = []
  const result = await runVerification(root, preset, { ...limits, maxVerificationOutputBytes: 32 }, chunk => {
    chunks.push(chunk)
    throw new Error('An output view cannot interrupt verification')
  })
  assert.equal(result.state, 'FAILED')
  assert.equal(result.exitCode, 7)
  assert.equal(result.signal, null)
  assert.equal(result.truncated, true)
  assert.equal(Buffer.byteLength(result.output), 32)
  assert.match(result.output, /^你x+$/)
  assert.equal(chunks.map(chunk => chunk.text).join(''), result.output)
  assert.ok(Number.isInteger(result.durationMs) && result.durationMs >= 0)
})

test('times out and kills an uncooperative verification process group before reporting', { timeout: 7_000 }, async t => {
  const root = await checkout(t)
  const worker = `
    require('node:fs').writeFileSync('worker.pid', String(process.pid));
    process.on('SIGTERM', () => {});
    setInterval(() => {}, 100);
  `
  const preset = argumentsPreset(`
    const { spawn } = require('node:child_process');
    process.on('SIGTERM', () => {});
    spawn(process.execPath, ['-e', process.argv[1]], { stdio: 'ignore' });
    setInterval(() => {}, 100);
  `, [worker], 700)
  const result = await runVerification(root, preset, limits)
  assert.equal(result.state, 'TIMEOUT')
  assert.equal(result.exitCode, null)
  assert.equal(result.signal, 'SIGKILL')
  assert.equal(result.reason, 'timeout')
  assert.ok(result.durationMs >= 690)
  await assertProcessStopped(Number(await readFile(join(root, 'worker.pid'), 'utf8')))
})

test('abort terminates an in-flight process and a previously aborted run never spawns', { timeout: 6_000 }, async t => {
  const root = await checkout(t)
  const controller = new AbortController()
  const result = await runVerification(root, argumentsPreset(`
    process.stdout.write(String(process.pid));
    setInterval(() => {}, 100);
  `), { ...limits, signal: controller.signal }, () => controller.abort())
  assert.equal(result.state, 'UNKNOWN')
  assert.equal(result.reason, 'cancelled')
  assert.equal(result.signal, 'SIGTERM')
  await assertProcessStopped(Number(result.output))
  const beforeStart = await runVerification(root, argumentsPreset('process.exit(9)'), {
    ...limits, signal: AbortSignal.abort(),
  })
  assert.equal(beforeStart.state, 'UNKNOWN')
  assert.equal(beforeStart.reason, 'cancelled')
  assert.equal(beforeStart.exitCode, null)
  assert.equal(beforeStart.output, '')
})

test('a zero exit with live group members does not claim a completed validation', { timeout: 7_000 }, async t => {
  const root = await checkout(t)
  const worker = `
    require('node:fs').writeFileSync('worker.pid', String(process.pid));
    setInterval(() => {}, 100);
  `
  const preset = argumentsPreset(`
    const { spawn } = require('node:child_process');
    const { existsSync } = require('node:fs');
    spawn(process.execPath, ['-e', process.argv[1]], { stdio: 'ignore' }).unref();
    setInterval(() => {
      if (existsSync('worker.pid')) process.exit(0);
    }, 25);
  `, [worker])
  const result = await runVerification(root, preset, limits)
  assert.equal(result.state, 'UNKNOWN')
  assert.equal(result.exitCode, 0)
  assert.equal(result.reason, 'background_processes')
  await assertProcessStopped(Number(await readFile(join(root, 'worker.pid'), 'utf8')))
})

test('a missing executable yields no invented exit status', async t => {
  const root = await checkout(t)
  const result = await runVerification(root, {
    ...argumentsPreset(''), executable: join(root, 'unavailable-program'),
  }, limits)
  assert.equal(result.state, 'UNKNOWN')
  assert.equal(result.reason, 'spawn_failed')
  assert.equal(result.exitCode, null)
  assert.equal(result.signal, null)
  await assert.rejects(() => runVerification(root, {
    ...argumentsPreset(''), executable: 'node',
  }, limits), /Invalid host verification preset/)
})

async function assertProcessStopped(pid) {
  assert.ok(Number.isInteger(pid) && pid > 0)
  try {
    const stat = await readFile(`/proc/${pid}/stat`, 'utf8')
    assert.match(stat.slice(stat.lastIndexOf(')') + 2), /^[ZX] /)
  } catch (failure) {
    if (failure.code !== 'ENOENT') throw failure
  }
}
