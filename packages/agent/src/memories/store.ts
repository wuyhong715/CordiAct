// From OpenAI Codex rust-v0.180.0, state/src/runtime/memories,
// memories/write/src/{storage,workspace,workspace_lock}.rs (Apache-2.0).
// The model sees a small virtual tree, never a shell or the private database.
import { randomUUIDv7 } from "node:crypto";
import { constants } from "node:fs";
import { lstat, mkdir, open, rename, unlink } from "node:fs/promises";
import { join, dirname } from "node:path";
import { DatabaseSync } from "node:sqlite";
import type { Memories } from "../types.ts";
import type { Requests } from "../system.ts";
import { prompt } from "../assets.ts";

export type Files = Map<string, string>;
export interface Source {
  id: string;
  revision: string;
  path: string;
  summary: string;
  raw: string;
}
export const noteDir = "extensions/ad_hoc/notes/";
export const now = () => Math.floor(Date.now() / 1000);
const DAY = 86400;

async function privateDir(home: string, relative: string, create: boolean) {
  let path = home;
  for (const name of relative.split("/")) {
    if (!name || name === "." || name === "..")
      throw Error("invalid private path");
    path = join(path, name);
    if (create)
      await mkdir(path, { mode: 0o700 }).catch((e) => {
        if (e.code !== "EEXIST") throw e;
      });
    const meta = await lstat(path);
    if (!meta.isDirectory() || (meta.mode & 0o077) !== 0)
      throw Error("expected a private memory directory (0700)");
  }
  return path;
}
const generated =
  /^(?:memory_summary\.md|MEMORY\.md|raw_memories\.md|rollout_summaries\/[a-zA-Z0-9_-]+\.md|skills\/[a-z0-9-]+\/SKILL\.md|extensions\/ad_hoc\/(?:instructions\.md|notes\/[\da-zT-]+\.md))$/;
