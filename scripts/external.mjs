// Compile a consumer outside the monorepo. Only the two packed SDKs,
// the example sources and the author's JS tools are accessible by path.
import {
  mkdtemp,
  mkdir,
  readFile,
  writeFile,
  copyFile,
  rm,
} from "node:fs/promises";
import { tmpdir } from "node:os";
import { resolve, join } from "node:path";
import { execFileSync } from "node:child_process";
import { build } from "esbuild";

const out = resolve("artifacts");
const work = await mkdtemp(join(tmpdir(), "cordi-consumer-"));
const node = process.execPath;
const exec = (command, args, cwd = work) =>
  execFileSync(command, args, {
    cwd,
    encoding: "utf8",
    stdio: ["ignore", "pipe", "inherit"],
  });
const pack = (folder) => {
  const name = exec(
    "npm",
    ["pack", "--ignore-scripts", "--pack-destination", out, "--silent"],
    folder,
  ).trim();
  return join(out, name);
};
try {
  await mkdir(out, { recursive: true });
  const sdk = pack(resolve("packages/sdk"));
  const testkit = pack(resolve("packages/testkit"));
  for (const file of ["index.ts", "cordiact.json", "LICENSE"])
    await copyFile(join("examples/test-first", file), join(work, file));
  const manifest = JSON.parse(
    await readFile("examples/test-first/package.json", "utf8"),
  );
  delete manifest.devDependencies;
  await writeFile(join(work, "package.json"), JSON.stringify(manifest));
  exec("npm", [
    "install",
    "--offline",
    "--ignore-scripts",
    "--no-audit",
    "--no-fund",
    "--no-save",
    sdk,
    testkit,
  ]);
  await writeFile(
    join(work, "tsconfig.json"),
    JSON.stringify({
      compilerOptions: {
        strict: true,
        module: "NodeNext",
        target: "ES2023",
        noEmit: true,
        types: [],
        skipLibCheck: false,
      },
      include: ["index.ts"],
    }),
  );
  exec(resolve("node_modules/.bin/tsc"), ["--project", work]);
  await build({
    absWorkingDir: work,
    bundle: true,
    format: "esm",
    platform: "node",
    entryPoints: ["index.ts"],
    outfile: "plugin.mjs",
  });
  await writeFile(
    join(work, "check.mjs"),
    [
      'import {strict as assert} from "node:assert";',
      'import {harness} from "@cordiact/testkit";',
      'import plugin from "./plugin.mjs";',
      "const h=await harness(plugin);",
      'assert(h.actions.has("test-changes"));',
      'assert((await h.run()).includes("blank-lines"));',
      "assert.equal(h.operations.length,1);",
      "await h.dispose();",
      "assert.equal(h.actions.size,0);",
    ].join("\n"),
  );
  exec(node, ["check.mjs"]);
  console.log("Standalone SDK consumer verified", pack(work));
} finally {
  await rm(work, { recursive: true, force: true });
}
