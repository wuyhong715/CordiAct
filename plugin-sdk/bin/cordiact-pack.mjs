#!/usr/bin/env node
import { mkdtempSync, renameSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { packExtension } from '../src/pack.mjs';

const [manifest, output, ...extra] = process.argv.slice(2);
if (manifest === '--check' && output && !extra.length) {
  try {
    const { id, version, schemaVersion, capabilities } = JSON.parse(packExtension(output));
    const contributions = capabilities.filter(capability => capability.endsWith('.publish'));
    process.stdout.write(JSON.stringify({ id, version, schemaVersion, capabilities, contributions }, null, 2) + '\n');
  } catch (error) {
    console.error(`cordiact-pack: ${error.message}`);
    process.exitCode = 1;
  }
} else if (!manifest || !output || extra.length || manifest === '--check') {
  console.error('Usage: cordiact-pack <manifest.json> <extension.json> | cordiact-pack --check <manifest.json>');
  process.exitCode = 1;
} else {
  try {
    if (resolve(manifest) === resolve(output)) throw new Error('The manifest and extension must have separate paths.');
    const artifact = packExtension(manifest);
    const staging = mkdtempSync(join(dirname(resolve(output)), '.cordiact-pack-'));
    try {
      const file = join(staging, 'extension.json');
      writeFileSync(file, artifact);
      renameSync(file, output);
    } finally {
      rmSync(staging, { recursive: true, force: true });
    }
  } catch (error) {
    console.error(`cordiact-pack: ${error.message}`);
    process.exitCode = 1;
  }
}