async function publish(
  root: string,
  name: string,
  value: string,
  exclusive = false,
) {
  if (!generated.test(name)) throw Error("invalid snapshot path");
  const parent = dirname(name);
  const dir = parent === "." ? root : await privateDir(root, parent, true);
  const target = join(root, name);
  const temp = exclusive ? target : join(dir, ".writing-" + randomUUIDv7());
  const file = await open(temp, "wx", 0o600);
  try {
    await file.writeFile(value);
    await file.sync();
    if (!exclusive) await rename(temp, target);
  } catch (e) {
    await unlink(temp).catch(() => {});
    throw e;
  } finally {
    await file.close();
  }
}
export class Workspace {
  readonly root: string;
  readonly config: Memories;
  readonly #db: DatabaseSync;
  readonly #system: Requests;
  private constructor(
    root: string,
    config: Memories,
    db: DatabaseSync,
    system: Requests,
  ) {
    this.root = root;
    this.config = config;
    this.#system = system;
    this.#db = db;
  }
  static async open(
    home: string,
    scope: string,
    config: Memories,
    system: Requests,
  ) {
    if (!/^[0-9a-f]{64}$/.test(scope)) throw Error("invalid memory scope");
    const relative =
      (config.version === "v1" ? "memories/" : "memories_v2/") + scope;
    const create = config.generate_memories;
    const root = await privateDir(home, relative, create);
    const path = join(root, ".state.sqlite");
    const handle = await open(
      path,
      constants.O_NOFOLLOW |
        constants.O_NONBLOCK |
        (create ? constants.O_RDWR | constants.O_CREAT : constants.O_RDONLY),
      0o600,
    );
    try {
      const meta = await handle.stat();
      if (!meta.isFile() || meta.nlink !== 1 || meta.mode & 0o077)
        throw Error("invalid memory index");
    } finally {
      await handle.close();
    }
    const db = new DatabaseSync(path, { readOnly: !create, timeout: 1000 });
    try {
      db.exec("PRAGMA trusted_schema=OFF");
      if (create)
        db.exec(`
        CREATE TABLE IF NOT EXISTS extracted (
          id TEXT PRIMARY KEY, revision TEXT NOT NULL, path TEXT NOT NULL,
          summary TEXT NOT NULL, raw TEXT NOT NULL, generated INTEGER NOT NULL,
          uses INTEGER NOT NULL DEFAULT 0, last_used INTEGER
        ) STRICT;
        CREATE TABLE IF NOT EXISTS jobs (
          id TEXT PRIMARY KEY, revision TEXT NOT NULL, retry INTEGER NOT NULL
        ) STRICT;
        CREATE TABLE IF NOT EXISTS published (path TEXT PRIMARY KEY, content TEXT NOT NULL) STRICT;
        CREATE TABLE IF NOT EXISTS notes (
          path TEXT PRIMARY KEY, content TEXT NOT NULL, created INTEGER NOT NULL
        ) STRICT;
      `);
      return new Workspace(root, config, db, system);
    } catch (e) {
      db.close();
      throw e;
    }
  }
  close() {
    this.#db.close();
  }
  async writer(fn: () => Promise<void>) {
    const params = { path: this.root };
    if (!(await this.#system.call<boolean>("memory/acquire", params))) return;
    try {
      await fn();
    } finally {
      await this.#system.call("memory/release", params);
    }
  }
  async sanitize(...values: string[]) {
    return this.#system.call<string[]>(
      "redact",
      values.map((value) =>
        value
          .replace(
            /([?&](?:access_token|token|auth|key|sig|signature|x-amz-signature)=)[^&\s)]+/gi,
            "$1[REDACTED_SECRET]",
          )
          .replace(
            /\b(?:github_pat_|gh[pousr]_)[\w-]{20,}/g,
            "[REDACTED_SECRET]",
          ),
      ),
    );
  }
  ready(id: string, revision: string) {
    return !this.#db
      .prepare(
        `SELECT 1 FROM extracted WHERE id=? AND revision=?
      UNION ALL SELECT 1 FROM jobs WHERE id=? AND revision=? AND retry>?`,
      )
      .get(id, revision, id, revision, now());
  }
  failed(id: string, revision: string) {
    this.#db
      .prepare("INSERT OR REPLACE INTO jobs VALUES (?,?,?)")
      .run(id, revision, now() + 3600);
  }
  save(source: Source) {
    const { id, revision, path, summary, raw } = source;
    this.#db
      .prepare(
        `INSERT INTO extracted(id,revision,path,summary,raw,generated) VALUES (?,?,?,?,?,?)
      ON CONFLICT(id) DO UPDATE SET revision=excluded.revision,path=excluded.path,summary=excluded.summary,
        raw=excluded.raw,generated=excluded.generated,last_used=NULL`,
      )
      .run(id, revision, path, summary, raw, now());
    this.#db.prepare("DELETE FROM jobs WHERE id=?").run(id);
  }
  use(paths: Set<string>) {
    if (!this.config.generate_memories) return;
    for (const path of paths)
      if (path.startsWith("rollout_summaries/"))
        this.#db
          .prepare("UPDATE extracted SET last_used=?,uses=uses+1 WHERE path=?")
          .run(now(), path);
  }
  selected() {
    const since = now() - this.config.max_unused_days * DAY;
    return this.#db
      .prepare(
        `SELECT id,revision,path,summary,raw FROM extracted
      WHERE (summary<>'' OR raw<>'') AND coalesce(last_used,generated)>=?
      ORDER BY uses DESC,coalesce(last_used,generated) DESC,id DESC LIMIT ?`,
      )
      .all(
        since,
        this.config.max_raw_memories_for_consolidation,
      ) as unknown as Source[];
  }
  snapshot() {
    const rows = this.#db
      .prepare("SELECT path,content FROM published ORDER BY path")
      .all();
    return new Map(rows.map((r) => [String(r.path), String(r.content)]));
  }
  summary() {
    return String(
      this.#db
        .prepare("SELECT content FROM published WHERE path='memory_summary.md'")
        .get()?.content ?? "",
    );
  }
  notes() {
    const rows = this.#db
      .prepare("SELECT path,content FROM notes WHERE created>=? ORDER BY path")
      .all(now() - 14 * DAY);
    const files: Files = new Map(
      rows.map((r) => [String(r.path), String(r.content)]),
    );
    if (files.size)
      files.set("extensions/ad_hoc/instructions.md", prompt("memories/ad_hoc"));
    return files;
  }
  async addNote(filename: string, note: string) {
    if (!this.config.generate_memories)
      throw Error("memory generation is disabled");
    if (
      !/^\d{4}-\d\d-\d\dT\d\d-\d\d-\d\d-[a-z0-9]+(?:-[a-z0-9]+)*\.md$/.test(
        filename,
      ) ||
      filename.length > 128
    )
      throw Error("invalid note filename");
    const date = filename.slice(0, 19);
    const instant = new Date(
      date.slice(0, 11) + date.slice(11).replaceAll("-", ":") + "Z",
    );
    if (
      !Number.isFinite(+instant) ||
      instant.toISOString().slice(0, 19).replaceAll(":", "-") !== date
    )
      throw Error("invalid note timestamp");
    if (!note.trim() || Buffer.byteLength(note) > 64 * 1024)
      throw Error("invalid note content");
    const path = noteDir + filename;
    const value = (await this.sanitize(note))[0]!;
    await publish(this.root, path, value, true);
    this.#db
      .prepare("INSERT INTO notes VALUES (?,?,?)")
      .run(path, value, now());
  }
  async commit(before: Files, after: Files) {
    // Markdown is the export. Readers only see the atomically committed SQL snapshot.
    for (const [path, value] of after)
      if (before.get(path) !== value && !path.startsWith(noteDir))
        await publish(this.root, path, value);
    for (const name of before.keys())
      if (!after.has(name) && generated.test(name)) {
        if (dirname(name) !== ".")
          await privateDir(this.root, dirname(name), false);
        await unlink(join(this.root, name)).catch((e) => {
          if (e.code !== "ENOENT") throw e;
        });
      }
    this.#db.exec("BEGIN IMMEDIATE");
    try {
      this.#db.exec("DELETE FROM published");
      const insert = this.#db.prepare("INSERT INTO published VALUES(?,?)");
      for (const [name, value] of after) insert.run(name, value);
      this.#db
        .prepare("DELETE FROM notes WHERE created<?")
        .run(now() - 14 * DAY);
      this.#db.prepare("DELETE FROM jobs WHERE retry<=?").run(now());
      this.#db
        .prepare("DELETE FROM extracted WHERE coalesce(last_used,generated)<?")
        .run(now() - this.config.max_unused_days * DAY);
      this.#db.exec("COMMIT");
    } catch (e) {
      this.#db.exec("ROLLBACK");
      throw e;
    }
  }
}
