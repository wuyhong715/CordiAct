import { realpathSync, statSync } from 'node:fs';
import { join } from 'node:path';
import { commitHash, identifier, sha256Hash } from './config.mjs';
import { createTaskWorktree, exportTaskDiff, repositoryIdentity, requireTaskWorktree } from './git-worktree.mjs';
import { applyEdits, discardEditStaging, inspectEdits, prepareEdits } from './project-edits.mjs';
import { sha256, TaskStore } from './task-store.mjs';
import { runVerification } from './verification.mjs';

const timestamp = () => new Date().toISOString();
const change = (run, value) => ({ run, value });
const digest = (value) => sha256(JSON.stringify(value));

function requiredId(value, label) {
  if (typeof value !== 'string' || !identifier.test(value)) throw new Error(`Invalid ${label}`);
  return value;
}

function getOperation(run, id, kind) {
  const operation = Object.hasOwn(run.operations, id) ? run.operations[id] : null;
  if (!operation || operation.kind !== kind) throw new Error('Unknown task operation');
  return operation;
}

function receipt(operation) {
  const { proposal, ...visible } = operation;
  return visible;
}

function classifyFiles(files, failure) {
  if (files.some((file) => file.state === 'UNKNOWN')) return 'UNKNOWN';
  if (files.every((file) => file.state === 'APPLIED')) return 'APPLIED';
  if (files.some((file) => file.state === 'APPLIED')) return 'PARTIAL';
  return failure?.code === 'STALE' ? 'STALE' : 'FAILED';
}

function executableIdentity(executable) {
  const path = realpathSync(executable);
  const file = statSync(path, { bigint: true });
  if (!file.isFile() || (file.mode & 0o111n) === 0n) throw new Error('Verification preset executable is unavailable');
  return [path, file.dev, file.ino, file.size, file.mtimeNs, file.ctimeNs].map(String);
}

/** Local host operator workflow. All consequential invocations are bound to a run and an approved digest. */
export class DevelopmentTasks {
  constructor(config, signal) {
    this.config = config;
    this.store = new TaskStore(config.stateDirectory);
    this.signal = signal;
  }

  close() { this.store.close(); }

