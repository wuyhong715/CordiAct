// OpenAI Codex rust-v0.180.0 skills/src/lib.rs (Apache-2.0).
import { constants } from "node:fs";
import {
  lstat,
  mkdir,
  mkdtemp,
  open,
  realpath,
  rename,
  rm,
  writeFile,
} from "node:fs/promises";
import { dirname, join } from "node:path";
import { createHash } from "node:crypto";
import { assets } from "../assets.ts";

const manifest = ".cordiact-system-skills.json";
const prepared = new Map<string, Promise<string | undefined>>();
const digest = (buf: Buffer) => createHash("sha256").update(buf).digest("hex");
const marker = JSON.stringify({
  version: assets.codex,
  files: Object.fromEntries(
    Object.entries(assets.skillFiles).map(([name, data]) => [
      name,
      digest(Buffer.from(data, "base64")),
    ]),
  ),
});

async function privateDirectory(path: string) {
  const stat = await lstat(path).catch(() => null);
  return (
    !!stat?.isDirectory() &&
    stat.uid === process.geteuid?.() &&
    !(stat.mode & 0o022) &&
    (await realpath(path)) === path
  );
}

async function install(home: string) {
  const root = join(home, "skills"),
    dest = join(root, ".system");
  if ((await realpath(home)) !== home) return;
  await mkdir(root, { mode: 0o700, recursive: true });
  if (!(await privateDirectory(root))) return;
  if (await lstat(dest).catch(() => null)) {
    if (!(await privateDirectory(dest))) return;
    // Never overwrite or delete an existing tree in a user-selected home.
    // Loading verifies each bundled skill body against our release catalog.
    return dest;
  }
  const temporary = await mkdtemp(join(root, ".cordiact-system-"));
  try {
    for (const [name, contents] of Object.entries(assets.skillFiles)) {
      if (!name || name.startsWith("/") || name.split("/").includes(".."))
        throw Error("invalid bundled skill locator");
      const target = join(temporary, name);
      await mkdir(dirname(target), { recursive: true, mode: 0o700 });
      await writeFile(target, Buffer.from(contents, "base64"), {
        mode: 0o600,
        flag: "wx",
      });
    }
    await writeFile(join(temporary, manifest), marker, {
      mode: 0o600,
      flag: "wx",
    });
    try {
      await rename(temporary, dest);
    } catch (e) {
      if (
        !["ENOTEMPTY", "EEXIST"].includes(
          (e as NodeJS.ErrnoException).code ?? "",
        )
      )
        throw e;
    }
    if (await privateDirectory(dest)) return dest;
  } finally {
    await rm(temporary, { force: true, recursive: true });
  }
}
export function installBundled(home: string) {
  let pending = prepared.get(home);
  if (!pending) {
    pending = install(home)
      .catch(() => undefined)
      .finally(() => prepared.delete(home));
    prepared.set(home, pending);
  }
  return pending;
}

// Treat only the known files of the pinned distribution as system skills.
// Never grant a substituted directory a system identity.
export async function bundledBody(root: string, relative: string) {
  const contents = assets.skillFiles[relative];
  if (!contents) return;
  const path = join(root, relative);
  if ((await realpath(path).catch(() => null)) !== path) return;
  const f = await open(
    path,
    constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK,
  ).catch(() => null);
  if (!f) return;
  try {
    const expected = Buffer.from(contents, "base64");
    const stat = await f.stat();
    if (!stat.isFile() || stat.size !== expected.length) return;
    const buffer = Buffer.alloc(stat.size);
    const { bytesRead } = await f.read(buffer);
    if (bytesRead === buffer.length && buffer.equals(expected))
      return buffer.toString("utf8");
  } finally {
    await f.close();
  }
}
