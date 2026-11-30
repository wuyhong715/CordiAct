import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { X509Certificate } from 'node:crypto';
import { chmod, mkdir, mkdtemp, readFile, rename, rm, writeFile } from 'node:fs/promises';
import { request } from 'node:https';
import { createServer } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import test from 'node:test';
import { setTimeout as wait } from 'node:timers/promises';
import { loadHostConfig } from '../config.mjs';
import { DevelopmentTasks } from '../development-task.mjs';
import { issueObservation, listenTaskObserver, revokeObservation } from '../observe.mjs';
import { sha256 } from '../task-store.mjs';

async function freePort() {
  const server = createServer();
  await new Promise((resolve, reject) => {
    server.once('error', reject);
    server.listen(0, '127.0.0.1', resolve);
  });
  const { port } = server.address();
  await new Promise(resolve => server.close(resolve));
  return port;
}

async function tlsIdentity(root, name) {
  const cert = join(root, name + '-cert.pem');
  const key = join(root, name + '-key.pem');
  execFileSync('openssl', ['req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1',
    '-sha256', '-nodes', '-days', '1', '-subj', '/CN=127.0.0.1', '-addext', 'subjectAltName=IP:127.0.0.1',
    '-keyout', key, '-out', cert], { stdio: 'ignore' });
  await chmod(key, 0o600);
  return { cert, key, ca: await readFile(cert) };
}

async function fixture(body) {
  const root = await mkdtemp(join(tmpdir(), 'cordiact-observer-'));
  let tasks;
  let listener;
  try {
    const repository = join(root, 'repo');
    await mkdir(repository);
    const git = (...args) => execFileSync('git', ['-C', repository, ...args], { encoding: 'utf8' }).trim();
    git('init', '-q', '--template=');
    await writeFile(join(repository, 'readme.txt'), 'baseline\n');
    git('add', '.');
    git('-c', 'user.name=Fixture', '-c', 'user.email=fixture@example.invalid', '-c', 'commit.gpgSign=false', 'commit', '-qm', 'Baseline');
    const baseline = git('rev-parse', 'HEAD');
    const { cert, key, ca } = await tlsIdentity(root, 'fixture');
    const port = await freePort();
    const configPath = join(root, 'config.json');
    await writeFile(configPath, JSON.stringify({
      version: 1, stateDirectory: join(root, 'state'),
      projects: { sample: { repository, verification: { check: {
        executable: process.execPath, args: ['-e', 'console.log("private verifier output")'], env: { FIXTURE: 'private-env' },
      } } }, other: { repository } },
      observer: { bindAddress: '127.0.0.1', host: '127.0.0.1', port, certificateFile: cert, privateKeyFile: key },
    }), { mode: 0o600 });
    const config = loadHostConfig(configPath);
    tasks = new DevelopmentTasks(config);
    const run = await tasks.create('run-one', 'sample', baseline);
    await tasks.create('run-other', 'other', baseline);
    const start = async (newConfig = config) => {
      await listener?.close();
      listener = await listenTaskObserver(newConfig);
      return listener;
    };
    await start();
    await body({ root, repository, config, tasks, run, baseline, ca, start, listener });
  } finally {
    await listener?.close();
    tasks?.close();
    await rm(root, { recursive: true, force: true });
  }
}

function read(fixture, grant, path = '/v1/task/status', options = {}) {
  const headers = { accept: 'application/json', ...options.headers };
  if (grant) headers.authorization = 'Bearer ' + grant.token;
  return new Promise((resolve, reject) => {
    const req = request({
      host: '127.0.0.1', port: fixture.config.observer.port, path, method: options.method ?? 'GET',
      minVersion: options.minVersion ?? 'TLSv1.3', maxVersion: options.maxVersion ?? 'TLSv1.3',
      ca: options.ca ?? fixture.ca, agent: false, headers, timeout: 7000,
    }, response => {
      let body = '';
      const protocol = response.socket.getProtocol();
      response.setEncoding('utf8');
      response.on('data', chunk => { body += chunk; });
      response.on('error', reject);
      response.on('end', () => {
        try { resolve({ code: response.statusCode, protocol, headers: response.headers, body: JSON.parse(body) }); }
        catch (error) { reject(error); }
      });
    });
    req.once('error', reject);
    req.once('timeout', () => req.destroy(new Error('Request timed out')));
    req.end();
  });
}

