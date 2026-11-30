import { createPrivateKey, randomBytes, X509Certificate } from 'node:crypto';
import { closeSync, constants, fchmodSync, fstatSync, lstatSync, openSync, readSync } from 'node:fs';
import { createServer } from 'node:https';
import { isIP } from 'node:net';
import { isAbsolute, join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { commitHash, identifier, sha256Hash } from './config.mjs';
import { DevelopmentTasks } from './development-task.mjs';
import { repositoryIdentity } from './git-worktree.mjs';
import { sha256 } from './task-store.mjs';

const DEFAULT_TTL = 15 * 60_000;
const MAX_TTL = 24 * 60 * 60_000;
const MAX_GRANTS = 64;
const MAX_STATUS = 512 * 1024;
const MAX_PATCH = 2 * 1024 * 1024;
const MAX_DIFF_RESPONSE = 13 * 1024 * 1024;
const MAX_CONNECTIONS = 16;
const GRANT_ID = /^[a-f0-9]{32}$/;
const STATES = {
  run: new Set(['CREATING', 'READY', 'UNKNOWN']),
  patch: new Set(['PREPARED', 'RUNNING', 'APPLIED', 'STALE', 'FAILED', 'PARTIAL', 'UNKNOWN']),
  verification: new Set(['NOT_RUN', 'RUNNING', 'STALE', 'PASSED', 'FAILED', 'TIMEOUT', 'UNKNOWN']),
  file: new Set(['UNCHANGED', 'APPLIED', 'UNKNOWN']),
  active: new Set(['create', 'recover-create', 'prepare', 'apply', 'reconcile', 'diff', 'plan-verification', 'verify']),
};

class ObserverError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

function requireCondition(condition, message) {
  if (!condition) throw new Error(message);
}

function validHost(host) {
  return typeof host === 'string' && host.length <= 253 &&
    host.split('.').every(label => /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/.test(label));
}

function readIdentityFile(path, privateFile) {
  requireCondition(typeof path === 'string' && isAbsolute(path), 'Configure absolute observer certificate and key paths');
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const before = fstatSync(fd, { bigint: true });
    const allowedMode = privateFile ? 0o077n : 0o022n;
    requireCondition(before.isFile() && before.nlink === 1n && before.uid === BigInt(process.getuid()) &&
      (before.mode & allowedMode) === 0n && before.size > 0 && before.size <= 64n * 1024n,
    'Observer certificate or key file is not protected or is too large');
    const buffer = Buffer.alloc(Number(before.size) + 1);
    let size = 0;
    while (size < buffer.length) {
      const count = readSync(fd, buffer, size, buffer.length - size, size);
      if (!count) break;
      size += count;
    }
    const after = fstatSync(fd, { bigint: true });
    requireCondition(size === Number(before.size) && before.mode === after.mode &&
      before.ctimeNs === after.ctimeNs && before.mtimeNs === after.mtimeNs &&
      before.size === after.size && before.nlink === after.nlink, 'Observer certificate or key changed while reading');
    return buffer.subarray(0, size);
  } finally { closeSync(fd); }
}

function loadIdentity(config) {
  const settings = config.observer;
  requireCondition(settings && validHost(settings.host) && isIP(settings.bindAddress) !== 0 &&
    Number.isSafeInteger(settings.port) && settings.port > 0 && settings.port <= 65535, 'Configure a valid observer endpoint');
  const leaf = new X509Certificate(readIdentityFile(settings.certificateFile, false));
  const secret = readIdentityFile(settings.privateKeyFile, true);
  try {
    const key = createPrivateKey(secret);
    const expiresAt = Date.parse(leaf.validTo);
    const now = Date.now();
    requireCondition(leaf.checkPrivateKey(key) && Date.parse(leaf.validFrom) <= now && now < expiresAt,
      'Observer certificate does not match its key or is outside its validity period');
    return { ...settings, cert: leaf.toString(), key, expiresAt, pin: sha256(leaf.raw) };
  } finally { secret.fill(0); }
}

