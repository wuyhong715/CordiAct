// Port of OpenAI Codex rust-v0.180.0 cli/src/migrate_rollouts.rs and
// cli/src/migrate_nfs_db.rs (Apache-2.0). Only Rust opens the SQLite stores.
import { createInterface } from "node:readline";
import { lstat, readdir } from "node:fs/promises";
import { join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { History, type Settings, type System } from "@cordiact/agent";
import type { Args } from "./args.ts";
import { line } from "./sanitize.ts";

type Outcome = {
  thread_id: string | null;
  rollout_path: string;
  status: string;
  failure_reason?: string;
  bytes_processed: number;
  message: string | null;
};
type Progress = {
  counts: [number, number, number, number];
  processed: number;
  total: number;
};
const write = (s: string) => process.stdout.write(s + "\n");
const warn = (s: string) => process.stderr.write(s + "\n");

function elapsed(start: number) {
  const n = Math.floor((performance.now() - start) / 1000);
  const pad = (v: number) => String(v).padStart(2, "0");
  const m = Math.floor(n / 60),
    h = Math.floor(m / 60);
  return m === 0
    ? n + "s"
    : (h ? h + "h" + pad(m % 60) : String(m)) + "m" + pad(n % 60) + "s";
}
function size(n: number) {
  for (const [i, unit] of [
    [3, "GB"],
    [2, "MB"],
    [1, "KB"],
  ] as const) {
    if (n >= 1024 ** i) return (n / 1024 ** i).toFixed(1) + " " + unit;
  }
  return n + " B";
}
async function storage(home: string, path: string) {
  let bytes = 0;
  const dirs = [join(home, "sessions"), join(home, "archived_sessions")];
  while (dirs.length) {
    const at = dirs.pop()!;
    const state = await lstat(at).catch(() => undefined);
    if (!state?.isDirectory()) continue;
    for (const entry of await readdir(at, { withFileTypes: true })) {
      const file = join(at, entry.name);
      if (entry.isDirectory()) dirs.push(file);
      if (entry.isFile()) bytes += (await lstat(file)).size;
    }
  }
  for (const suffix of ["", "-wal", "-shm"])
    bytes += (await lstat(path + suffix).catch(() => undefined))?.size ?? 0;
  return bytes;
}

function details(
  outcomes: Outcome[],
  apply: boolean,
  verbose: boolean,
  start: number,
  before?: number,
  after?: number,
) {
  const count = (key: string) =>
    outcomes.filter((row) => row.status === key).length;
  const target = apply ? "migrated" : "eligible";
  const busy = count("skipped_busy"),
    empty = count("skipped_empty");
  write(
    (apply ? "Migration" : "Scan") + " complete in " + elapsed(start) + ".",
  );
  write(
    "Scanned " +
      outcomes.length +
      " rollout(s): " +
      count(target) +
      " " +
      target +
      ", " +
      count("already_paginated") +
      " already paginated, " +
      (busy + empty) +
      " skipped (" +
      empty +
      " empty, " +
      busy +
      " busy), " +
      count("failed") +
      " failed.",
  );
  if (before != null && after != null)
    write(
      "Disk used for thread storage: " + size(before) + " -> " + size(after),
    );
  if (!apply && count(target) > 0)
    write(
      "Run `cordiact migrate-rollouts --apply` to migrate eligible sessions.",
    );
  const rows = verbose
    ? outcomes
    : outcomes.filter(
        ({ status }) => status === "skipped_busy" || status === "failed",
      );
  if (!verbose && rows.length) write("");
  for (const row of verbose ? rows : rows.slice(0, 20)) {
    write(
      row.status.replaceAll("_", " ") +
        "\t" +
        (row.thread_id ?? "unknown") +
        (row.message ? "\t" + line(row.message) : ""),
    );
  }
  if (!verbose && rows.length > 20)
    write(
      "... and " +
        (rows.length - 20) +
        " more; rerun with --json for the complete report.",
    );
}

async function migrateRollouts(
  args: Args,
  system: System,
  c: Settings,
  signal: AbortSignal,
) {
  const { v } = args;
  const apply = !!v.apply,
    json = !!v.json;
  const tty = !!process.stderr.isTTY && process.env.TERM !== "dumb";
  const mib = v["max-mib-per-second"];
  const db =
    apply && !json
      ? await system.call<string>("storage/history-db", {}, signal)
      : undefined;
  const used = () =>
    db ? storage(c.home, db).catch(() => undefined) : undefined;
  const before = await used();
  const start = performance.now();
  let last = 0,
    lastUpdate = start;
  if (!json) warn("Scanning local rollouts...");
  const tick = ({ counts, processed, total }: Progress) => {
    if (
      json ||
      (processed !== total &&
        (tty ? performance.now() - lastUpdate < 250 : processed - last < 1000))
    )
      return;
    last = processed;
    lastUpdate = performance.now();
    const [acted, paginated, skipped, failed] = counts;
    const percent = total ? Math.floor((100 * processed) / total) : 100;
    const text =
      (apply ? "Migrating" : "Checking") +
      " rollouts  " +
      processed +
      "/" +
      total +
      " (" +
      percent +
      "%)  •  " +
      acted +
      (apply ? " migrated" : " eligible") +
      "  •  " +
      paginated +
      " already paginated  •  " +
      skipped +
      " skipped  •  " +
      failed +
      " failed  •  " +
      elapsed(start);
    if (tty) process.stderr.write("\r\x1b[2K" + text);
    else warn(text);
  };
  const result = await system
    .call<{ outcomes: Outcome[] }, Progress>(
      "storage/migrate-rollouts",
      {
        apply,
        threads: args.rolloutThreads,
        max_mib: mib,
        progress: !json,
      },
      signal,
      tick,
    )
    .finally(() => {
      if (tty && last) process.stderr.write("\r\x1b[2K");
    });
  for (const outcome of result.outcomes) {
    signal.throwIfAborted();
    if (
      outcome.status !== "failed" ||
      outcome.failure_reason !== "invalid_session_metadata"
    )
      continue;
    try {
      const t = performance.now();
      const update = await History.migrateLegacy(
        system,
        c,
        outcome.rollout_path,
        apply,
      );
      if (!update) continue;
      Object.assign(outcome, update, { message: null });
      delete outcome.failure_reason;
      if (mib) {
        const rest =
          (update.bytes_processed * 1000) / 1048576 / Number(mib) -
          (performance.now() - t);
        if (rest > 0) await delay(rest, undefined, { signal });
      }
    } catch (error) {
      signal.throwIfAborted();
      outcome.message = line(error);
      if (outcome.message.includes("in use")) {
        outcome.status = "skipped_busy";
        delete outcome.failure_reason;
      } else outcome.failure_reason = "legacy_rollout_conversion_failed";
    }
  }
  if (json) write(JSON.stringify(result, null, 2));
  else
    details(result.outcomes, apply, !!v.verbose, start, before, await used());
  if (result.outcomes.some((r) => r.status === "failed"))
    throw Error("one or more rollout migrations failed");
}

export async function confirmOperation(prompt: string, signal: AbortSignal) {
  signal.throwIfAborted();
  warn(prompt);
  const reader = createInterface({
    input: process.stdin,
    terminal: false,
    signal,
  });
  try {
    for await (const text of reader) return /^(?:y|yes)$/i.test(text.trim());
    signal.throwIfAborted();
    return false;
  } finally {
    reader.close();
  }
}

async function migrateNfs(args: Args, system: System, signal: AbortSignal) {
  warn("WARNING: This operation is unsafe under concurrency.");
  warn(
    "Stop all Codex instances on every host that uses these databases.\nKeep them stopped until the migration completes successfully.",
  );
  const { missing, permissions } = await system.call<{
    missing?: boolean;
    permissions?: boolean;
  }>("storage/nfs", { apply: false }, signal);
  if (missing) {
    write("No databases found.");
    return;
  }
  if (permissions)
    warn(
      "Some database files have permissions other than 0600.\nMigration preserves file mode bits, including group and other access.",
    );
  warn(
    "Replacement files belong to you; the original owner, group, and extended ACLs are not copied.\n" +
      "This can remove another user's access even when file permissions are 0600.\n" +
      "Original files remain in a private backup directory.\nYou need write access to the database directory and its migration lock.",
  );
  const prompt = permissions
    ? "Migrate databases, including files with permissions other than 0600? [y/N]:"
    : "Continue? [y/N]:";
  if (!(await confirmOperation(prompt, signal)))
    throw Error("Migration cancelled. No databases were changed.");
  const staging = args.v["staging-dir"];
  type Change = {
    status: "already" | "migrated" | "skipped";
    path: string;
    backup?: string;
  };
  const { found } = await system.call<{ found: number }, Change>(
    "storage/nfs",
    {
      apply: true,
      permissions,
      staging: staging ? resolve(args.root, staging) : undefined,
    },
    signal,
    (row) => {
      if (row.status === "skipped")
        write("Skipped logs database: log_dir is configured.");
      else if (row.status === "already")
        write("Already in DELETE mode: " + line(row.path));
      else
        write(
          "Migrated database: " +
            line(row.path) +
            "\nWAL backup: " +
            line(row.backup),
        );
    },
  );
  write(
    found
      ? "Migration completed successfully. You can restart Codex."
      : "No databases found.",
  );
}

export function migrations(
  args: Args,
  system: System,
  c: Settings,
  signal: AbortSignal,
) {
  return args.command === "migrate-nfs-db"
    ? migrateNfs(args, system, signal)
    : migrateRollouts(args, system, c, signal);
}
