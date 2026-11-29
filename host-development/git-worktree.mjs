import { spawn } from 'node:child_process'
import { createHash } from 'node:crypto'
import { constants } from 'node:fs'
import { lstat, mkdir, mkdtemp, open, opendir, realpath, rm, writeFile } from 'node:fs/promises'
import { basename, dirname, isAbsolute, join, normalize, relative, resolve, sep } from 'node:path'

const OBJECT_ID = /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/
const PATH_CONTROL = /[\u0000-\u001f\u007f]/
const SAFE_GIT = [
  '--no-pager',
  '-c', 'core.hooksPath=/dev/null',
  '-c', 'core.fsmonitor=false',
  '-c', 'core.sparseCheckout=false',
  '-c', 'core.splitIndex=false',
  '-c', 'core.untrackedCache=false',
  '-c', 'core.logAllRefUpdates=false',
  '-c', 'core.sharedRepository=0',
  '-c', 'core.quotePath=true',
  '-c', 'gc.auto=0',
  '-c', 'maintenance.auto=false',
  '-c', 'protocol.allow=never',
  '-c', 'worktree.useRelativePaths=false',
]
const FILE_FLAGS = constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK
const UTF8 = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true })
const exists = path => lstat(path, { bigint: true }).catch(error => {
  if (error.code !== 'ENOENT') throw error
  return null
})
const sha256 = bytes => createHash('sha256').update(bytes).digest('hex')

function requireCondition(condition, message) {
  if (!condition) throw new Error(message)
}

function exactPath(path) {
  return typeof path === 'string' && isAbsolute(path) && path !== '/' && normalize(path) === path &&
    !PATH_CONTROL.test(path) && !path.endsWith(sep)
}

function contained(parent, path) {
  const part = relative(parent, path)
  return part !== '' && part !== '..' && !part.startsWith('..' + sep) && !isAbsolute(part)
}

function fileName(path) {
  const segments = path.split('/')
  requireCondition(path.length > 0 && !PATH_CONTROL.test(path) && !path.includes('\\') &&
    segments.every(part => part !== '' && part !== '.' && part !== '..' && part.toLowerCase() !== '.git' &&
      !part.startsWith('.cordiact-stage-')), 'Unsupported Git worktree path')
  requireCondition(Buffer.byteLength(path) <= 4096 && segments.length <= 64 &&
    segments.every(part => Buffer.byteLength(part) <= 255), 'Git worktree path exceeds its limit')
}

function limit(limits, key, fallback, ceiling) {
  const value = limits?.[key] ?? fallback
  requireCondition(Number.isSafeInteger(value) && value > 0 && value <= ceiling, `Invalid ${key}`)
  return value
}

function runGit(cwd, args, limits, { input, bound = 64 * 1024 } = {}) {
  const timeout = limit(limits, 'gitTimeoutMs', 30_000, 600_000)
  const operation = args.find(arg => !arg.startsWith('--'))
  return new Promise((accept, reject) => {
    const child = spawn('git', [...SAFE_GIT, ...args], {
      cwd,
      env: {
        PATH: process.env.PATH ?? '/usr/bin:/bin', LC_ALL: 'C', GIT_CONFIG_GLOBAL: '/dev/null',
        GIT_CONFIG_NOSYSTEM: '1', GIT_ATTR_NOSYSTEM: '1', GIT_OPTIONAL_LOCKS: '0',
        GIT_NO_LAZY_FETCH: '1', GIT_NO_REPLACE_OBJECTS: '1', GIT_TERMINAL_PROMPT: '0',
      },
      stdio: ['pipe', 'pipe', 'pipe'],
    })
    const chunks = []
    let length = 0
    let failure
    const stop = reason => {
      if (failure) return
      failure = reason
      child.kill('SIGKILL')
    }
    const timer = setTimeout(() => stop(new Error(`Git ${operation} timed out`)), timeout)
    child.stdout.on('data', chunk => {
      if (failure) return
      length += chunk.length
      if (length > bound) stop(new Error('Git output exceeds its limit'))
      else chunks.push(chunk)
    })
    child.stderr.resume()
    child.stdin.on('error', error => {
      if (error.code !== 'EPIPE') stop(error)
    })
    child.on('error', error => {
      failure ??= error
    })
    child.on('close', code => {
      clearTimeout(timer)
      if (failure) reject(failure)
      else if (code !== 0) reject(new Error(`Git ${operation} did not complete (exit ${code})`))
      else accept(Buffer.concat(chunks, length))
    })
    child.stdin.end(input)
  })
}

