import assert from 'node:assert/strict'
import { createHash } from 'node:crypto'
import { chmod, link, mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from 'node:fs/promises'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import test from 'node:test'
import { applyEdits, discardEditStaging, inspectEdits, prepareEdits } from '../project-edits.mjs'

const limits = { maxFiles: 4, maxFileBytes: 1024, maxPatchBytes: 4096 }
const hash = value => createHash('sha256').update(value).digest('hex')
const replacement = (path, oldText, newText) => ({ path, expectedRevision: hash(oldText), oldText, newText })

async function withCheckout(use) {
  const root = await mkdtemp(join(tmpdir(), 'cordiact-edits-'))
  try {
    const checkout = join(root, 'worktree')
    await mkdir(join(checkout, 'src'), { recursive: true })
    await use(checkout, root)
  } finally {
    await rm(root, { recursive: true, force: true })
  }
}

test('applies a before-bound edit, addition, and deletion in ordered atomic steps', async () => withCheckout(async checkout => {
  const original = '\uFEFFfirst\r\nold line\r\n'
  const changed = '\uFEFFfirst\r\nnew line\r\n'
  const edited = join(checkout, 'src', 'run with space.sh')
  const removed = join(checkout, 'remove.txt')
  const added = join(checkout, '.sample')
  await writeFile(edited, original)
  await chmod(edited, 0o750)
  await writeFile(removed, 'obsolete\n')
  const proposal = await prepareEdits(checkout, [
    { path: 'src/run with space.sh', expectedRevision: hash(original), oldText: 'old line', newText: 'new line' },
    { path: '.sample', action: 'add', expectedRevision: null, oldText: '', newText: 'value\n' },
    { path: 'remove.txt', action: 'delete', expectedRevision: hash('obsolete\n'), oldText: 'obsolete\n', newText: '' },
  ], limits)
  assert.equal(proposal.files[0].after, changed)
  assert.equal(proposal.files[0].afterSha256, hash(changed))
  assert.equal(await readFile(edited, 'utf8'), original)
  const receipts = []
  assert.deepEqual(await applyEdits(checkout, proposal, limits, (path, state) => receipts.push({ path, state })), receipts)
  assert.deepEqual(receipts.map(entry => entry.state), ['APPLIED', 'APPLIED', 'APPLIED'])
  assert.equal(await readFile(edited, 'utf8'), changed)
  assert.equal((await stat(edited)).mode & 0o777, 0o750)
  assert.equal(await readFile(added, 'utf8'), 'value\n')
  await assert.rejects(readFile(removed), { code: 'ENOENT' })
  assert.deepEqual(await inspectEdits(checkout, proposal, limits), receipts)
  await assert.rejects(applyEdits(checkout, proposal, limits), { code: 'STALE' })
  assert.deepEqual(await readdir(join(checkout, 'src')), ['run with space.sh'])
}))

test('validates every file before applying the first edit', async () => withCheckout(async checkout => {
  await writeFile(join(checkout, 'a'), 'old a')
  await writeFile(join(checkout, 'b'), 'old b')
  const proposal = await prepareEdits(checkout, [
    replacement('a', 'old a', 'new a'), replacement('b', 'old b', 'new b'),
  ], limits)
  await writeFile(join(checkout, 'b'), 'someone else wrote this')
  await assert.rejects(applyEdits(checkout, proposal, limits, () => assert.fail('stale edit must not publish')), { code: 'STALE' })
  assert.equal(await readFile(join(checkout, 'a'), 'utf8'), 'old a')
  assert.deepEqual(await inspectEdits(checkout, proposal, limits), [
    { path: 'a', state: 'UNCHANGED' }, { path: 'b', state: 'UNKNOWN' },
  ])
  assert.deepEqual((await readdir(checkout)).sort(), ['a', 'b', 'src'])
}))

test('an interrupted checkpoint leaves an identifiable partial result and removes staging', async () => withCheckout(async checkout => {
  await writeFile(join(checkout, 'a'), 'old a')
  await writeFile(join(checkout, 'src', 'b'), 'old b')
  const proposal = await prepareEdits(checkout, [
    replacement('a', 'old a', 'new a'), replacement('src/b', 'old b', 'new b'),
  ], limits)
  await assert.rejects(applyEdits(checkout, proposal, limits, (path, state) => {
    assert.equal(path, 'a')
    assert.equal(state, 'APPLIED')
    throw new Error('receipt store unavailable')
  }), /receipt store unavailable/)
  assert.deepEqual(await inspectEdits(checkout, proposal, limits), [
    { path: 'a', state: 'APPLIED' }, { path: 'src/b', state: 'UNCHANGED' },
  ])
  assert.deepEqual(await readdir(join(checkout, 'src')), ['b'])
  assert.equal(await readFile(join(checkout, 'a'), 'utf8'), 'new a')
  await assert.rejects(applyEdits(checkout, proposal, limits), { code: 'STALE' })
}))

test('handles interrupted no-overwrite publication cleanup without deleting the result', async () => withCheckout(async checkout => {
  const proposal = await prepareEdits(checkout, [
    { path: 'new.txt', action: 'add', expectedRevision: null, oldText: '', newText: 'new' },
  ], limits)
  const staged = join(checkout, '.cordiact-stage-' + proposal.stagingId + '-0')
  const destination = join(checkout, 'new.txt')
  await writeFile(staged, 'new')
  await link(staged, destination)
  assert.deepEqual(await inspectEdits(checkout, proposal, limits), [{ path: 'new.txt', state: 'UNKNOWN' }])
  await discardEditStaging(checkout, proposal, limits)
  assert.deepEqual(await inspectEdits(checkout, proposal, limits), [{ path: 'new.txt', state: 'APPLIED' }])
  await assert.rejects(readFile(staged), { code: 'ENOENT' })
}))

test('refuses scope escapes, links, duplicate paths, ambiguous text, and oversized or altered proposals', async () => withCheckout(async (checkout, root) => {
  const outside = join(root, 'outside')
  await mkdir(outside)
  await writeFile(join(outside, 'external'), 'old')
  await symlink(outside, join(checkout, 'elsewhere'))
  await symlink(join(outside, 'external'), join(checkout, 'symlink'))
  await link(join(outside, 'external'), join(checkout, 'hardlink'))
  for (const path of ['../outside/external', '.GIT/config', 'elsewhere/external', 'symlink', 'hardlink',
    '.cordiact-stage-test', '/absolute', 'src/../hardlink']) {
    await assert.rejects(prepareEdits(checkout, [replacement(path, 'old', 'new')], limits), undefined, path)
  }
  await writeFile(join(checkout, 'source'), 'first first')
  const edit = { ...replacement('source', 'first first', 'later'), oldText: 'first' }
  await assert.rejects(prepareEdits(checkout, [edit], limits), /appear exactly once/)
  const exact = replacement('source', 'first first', 'later')
  await assert.rejects(prepareEdits(checkout, [exact, exact], limits), /only once/)
  await assert.rejects(prepareEdits(checkout, [exact], { ...limits, maxPatchBytes: 12 }), /byte limit/)
  await assert.rejects(prepareEdits(checkout, [{ ...exact, newText: '\uD800' }], limits), /UTF-8/)
  const proposal = await prepareEdits(checkout, [exact], limits)
  proposal.files[0].after = 'unapproved'
  await assert.rejects(applyEdits(checkout, proposal, limits), /proposal content changed/)
  assert.equal(await readFile(join(checkout, 'source'), 'utf8'), 'first first')
  assert.equal(await readFile(join(outside, 'external'), 'utf8'), 'old')
}))