  #project(id) {
    const project = this.config.projects.get(requiredId(id, 'project ID'));
    if (!project) throw new Error('Project is not registered on this host');
    return project;
  }

  #path(run) { return join(this.store.checkouts, run.id); }
  #limits() { return this.config.limits; }

  #checkAbort() {
    if (this.signal?.aborted) throw new Error('Task operation cancelled');
  }

  #update(id, fn) {
    return this.store.change(requiredId(id, 'run ID'), (run) => {
      if (!run) throw new Error('Unknown task run');
      return change(run, fn(run));
    });
  }

  #claim(run, kind, operationId = null) {
    if (run.active) throw new Error('The task already has an active operation');
    if (run.state !== 'READY' && kind !== 'create' && kind !== 'recover-create') throw new Error('Task worktree is unavailable');
    if (kind !== 'reconcile' && Object.values(run.operations).some((item) => item.requiresReconciliation)) {
      throw new Error('Reconcile the uncertain task operation before continuing');
    }
    run.active = { kind, operationId, owner: this.store.owner };
  }

  #release(id) {
    this.#update(id, (run) => {
      const owner = run.active?.owner;
      if (owner?.pid === this.store.owner.pid && owner.started === this.store.owner.started) run.active = null;
    });
  }

  async #worktree(run) {
    this.#checkAbort();
    const project = { ...this.#project(run.projectId), identity: run.repositoryIdentity };
    await requireTaskWorktree(project, this.#path(run), run.baseline, this.#limits());
    return project;
  }

  async #diff(run, project) {
    this.#checkAbort();
    return exportTaskDiff(project, this.#path(run), run.baseline, this.#limits());
  }

  status(id) {
    return this.#update(id, ({ active, operations, ...run }) => ({
      ...run,
      checkout: this.#path(run),
      active: active == null ? null : { kind: active.kind, operationId: active.operationId },
      operations: Object.values(operations).map(receipt),
    }));
  }

  async create(id, projectId, baseline) {
    requiredId(id, 'run ID');
    const project = this.#project(projectId);
    if (typeof baseline !== 'string' || !commitHash.test(baseline)) throw new Error('Set a full lowercase Git commit ID');
    this.#checkAbort();
    const identity = await repositoryIdentity(project, this.#limits());
    const started = this.store.change(id, (existing) => {
      if (existing) {
        if (existing.projectId !== projectId || existing.baseline !== baseline || existing.repositoryIdentity !== identity) {
          throw new Error('Run ID is already bound to a different project or baseline');
        }
        return change(existing, null);
      }
      const run = { id, projectId, repositoryIdentity: identity, baseline, state: 'CREATING', createdAt: timestamp(), operations: {} };
      this.#claim(run, 'create');
      return change(run, run);
    });
    if (started == null) return this.status(id);
    try {
      await createTaskWorktree({ ...project, identity }, this.#path(started), baseline, this.#limits());
      this.#update(id, (run) => { run.state = 'READY'; });
    } catch (failure) {
      this.#update(id, (run) => { run.state = 'UNKNOWN'; });
      throw failure;
    } finally { this.#release(id); }
    return this.status(id);
  }

  async #withLease(id, kind, operationId, action) {
    const run = this.#update(id, (run) => {
      this.#claim(run, kind, operationId);
      return run;
    });
    try { return await action(run); }
    finally { this.#release(id); }
  }

  async diff(id) {
    return this.#withLease(id, 'diff', null, async (run) => this.#diff(run, await this.#worktree(run)));
  }

  #newOperation(run, id, kind, inputDigest) {
    requiredId(id, 'operation ID');
    if (Object.hasOwn(run.operations, id)) {
      const previous = run.operations[id];
      if (previous.kind !== kind || previous.inputDigest !== inputDigest) throw new Error('Operation ID already identifies different input');
      return previous;
    }
    if (Object.keys(run.operations).length >= this.#limits().maxOperationsPerRun) throw new Error('Task operation limit reached');
    return null;
  }

  async prepare(id, operationId, edits) {
    const inputDigest = digest(edits);
    const previous = this.#update(id, (run) => this.#newOperation(run, operationId, 'patch', inputDigest));
    if (previous) return this.#patchPlan(previous);
    return this.#withLease(id, 'prepare', operationId, async (run) => {
      const existing = this.#newOperation(run, operationId, 'patch', inputDigest);
      if (existing) return this.#patchPlan(existing);
      const project = await this.#worktree(run);
      const snapshot = await this.#diff(run, project);
      const proposal = await prepareEdits(this.#path(run), edits, this.#limits());
      if ((await this.#diff(run, project)).revision !== snapshot.revision) throw new Error('Worktree changed while preparing patch');
      const operation = { id: operationId, kind: 'patch', state: 'PREPARED', inputDigest, createdAt: timestamp(),
        revision: snapshot.revision,
        approval: digest(['patch', id, operationId, run.repositoryIdentity, run.baseline, snapshot.revision, proposal.digest]),
        files: proposal.files.map(({ path, beforeSha256, afterSha256 }) => ({
          path, beforeSha256, afterSha256, state: 'UNCHANGED', checkpointed: false,
        })),
        proposal };
      this.#update(id, (run) => { run.operations[operationId] = operation; });
      return this.#patchPlan(operation);
    });
  }

  #patchPlan(operation) {
    return { ...receipt(operation), preview: operation.proposal?.files.map(({ path, before, after }) => ({ path, before, after })) ?? null };
  }

  async apply(id, operationId, approval) {
    requiredId(operationId, 'operation ID');
    const previous = this.#approved(id, operationId, 'patch', approval);
    if (previous.state !== 'PREPARED') return receipt(previous);
    return this.#withLease(id, 'apply', operationId, async (run) => {
      const operation = getOperation(run, operationId, 'patch');
      if (operation.state !== 'PREPARED') return receipt(operation);
      const project = await this.#worktree(run);
      if ((await this.#diff(run, project)).revision !== operation.revision) {
        return this.#settlePatch(id, operationId, 'STALE', operation.files);
      }
      this.#checkAbort();
      this.#update(id, (run) => { getOperation(run, operationId, 'patch').state = 'RUNNING'; });
      try {
        const files = await applyEdits(this.#path(run), operation.proposal, this.#limits(), (path, state) => {
          this.#update(id, (run) => {
            const file = getOperation(run, operationId, 'patch').files.find((file) => file.path === path);
            file.state = state;
            file.checkpointed = true;
          });
        }, () => this.#checkAbort());
        return this.#settlePatch(id, operationId, classifyFiles(files), files);
      } catch (failure) {
        return this.#inspectPatch(id, run, operation, failure);
      }
    });
  }

  #approved(id, operationId, kind, approval) {
    return this.#update(id, (run) => {
      const operation = getOperation(run, operationId, kind);
      if (!sha256Hash.test(approval ?? '') || approval !== operation.approval) throw new Error('Approval digest does not match the plan');
      return operation;
    });
  }

  async #inspectPatch(id, run, operation, failure) {
    let files;
    try {
      await discardEditStaging(this.#path(run), operation.proposal, this.#limits());
      files = await inspectEdits(this.#path(run), operation.proposal, this.#limits());
    } catch {
      files = operation.files.map(({ path }) => ({ path, state: 'UNKNOWN' }));
    }
    return this.#settlePatch(id, operation.id, classifyFiles(files, failure), files);
  }

  #settlePatch(id, operationId, state, files) {
    return this.#update(id, (run) => {
      const operation = getOperation(run, operationId, 'patch');
      operation.state = state;
      operation.requiresReconciliation = state === 'UNKNOWN';
      operation.finishedAt = timestamp();
      for (const file of operation.files) file.state = files.find(({ path }) => path === file.path)?.state ?? 'UNKNOWN';
      if (state !== 'UNKNOWN') delete operation.proposal;
      return receipt(operation);
    });
  }

  async reconcile(id, operationId) {
    requiredId(operationId, 'operation ID');
    const previous = this.#update(id, (run) => getOperation(run, operationId, 'patch'));
    if (previous.state !== 'UNKNOWN') return receipt(previous);
    return this.#withLease(id, 'reconcile', operationId, async (run) => {
      await this.#worktree(run);
      const operation = getOperation(run, operationId, 'patch');
      if (operation.state !== 'UNKNOWN') return receipt(operation);
      return this.#inspectPatch(id, run, operation);
    });
  }

  async recoverCreate(id) {
    return this.#withLease(id, 'recover-create', null, async (run) => {
      if (run.state === 'READY') return this.status(id);
      const project = await this.#worktree(run);
      if ((await this.#diff(run, project)).patch !== '') throw new Error('The interrupted checkout could not be confirmed complete');
      this.#update(id, (run) => { run.state = 'READY'; });
      return this.status(id);
    });
  }

  async planVerification(id, operationId, name) {
    requiredId(name, 'verification preset ID');
    return this.#withLease(id, 'plan-verification', operationId, async (run) => {
      const project = await this.#worktree(run);
      const preset = project.verification.get(name);
      if (!preset) throw new Error('Verification preset is not configured for this project');
      const previous = this.#newOperation(run, operationId, 'verification', digest(name));
      if (previous) return receipt(previous);
      const snapshot = await this.#diff(run, project);
      const executable = executableIdentity(preset.executable);
      const configDigest = digest([preset, executable]);
      const operation = { id: operationId, kind: 'verification', state: 'NOT_RUN', inputDigest: digest(name),
        preset: name, createdAt: timestamp(), revision: snapshot.revision, configDigest,
        command: { executable: preset.executable, args: preset.args, envKeys: Object.keys(preset.env), timeoutMs: preset.timeoutMs },
        approval: digest(['verification', id, operationId, run.repositoryIdentity, run.baseline, snapshot.revision, configDigest, name]) };
      this.#update(id, (run) => { run.operations[operationId] = operation; });
      return receipt(operation);
    });
  }

  async verify(id, operationId, approval) {
    requiredId(operationId, 'operation ID');
    const previous = this.#approved(id, operationId, 'verification', approval);
    if (previous.state !== 'NOT_RUN') return receipt(previous);
    return this.#withLease(id, 'verify', operationId, async (run) => {
      const operation = getOperation(run, operationId, 'verification');
      if (operation.state !== 'NOT_RUN') return receipt(operation);
      const project = await this.#worktree(run);
      const preset = project.verification.get(operation.preset);
      if (!preset || (await this.#diff(run, project)).revision !== operation.revision) {
        return this.#settleVerification(id, operationId, { state: 'STALE' });
      }
      let executable;
      try { executable = executableIdentity(preset.executable); } catch {
        return this.#settleVerification(id, operationId, { state: 'STALE' });
      }
      if (digest([preset, executable]) !== operation.configDigest) {
        return this.#settleVerification(id, operationId, { state: 'STALE' });
      }
      this.#checkAbort();
      this.#update(id, (run) => { getOperation(run, operationId, 'verification').state = 'RUNNING'; });
      try {
        const result = await runVerification(this.#path(run), { ...preset, executable: executable[0] },
          { ...this.#limits(), signal: this.signal });
        const after = await this.#diff(run, project).catch(() => null);
        if (result.state === 'PASSED' && after?.revision !== operation.revision) {
          result.state = 'UNKNOWN';
          result.reason = 'The worktree revision could not be confirmed after verification';
        }
        return this.#settleVerification(id, operationId, {
          ...result, observedAfterRevision: after?.revision ?? null,
          requiresReconciliation: result.reason === 'termination_unconfirmed',
        });
      } catch {
        return this.#settleVerification(id, operationId, { state: 'UNKNOWN', requiresReconciliation: true });
      }
    });
  }

  #settleVerification(id, operationId, result) {
    return this.#update(id, (run) => {
      const operation = getOperation(run, operationId, 'verification');
      Object.assign(operation, result, { finishedAt: timestamp() });
      return receipt(operation);
    });
  }
}
