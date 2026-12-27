// Port of Codex rust-v0.180.0 app-server-daemon/src/{managed_install,
// prepare_install}.rs. Pin only the installed CordiAct distribution (never
// an upstream executable). Switch a complete release with one rename.
import { randomUUID, createHash } from "node:crypto";
import { constants } from "node:fs";
import {
  mkdir,
  lstat,
  mkdtemp,
  open,
  realpath,
  rename,
  rm,
  readlink,
  symlink,
  copyFile,
  chmod,
  chown,
} from "node:fs/promises";
import { dirname, join, basename } from "node:path";
import { assets, record } from "@cordiact/agent";

export async function directory(root: string, leaf: string) {
  const path = join(root, leaf);
  await mkdir(path, { recursive: true, mode: 0o700 });
  const s = await lstat(path);
  if (
    !s.isDirectory() ||
    s.uid !== process.getuid?.() ||
    s.mode & 0o022 ||
    (await realpath(path)) !== path
  )
    throw Error("unsafe daemon directory: " + path);
  return path;
}

export async function writeAtomic(path: string, value: unknown) {
  const file = path + "." + randomUUID();
  const handle = await open(file, "wx", 0o600);
  try {
    try {
      await handle.writeFile(JSON.stringify(value) + "\n");
      await handle.sync();
    } finally {
      await handle.close();
    }
    await rename(file, path);
  } finally {
    await rm(file, { force: true });
  }
}
export async function readState(path: string) {
  const file = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  ).catch((e: NodeJS.ErrnoException) => {
    if (e.code !== "ENOENT") throw e;
  });
  if (!file) return;
  try {
    const stat = await file.stat();
    if (
      !stat.isFile() ||
      stat.uid !== process.getuid?.() ||
      stat.nlink !== 1 ||
      stat.mode & 0o022 ||
      stat.size > 1024 * 1024
    )
      throw Error("unsafe daemon state file");
    return JSON.parse(await file.readFile("utf8")) as unknown;
  } finally {
    await file.close();
  }
}

export interface Distribution {
  node: string;
  module: string;
  binary: string;
  launcher: string;
  version: string;
}

function layout(root: string, version: string): Distribution {
  const lib = join(root, "lib/cordiact");
  return {
    node: join(lib, "node"),
    module: join(lib, "cli.mjs"),
    binary: join(lib, "cordiactd"),
    launcher: join(root, "bin/cordiact"),
    version,
  };
}
export function managedPath(home: string) {
  return layout(
    join(home, "packages/app-server-daemon/current"),
    assets.version,
  ).launcher;
}
export async function selected(
  home: string,
  verify = false,
): Promise<Distribution | undefined> {
  const base = join(home, "packages/app-server-daemon");
  const current = join(base, "current");
  const link = await readlink(current).catch((e: NodeJS.ErrnoException) => {
    if (e.code !== "ENOENT") throw e;
  });
  if (!link) return;
  if (!/^releases\/install-[A-Za-z0-9_-]{6}$/.test(link))
    throw Error("invalid daemon package selection");
  const root = join(base, link);
  if ((await realpath(current)) !== root)
    throw Error("invalid managed daemon directory");
  const meta = await readState(join(root, "package.json"));
  if (
    !record(meta) ||
    typeof meta.version !== "string" ||
    meta.product !== "cordiact" ||
    !record(meta.files)
  )
    throw Error("invalid daemon package manifest");
  const files = layout(root, meta.version);
  for (const path of [
    files.node,
    files.module,
    files.binary,
    files.launcher,
    ...["cell.mjs", "codex.json", "codex-resources/bwrap"].map((key) =>
      join(dirname(files.module), key),
    ),
  ]) {
    const st = await lstat(path);
    if (
      !st.isFile() ||
      st.mode & 0o022 ||
      st.uid !== process.getuid?.() ||
      (await realpath(path)) !== path
    )
      throw Error("invalid daemon file " + path);
    if (
      verify &&
      (await digest(path)) !== meta.files[path.slice(root.length + 1)]
    )
      throw Error("daemon package verification failed");
  }
  return files;
}
async function digest(path: string) {
  const file = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  );
  try {
    if (!(await file.stat()).isFile())
      throw Error("expected a distribution file");
    const hash = createHash("sha256");
    for await (const chunk of file.createReadStream({ autoClose: false }))
      hash.update(chunk);
    return hash.digest("hex");
  } finally {
    await file.close();
  }
}
export async function pin(home: string, binary: string, signal: AbortSignal) {
  const base = await directory(
    await directory(home, "packages"),
    "app-server-daemon",
  );
  const versions = await directory(base, "releases");
  const root = await mkdtemp(join(versions, "install-"));
  const target = join(base, ".selection-" + randomUUID());
  const cli = await realpath(process.argv[1]!);
  const lib = dirname(cli);
  const dev = basename(lib) === "dist";
  const launcher = dev
    ? join(dirname(binary), "cordiact")
    : join(lib, "../../bin/cordiact");
  const bwrap = dev
    ? join(dirname(binary), "bwrap")
    : join(lib, "codex-resources/bwrap");
  const dist = layout(root, assets.version);
  const installed = dirname(dist.module);
  const members: [string, string, boolean][] = [
    [launcher, dist.launcher, true],
    [process.execPath, dist.node, true],
    [binary, dist.binary, true],
    [bwrap, join(installed, "codex-resources/bwrap"), true],
    ...["cli.mjs", "cell.mjs", "codex.json"].map(
      (n) =>
        [join(lib, n), join(installed, n), false] as [string, string, boolean],
    ),
    ...["LICENSE", "NOTICE"].map(
      (n) =>
        [join(lib, dev ? ".." : "../..", n), join(root, n), false] as [
          string,
          string,
          boolean,
        ],
    ),
  ];
  try {
    const files: Record<string, string> = {};
    for (const [src, dest, exe] of members) {
      signal.throwIfAborted();
      await mkdir(dirname(dest), { recursive: true, mode: 0o700 });
      await copyFile(
        await realpath(src),
        dest,
        constants.COPYFILE_EXCL | constants.COPYFILE_FICLONE,
      );
      // libuv may retain the archive owner's uid on a privileged copy.
      if ((await lstat(dest)).uid !== process.getuid!())
        await chown(dest, process.getuid!(), process.getgid!());
      await chmod(dest, exe ? 0o700 : 0o600);
      files[dest.slice(root.length + 1)] = await digest(dest);
    }
    await writeAtomic(join(root, "package.json"), {
      product: "cordiact",
      version: assets.version,
      files,
    });
    await symlink("releases/" + basename(root), target);
    signal.throwIfAborted();
    await rename(target, join(base, "current"));
    return dist;
  } catch (error) {
    await rm(target, { force: true });
    await rm(root, { recursive: true, force: true });
    throw error;
  }
}
