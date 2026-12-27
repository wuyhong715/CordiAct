// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/
// turn_diff_tracker.rs and tools/events.rs (Apache-2.0).
import { hash } from "node:crypto";
import { relative } from "node:path";
import type { Requests } from "../system.ts";
import type { DisplayDetails } from "../types.ts";

// Ordered, committed operations from codex_apply_patch::AppliedPatchDelta.
// A missing delta means the helper could not guarantee an exact text diff.
export interface Edit {
  path: string;
  kind: "add" | "update" | "delete";
  target: string | null;
  before: string | null;
  after: string | null;
  overwritten: string | null;
}
type Changes = NonNullable<DisplayDetails["changes"]>;

function oid(body?: string) {
  return body === undefined
    ? "0".repeat(40)
    : hash("sha1", `blob ${Buffer.byteLength(body)}\0${body}`);
}
const limit = 16 * 1024 * 1024;

export class TurnDiff {
  readonly #root: string;
  readonly #system: Requests;
  readonly #before = new Map<string, string>();
  readonly #current = new Map<string, string>();
  readonly #origins = new Map<string, string>();
  #cache = new Map<string, string>();
  #valid = true;
  #latest = "";

  constructor(root: string, system: Requests) {
    this.#root = root;
    this.#system = system;
  }
  get latest() {
    return this.#latest;
  }
  invalidate() {
    this.#valid = false;
    this.#current.clear();
    this.#before.clear();
    this.#origins.clear();
    this.#cache.clear();
    const clear = this.#latest !== "";
    this.#latest = "";
    return clear ? "" : undefined;
  }
  #remember(path: string, value: string | null) {
    if (value !== null && !this.#before.has(path) && !this.#current.has(path))
      this.#before.set(path, value);
  }
  #apply(edit: Edit) {
    const { path, kind, target, before, after } = edit;
    this.#remember(path, before);
    if (kind === "delete") {
      this.#current.delete(path);
      this.#origins.delete(path);
    } else if (kind === "update" && target !== null) {
      this.#remember(target, edit.overwritten);
      const origin = this.#origins.get(path) ?? path;
      this.#current.delete(path);
      this.#origins.delete(path);
      this.#origins.delete(target);
      this.#current.set(target, after!);
      if (origin !== target) this.#origins.set(target, origin);
    } else {
      if (kind === "add") this.#origins.delete(path);
      this.#current.set(path, after!);
    }
  }
  #display(path: string) {
    const name = relative(this.#root, path);
    return (name === ".." || name.startsWith("../") ? path : name).replaceAll(
      "\\",
      "/",
    );
  }
  async #render(signal: AbortSignal) {
    const renamed = new Map<string, string>();
    for (const [dest, from] of this.#origins)
      if (
        !this.#current.has(from) &&
        this.#current.has(dest) &&
        this.#before.has(from) &&
        !this.#before.has(dest)
      )
        renamed.set(from, dest);
    const files = new Set([...this.#before.keys(), ...this.#current.keys()]);
    for (const dest of renamed.values()) files.delete(dest);
    const sorted = [...files]
      .map((path) => ({
        path,
        sort: Buffer.from(this.#display(path)),
      }))
      .sort((a, b) => a.sort.compare(b.sort));
    const cache = new Map<string, string>();
    let total = 0;
    let result = "";
    for (const { path } of sorted) {
      const dest = renamed.get(path) ?? path;
      const old = this.#before.get(path);
      const next = this.#current.get(dest);
      if (old === next) continue;
      const left = "a/" + this.#display(path);
      const right = "b/" + this.#display(dest);
      const fromId = oid(old);
      const toId = oid(next);
      const key = JSON.stringify([path, dest, fromId, toId]);
      let diff = this.#cache.get(key);
      if (diff === undefined) {
        diff = `diff --git ${left} ${right}\n`;
        if (old === undefined) diff += "new file mode 100644\n";
        if (next === undefined) diff += "deleted file mode 100644\n";
        diff += `index ${fromId}..${toId}\n`;
        diff += await this.#system.call<string>(
          "text/diff",
          {
            old: old ?? "",
            new: next ?? "",
            left: old === undefined ? "/dev/null" : left,
            right: next === undefined ? "/dev/null" : right,
          },
          signal,
        );
        if (!diff.endsWith("\n")) diff += "\n";
      }
      total += Buffer.byteLength(diff);
      if (total > limit) throw Error("turn diff exceeds size limit");
      cache.set(key, diff);
      result += diff;
    }
    this.#cache = cache;
    return result;
  }
  async track(delta: Edit[] | null, proposed: Changes, signal: AbortSignal) {
    if (!this.#valid) return;
    if (!delta) return this.invalidate();
    if (!delta.length) return;
    try {
      for (const change of delta) this.#apply(change);
      let size = 0;
      for (const map of [this.#current, this.#before])
        for (const value of map.values()) size += Buffer.byteLength(value);
      if (size > limit) return this.invalidate();
      // The per-item view uses one line of context. The turn view below
      // compares each path with its state before the first edit.
      for (const [i, edit] of delta.entries()) {
        const row = proposed[i];
        if (!row || row.path !== edit.path || row.kind !== edit.kind) continue;
        row.diff =
          edit.kind === "add"
            ? edit.after!
            : edit.kind === "delete"
              ? edit.before!
              : await this.#system.call<string>(
                  "text/diff",
                  { old: edit.before, new: edit.after },
                  signal,
                );
        if (edit.target) row.diff += "\n\nMoved to: " + edit.target;
      }
      const next = await this.#render(signal);
      const publish = this.#latest !== "" || next !== "";
      this.#latest = next;
      return publish ? next : undefined;
    } catch {
      // Display failures must not cause an already committed edit to retry.
      return this.invalidate();
    }
  }
}
