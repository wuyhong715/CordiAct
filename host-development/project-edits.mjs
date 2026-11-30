import { createHash, randomUUID } from 'node:crypto'
import { constants } from 'node:fs'
import { link, lstat, open, rename, unlink } from 'node:fs/promises'
import { isAbsolute, normalize } from 'node:path'
import { TextDecoder } from 'node:util'

const DIRECTORY_FLAGS = constants.O_RDONLY | constants.O_DIRECTORY | constants.O_NOFOLLOW
const FILE_FLAGS = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK
const STAGE_FLAGS = constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW
const STAGE_PREFIX = '.cordiact-stage-'
const SHA256 = /^[a-f0-9]{64}$/
const UUID = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/
const CONTROL = /[\u0000-\u001f\u007f-\u009f]/
const anchored = (handle, name) => '/proc/self/fd/' + handle.fd + '/' + name
const sha256 = data => createHash('sha256').update(data).digest('hex')
const proposalDigest = files => sha256(JSON.stringify(files))

export class EditConflictError extends Error {
  constructor(path) {
    super('File changed after its revision was captured: ' + path)
    this.name = 'EditConflictError'
    this.code = 'STALE'
  }
}

function validateLimits(limits) {
  for (const key of ['maxFiles', 'maxFileBytes', 'maxPatchBytes']) {
    if (!Number.isSafeInteger(limits?.[key]) || limits[key] < 1) throw new TypeError('Invalid edit limit: ' + key)
  }
}

function utf8String(value) {
  return typeof value === 'string' && !value.includes('\0') && Buffer.from(value).toString('utf8') === value
}

function splitPath(path) {
  if (!utf8String(path) || CONTROL.test(path) || path.includes('\\') || Buffer.byteLength(path) > 4096) {
    throw new TypeError('Invalid project-relative file path')
  }
  const parts = path.split('/')
  if (parts.length > 64 || parts.some(part => !part || part === '.' || part === '..' ||
      part.toLowerCase() === '.git' || part.startsWith(STAGE_PREFIX) || Buffer.byteLength(part) > 255)) {
    throw new TypeError('Invalid project-relative file path')
  }
  return parts
}

function stamp(info) {
  return [info.dev, info.ino, info.mode, info.uid, info.nlink, info.size, info.mtimeNs, info.ctimeNs].join('/')
}

function identity(info) {
  return info.dev + '/' + info.ino
}

/** Keeps the leaf parent anchored and opens every directory without following symlinks. */
async function openParent(checkoutPath, relativePath) {
  if (process.platform !== 'linux' || typeof checkoutPath !== 'string' || !isAbsolute(checkoutPath) ||
      checkoutPath === '/' || checkoutPath.endsWith('/') || normalize(checkoutPath) !== checkoutPath ||
      checkoutPath.includes('\0')) throw new TypeError('Expected a normalized Linux worktree path')
  const parts = splitPath(relativePath)
  const names = [...checkoutPath.slice(1).split('/'), ...parts.slice(0, -1)]
  let parent = await open('/', DIRECTORY_FLAGS)
  try {
    for (const name of names) {
      const next = await open(anchored(parent, name), DIRECTORY_FLAGS)
      const previous = parent
      parent = next
      await previous.close()
    }
    const info = await parent.stat({ bigint: true })
    if (info.uid !== BigInt(process.geteuid())) throw new Error('Worktree file parent is not owned by the host user')
    return { parent, id: identity(info), name: parts.at(-1) }
  } catch (failure) {
    await parent.close()
    throw failure
  }
}

async function withTarget(checkoutPath, path, use) {
  const target = await openParent(checkoutPath, path)
  try {
    return await use(target)
  } finally {
    await target.parent.close()
  }
}

/** Reads bounded bytes from a single regular, singly linked descriptor. */
async function readFileState(parent, name, maxBytes) {
  const path = anchored(parent, name)
  const listed = await statIfPresent(path)
  if (listed === null) return null
  if (!listed.isFile()) throw new Error('Expected an ordinary host-owned project file')
  const file = await open(path, FILE_FLAGS)
  try {
    const before = await file.stat({ bigint: true })
    if (stamp(before) !== stamp(listed)) throw new Error('File changed while being opened')
    if (before.nlink !== 1n || before.uid !== BigInt(process.geteuid()) ||
        (before.mode & 0o7000n) !== 0n) throw new Error('Expected an ordinary host-owned project file')
    if (before.size > BigInt(maxBytes)) throw new Error('Project file exceeds the edit limit')
    const data = Buffer.alloc(Number(before.size) + 1)
    let offset = 0
    while (offset < data.length) {
      const { bytesRead } = await file.read(data, offset, data.length - offset, offset)
      if (bytesRead === 0) break
      offset += bytesRead
    }
    const fingerprint = stamp(before)
    if (offset !== Number(before.size) || stamp(await file.stat({ bigint: true })) !== fingerprint ||
        stamp(await lstat(path, { bigint: true })) !== fingerprint) throw new Error('File changed while being read')
    const bytes = data.subarray(0, offset)
    return { bytes, digest: sha256(bytes), mode: Number(before.mode & 0o777n), stamp: fingerprint }
  } finally {
    await file.close()
  }
}