test('observes a pinned task and separately granted diff over real HTTPS without host-private data', () => fixture(async f => {
  const plan = await f.tasks.prepare(f.run.id, 'edit', [{
    path: 'readme.txt', expectedRevision: sha256('baseline\n'), oldText: 'baseline', newText: 'updated',
  }]);
  await f.tasks.apply(f.run.id, 'edit', plan.approval);
  const check = await f.tasks.planVerification(f.run.id, 'check-run', 'check');
  await f.tasks.verify(f.run.id, 'check-run', check.approval);
  const { grantId, grant } = await issueObservation(f.config, 'sample', f.run.id, { allowDiff: true });
  assert.match(grantId, /^[a-f0-9]{32}$/);
  assert.equal(grant.certificateSha256, sha256(new X509Certificate(f.ca).raw));
  assert.deepEqual(Object.keys(grant).sort(), [
    'version', 'host', 'port', 'certificateSha256', 'projectId', 'runId', 'baseline', 'expiresAtMillis', 'allowDiff', 'token',
  ].sort());
  const status = await read(f, grant);
  assert.equal(status.code, 200);
  assert.equal(status.protocol, 'TLSv1.3');
  assert.equal(status.headers['content-type'], 'application/json; charset=utf-8');
  assert.equal(status.headers['cache-control'], 'no-store');
  assert.equal(status.body.version, 1);
  assert.equal(status.body.projectId, 'sample');
  assert.equal(status.body.runId, f.run.id);
  assert.equal(status.body.baseline, f.baseline);
  assert.equal(status.body.state, 'READY');
  assert.equal(status.body.active, null);
  const [patch, verify] = status.body.operations;
  assert.deepEqual(patch.files, [{
    path: 'readme.txt', beforeSha256: sha256('baseline\n'), afterSha256: sha256('updated\n'),
    state: 'APPLIED', checkpointed: true,
  }]);
  assert.equal(verify.exitCode, 0);
  assert.equal(verify.state, 'PASSED');
  assert.equal(verify.preset, 'check');
  assert.ok(Number.isSafeInteger(verify.durationMs));
  assert.equal(verify.truncated, false);
  const serialized = JSON.stringify(status.body);
  for (const privateText of [f.root, plan.approval, check.approval, 'private verifier output', 'private-env', 'checkout', 'repositoryIdentity', 'approval', 'command', 'inputDigest']) {
    assert.equal(serialized.includes(privateText), false, privateText);
  }
  const diff = await read(f, grant, '/v1/task/diff');
  assert.equal(diff.code, 200);
  assert.equal(diff.body.revision, sha256(diff.body.patch));
  assert.equal(diff.body.revision, verify.observedAfterRevision);
  assert.match(diff.body.patch, /-baseline\n\+updated/);
  assert.equal(await readFile(join(f.repository, 'readme.txt'), 'utf8'), 'baseline\n');
  const databasePath = join(f.config.stateDirectory, 'observer-grants.sqlite');
  const database = new DatabaseSync(databasePath, { readOnly: true });
  try {
    const saved = database.prepare('SELECT digest FROM observer_grants WHERE grantId = ?').get(grantId);
    assert.equal(saved.digest, sha256(grant.token));
    assert.equal((await readFile(databasePath)).includes(Buffer.from(grant.token)), false);
  } finally { database.close(); }
  await f.start();
  assert.deepEqual((await read(f, grant)).body, status.body);
  assert.deepEqual((await read(f, grant, '/v1/task/diff')).body, diff.body);
  assert.deepEqual(revokeObservation(f.config, grantId), { revoked: true });
  assert.equal((await read(f, grant)).code, 401);
  assert.deepEqual(revokeObservation(f.config, grantId), { revoked: false });
}));

