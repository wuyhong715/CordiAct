import { build } from "esbuild";
import { cp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const root = fileURLToPath(new URL("../", import.meta.url));
const source = join(root, "packages/web");
const target = join(root, "dist/web");
await rm(target, { recursive: true, force: true });
await mkdir(join(target, "assets"), { recursive: true });
await build({
  absWorkingDir: root,
  entryPoints: [join(source, "src/main.ts")],
  bundle: true,
  format: "esm",
  target: "es2023",
  minify: true,
  sourcemap: true,
  outfile: join(target, "assets/main.js"),
});
await cp(join(source, "src/styles.css"), join(target, "assets/styles.css"));
const html = await readFile(join(source, "index.html"), "utf8");
await writeFile(
  join(target, "index.html"),
  html
    .replace("/src/main.ts", "/assets/main.js")
    .replace("/src/styles.css", "/assets/styles.css"),
);
console.log(`Web workbench written to ${dirname(join(target, "index.html"))}`);