async function physicalDirectory(path) {
  const stat = await lstat(path, { bigint: true })
  requireCondition(stat.isDirectory() && await realpath(path) === path, 'Git directory must be a physical directory')
  return stat
}

async function readStable(path, expected, maxBytes) {
  const file = await open(path, FILE_FLAGS)
  try {
    const before = await file.stat({ bigint: true })
    requireCondition(before.isFile() && before.size <= BigInt(maxBytes), 'Git worktree file is unavailable or exceeds its limit')
    requireCondition(expected == null || sameStamp(before, expected), 'Git worktree changed during snapshot')
    const bytes = Buffer.alloc(Number(before.size) + 1)
    let count = 0
    while (count < bytes.length) {
      const { bytesRead } = await file.read(bytes, count, bytes.length - count, count)
      if (bytesRead === 0) break
      count += bytesRead
    }
    requireCondition(count === Number(before.size) && sameStamp(before, await file.stat({ bigint: true })) &&
      sameStamp(before, await lstat(path, { bigint: true })), 'Git worktree changed during snapshot')
    return bytes.subarray(0, count)
  } finally {
    await file.close()
  }
}

function sameStamp(left, right) {
  return left.dev === right.dev && left.ino === right.ino && left.mode === right.mode && left.nlink === right.nlink && left.size === right.size &&
    left.ctimeNs === right.ctimeNs && left.mtimeNs === right.mtimeNs
}

function gitIn(gitDir, workTree, args) {
  return [`--git-dir=${gitDir}`, `--work-tree=${workTree}`, ...args]
}

async function repositoryInfo(project, limits) {
  const repository = project?.repository
  requireCondition(exactPath(repository), 'Configure an absolute canonical project repository path')
  const rootStat = await physicalDirectory(repository)
  const commonGitDir = join(repository, '.git')
  const gitStat = await physicalDirectory(commonGitDir)
  requireCondition((await lstat(join(commonGitDir, 'config'))).isFile(), 'Git repository must have a physical configuration file')
  const objects = join(commonGitDir, 'objects')
  await physicalDirectory(objects)
  for (const child of ['worktrees', 'objects/info', 'objects/pack']) {
    const path = join(commonGitDir, child)
    if (await exists(path)) await physicalDirectory(path)
  }
  for (const child of ['objects/info/alternates', 'objects/info/http-alternates', 'commondir']) {
    requireCondition(await exists(join(commonGitDir, child)) === null, 'Git repository has an external object store')
  }
  const config = UTF8.decode(await runGit(repository,
    gitIn(commonGitDir, repository, ['config', '--local', '--name-only', '--list', '--no-includes', '-z']), limits))
  requireCondition(!config.split('\0').some(key => /^(?:include(?:if)?\.|extensions\.partialclone$|remote\..*\.promisor$)/i.test(key)),
    'Git repository uses an external configuration or partial clone')
  const format = UTF8.decode(await runGit(repository,
    gitIn(commonGitDir, repository, ['rev-parse', '--show-object-format']), limits)).trim()
  requireCondition(format === 'sha1' || format === 'sha256', 'Unsupported Git object format')
  const identity = sha256(JSON.stringify([repository, rootStat.dev.toString(), rootStat.ino.toString(),
    commonGitDir, gitStat.dev.toString(), gitStat.ino.toString(), format]))
  return { repository, commonGitDir, objects, format, identity }
}

export async function repositoryIdentity(project, limits) {
  return (await repositoryInfo(project, limits)).identity
}

function requireBaseline(info, baseline) {
  requireCondition(typeof baseline === 'string' && OBJECT_ID.test(baseline) &&
    baseline.length === (info.format === 'sha256' ? 64 : 40), 'Pass a full Git baseline commit ID')
}

async function taskPath(info, checkoutPath) {
  requireCondition(exactPath(checkoutPath) && checkoutPath !== info.repository &&
    !contained(info.repository, checkoutPath) && !contained(checkoutPath, info.repository),
  'Task worktree must be outside of the project repository')
  const parent = await physicalDirectory(dirname(checkoutPath))
  requireCondition(parent.uid === BigInt(process.geteuid()) && (parent.mode & 0o777n) === 0o700n, 'Task worktree parent must be private')
}

