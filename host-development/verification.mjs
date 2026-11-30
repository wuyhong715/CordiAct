import { spawn } from 'node:child_process'
import { mkdtemp, readdir, readFile, rm } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { isAbsolute, join } from 'node:path'
import { StringDecoder } from 'node:string_decoder'
import { setTimeout as delay } from 'node:timers/promises'

const MAX_TIMER_MS = 2_147_483_647
const DEFAULT_KILL_GRACE_MS = 250
const TERMINATION_CONFIRMATION_MS = 2_000

/** Executes a local, operator-configured verification preset in its task checkout. */
export async function runVerification(checkoutPath, preset, limits, onOutput) {
  const {
    maxVerificationOutputBytes: maxOutputBytes,
    verificationKillGraceMs = DEFAULT_KILL_GRACE_MS,
    signal: cancellation,
  } = limits
  const { executable, args, env = {}, timeoutMs } = preset
  validatePreset(checkoutPath, executable, args, env, timeoutMs, maxOutputBytes, verificationKillGraceMs)
  const programArgs = [...args]
  const programEnvironment = { ...env }
  const started = performance.now()
  const output = captureOutput(maxOutputBytes, onOutput)
  const receipt = (state, result, reason = null) => ({
    state, exitCode: result?.exitCode ?? null, signal: result?.signal ?? null,
    ...output.finish(), durationMs: Math.round(performance.now() - started), reason,
  })
  if (process.platform !== 'linux') return receipt('UNKNOWN', null, 'unsupported_host')
  if (cancellation?.aborted) return receipt('UNKNOWN', null, 'cancelled')

  // An ephemeral HOME and temp directory keep the launcher independent of the operator's
  // shell environment. The preset may specify its own non-secret environment.
  let temporary
  try {
    temporary = await mkdtemp(join(tmpdir(), 'cordiact-verify-'))
  } catch {
    return receipt('UNKNOWN', null, 'environment_unavailable')
  }
  try {
    if (cancellation?.aborted) return receipt('UNKNOWN', null, 'cancelled')
    let child
    try {
      child = spawn(executable, programArgs, {
        cwd: checkoutPath,
        env: { PATH: '/usr/bin:/bin', LANG: 'C.UTF-8', HOME: temporary, TMPDIR: temporary, ...programEnvironment },
        stdio: ['ignore', 'pipe', 'pipe'],
        shell: false,
        detached: true,
      })
    } catch {
      return receipt('UNKNOWN', null, 'spawn_failed')
    }
    child.stdout.on('data', chunk => output.add('stdout', chunk))
    child.stderr.on('data', chunk => output.add('stderr', chunk))
    let result = null
    let spawnFailed = false
    let pid = child.pid
    child.once('spawn', () => { pid = child.pid })
    child.once('error', () => { spawnFailed = true })
    const closed = new Promise(resolve => child.once('close', (exitCode, signal) => {
      result = { exitCode, signal }
      resolve('closed')
    }))
    let stop
    const stopped = new Promise(resolve => { stop = resolve })
    const timer = setTimeout(() => stop('timeout'), timeoutMs)
    const abort = () => stop('cancelled')
    cancellation?.addEventListener('abort', abort, { once: true })
    if (cancellation?.aborted) abort()
    let outcome
    try {
      outcome = await Promise.race([closed, stopped])
    } finally {
      clearTimeout(timer)
      cancellation?.removeEventListener('abort', abort)
    }
    if (spawnFailed) return receipt('UNKNOWN', null, 'spawn_failed')
    if (outcome === 'closed' && await liveProcessGroup(pid) === false) {
      if (result.exitCode !== null) return receipt(result.exitCode === 0 ? 'PASSED' : 'FAILED', result)
      return receipt('UNKNOWN', result, 'interrupted')
    }

    const termination = await terminateProcessGroup(pid, verificationKillGraceMs, () => result !== null)
    if (!termination) {
      child.stdout.destroy()
      child.stderr.destroy()
      return receipt('UNKNOWN', result, 'termination_unconfirmed')
    }
    if (outcome === 'timeout') return receipt('TIMEOUT', result, 'timeout')
    if (outcome === 'cancelled') return receipt('UNKNOWN', result, 'cancelled')
    return receipt('UNKNOWN', result, 'background_processes')
  } finally {
    await rm(temporary, { recursive: true, force: true }).catch(() => {})
  }
}