function nextFile(action, before, oldText, newText) {
  if (action === 'add') {
    if (before !== null || oldText !== '') throw new TypeError('An addition requires an absent path and empty oldText')
    return newText
  }
  if (action === 'delete') {
    if (before !== oldText || before === null || newText !== '') {
      throw new TypeError('A deletion must repeat the entire old file and leave newText empty')
    }
    return null
  }
  if (!oldText || oldText === newText || before === null) throw new TypeError('Expected a nonempty existing span and a different replacement')
  const first = before.indexOf(oldText)
  if (first === -1 || before.indexOf(oldText, first + 1) !== -1) throw new TypeError('The original span must appear exactly once')
  return before.slice(0, first) + newText + before.slice(first + oldText.length)
}

function checkText(value, maxBytes) {
  if (!utf8String(value) || Buffer.byteLength(value) > maxBytes) throw new TypeError('Expected bounded UTF-8 text')
}

/** Prepare a bounded proposal from current worktree bytes. The caller presents it for approval. */
export async function prepareEdits(checkoutPath, edits, limits) {
  validateLimits(limits)
  if (!Array.isArray(edits) || edits.length < 1 || edits.length > limits.maxFiles) {
    throw new TypeError('Edit count is outside the configured limit')
  }
  const files = []
  const seen = new Set()
  let textBytes = 0
  for (const edit of edits) {
    const { path, expectedRevision, oldText, newText, action = 'replace' } = edit ?? {}
    splitPath(path)
    if (seen.has(path)) throw new TypeError('A proposal must use each path only once')
    seen.add(path)
    if (!['replace', 'add', 'delete'].includes(action) ||
        (action === 'add' ? expectedRevision !== null : typeof expectedRevision !== 'string' || !SHA256.test(expectedRevision))) {
      throw new TypeError('Expected an edit action and an exact file revision')
    }
    checkText(oldText, limits.maxFileBytes)
    checkText(newText, limits.maxFileBytes)
    const current = await withTarget(checkoutPath, path, ({ parent, name }) => readFileState(parent, name, limits.maxFileBytes))
    const beforeSha256 = current?.digest ?? null
    if (beforeSha256 !== expectedRevision) throw new EditConflictError(path)
    const before = current === null ? null : new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(current.bytes)
    if (before !== null) checkText(before, limits.maxFileBytes)
    const after = nextFile(action, before, oldText, newText)
    if (after !== null) checkText(after, limits.maxFileBytes)
    textBytes += Buffer.byteLength(before ?? '') + Buffer.byteLength(after ?? '')
    if (textBytes > limits.maxPatchBytes) throw new TypeError('Proposal exceeds the configured byte limit')
    files.push({ path, beforeSha256, afterSha256: after === null ? null : sha256(after), before, after })
  }
  return { files, digest: proposalDigest(files), stagingId: randomUUID() }
}

function validateProposal(proposal, limits) {
  validateLimits(limits)
  const { files, digest, stagingId } = proposal ?? {}
  if (!Array.isArray(files) || files.length < 1 || files.length > limits.maxFiles ||
      typeof stagingId !== 'string' || !UUID.test(stagingId) || typeof digest !== 'string' || !SHA256.test(digest)) {
    throw new TypeError('Invalid edit proposal')
  }
  const seen = new Set()
  let bytes = 0
  const normalized = files.map(file => {
    const { path, beforeSha256, afterSha256, before, after } = file ?? {}
    splitPath(path)
    if (seen.has(path) || before === after) throw new TypeError('Invalid duplicate or empty edit')
    seen.add(path)
    for (const [text, expected] of [[before, beforeSha256], [after, afterSha256]]) {
      if (text !== null) {
        checkText(text, limits.maxFileBytes)
        bytes += Buffer.byteLength(text)
        if (bytes > limits.maxPatchBytes) throw new TypeError('Proposal exceeds the configured byte limit')
      }
      if ((text === null ? null : sha256(text)) !== expected) throw new TypeError('Edit proposal content changed')
    }
    return { path, beforeSha256, afterSha256, before, after }
  })
  if (proposalDigest(normalized) !== digest) throw new TypeError('Edit proposal digest changed')
  return normalized
}

function stageName(stagingId, index) {
  return STAGE_PREFIX + stagingId + '-' + index
}