async function assertWorktree(info, checkoutPath, baseline) {
  requireBaseline(info, baseline)
  await taskPath(info, checkoutPath)
  await physicalDirectory(checkoutPath)
  const link = join(checkoutPath, '.git')
  const gitDir = UTF8.decode(await readStable(link, null, 8192)).match(/^gitdir: (.+)\n$/)?.[1]
  const admin = join(info.commonGitDir, 'worktrees')
  requireCondition(exactPath(gitDir) && dirname(gitDir) === admin && basename(gitDir) !== '', 'Unexpected task Git worktree metadata')
  await physicalDirectory(gitDir)
  const backlink = UTF8.decode(await readStable(join(gitDir, 'gitdir'), null, 8192)).trimEnd()
  const common = UTF8.decode(await readStable(join(gitDir, 'commondir'), null, 8192)).trimEnd()
  const head = UTF8.decode(await readStable(join(gitDir, 'HEAD'), null, 130)).trimEnd()
  requireCondition(backlink === link && resolve(gitDir, common) === info.commonGitDir && head === baseline,
    'Task worktree no longer matches its recorded detached baseline')
  return { ...info, gitDir, checkoutPath, baseline }
}

export async function requireTaskWorktree(project, checkoutPath, baseline, limits) {
  const info = await repositoryInfo(project, limits)
  if (project.identity != null) requireCondition(info.identity === project.identity, 'Registered project repository identity changed')
  return assertWorktree(info, checkoutPath, baseline)
}

async function baselineFiles(info, baseline, limits) {
  const fileLimit = limit(limits, 'maxWorktreeFiles', 10_000, 100_000)
  const byteLimit = limit(limits, 'maxWorktreeBytes', 128 * 1024 * 1024, 512 * 1024 * 1024)
  const git = args => gitIn(info.commonGitDir, info.repository, args)
  const commit = UTF8.decode(await runGit(info.repository, git(['rev-parse', '--verify', `${baseline}^{commit}`]), limits)).trim()
  requireCondition(commit === baseline, 'Baseline must name a commit object')
  const listing = await runGit(info.repository, git(['ls-tree', '-r', '-z', '-l', '--full-tree', baseline]), limits,
    { bound: Math.min(fileLimit * 4200 + 1, 32 * 1024 * 1024) })
  const entries = []
  const directories = new Set()
  const uniqueObjects = new Map()
  let bytes = 0
  const raw = UTF8.decode(listing).split('\0')
  requireCondition(raw.pop() === '', 'Incomplete Git baseline listing')
  for (const row of raw) {
    const parts = /^(100644|100755) blob ([a-f0-9]+) +(\d+)\t(.+)$/.exec(row)
    requireCondition(parts !== null, 'Git baseline contains a symbolic link, submodule or unsupported file type')
    const [, mode, objectId, rawSize, path] = parts
    fileName(path)
    let parent = dirname(path)
    while (parent !== '.' && !directories.has(parent)) {
      directories.add(parent)
      parent = dirname(parent)
    }
    const size = Number(rawSize)
    requireCondition(OBJECT_ID.test(objectId) && objectId.length === baseline.length && Number.isSafeInteger(size) &&
      size <= byteLimit - bytes && entries.length + directories.size < fileLimit, 'Git baseline exceeds the worktree entry or byte limit')
    uniqueObjects.set(objectId, size)
    entries.push({ path, objectId, mode })
    bytes += size
  }
  if (uniqueObjects.size === 0) return { entries, objects: new Map() }
  const result = await runGit(info.repository, git(['cat-file', '--batch']), limits, {
    input: [...uniqueObjects.keys()].join('\n') + '\n',
    bound: bytes + uniqueObjects.size * 100,
  })
  const objects = new Map()
  let offset = 0
  for (const [objectId, size] of uniqueObjects) {
    const end = result.indexOf(10, offset)
    requireCondition(end !== -1 && result.toString('ascii', offset, end) === `${objectId} blob ${size}`, 'Git returned an unexpected baseline object')
    const next = end + size + 1
    requireCondition(result[next] === 10, 'Git returned an incomplete baseline object')
    objects.set(objectId, result.subarray(end + 1, next))
    offset = next + 1
  }
  requireCondition(offset === result.length, 'Git returned extra baseline objects')
  return { entries, objects }
}

export async function createTaskWorktree(project, checkoutPath, baseline, limits) {
  const info = await repositoryInfo(project, limits)
  if (project.identity != null) requireCondition(info.identity === project.identity, 'Registered project repository identity changed')
  requireBaseline(info, baseline)
  await taskPath(info, checkoutPath)
  requireCondition(await exists(checkoutPath) === null, 'Task worktree already exists')
  const { entries, objects } = await baselineFiles(info, baseline, limits)
  requireCondition(await repositoryIdentity(project, limits) === info.identity, 'Registered project repository identity changed')
  await runGit(info.repository, gitIn(info.commonGitDir, info.repository,
    ['worktree', 'add', '--detach', '--no-checkout', '--', checkoutPath, baseline]), limits)
  const task = await assertWorktree(info, checkoutPath, baseline)
  for (const entry of entries) {
    const target = join(checkoutPath, entry.path)
    await mkdir(dirname(target), { recursive: true, mode: 0o700 })
    await writeFile(target, objects.get(entry.objectId), { flag: 'wx', mode: entry.mode === '100755' ? 0o700 : 0o600 })
  }
  await runGit(checkoutPath, gitIn(task.gitDir, checkoutPath, ['read-tree', baseline]), limits)
  return task
}

