import { build } from "esbuild";
import { copyFile, mkdir, writeFile } from "node:fs/promises";
import { Registry } from "../packages/agent/src/registry.ts";
import { defaults } from "../packages/agent/src/builtin.ts";

const options = {
  bundle: true,
  format: "esm",
  target: "node26",
  platform: "node",
  legalComments: "linked",
  metafile: true,
};
// The YAML distribution uses Node's built-in process and buffer modules from CJS.
const banner = {
  js: "import {createRequire} from 'node:module'; const require=createRequire(import.meta.url);",
};
const result = await build({
  ...options,
  banner,
  entryPoints: ["packages/agent/src/main.ts"],
  outfile: "dist/agent.mjs",
});
await writeFile(
  "dist/agent.meta.json",
  JSON.stringify(result.metafile, null, 2),
);
await build({
  ...options,
  entryPoints: ["examples/test-first/index.ts"],
  outfile: "examples/test-first/plugin.mjs",
});
const registry = await Registry.assemble(defaults);
await writeFile(
  "dist/catalog.json",
  JSON.stringify(registry.catalog(), null, 2),
);
await registry.dispose();
for (const folder of [
  "packages/sdk",
  "packages/sdk/starter",
  "packages/testkit",
  "examples/test-first",
]) {
  await mkdir(folder, { recursive: true });
  await copyFile("LICENSE", folder + "/LICENSE");
}
