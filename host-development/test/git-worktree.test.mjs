import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import { chmod, mkdir, mkdtemp, readFile, rm, symlink, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { createTaskWorktree, exportTaskDiff, repositoryIdentity, requireTaskWorktree } from '../git-worktree.mjs'

const isolatedEnv = { PATH: process.env.PATH, GIT_CONFIG_NOSYSTEM: '1', GIT_CONFIG_GLOBAL: '/dev/null', GIT_OPTIONAL_LOCKS: '0' }

function git(repository, ...args) {
  return execFileSync('git', ['-C', repository, ...args], { env: isolatedEnv, encoding: 'utf8' }).trim()
}

async function fixture(run, format = 'sha1') {
  const root = await mkdtemp(join(tmpdir(), 'cordiact-git-fixture-'))
  try {
    const repository = join(root, 'original')
    const runs = join(root, 'runs')
    await mkdir(repository)
    await mkdir(runs, { mode: 0o700 })
    git(repository, 'init', '-q', '--template=', `--object-format=${format}`)
    await mkdir(join(repository, 'src'))
    await writeFile(join(repository, 'src', 'first.txt'), 'old first\n')
    await writeFile(join(repository, 'obsolete.txt'), 'old obsolete\n')
    await writeFile(join(repository, '.gitignore'), '*.generated\n')
    await writeFile(join(repository, '.gitattributes'), 'src/*.txt filter=fixture diff=fixture\n')
    git(repository, 'add', '.')
    git(repository, '-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', 'commit', '-qm', 'Fixture baseline')
    const baseline = git(repository, 'rev-parse', 'HEAD')
    const project = { id: 'fixture', repository }
    project.identity = await repositoryIdentity(project)
    await run({ root, repository, runs, project, baseline })
  } finally {
    await rm(root, { recursive: true, force: true })
  }
}

test('creates distinct detached native worktrees and exports all working changes without staging them', () => fixture(async ({
  repository, runs, project, baseline,
}) => {
  const first = join(runs, 'first')
  const second = join(runs, 'second')
  await writeFile(join(repository, 'src', 'first.txt'), 'operator staged\n')
  git(repository, 'add', 'src/first.txt')
  await writeFile(join(repository, 'src', 'first.txt'), 'operator unstaged\n')
  const originalIndex = await readFile(join(repository, '.git', 'index'))
  const refs = git(repository, 'show-ref')
  const firstTask = await createTaskWorktree(project, first, baseline)
  const secondTask = await createTaskWorktree(project, second, baseline)
  assert.notEqual(firstTask.gitDir, secondTask.gitDir)
  assert.equal(git(first, 'rev-parse', 'HEAD'), baseline)
  assert.equal(git(second, 'rev-parse', 'HEAD'), baseline)
  assert.equal(git(first, 'branch', '--show-current'), '')
  assert.equal(await readFile(join(first, 'src', 'first.txt'), 'utf8'), 'old first\n')
  assert.equal((await exportTaskDiff(project, first, baseline)).patch, '')

  const taskIndex = await readFile(join(firstTask.gitDir, 'index'))
  await writeFile(join(first, 'src', 'first.txt'), 'new first\n')
  await rm(join(first, 'obsolete.txt'))
  await writeFile(join(first, 'new with spaces.txt'), 'new content\n')
  await writeFile(join(first, 'ignored.generated'), 'included artifact\n')
  await chmod(join(first, 'new with spaces.txt'), 0o700)
  const diff = await exportTaskDiff(project, first, baseline)
  assert.match(diff.patch, /-old first\n\+new first/)
  assert.match(diff.patch, /-old obsolete/)
  assert.match(diff.patch, /new with spaces\.txt\nnew file mode 100755/)
  assert.match(diff.patch, /\+included artifact/)
  assert.equal(diff.revision, createHash('sha256').update(diff.patch).digest('hex'))
  assert.deepEqual(await exportTaskDiff(project, first, baseline), diff)
  assert.deepEqual(await readFile(join(firstTask.gitDir, 'index')), taskIndex)
  assert.equal((await exportTaskDiff(project, second, baseline)).patch, '')
  assert.equal(git(repository, 'show-ref'), refs)
  assert.deepEqual(await readFile(join(repository, '.git', 'index')), originalIndex)
  assert.equal(await readFile(join(repository, 'src', 'first.txt'), 'utf8'), 'operator unstaged\n')
  const patchFile = join(runs, 'export.patch')
  await writeFile(patchFile, diff.patch)
  git(second, 'apply', '--check', patchFile)
  git(second, 'apply', patchFile)
  assert.deepEqual(await exportTaskDiff(project, second, baseline), diff)
}))

test('checkout and diff never run source repository hooks, filters or external diff drivers', () => fixture(async ({
  root, repository, runs, project, baseline,
}) => {
  const marker = join(root, 'executed')
  const hooks = join(root, 'hooks')
  await mkdir(hooks)
  await writeFile(join(hooks, 'post-checkout'), `#!/bin/sh\nprintf checked > "${marker}"\n`, { mode: 0o700 })
  git(repository, 'config', 'core.hooksPath', hooks)
  git(repository, 'config', 'filter.fixture.smudge', `touch "${marker}" && cat`)
  git(repository, 'config', 'filter.fixture.clean', `touch "${marker}" && cat`)
  git(repository, 'config', 'diff.fixture.command', `touch "${marker}"`)
  git(repository, 'config', 'diff.fixture.textconv', `touch "${marker}"`)
  const path = join(runs, 'task')
  await createTaskWorktree(project, path, baseline)
  assert.equal(await readFile(join(path, 'src', 'first.txt'), 'utf8'), 'old first\n')
  await writeFile(join(path, 'src', 'first.txt'), 'changed\n')
  assert.match((await exportTaskDiff(project, path, baseline)).patch, /\+changed/)
  await assert.rejects(readFile(marker), { code: 'ENOENT' })
}))

test('rejects limits, symbolic paths, abandoned staging and mismatched worktree identity', () => fixture(async ({
  root, repository, runs, project, baseline,
}) => {
  const path = join(runs, 'task')
  await assert.rejects(createTaskWorktree(project, path, baseline.slice(0, 8)), /full Git baseline/)
  await assert.rejects(createTaskWorktree(project, path, baseline, { maxWorktreeFiles: 1 }), /exceeds/)
  const task = await createTaskWorktree(project, path, baseline)
  await writeFile(join(path, 'src', 'first.txt'), 'changed\n')
  await assert.rejects(exportTaskDiff(project, path, baseline, { maxPatchBytes: 12 }), /exceeds/)
  const src = join(path, 'src')
  await symlink(join(repository, 'src', 'first.txt'), join(src, 'outside.txt'))
  await assert.rejects(exportTaskDiff(project, path, baseline), /symbolic link/)
  await rm(join(src, 'outside.txt'))
  await writeFile(join(src, '.cordiact-stage-sample-0'), 'unpublished artifact\n')
  await assert.rejects(exportTaskDiff(project, path, baseline), /Unsupported Git worktree path/)
  await rm(join(src, '.cordiact-stage-sample-0'))
  await assert.rejects(requireTaskWorktree({ ...project, identity: 'changed' }, path, baseline), /repository identity changed/)
  await writeFile(join(task.gitDir, 'gitdir'), join(root, 'somewhere', '.git') + '\n')
  await assert.rejects(exportTaskDiff(project, path, baseline), /no longer matches/)
}))

test('pins and compares a SHA-256 Git repository without truncating commit or object IDs', () => fixture(async ({
  runs, project, baseline,
}) => {
  assert.equal(baseline.length, 64)
  const path = join(runs, 'sha256-task')
  await createTaskWorktree(project, path, baseline)
  await writeFile(join(path, 'src', 'first.txt'), 'changed SHA-256\n')
  const { patch } = await exportTaskDiff(project, path, baseline)
  assert.match(patch, /\nindex [a-f0-9]{64}\.\.[a-f0-9]{64} 100644\n/)
  assert.match(patch, /\+changed SHA-256/)
}, 'sha256'))