async function statIfPresent(path) {
  try {
    return await lstat(path, { bigint: true })
  } catch (failure) {
    if (failure.code === 'ENOENT') return null
    throw failure
  }
}

/** Remove only the staging artifacts belonging to this interrupted proposal. */
export async function discardEditStaging(checkoutPath, proposal, limits) {
  const files = validateProposal(proposal, limits)
  for (const [index, file] of files.entries()) {
    if (file.after === null) continue
    await withTarget(checkoutPath, file.path, async ({ parent, name }) => {
      const path = anchored(parent, stageName(proposal.stagingId, index))
      const info = await statIfPresent(path)
      if (info === null) return
      if (!info.isFile() || info.uid !== BigInt(process.geteuid()) || info.nlink > 2n) throw new Error('Unrecognized staging file')
      if (info.nlink === 2n) {
        const final = await lstat(anchored(parent, name), { bigint: true })
        if (identity(final) !== identity(info)) throw new Error('Unrecognized staging link')
      }
      await unlink(path)
      await parent.sync()
    })
  }
}

async function checkStageInput(checkoutPath, stage, limits) {
  await withTarget(checkoutPath, stage.file.path, async target => {
    const current = await readFileState(target.parent, target.name, limits.maxFileBytes)
    if (target.id !== stage.id || (current?.stamp ?? null) !== (stage.before?.stamp ?? null) ||
        (current?.digest ?? null) !== stage.file.beforeSha256) {
      throw new EditConflictError(stage.file.path)
    }
  })
}

/** Stage every replacement and recheck all inputs before beginning the sequence of atomic edits. */
export async function applyEdits(checkoutPath, proposal, limits, recordFile = async () => {}, beforeWrite = () => {}) {
  const files = validateProposal(proposal, limits)
  const stages = []
  let primaryError
  try {
    for (const [index, file] of files.entries()) {
      const target = await openParent(checkoutPath, file.path)
      const stage = { ...target, file, temp: null, tempStamp: null, before: null }
      stages.push(stage)
      stage.before = await readFileState(stage.parent, stage.name, limits.maxFileBytes)
      if ((stage.before?.digest ?? null) !== file.beforeSha256) throw new EditConflictError(file.path)
      if (file.after === null) continue
      const temporary = anchored(stage.parent, stageName(proposal.stagingId, index))
      const output = await open(temporary, STAGE_FLAGS, 0o600)
      stage.temp = temporary
      try {
        await output.writeFile(file.after, 'utf8')
        await output.chmod(stage.before?.mode ?? 0o644)
        await output.sync()
        stage.tempStamp = stamp(await output.stat({ bigint: true }))
      } finally {
        await output.close()
      }
    }
    for (const stage of stages) await checkStageInput(checkoutPath, stage, limits)

    for (const stage of stages) {
      await checkStageInput(checkoutPath, stage, limits)
      const destination = anchored(stage.parent, stage.name)
      if (stage.temp !== null && stamp(await lstat(stage.temp, { bigint: true })) !== stage.tempStamp) {
        throw new Error('Staged replacement changed before publication')
      }
      beforeWrite()
      if (stage.temp === null) {
        await unlink(destination)
      } else if (stage.before === null) {
        // An atomic link refuses to overwrite a path created after the revision check.
        await link(stage.temp, destination)
        await unlink(stage.temp)
        stage.temp = null
      } else {
        await rename(stage.temp, destination)
        stage.temp = null
      }
      await stage.parent.sync()
      await recordFile(stage.file.path, 'APPLIED')
    }
    return files.map(({ path }) => ({ path, state: 'APPLIED' }))
  } catch (failure) {
    primaryError = failure
    throw failure
  } finally {
    let cleanupError
    for (const { parent, temp } of stages) {
      try {
        if (temp !== null && await statIfPresent(temp)) await unlink(temp)
      } catch (failure) {
        cleanupError ??= failure
      } finally {
        try { await parent.close() } catch (failure) { cleanupError ??= failure }
      }
    }
    if (!primaryError && cleanupError) throw cleanupError
  }
}

/** Reports the observed revision of each target after interrupted application. */
export async function inspectEdits(checkoutPath, proposal, limits) {
  const files = validateProposal(proposal, limits)
  const observed = []
  for (const file of files) {
    let state = 'UNKNOWN'
    try {
      const current = await withTarget(checkoutPath, file.path, ({ parent, name }) => readFileState(parent, name, limits.maxFileBytes))
      const revision = current?.digest ?? null
      if (revision === file.afterSha256) state = 'APPLIED'
      else if (revision === file.beforeSha256) state = 'UNCHANGED'
    } catch {
      // Missing ownership or unreliable bytes cannot prove an outcome.
    }
    observed.push({ path: file.path, state })
  }
  return observed
}