class ObservationGrants {
  constructor(root) {
    // DevelopmentTasks has already verified the state directory and its ownership.
    const path = join(root, 'observer-grants.sqlite');
    const fd = openSync(path, constants.O_RDWR | constants.O_CREAT | constants.O_NOFOLLOW | constants.O_NONBLOCK, 0o600);
    try {
      const opened = fstatSync(fd);
      const entry = lstatSync(path);
      requireCondition(opened.isFile() && opened.nlink === 1 && opened.uid === process.getuid() &&
        (opened.mode & 0o077) === 0 && opened.dev === entry.dev && opened.ino === entry.ino, 'Observer grants database is not private');
      fchmodSync(fd, 0o600);
      this.database = new DatabaseSync(path);
    } finally { closeSync(fd); }
    try {
      this.database.exec('PRAGMA busy_timeout = 1000; PRAGMA synchronous = FULL; PRAGMA secure_delete = ON;' +
        'CREATE TABLE IF NOT EXISTS observer_grants (' +
        'grantId TEXT PRIMARY KEY NOT NULL, digest TEXT NOT NULL UNIQUE, host TEXT NOT NULL, port INTEGER NOT NULL,' +
        'certificateSha256 TEXT NOT NULL, projectId TEXT NOT NULL, runId TEXT NOT NULL, baseline TEXT NOT NULL,' +
        'repositoryIdentity TEXT NOT NULL, expiresAtMillis INTEGER NOT NULL, allowDiff INTEGER NOT NULL) STRICT;');
    } catch (error) { this.database.close(); throw error; }
  }

  issue(grantId, digest, grant, repository) {
    this.database.exec('BEGIN IMMEDIATE');
    try {
      this.database.prepare('DELETE FROM observer_grants WHERE expiresAtMillis <= ?').run(Date.now());
      const { count } = this.database.prepare('SELECT count(*) AS count FROM observer_grants').get();
      requireCondition(count < MAX_GRANTS, 'Maximum active observer grants reached');
      this.database.prepare('INSERT INTO observer_grants VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)').run(grantId, digest, grant.host,
        grant.port, grant.certificateSha256, grant.projectId, grant.runId, grant.baseline, repository, grant.expiresAtMillis,
        Number(grant.allowDiff));
      this.database.exec('COMMIT');
    } catch (error) { this.database.exec('ROLLBACK'); throw error; }
  }

  get(digest, identity) {
    const grant = this.database.prepare('SELECT * FROM observer_grants WHERE digest = ?').get(digest);
    if (!grant) throw new ObserverError(401, 'unauthorized');
    if (grant.expiresAtMillis <= Date.now() || identity.expiresAt <= Date.now() || grant.host !== identity.host ||
        grant.port !== identity.port || grant.certificateSha256 !== identity.pin) throw new ObserverError(403, 'grant_unavailable');
    return grant;
  }

  revoke(grantId) {
    return { revoked: this.database.prepare('DELETE FROM observer_grants WHERE grantId = ?').run(grantId).changes !== 0 };
  }

  close() { this.database.close(); }
}

async function taskStatus(config, tasks, projectId, runId, grant) {
  const project = config.projects.get(projectId);
  const read = () => {
    let status;
    try { if (project) status = tasks.status(runId); } catch { /* A missing or withdrawn task shares one response. */ }
    if (!status || status.id !== runId || status.projectId !== projectId) throw new ObserverError(404, 'task_unavailable');
    return status;
  };
  const initial = read();
  let identity;
  try {
    identity = await repositoryIdentity(project, config.limits);
  } catch { throw new ObserverError(409, 'task_binding_changed'); }
  const status = read();
  if (!commitHash.test(status.baseline) || !sha256Hash.test(status.repositoryIdentity) ||
      status.baseline !== initial.baseline || status.repositoryIdentity !== initial.repositoryIdentity ||
      (grant && (status.baseline !== grant.baseline || status.repositoryIdentity !== grant.repositoryIdentity)) ||
      status.repositoryIdentity !== identity) throw new ObserverError(409, 'task_binding_changed');
  return status;
}

