// Adapted from OpenAI Codex rust-v0.180.0 core-plugins/src/{marketplace_add,
// marketplace_staging,npm_source}.rs. Explicit user installs only. The agent's
// tool registry never exposes these package management operations.
import { execFile } from "node:child_process";
import { constants } from "node:fs";
import {
  copyFile,
  lstat,
  mkdir,
  open,
  readdir,
  readFile,
  realpath,
  rename,
  rm,
  writeFile,
} from "node:fs/promises";
import { homedir } from "node:os";
import { dirname, isAbsolute, join, relative, resolve } from "node:path";
import { promisify } from "node:util";
import { gunzip } from "node:zlib";
import {
  directory,
  gitUrl,
  inside,
  readJson,
  under,
  type Source,
  type MarketSource,
} from "./manifest.ts";

const execute = promisify(execFile);
const maximum = 128 * 1024 * 1024;
const fileLimit = 16_384;
export async function privateDir(home: string, path: string) {
  if (!inside(home, path)) throw Error("invalid plugin directory");
  let here = home;
  for (const name of relative(home, path).split("/").filter(Boolean)) {
    here = join(here, name);
    await mkdir(here, { mode: 0o700 }).catch((e: NodeJS.ErrnoException) => {
      if (e.code !== "EEXIST") throw e;
    });
    await directory(here);
  }
  return here;
}
export async function replaceTree(
  destination: string,
  next: string | undefined,
  temp: string,
  commit: () => Promise<void>,
) {
  const previous = join(temp, "previous");
  const existed = await lstat(destination).catch((e: NodeJS.ErrnoException) => {
    if (e.code !== "ENOENT") throw e;
  });
  if (existed) {
    await directory(destination);
    await rename(destination, previous);
  }
  let moved = false;
  try {
    if (next) {
      await rename(next, destination);
      moved = true;
    }
    await commit();
  } catch (error) {
    if (moved) await rename(destination, next!);
    if (existed) await rename(previous, destination);
    throw error;
  }
  if (existed) await rm(previous, { recursive: true, force: true });
}
export async function parseMarket(
  raw: string,
  cwd: string,
  refName?: string,
  sparse: string[] = [],
): Promise<MarketSource> {
  let source = raw.trim();
  const hash = source.lastIndexOf("#");
  const at = /^[\w.-]+\/[\w.-]+@/.test(source) ? source.indexOf("@") : -1;
  const split = hash >= 0 ? hash : at;
  const ref =
    refName ??
    (split >= 0 ? source.slice(split + 1).trim() || undefined : undefined);
  if (split >= 0) source = source.slice(0, split);
  if (!source) throw Error("marketplace source must not be empty");
  if (
    isAbsolute(source) ||
    source === "." ||
    source === ".." ||
    /^(?:\.{1,2}|~)\//.test(source)
  ) {
    if (ref || sparse.length)
      throw Error(
        (ref ? "--ref" : "--sparse") +
          " is only supported for git marketplace sources",
      );
    const path = await realpath(
      source.startsWith("~/")
        ? join(homedir(), source.slice(2))
        : resolve(cwd, source),
    );
    return { source_type: "local", source: await directory(path) };
  }
  return {
    source_type: "git",
    source: gitUrl(source),
    ref,
    sparse_paths: sparse.length ? sparse : undefined,
  };
}
async function git(cwd: string, args: string[], signal: AbortSignal) {
  // Never use a repository's hooks, replacement objects, or inherited working
  // directories when building a snapshot. Keep user Git transport configuration.
  const env = {
    ...process.env,
    GIT_TERMINAL_PROMPT: "0",
    GIT_NO_REPLACE_OBJECTS: "1",
  } as NodeJS.ProcessEnv;
  for (const k of [
    "GIT_DIR",
    "GIT_INDEX_FILE",
    "GIT_WORK_TREE",
    "GIT_OBJECT_DIRECTORY",
    "GIT_COMMON_DIR",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES",
    "GIT_TEMPLATE_DIR",
  ])
    delete env[k];
  try {
    return (
      await execute(
        "/usr/bin/git",
        [
          "-c",
          "core.hooksPath=/dev/null",
          "-c",
          "protocol.ext.allow=never",
          ...args,
        ],
        { cwd, env, signal, timeout: 120_000, maxBuffer: 1024 * 1024 },
      )
    ).stdout.trim();
  } catch (err) {
    signal.throwIfAborted();
    const reason = args[0] === "checkout" ? " " + args[1] : "";
    throw Error(
      "git " +
        args[0] +
        reason +
        " failed" +
        ((err as NodeJS.ErrnoException).code === "ENOENT"
          ? " (git is required)"
          : ""),
    );
  }
}
export const revision = (cwd: string, signal: AbortSignal) =>
  git(cwd, ["rev-parse", "HEAD"], signal);
