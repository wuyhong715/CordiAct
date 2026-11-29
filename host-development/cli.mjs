#!/usr/bin/env node
import { loadHostConfig } from './config.mjs';
import { DevelopmentTasks } from './development-task.mjs';

const USAGE = `Usage: node host-development/cli.mjs --config FILE COMMAND
  create RUN PROJECT BASE_COMMIT
  status RUN
  recover-create RUN
  diff RUN
  prepare RUN OPERATION   (read a JSON array of edits from stdin)
  apply RUN OPERATION APPROVAL
  reconcile RUN OPERATION
  plan-verification RUN OPERATION PRESET
  verify RUN OPERATION APPROVAL`;

async function readEdits(maxBytes) {
  const chunks = [];
  let size = 0;
  for await (const chunk of process.stdin) {
    size += chunk.length;
    if (size > maxBytes) throw new Error('Patch request exceeds the host input limit');
    chunks.push(chunk);
  }
  try {
    const value = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(Buffer.concat(chunks, size)));
    if (!Array.isArray(value)) throw new Error();
    return value;
  } catch { throw new Error('Provide a UTF-8 JSON array of edits on stdin'); }
}

const commands = new Map([
  ['create', [3, (tasks, args) => tasks.create(...args)]],
  ['status', [1, (tasks, args) => tasks.status(...args)]],
  ['recover-create', [1, (tasks, args) => tasks.recoverCreate(...args)]],
  ['diff', [1, (tasks, args) => tasks.diff(...args)]],
  ['prepare', [2, async (tasks, args, limits) => tasks.prepare(...args, await readEdits(6 * limits.maxPatchBytes))]],
  ['apply', [3, (tasks, args) => tasks.apply(...args)]],
  ['reconcile', [2, (tasks, args) => tasks.reconcile(...args)]],
  ['plan-verification', [3, (tasks, args) => tasks.planVerification(...args)]],
  ['verify', [3, (tasks, args) => tasks.verify(...args)]],
]);

async function main(args) {
  if (args.length === 1 && args[0] === '--help') {
    process.stdout.write(`${USAGE}\n`);
    return;
  }
  const [flag, configPath, method, ...fields] = args;
  const command = commands.get(method);
  if (flag !== '--config' || !configPath || !command || fields.length !== command[0]) throw new Error(USAGE);
  const config = loadHostConfig(configPath);
  const cancellation = new AbortController();
  const cancel = () => cancellation.abort();
  process.once('SIGINT', cancel);
  process.once('SIGTERM', cancel);
  const tasks = new DevelopmentTasks(config, cancellation.signal);
  try {
    const result = await command[1](tasks, fields, config.limits);
    process.stdout.write(`${JSON.stringify(result)}\n`);
  } finally {
    tasks.close();
    process.off('SIGINT', cancel);
    process.off('SIGTERM', cancel);
  }
}

try {
  await main(process.argv.slice(2));
} catch (error) {
  process.stderr.write(`${JSON.stringify({ error: error.message })}\n`);
  process.exitCode = 1;
}