/** Issues a separate run-scoped read grant. The UID-local store only persists its digest. */
export async function issueObservation(config, projectId, runId, { ttlMillis = DEFAULT_TTL, allowDiff = false } = {}) {
  requireCondition(typeof projectId === 'string' && identifier.test(projectId) &&
    typeof runId === 'string' && identifier.test(runId), 'Invalid observer project or run ID');
  requireCondition(Number.isSafeInteger(ttlMillis) && ttlMillis >= 1000 && ttlMillis <= MAX_TTL &&
    typeof allowDiff === 'boolean', 'Invalid observer grant options');
  const identity = loadIdentity(config);
  const tasks = new DevelopmentTasks(config);
  try {
    const status = await taskStatus(config, tasks, projectId, runId);
    const token = randomBytes(32).toString('hex');
    const grantId = randomBytes(16).toString('hex');
    const grant = {
      version: 1, host: identity.host, port: identity.port, certificateSha256: identity.pin,
      projectId, runId, baseline: status.baseline,
      expiresAtMillis: Math.min(Date.now() + ttlMillis, identity.expiresAt), allowDiff, token,
    };
    requireCondition(grant.expiresAtMillis > Date.now(), 'Observer certificate expired');
    const store = new ObservationGrants(tasks.store.root);
    try { store.issue(grantId, sha256(token), grant, status.repositoryIdentity); }
    finally { store.close(); }
    return { grantId, grant };
  } finally { tasks.close(); }
}

export function revokeObservation(config, grantId) {
  requireCondition(typeof grantId === 'string' && GRANT_ID.test(grantId), 'Invalid observer grant ID');
  const tasks = new DevelopmentTasks(config);
  try {
    const store = new ObservationGrants(tasks.store.root);
    try { return store.revoke(grantId); } finally { store.close(); }
  } finally { tasks.close(); }
}

function expectValue(predicate) {
  if (!predicate) throw new ObserverError(503, 'observer_unavailable');
}

function publicOperation(item) {
  expectValue(identifier.test(item.id) && ['patch', 'verification'].includes(item.kind) &&
    STATES[item.kind].has(item.state) && sha256Hash.test(item.revision));
  const result = { id: item.id, kind: item.kind, state: item.state, revision: item.revision };
  if (typeof item.requiresReconciliation === 'boolean') result.requiresReconciliation = item.requiresReconciliation;
  if (item.kind === 'patch') {
    expectValue(Array.isArray(item.files) && item.files.length <= 200);
    result.files = item.files.map(file => {
      expectValue(typeof file.path === 'string' && Buffer.byteLength(file.path) <= 4096 && file.path.length > 0 &&
        !/[\x00-\x1f\x7f\\]/.test(file.path) && file.path.split('/').every(part => part && part !== '.' && part !== '..') &&
        STATES.file.has(file.state) && typeof file.checkpointed === 'boolean' &&
        (file.beforeSha256 === null || sha256Hash.test(file.beforeSha256)) &&
        (file.afterSha256 === null || sha256Hash.test(file.afterSha256)));
      return { path: file.path, beforeSha256: file.beforeSha256, afterSha256: file.afterSha256,
        state: file.state, checkpointed: file.checkpointed };
    });
  } else {
    expectValue(identifier.test(item.preset));
    result.preset = item.preset;
    if (Number.isSafeInteger(item.exitCode) && item.exitCode >= 0 && item.exitCode <= 255) result.exitCode = item.exitCode;
    if (typeof item.signal === 'string' && /^SIG[A-Z0-9]+$/.test(item.signal)) result.signal = item.signal;
    if (Number.isSafeInteger(item.durationMs) && item.durationMs >= 0) result.durationMs = item.durationMs;
    if (typeof item.truncated === 'boolean') result.truncated = item.truncated;
    if (sha256Hash.test(item.observedAfterRevision ?? '')) result.observedAfterRevision = item.observedAfterRevision;
  }
  return result;
}