export async function checkout(
  dest: string,
  source: string,
  signal: AbortSignal,
  ref?: string | null,
  sparse?: string[] | null,
  sha?: string,
) {
  const url = isAbsolute(source) ? await directory(source) : gitUrl(source);
  if (
    ref &&
    (!/^[\w./+@-]+$/.test(ref) || ref.startsWith("-") || ref.includes(".."))
  )
    throw Error("invalid Git ref");
  if (sha && !/^[a-fA-F0-9]{7,64}$/.test(sha))
    throw Error("invalid Git revision");
  for (const path of sparse ?? []) {
    under(dest, path);
    if (path.startsWith("-")) throw Error("invalid sparse checkout path");
  }
  await git(
    dirname(dest),
    [
      "clone",
      "--no-local",
      ...(sparse?.length ? ["--filter=blob:none", "--no-checkout"] : []),
      "--",
      url,
      dest,
    ],
    signal,
  );
  if (sparse?.length)
    await git(dest, ["sparse-checkout", "set", ...sparse], signal);
  if (ref || sha || sparse?.length)
    await git(dest, ["checkout", sha ?? ref ?? "HEAD", "--"], signal);
  if (sha && !(await revision(dest, signal)).startsWith(sha.toLowerCase()))
    throw Error("Git revision mismatch");
}
// Copy a regular file through its opened descriptor. Reject links (including
// changed parents), devices and recursive copies into our own staging tree.
export async function copyPackage(
  root: string,
  dest: string,
  signal: AbortSignal,
) {
  await directory(root);
  if (inside(root, dest) || inside(dest, root))
    throw Error("plugin cache cannot overlap the plugin source");
  let size = 0,
    count = 0;
  async function visit(src: string, out: string, level: number) {
    signal.throwIfAborted();
    if (++count > fileLimit || level > 64) throw Error("too many plugin files");
    const status = await lstat(src);
    if (status.isSymbolicLink() || (await realpath(src)) !== src)
      throw Error("plugin links are not allowed");
    if (status.isDirectory()) {
      await mkdir(out, { mode: 0o700 });
      for (const part of await readdir(src))
        if (part !== ".git")
          await visit(join(src, part), join(out, part), level + 1);
    } else {
      if (!status.isFile() || (size += status.size) > maximum)
        throw Error("invalid plugin package file");
      const fd = await open(
        src,
        constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
      );
      try {
        const file = await fd.stat();
        const link = "/proc/self/fd/" + fd.fd;
        if (
          !file.isFile() ||
          file.size !== status.size ||
          file.dev !== status.dev ||
          file.ino !== status.ino ||
          (await realpath(link)) !== src
        )
          throw Error("plugin source changed");
        await copyFile(link, out, constants.COPYFILE_EXCL);
        const dst = await open(out, "r");
        try {
          if ((await dst.stat()).size !== status.size)
            throw Error("plugin source changed");
          await dst.chmod(status.mode & 0o111 ? 0o700 : 0o600);
        } finally {
          await dst.close();
        }
      } finally {
        await fd.close();
      }
    }
  }
  await visit(root, dest, 0);
}
async function npmPackage(
  tmp: string,
  src: Extract<Source, { source: "npm" }>,
  signal: AbortSignal,
) {
  // Like core-plugins/npm_source.rs, npm runs without scripts. Never use npm
  // install or a registry-controlled command to unpack an artifact.
  const spec = src.package + (src.version ? "@" + src.version : "");
  try {
    await execute(
      "npm",
      [
        "pack",
        "--ignore-scripts",
        "--no-audit",
        "--no-fund",
        ...(src.registry ? ["--registry", src.registry] : []),
        "--",
        spec,
      ],
      { signal, cwd: tmp, timeout: 120_000, maxBuffer: 1024 * 1024 },
    );
  } catch {
    signal.throwIfAborted();
    throw Error("npm pack failed for " + src.package + " (npm is required)");
  }
  const files = (await readdir(tmp)).filter((f) => f.endsWith(".tgz"));
  if (files.length !== 1) throw Error("expected a single npm package");
  const archive = join(tmp, files[0]!);
  const info = await lstat(archive);
  if (!info.isFile() || info.size > maximum)
    throw Error("invalid npm package archive");
  const contents = await promisify(gunzip)(await readFile(archive), {
    maxOutputLength: maximum,
  });
  const dir = join(tmp, "package");
  await mkdir(dir, { mode: 0o700 });
  let count = 0;
  for (let i = 0; i + 512 <= contents.length;) {
    signal.throwIfAborted();
    const block = contents.subarray(i, i + 512);
    if (block.every((x) => x === 0)) break;
    const field = (offset: number, length: number) =>
      block.toString("utf8", offset, offset + length).split("\0", 1)[0]!;
    const octal = (o: number, n: number) => {
      const s = field(o, n).trim();
      if (!/^[0-7]+$/.test(s)) throw Error("invalid tar field");
      return Number.parseInt(s, 8);
    };
    if (
      ++count > fileLimit ||
      block.reduce((sum, v, n) => sum + (n >= 148 && n < 156 ? 32 : v), 0) !==
        octal(148, 8)
    )
      throw Error("invalid npm archive header");
    const prefix = field(345, 155);
    const path = (prefix ? prefix + "/" : "") + field(0, 100);
    const size = octal(124, 12);
    if (!path.startsWith("package/") || i + 512 + size > contents.length)
      throw Error("invalid npm archive path or size");
    const file = under(tmp, path);
    if (!inside(dir, file)) throw Error("invalid npm file path");
    switch (block[156]) {
      case 53:
        await mkdir(file, { recursive: true, mode: 0o700 });
        break;
      case 0:
      case 48:
        await mkdir(dirname(file), { recursive: true, mode: 0o700 });
        await writeFile(file, contents.subarray(i + 512, i + 512 + size), {
          flag: "wx",
          mode: octal(100, 8) & 0o111 ? 0o700 : 0o600,
        });
        break;
      default:
        throw Error("unsupported npm package entry");
    }
    i += 512 + Math.ceil(size / 512) * 512;
  }
  if ((await readJson(dir, "package.json"))?.name !== src.package)
    throw Error("npm package name mismatch");
  return dir;
}
export async function materialize(
  source: Source,
  tmp: string,
  signal: AbortSignal,
) {
  if (source.source === "local") return source.path;
  if (source.source === "npm") return npmPackage(tmp, source, signal);
  const root = join(tmp, "checkout");
  await checkout(root, source.url, signal, source.ref, [], source.sha);
  return source.path ? under(root, source.path) : root;
}
