import { constants, fstatSync, openSync, readSync, closeSync, realpathSync } from 'node:fs';
import { isIP } from 'node:net';
import { isAbsolute, relative, resolve, sep } from 'node:path';

export const identifier = /^[A-Za-z0-9][A-Za-z0-9_-]{0,79}$/;
export const commitHash = /^(?:[a-f0-9]{40}|[a-f0-9]{64})$/;
export const sha256Hash = /^[a-f0-9]{64}$/;

const LIMITS = {
  maxFiles: [20, 1, 200],
  maxFileBytes: [128 * 1024, 1, 10 * 1024 * 1024],
  maxPatchBytes: [128 * 1024, 1024, 2 * 1024 * 1024],
  maxWorktreeFiles: [10000, 1, 100000],
  maxWorktreeBytes: [128 * 1024 * 1024, 1, 512 * 1024 * 1024],
  gitTimeoutMs: [30_000, 100, 300_000],
  maxVerificationOutputBytes: [128 * 1024, 1, 1024 * 1024],
  verificationKillGraceMs: [1000, 100, 10_000],
  maxOperationsPerRun: [200, 1, 1000],
};

function record(value, label) {
  if (value == null || typeof value !== 'object' || Array.isArray(value)) throw new Error(`${label} must be an object`);
  return value;
}

function shape(value, keys, label) {
  if (Object.keys(record(value, label)).some((key) => !keys.includes(key))) throw new Error(`Unknown ${label} setting`);
  return value;
}

function boundedInteger(value, min, max, label) {
  if (!Number.isSafeInteger(value) || value < min || value > max) throw new Error(`${label} must be in ${min}..${max}`);
  return value;
}

function text(value, max = 4096) {
  return typeof value === 'string' && value.length <= max && !value.includes('\0');
}

function within(parent, candidate) {
  const path = relative(parent, candidate);
  return path === '' || (!path.startsWith(`..${sep}`) && path !== '..' && !isAbsolute(path));
}

export function loadHostConfig(path) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  let config;
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || stat.uid !== process.getuid() || (stat.mode & 0o022) !== 0) {
      throw new Error('Host config must be owned by the operator and protected from other writers');
    }
    const data = Buffer.alloc(64 * 1024 + 1);
    let size = 0;
    while (size < data.length) {
      const read = readSync(fd, data, size, data.length - size, null);
      if (read === 0) break;
      size += read;
    }
    if (size === data.length) throw new Error('Host config exceeds 64 KiB');
    try { config = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(data.subarray(0, size))); }
    catch { throw new Error('Invalid host config JSON'); }
  } finally { closeSync(fd); }
  shape(config, ['version', 'stateDirectory', 'projects', 'limits', 'observer'], 'host config');
  if (config.version !== 1) throw new Error('Unsupported host configuration version');
  if (!text(config.stateDirectory) || !isAbsolute(config.stateDirectory)) throw new Error('Set an absolute stateDirectory');
  const stateDirectory = resolve(config.stateDirectory);
  const configuredLimits = shape(config.limits ?? {}, Object.keys(LIMITS), 'limits');
  const limits = Object.fromEntries(Object.entries(LIMITS).map(([key, [fallback, min, max]]) =>
    [key, boundedInteger(configuredLimits[key] ?? fallback, min, max, key)]));
  const projects = new Map(Object.entries(record(config.projects, 'projects')).map(([id, value]) => {
    if (!identifier.test(id)) throw new Error('Invalid project ID');
    const project = shape(value, ['repository', 'verification'], 'project');
    if (!text(project.repository) || !isAbsolute(project.repository)) throw new Error('Project repository must be an absolute path');
    let repository = resolve(project.repository);
    try { repository = realpathSync(repository); }
    catch (failure) { if (failure.code !== 'ENOENT' && failure.code !== 'ENOTDIR') throw failure; }
    if (within(repository, stateDirectory) || within(stateDirectory, repository)) {
      throw new Error('Keep the host state directory and project repositories separate');
    }
    const verification = new Map(Object.entries(record(project.verification ?? {}, 'verification')).map(([name, value]) => {
      if (!identifier.test(name)) throw new Error('Invalid verification preset ID');
      const preset = shape(value, ['executable', 'args', 'env', 'timeoutMs'], 'verification preset');
      if (!text(preset.executable) || !isAbsolute(preset.executable) || !Array.isArray(preset.args) ||
          preset.args.length > 100 || !preset.args.every((arg) => text(arg))) throw new Error('Invalid verification executable or arguments');
      const env = Object.entries(record(preset.env ?? {}, 'verification environment')).sort(([a], [b]) => a < b ? -1 : a === b ? 0 : 1);
      if (env.length > 64 || !env.every(([key, value]) => /^[A-Za-z_][A-Za-z0-9_]*$/.test(key) && text(value))) {
        throw new Error('Invalid verification environment');
      }
      const timeoutMs = boundedInteger(preset.timeoutMs ?? 60_000, 100, 30 * 60_000, 'verification timeoutMs');
      return [name, { executable: preset.executable, args: preset.args, env: Object.fromEntries(env), timeoutMs }];
    }));
    return [id, { id, repository, verification }];
  }));
  if (projects.size === 0) throw new Error('Register at least one project in host config');
  let observer;
  if (config.observer !== undefined) {
    const settings = shape(config.observer, ['bindAddress', 'host', 'port', 'certificateFile', 'privateKeyFile'], 'observer');
    const { bindAddress, host, certificateFile, privateKeyFile } = settings;
    const dns = /^(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*$/;
    if (typeof bindAddress !== 'string' || isIP(bindAddress) === 0 || typeof host !== 'string' ||
        (isIP(host) !== 4 && (!dns.test(host) || /^[0-9.]+$/.test(host)))) throw new Error('Invalid observer network endpoint');
    if (![certificateFile, privateKeyFile].every((path) => text(path) && isAbsolute(path))) {
      throw new Error('Set absolute observer certificateFile and privateKeyFile');
    }
    observer = { bindAddress, host, port: boundedInteger(settings.port, 1, 65535, 'observer port'), certificateFile, privateKeyFile };
  }
  return { stateDirectory, limits, projects, observer };
}