function publicStatus(base, status) {
  expectValue(STATES.run.has(status.state) && Array.isArray(status.operations));
  const active = status.active;
  if (active) expectValue(STATES.active.has(active.kind) && (active.operationId === null || identifier.test(active.operationId)));
  const view = { ...base, state: status.state,
    active: active ? { kind: active.kind, operationId: active.operationId ?? null } : null, operations: [] };
  let remaining = MAX_STATUS - Buffer.byteLength(JSON.stringify(view));
  const recent = status.operations.toSorted((a, b) => a.createdAt.localeCompare(b.createdAt)).slice(-50).reverse();
  for (const item of recent) {
    const operation = publicOperation(item);
    const needed = Buffer.byteLength(JSON.stringify(operation)) + (view.operations.length === 0 ? 0 : 1);
    if (needed > remaining) {
      if (view.operations.length === 0) throw new ObserverError(503, 'observer_limit');
      break;
    }
    view.operations.push(operation);
    remaining -= needed;
  }
  view.operations.reverse();
  return view;
}

function header(request, name) {
  const values = request.headersDistinct[name] ?? [];
  if (values.length > 1) throw new ObserverError(403, 'request_not_allowed');
  return values[0];
}

function send(response, status, body, max = MAX_STATUS) {
  if (response.destroyed) return;
  const bytes = Buffer.from(JSON.stringify(body), 'utf8');
  if (bytes.length > max) throw new ObserverError(503, 'observer_limit');
  response.sendDate = false;
  response.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store',
    'Content-Length': bytes.length, Connection: 'close', 'X-Content-Type-Options': 'nosniff',
  });
  response.end(bytes);
}

