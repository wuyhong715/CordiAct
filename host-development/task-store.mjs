import { createHash } from 'node:crypto';
import { closeSync, constants, fchmodSync, lstatSync, mkdirSync, openSync, readFileSync, realpathSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { DatabaseSync } from 'node:sqlite';

const BOOT_ID = '/proc/sys/kernel/random/boot_id';

function processIdentity(pid) {
  const raw = readFileSync(`/proc/${pid}/stat`, 'utf8');
  const tail = raw.slice(raw.lastIndexOf(') ') + 2).split(' ');
  if (tail.length < 20 || tail[0] === 'Z' || tail[0] === 'X') return null;
  return tail[19];
}

function active(owner, boot) {
  if (owner.boot !== boot) return false;
  try {
    return processIdentity(owner.pid) === owner.started;
  } catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ESRCH') return false;
    throw error;
  }
}

export const sha256 = (value) => createHash('sha256').update(value).digest('hex');

/** Each transition commits before external activity. Run leases are shared by separate CLI invocations. */
export class TaskStore {
  constructor(path) {
    if (process.platform !== 'linux') throw new Error('The development host requires Linux');
    const root = resolve(path);
    mkdirSync(root, { mode: 0o700, recursive: true });
    const attrs = lstatSync(root);
    if (realpathSync(root) !== root || !attrs.isDirectory() || attrs.uid !== process.getuid() || (attrs.mode & 0o077) !== 0) {
      throw new Error('Use a private state directory owned by the current user');
    }
    this.root = root;
    this.checkouts = join(root, 'checkouts');
    try { mkdirSync(this.checkouts, { mode: 0o700 }); } catch (error) { if (error.code !== 'EEXIST') throw error; }
    const checkouts = lstatSync(this.checkouts);
    if (!checkouts.isDirectory() || checkouts.uid !== process.getuid() || (checkouts.mode & 0o077) !== 0) {
      throw new Error('Invalid task checkout directory');
    }
    const file = join(root, 'tasks.sqlite');
    const fd = openSync(file, constants.O_NOFOLLOW | constants.O_NONBLOCK | constants.O_CREAT | constants.O_RDWR, 0o600);
    try {
      const attrs = lstatSync(file);
      if (!attrs.isFile() || attrs.nlink !== 1 || attrs.uid !== process.getuid()) throw new Error('Invalid task database');
      fchmodSync(fd, 0o600);
    } finally { closeSync(fd); }
    const boot = readFileSync(BOOT_ID, 'utf8').trim();
    const started = processIdentity(process.pid);
    if (!boot || started == null) throw new Error('Cannot identify the local host process');
    this.owner = { boot, pid: process.pid, started };
    this.db = new DatabaseSync(file);
    this.db.exec('PRAGMA busy_timeout = 5000; PRAGMA synchronous = FULL; PRAGMA secure_delete = ON;');
    this.db.exec('CREATE TABLE IF NOT EXISTS task_runs (id TEXT PRIMARY KEY, document TEXT NOT NULL);');
    this.read = this.db.prepare('SELECT document FROM task_runs WHERE id = ?');
    this.save = this.db.prepare('INSERT INTO task_runs(id, document) VALUES (?, ?) ON CONFLICT(id) DO UPDATE SET document = excluded.document');
  }

  close() { this.db.close(); }

  /** Reconciles a retired process as unknown. Only a fresh inspection can resolve an uncertain edit. */
  change(id, update) {
    this.db.exec('BEGIN IMMEDIATE');
    try {
      const old = this.read.get(id)?.document ?? null;
      const run = old == null ? null : JSON.parse(old);
      if (run?.active && !active(run.active.owner, this.owner.boot)) {
        const { kind, operationId } = run.active;
        if (kind === 'create') run.state = 'UNKNOWN';
        if (operationId != null && run.operations[operationId]?.state === 'RUNNING') {
          const operation = run.operations[operationId];
          operation.state = 'UNKNOWN';
          operation.requiresReconciliation = true;
        }
        run.active = null;
      }
      const result = update(run);
      if (result.run != null) {
        const document = JSON.stringify(result.run);
        if (document !== old) this.save.run(id, document);
      }
      this.db.exec('COMMIT');
      return result.value;
    } catch (error) {
      this.db.exec('ROLLBACK');
      throw error;
    }
  }
}