test('declines unsupported requests, wrong scopes, TLS downgrade, and expired or rotated grants', () => fixture(async f => {
  const { grant } = await issueObservation(f.config, 'sample', f.run.id);
  assert.ok(grant.expiresAtMillis - Date.now() > 14 * 60_000);
  assert.equal((await read(f, grant, '/v1/task/diff')).code, 403);
  assert.equal((await read(f, null)).code, 401);
  assert.equal((await read(f, { token: 'a'.repeat(64) })).code, 401);
  assert.equal((await read(f, grant, '/v1/task/status?run=run-other')).code, 404);
  assert.equal((await read(f, grant, '/v1/task/%73tatus')).code, 404);
  assert.equal((await read(f, grant, '/v1/task/apply')).code, 404);
  assert.equal((await read(f, grant, '/v1/task/status', { method: 'POST' })).code, 403);
  assert.equal((await read(f, grant, '/v1/task/status', { headers: { 'content-length': '1' } })).code, 403);
  await assert.rejects(read(f, grant, '/v1/task/status', { minVersion: 'TLSv1.2', maxVersion: 'TLSv1.2' }));
  await assert.rejects(issueObservation(f.config, 'other', f.run.id), /task_unavailable/);
  await assert.rejects(issueObservation(f.config, 'sample', 'run-other'), /task_unavailable/);
  const { grant: short } = await issueObservation(f.config, 'sample', f.run.id, { ttlMillis: 1000 });
  await wait(Math.max(0, short.expiresAtMillis - Date.now() + 20));
  assert.equal((await read(f, short)).code, 403);

  const replacement = await tlsIdentity(f.root, 'replacement');
  const config = { ...f.config, observer: { ...f.config.observer, certificateFile: replacement.cert, privateKeyFile: replacement.key } };
  await f.start(config);
  await assert.rejects(read(f, grant));
  assert.equal((await read(f, grant, '/v1/task/status', { ca: replacement.ca })).code, 403);
  const { grant: rotated } = await issueObservation(config, 'sample', f.run.id);
  assert.equal((await read(f, rotated, '/v1/task/status', { ca: replacement.ca })).code, 200);
}));

test('refuses a project mapping change and retires listener on abort', () => fixture(async f => {
  const { grant } = await issueObservation(f.config, 'sample', f.run.id);
  const moved = join(f.root, 'moved');
  await rename(f.repository, moved);
  try { assert.equal((await read(f, grant)).code, 409); }
  finally { await rename(moved, f.repository); }
  const controller = new AbortController();
  await f.listener.close();
  const listener = await listenTaskObserver(f.config, { signal: controller.signal });
  try {
    assert.equal((await read(f, grant)).code, 200);
    controller.abort();
    await listener.closed;
    await assert.rejects(read(f, grant));
  } finally { await listener.close(); }
}));

test('bounds pending diff reads and drops a captured response when its grant was revoked', t => fixture(async f => {
  const { grantId, grant } = await issueObservation(f.config, 'sample', f.run.id, { allowDiff: true });
  const original = DevelopmentTasks.prototype.diff;
  const captured = Promise.withResolvers();
  const submit = Promise.withResolvers();
  const observe = t.mock.method(DevelopmentTasks.prototype, 'diff', async function (runId) {
    const result = await original.call(this, runId);
    captured.resolve();
    await submit.promise;
    return result;
  });
  const waiting = read(f, grant, '/v1/task/diff');
  try {
    await captured.promise;
    assert.equal((await read(f, grant, '/v1/task/diff')).code, 409);
    assert.deepEqual(revokeObservation(f.config, grantId), { revoked: true });
    submit.resolve();
    const denied = await waiting;
    assert.equal(denied.code, 401);
    assert.deepEqual(denied.body, { error: 'unauthorized' });
    assert.equal(observe.mock.callCount(), 1);
  } finally { submit.resolve(); await waiting.catch(() => {}); }
}));
