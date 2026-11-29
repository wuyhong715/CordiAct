import assert from 'node:assert/strict';
import { execFileSync, spawn, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import { once } from 'node:events';
import { setTimeout as delay } from 'node:timers/promises';

const cli = fileURLToPath(new URL('../cli.mjs', import.meta.url));
const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

function fixture(t) {
  const root = mkdtempSync(join(tmpdir(), 'cordiact-host-test-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const repository = join(root, 'repository');
  mkdirSync(repository);
  const git = (...args) => execFileSync('git', ['-C', repository, ...args], { encoding: 'utf8' }).trim();
  git('init', '-q');
  git('config', 'user.name', 'Fixture');
  git('config', 'user.email', 'fixture@example.test');
  git('config', 'commit.gpgSign', 'false');
  writeFileSync(join(repository, 'first.txt'), 'alpha\n');
  writeFileSync(join(repository, 'second.txt'), 'beta\n');
  git('add', '--', 'first.txt', 'second.txt');
  git('commit', '-qm', 'Fixture baseline');
  const baseline = git('rev-parse', 'HEAD');
  const originalIndex = sha256(readFileSync(join(repository, '.git', 'index')));
  const originalRefs = git('show-ref');
  const config = join(root, 'host.json');
  const state = join(root, 'state');
  const verificationCalls = join(root, 'verification-calls');
  const verificationPid = join(root, 'verification-pid');
  const preset = (source) => ({ executable: process.execPath, args: ['-e', source] });
  writeFileSync(config, JSON.stringify({
    version: 1,
    stateDirectory: state,
    projects: {
      sample: {
        repository,
        verification: {
          check: preset(`const f=require('node:fs'); if(f.readFileSync('first.txt','utf8')!=='new alpha\\n') process.exit(3); f.appendFileSync(${JSON.stringify(verificationCalls)},'1'); console.log('checked')`),
          fail: preset("console.error('fixture failure'); process.exit(17)"),
          timeout: { ...preset("setInterval(()=>{},2000)"), timeoutMs: 150 },
          interruption: preset(`require('node:fs').writeFileSync(${JSON.stringify(verificationPid)},String(process.pid),{flag:'wx'}); setInterval(()=>{},2000)`),
        },
      },
    },
  }), { mode: 0o600 });
  function invoke(args, input) {
    return spawnSync(process.execPath, [cli, '--config', config, ...args], {
      input: input == null ? null : JSON.stringify(input), encoding: 'utf8', timeout: 15_000, maxBuffer: 2 * 1024 * 1024,
    });
  }
  function run(args, input) {
    const result = invoke(args, input);
    assert.equal(result.status, 0, result.error?.message ?? result.stderr);
    return JSON.parse(result.stdout);
  }
  function edit(path, before, after) {
    return { path, expectedRevision: sha256(before), oldText: before.trimEnd(), newText: after.trimEnd() };
  }
  return { root, repository, baseline, state, config, run, invoke, edit, verificationCalls, verificationPid, assertOriginal() {
    assert.equal(git('rev-parse', 'HEAD'), baseline);
    assert.equal(git('show-ref'), originalRefs);
    assert.equal(sha256(readFileSync(join(repository, '.git', 'index'))), originalIndex);
    assert.equal(readFileSync(join(repository, 'first.txt'), 'utf8'), 'alpha\n');
    assert.equal(git('status', '--porcelain'), '');
  } };
}

test('an operator can isolate two worktrees, apply a bound two-file proposal, export changes, and verify once', (t) => {
  const f = fixture(t);
  const run = f.run(['create', 'change-one', 'sample', f.baseline]);
  const other = f.run(['create', 'change-two', 'sample', f.baseline]);
  assert.equal(run.state, 'READY');
  assert.equal(run.active, null);
  assert.notEqual(run.checkout, other.checkout);
  assert.equal(f.run(['create', 'change-one', 'sample', f.baseline]).checkout, run.checkout);
  const edits = [f.edit('first.txt', 'alpha\n', 'new alpha\n'), f.edit('second.txt', 'beta\n', 'new beta\n')];
  const plan = f.run(['prepare', 'change-one', 'patch-one'], edits);
  assert.equal(plan.state, 'PREPARED');
  assert.deepEqual(plan.preview.map(({ before, after }) => [before, after]), [
    ['alpha\n', 'new alpha\n'], ['beta\n', 'new beta\n'],
  ]);
  assert.equal(f.run(['status', 'change-one']).operations[0].preview, undefined);
  assert.equal(f.invoke(['apply', 'change-one', 'patch-one', '0'.repeat(64)]).status, 1);
  assert.equal(readFileSync(join(run.checkout, 'first.txt'), 'utf8'), 'alpha\n');
  const applied = f.run(['apply', 'change-one', 'patch-one', plan.approval]);
  assert.equal(applied.state, 'APPLIED');
  assert.deepEqual(applied.files.map((file) => file.state), ['APPLIED', 'APPLIED']);
  assert.deepEqual(f.run(['apply', 'change-one', 'patch-one', plan.approval]), applied);
  assert.equal(f.run(['prepare', 'change-one', 'patch-one'], edits).preview, null);
  assert.equal(f.run(['diff', 'change-two']).patch, '');
  const exported = f.run(['diff', 'change-one']);
  assert.match(exported.patch, /\+new alpha/);
  assert.match(exported.patch, /\+new beta/);
  const verification = f.run(['plan-verification', 'change-one', 'check-one', 'check']);
  assert.equal(verification.revision, exported.revision);
  assert.equal(verification.state, 'NOT_RUN');
  const checked = f.run(['verify', 'change-one', 'check-one', verification.approval]);
  assert.equal(checked.state, 'PASSED');
  assert.equal(checked.exitCode, 0);
  assert.equal(checked.observedAfterRevision, exported.revision);
  assert.match(checked.output, /checked/);
  assert.deepEqual(f.run(['verify', 'change-one', 'check-one', verification.approval]), checked);
  assert.equal(readFileSync(f.verificationCalls, 'utf8'), '1');
  f.assertOriginal();
});

test('a killed CLI leaves a running verification uncertain and handing off does not relaunch it', async (t) => {
  const f = fixture(t);
  f.run(['create', 'interrupted', 'sample', f.baseline]);
  const plan = f.run(['plan-verification', 'interrupted', 'test-once', 'interruption']);
  const child = spawn(process.execPath, [cli, '--config', f.config, 'verify', 'interrupted', 'test-once', plan.approval],
    { stdio: 'ignore' });
  const closed = once(child, 'close');
  try {
    const deadline = Date.now() + 5000;
    while (!existsSync(f.verificationPid) && Date.now() < deadline) await delay(20);
    assert.ok(existsSync(f.verificationPid), 'the configured verification subprocess actually started');
    const originalPid = readFileSync(f.verificationPid, 'utf8');
    const live = f.run(['status', 'interrupted']);
    assert.equal(live.active.kind, 'verify');
    assert.equal(live.operations[0].state, 'RUNNING');
    assert.equal(f.invoke(['diff', 'interrupted']).status, 1);
    child.kill('SIGKILL');
    assert.deepEqual(await closed, [null, 'SIGKILL']);
    const reconciled = f.run(['status', 'interrupted']);
    assert.equal(reconciled.active, null);
    assert.equal(reconciled.operations[0].state, 'UNKNOWN');
    assert.equal(f.run(['verify', 'interrupted', 'test-once', plan.approval]).state, 'UNKNOWN');
    assert.equal(readFileSync(f.verificationPid, 'utf8'), originalPid);
    assert.equal(f.invoke(['diff', 'interrupted']).status, 1);
  } finally {
    child.kill('SIGKILL');
    await closed;
    if (existsSync(f.verificationPid)) {
      const pid = Number(readFileSync(f.verificationPid, 'utf8'));
      if (Number.isInteger(pid) && pid > 1) {
        try { process.kill(-pid, 'SIGKILL'); } catch (error) { if (error.code !== 'ESRCH') throw error; }
      }
    }
  }
});

test('stale plans, verification exit status, timeout and interrupted receipts survive a new CLI process', (t) => {
  const f = fixture(t);
  const run = f.run(['create', 'stale', 'sample', f.baseline]);
  const plan = f.run(['prepare', 'stale', 'different'], [f.edit('first.txt', 'alpha\n', 'change\n')]);
  writeFileSync(join(run.checkout, 'second.txt'), 'other owner edit\n');
  assert.equal(f.run(['apply', 'stale', 'different', plan.approval]).state, 'STALE');
  assert.equal(readFileSync(join(run.checkout, 'first.txt'), 'utf8'), 'alpha\n');
  for (const [preset, expected, code] of [['fail', 'FAILED', 17], ['timeout', 'TIMEOUT', null]]) {
    const verify = f.run(['plan-verification', 'stale', preset, preset]);
    const receipt = f.run(['verify', 'stale', preset, verify.approval]);
    assert.equal(receipt.state, expected);
    assert.equal(receipt.exitCode, code);
  }
  const recovery = f.run(['prepare', 'stale', 'recover'], [
    f.edit('first.txt', 'alpha\n', 'modified\n'),
    f.edit('second.txt', 'other owner edit\n', 'modified too\n'),
  ]);
  // The first atomic replacement was visible when the controlling process stopped.
  writeFileSync(join(run.checkout, 'first.txt'), 'modified\n');
  const db = new DatabaseSync(join(f.state, 'tasks.sqlite'));
  try {
    const row = JSON.parse(db.prepare('SELECT document FROM task_runs WHERE id = ?').get('stale').document);
    row.operations.recover.state = 'RUNNING';
    row.active = { kind: 'apply', operationId: 'recover', owner: { boot: 'prior boot', pid: 99999, started: '0' } };
    db.prepare('UPDATE task_runs SET document = ? WHERE id = ?').run(JSON.stringify(row), 'stale');
  } finally { db.close(); }
  assert.equal(f.run(['status', 'stale']).operations.at(-1).state, 'UNKNOWN');
  assert.equal(f.run(['apply', 'stale', 'recover', recovery.approval]).state, 'UNKNOWN');
  const reconciled = f.run(['reconcile', 'stale', 'recover']);
  assert.equal(reconciled.state, 'PARTIAL');
  assert.deepEqual(reconciled.files.map((file) => file.state), ['APPLIED', 'UNCHANGED']);
  assert.equal(readFileSync(join(run.checkout, 'second.txt'), 'utf8'), 'other owner edit\n');
  f.assertOriginal();
});
