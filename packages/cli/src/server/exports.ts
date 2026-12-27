// Port of app-server-protocol/src/precomputed_exports.rs (Codex 0.180.0).
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { zstdDecompressSync } from "node:zlib";
import {
  mkdir,
  open,
  realpath,
  readFile,
  rename,
  unlink,
  lstat,
} from "node:fs/promises";
import { dirname, join, resolve } from "node:path";
import { randomUUID } from "node:crypto";
import type { Args } from "../args.ts";

declare const CODEX_PROTOCOL_EXPORTS: Record<"stable" | "experimental", string>;

async function write(path: string, body: string) {
  const tmp = join(dirname(path), ".export-" + randomUUID());
  const file = await open(tmp, "wx", 0o644);
  try {
    try {
      await file.writeFile(body);
    } finally {
      await file.close();
    }
    await rename(tmp, path);
  } catch (e) {
    await unlink(tmp).catch(() => {});
    throw e;
  }
}

export async function exportBindings(args: Args) {
  const isTS = args.route === "app-server generate-ts";
  const channel = args.v.experimental ? "experimental" : "stable";
  const blob = Buffer.from(CODEX_PROTOCOL_EXPORTS[channel], "base64");
  const files: Record<string, string> = JSON.parse(
    zstdDecompressSync(blob, { maxOutputLength: 16 * 1024 * 1024 }).toString(),
  )[isTS ? "typescript" : "json_schema"];
  const dest = resolve(args.v.out!);
  await mkdir(dest, { recursive: true });
  const root = await realpath(dest);
  const folders = new Set<string>([root]);
  const paths: string[] = [];
  // Refuse symlinked subdirectories before writing any file. Each output
  // is replaced atomically without following a pre-existing target link.
  for (const relative of Object.keys(files)) {
    const path = resolve(root, relative);
    if (!path.startsWith(root + "/") || relative.split("/").includes(".."))
      throw Error("invalid export path");
    const dir = dirname(path);
    if (!folders.has(dir)) {
      await mkdir(dir, { recursive: true });
      if ((await realpath(dir)) !== dir)
        throw Error("refusing symlinked schema directory");
      folders.add(dir);
    }
    const info = await lstat(path).catch((e: NodeJS.ErrnoException) => {
      if (e.code !== "ENOENT") throw e;
    });
    if (info && !info.isFile()) throw Error("expected a regular output file");
    paths.push(path);
  }
  for (const [name, body] of Object.entries(files))
    await write(join(root, name), body);
  if (isTS && args.v.prettier) {
    await promisify(execFile)(args.v.prettier, [
      "--write",
      "--log-level",
      "warn",
      ...paths,
    ]);
    for (const path of paths) {
      const text = await readFile(path, "utf8");
      const trimmed = text.replace(/[ \t]+$/gm, "");
      if (text !== trimmed) await write(path, trimmed);
    }
  }
}