function validatePreset(checkoutPath, executable, args, env, timeoutMs, maxOutputBytes, graceMs) {
  const safeString = value => typeof value === 'string' && !value.includes('\0')
  if (![checkoutPath, executable].every(value => safeString(value) && isAbsolute(value)) ||
      !Array.isArray(args) || !args.every(safeString) ||
      env === null || typeof env !== 'object' || Array.isArray(env) ||
      !Object.entries(env).every(([key, value]) => /^[A-Za-z_][A-Za-z_0-9]*$/.test(key) && safeString(value))) {
    throw new TypeError('Invalid host verification preset')
  }
  if (!Number.isSafeInteger(timeoutMs) || timeoutMs < 1 || timeoutMs > MAX_TIMER_MS ||
      !Number.isSafeInteger(maxOutputBytes) || maxOutputBytes < 1 ||
      !Number.isSafeInteger(graceMs) || graceMs < 0 || graceMs > MAX_TIMER_MS) {
    throw new RangeError('Invalid host verification limits')
  }
}

function captureOutput(limit, onOutput) {
  const decoders = { stdout: new StringDecoder('utf8'), stderr: new StringDecoder('utf8') }
  const chunks = []
  let remainingInput = limit
  let remainingOutput = limit
  let truncated = false
  let finished = false
  function append(stream, text) {
    const bytes = Buffer.from(text)
    let prefix = bytes
    if (bytes.length > remainingOutput) {
      truncated = true
      let end = remainingOutput
      while (end > 0 && (bytes[end] & 0xc0) === 0x80) end--
      prefix = bytes.subarray(0, end)
    }
    if (prefix.length === 0) return
    remainingOutput -= prefix.length
    const accepted = prefix.toString('utf8')
    chunks.push(accepted)
    try { onOutput?.({ stream, text: accepted }) } catch {}
  }
  return {
    add(stream, chunk) {
      if (finished) return
      const length = Math.min(remainingInput, chunk.length)
      if (length < chunk.length) truncated = true
      remainingInput -= length
      append(stream, decoders[stream].write(chunk.subarray(0, length)))
    },
    finish() {
      if (!finished) {
        finished = true
        // When input hit the cap, omit any unfinished multibyte character at its boundary.
        if (!truncated) {
          for (const [stream, decoder] of Object.entries(decoders)) append(stream, decoder.end())
        }
      }
      return { output: chunks.join(''), truncated }
    },
  }
}

function signalProcessGroup(pid, signal) {
  if (!Number.isInteger(pid) || pid <= 0) return false
  try {
    process.kill(-pid, signal)
    return true
  } catch (failure) {
    return failure.code === 'ESRCH' ? false : null
  }
}

async function liveProcessGroup(pid) {
  const present = signalProcessGroup(pid, 0)
  if (present !== true) return present
  // In a container with a slow PID 1, a terminated descendant can remain a zombie.
  // It no longer executes work and must not keep a verified timeout pending.
  let hiddenStatus = false
  let entries
  try { entries = await readdir('/proc') } catch { return null }
  for (const entry of entries) {
    if (!/^[0-9]+$/.test(entry)) continue
    let stat
    try { stat = await readFile(`/proc/${entry}/stat`, 'utf8') } catch (failure) {
      if (failure.code !== 'ENOENT' && failure.code !== 'ESRCH') hiddenStatus = true
      continue
    }
    // The leading name field may itself contain spaces and parentheses.
    const [state, , group] = stat.slice(stat.lastIndexOf(')') + 2).split(' ', 4)
    if (Number(group) === pid && state !== 'Z' && state !== 'X') return true
  }
  return hiddenStatus && signalProcessGroup(pid, 0) !== false ? null : false
}

async function terminateProcessGroup(pid, graceMs, hasClosed) {
  const awaitTermination = async milliseconds => {
    const deadline = performance.now() + milliseconds
    do {
      if (hasClosed() && await liveProcessGroup(pid) === false) return true
      const remaining = deadline - performance.now()
      if (remaining <= 0) return false
      await delay(Math.min(20, remaining))
    } while (true)
  }
  signalProcessGroup(pid, 'SIGTERM')
  if (await awaitTermination(graceMs)) return true
  signalProcessGroup(pid, 'SIGKILL')
  return awaitTermination(TERMINATION_CONFIRMATION_MS)
}
