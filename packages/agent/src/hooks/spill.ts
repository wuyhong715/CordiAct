// Port of OpenAI Codex rust-v0.180.0 hooks/src/output_spill.rs (Apache-2.0).
import { randomUUID } from "node:crypto";
import { constants } from "node:fs";
import { lstat, mkdir, open, realpath } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";
import { truncate } from "../tools/shell.ts";

// Never publish the transcript to a shared or redirected temporary directory.
// When a private path is unavailable only a budgeted preview is returned.
async function privateDir(parent: string, name: string) {
  const path = join(parent, name);
  try {
    await mkdir(path, { mode: 0o700 });
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error;
  }
  const st = await lstat(path);
  if (
    !st.isDirectory() ||
    st.uid !== process.getuid?.() ||
    st.mode & 0o077 ||
    (await realpath(path)) !== path
  )
    throw Error("unsafe output directory");
  return path;
}
export async function spilled(thread: string, value: string, limit: number) {
  if (!limit || Buffer.byteLength(value) <= limit * 4) return value;
  try {
    if (!/^[a-fA-F0-9-]{36}$/.test(thread)) throw Error("invalid thread id");
    const root = await privateDir(await realpath(tmpdir()), "hook_outputs");
    const dir = await privateDir(root, thread);
    const path = join(dir, randomUUID() + ".txt");
    const handle = await open(
      path,
      constants.O_WRONLY |
        constants.O_CREAT |
        constants.O_EXCL |
        constants.O_NOFOLLOW,
      0o600,
    );
    try {
      if ((await realpath("/proc/self/fd/" + handle.fd)) !== path)
        throw Error("unsafe output file");
      await handle.writeFile(value);
    } finally {
      await handle.close();
    }
    const footer = "\n\nFull hook output saved to: " + path;
    return (
      truncate(
        value,
        Math.max(0, limit - Math.ceil(Buffer.byteLength(footer) / 4)),
      ) + footer
    );
  } catch {
    return truncate(value, limit);
  }
}