/** TLS-only data surface. Task shell and approval capabilities are never registered here. */
export async function listenTaskObserver(config, { signal } = {}) {
  const identity = loadIdentity(config);
  if (signal?.aborted) throw new Error('Observer startup cancelled');
  const cancellation = new AbortController();
  const tasks = new DevelopmentTasks(config, cancellation.signal);
  let store;
  try { store = new ObservationGrants(tasks.store.root); } catch (error) { tasks.close(); throw error; }
  let diffBusy = false;
  let stopping = false;
  const sockets = new Set();
  const inFlight = new Set();
  let server;
  try {
    server = createServer({
      key: identity.key.export({ type: 'pkcs8', format: 'pem' }), cert: identity.cert, minVersion: 'TLSv1.3', maxVersion: 'TLSv1.3',
      ALPNProtocols: ['http/1.1'], handshakeTimeout: 5000, maxHeaderSize: 8 * 1024, requireHostHeader: true,
      requestTimeout: 10_000, headersTimeout: 5000, keepAliveTimeout: 1000,
    });
  } catch (error) { try { store.close(); } finally { tasks.close(); } throw error; }
  function fail(response, error) {
    try { send(response, error instanceof ObserverError ? error.status : 503,
      { error: error instanceof ObserverError ? error.code : 'observer_unavailable' }); }
    catch { response.destroy(); }
  }
  async function handle(request, response) {
    try {
      if (stopping || request.httpVersion !== '1.1' || request.method !== 'GET' ||
          header(request, 'transfer-encoding') !== undefined || ![undefined, '0'].includes(header(request, 'content-length')) ||
          header(request, 'expect') !== undefined) throw new ObserverError(403, 'request_not_allowed');
      const route = request.url;
      if (route !== '/v1/task/status' && route !== '/v1/task/diff') throw new ObserverError(404, 'not_found');
      const authorization = header(request, 'authorization');
      if (typeof authorization !== 'string' || !/^Bearer [a-f0-9]{64}$/.test(authorization)) throw new ObserverError(401, 'unauthorized');
      const digest = sha256(authorization.slice(7));
      const grant = store.get(digest, identity);
      const base = { version: 1, projectId: grant.projectId, runId: grant.runId, baseline: grant.baseline };
      if (route === '/v1/task/status') {
        const status = await taskStatus(config, tasks, grant.projectId, grant.runId, grant);
        if (stopping || response.destroyed) return;
        store.get(digest, identity);
        send(response, 200, publicStatus(base, status));
        return;
      }
      if (!grant.allowDiff) throw new ObserverError(403, 'diff_not_authorized');
      if (diffBusy) throw new ObserverError(409, 'observer_busy');
      diffBusy = true;
      try {
        await taskStatus(config, tasks, grant.projectId, grant.runId, grant);
        if (stopping || response.destroyed) return;
        store.get(digest, identity);
        let diff;
        try { diff = await tasks.diff(grant.runId); }
        catch { throw new ObserverError(409, 'diff_unavailable'); }
        if (stopping || response.destroyed) return;
        await taskStatus(config, tasks, grant.projectId, grant.runId, grant);
        if (stopping || response.destroyed) return;
        store.get(digest, identity);
        expectValue(typeof diff.patch === 'string' && !diff.patch.includes('\0') &&
          Buffer.byteLength(diff.patch, 'utf8') <= MAX_PATCH && sha256(diff.patch) === diff.revision);
        // Keep the diff budget occupied until these bytes are handed off or the socket closes.
        await new Promise((resolve, reject) => {
          response.once('close', resolve);
          response.once('finish', resolve);
          try { send(response, 200, { ...base, revision: diff.revision, patch: diff.patch }, MAX_DIFF_RESPONSE); }
          catch (error) { reject(error); }
        });
      } finally { diffBusy = false; }
    } catch (error) { fail(response, error); }
  }

  function dispatch(request, response) {
    const job = handle(request, response);
    inFlight.add(job);
    void job.finally(() => inFlight.delete(job));
  }
  server.on('request', dispatch);
  server.on('checkContinue', dispatch);
  server.on('checkExpectation', dispatch);
  server.on('connect', (_request, socket) => socket.destroy());
  server.on('upgrade', (_request, socket) => socket.destroy());
  server.on('tlsClientError', (_error, socket) => socket.destroy());
  server.on('clientError', (_error, socket) => socket.destroy());
  server.maxConnections = MAX_CONNECTIONS;
  server.maxRequestsPerSocket = 1;
  server.on('connection', socket => {
    if (stopping) { socket.destroy(); return; }
    sockets.add(socket);
    const timer = setTimeout(() => socket.destroy(), 15_000);
    timer.unref();
    socket.once('close', () => { clearTimeout(timer); sockets.delete(socket); });
  });

  let resolveClosed;
  const closed = new Promise(resolveClosedPromise => { resolveClosed = resolveClosedPromise; });
  function close() {
    if (stopping) return closed;
    stopping = true;
    cancellation.abort();
    signal?.removeEventListener('abort', abort);
    for (const socket of sockets) socket.destroy();
    server.close(async () => {
      await Promise.allSettled(inFlight);
      try { store.close(); }
      finally { try { tasks.close(); } finally { resolveClosed(); } }
    });
    return closed;
  }
  const abort = () => { void close(); };
  try {
    await new Promise((accept, reject) => {
      server.once('error', reject);
      server.listen({ host: identity.bindAddress, port: identity.port, exclusive: true }, () => {
        server.off('error', reject);
        server.on('error', abort);
        accept();
      });
    });
    signal?.addEventListener('abort', abort, { once: true });
    if (signal?.aborted) throw new Error('Observer startup cancelled');
    return Object.freeze({ port: identity.port, close, closed });
  } catch (error) { await close(); throw error; }
}