async function snapshotTree(checkoutPath, files, limits) {
  const fileLimit = limit(limits, 'maxWorktreeFiles', 10_000, 100_000)
  const byteLimit = limit(limits, 'maxWorktreeBytes', 128 * 1024 * 1024, 512 * 1024 * 1024)
  const entries = []
  const stamps = new Map()
  let seen = 0
  let bytes = 0
  async function visit(directory, prefix) {
    stamps.set(directory, await physicalDirectory(directory))
    const handle = await opendir(directory, { encoding: 'buffer' })
    for await (const child of handle) {
      const name = UTF8.decode(child.name)
      if (prefix === '' && name === '.git') continue
      requireCondition(++seen <= fileLimit, 'Git worktree exceeds its entry limit')
      const path = prefix + name
      fileName(path)
      const actual = join(directory, name)
      const stat = await lstat(actual, { bigint: true })
      if (stat.isDirectory()) {
        await visit(actual, path + '/')
        continue
      }
      requireCondition(stat.isFile() && stat.nlink === 1n, 'Git worktree contains a symbolic link, hard link or unsupported file type')
      const content = await readStable(actual, stat, byteLimit - bytes)
      stamps.set(actual, stat)
      entries.push({ path, mode: stat.mode & 0o100n ? '100755' : '100644' })
      bytes += content.length
      const target = join(files, path)
      await mkdir(dirname(target), { recursive: true, mode: 0o700 })
      await writeFile(target, content, { flag: 'wx', mode: 0o600 })
    }
  }
  await visit(checkoutPath, '')
  for (const [path, stamp] of stamps) {
    requireCondition(sameStamp(stamp, await lstat(path, { bigint: true })), 'Git worktree changed during snapshot')
  }
  return entries
}

export async function exportTaskDiff(project, checkoutPath, baseline, limits) {
  const task = await requireTaskWorktree(project, checkoutPath, baseline, limits)
  const maxPatch = limit(limits, 'maxPatchBytes', 128 * 1024, 16 * 1024 * 1024)
  const scratch = await mkdtemp(join(dirname(checkoutPath), '.cordiact-diff-'))
  try {
    const files = join(scratch, 'files')
    const gitDir = join(scratch, 'git')
    await mkdir(files, { mode: 0o700 })
    const entries = await snapshotTree(checkoutPath, files, limits)
    await runGit(scratch, ['init', '--bare', '--template=', `--object-format=${task.format}`, gitDir], limits)
    await writeFile(join(gitDir, 'objects', 'info', 'alternates'), task.objects + '\n', { mode: 0o600, flag: 'wx' })
    const git = (args, options) => runGit(scratch, gitIn(gitDir, files, args), limits, options)
    if (entries.length > 0) {
      const output = await git(['hash-object', '--no-filters', '-w', '--stdin-paths'], {
        input: entries.map(entry => './files/' + entry.path).join('\n') + '\n',
        bound: entries.length * (baseline.length + 1),
      })
      const ids = UTF8.decode(output).trimEnd().split('\n')
      requireCondition(ids.length === entries.length && ids.every(id => OBJECT_ID.test(id) && id.length === baseline.length),
        'Git returned an invalid snapshot')
      await git(['update-index', '-z', '--index-info'], {
        input: entries.map(({ mode, path }, index) => `${mode} ${ids[index]}\t${path}\0`).join(''),
      })
    }
    const output = await git(['diff', '--cached', '--full-index', '--binary', '--no-renames', '--no-ext-diff', '--no-textconv',
      '--no-color', '--src-prefix=a/', '--dst-prefix=b/', baseline, '--'], { bound: maxPatch })
    const current = await requireTaskWorktree(project, checkoutPath, baseline, limits)
    requireCondition(current.identity === task.identity && current.gitDir === task.gitDir, 'Task Git worktree changed during export')
    return { patch: UTF8.decode(output), revision: sha256(output) }
  } finally {
    await rm(scratch, { recursive: true, force: true })
  }
}
