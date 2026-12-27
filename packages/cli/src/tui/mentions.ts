// Adapted from Codex 0.180.0 tui/src/file_search.rs and the file and skill
// popups in bottom_pane/chat_composer.rs. Never attach file bytes implicitly.
import type { Agent } from "@cordiact/agent";
import { FileIndex } from "../search.ts";
import { safe } from "../terminal.ts";
import type { Composer } from "./composer.ts";
import type { Picker } from "./frame.ts";

type Target = ReturnType<Composer["mention"]>;

export class Mentions {
  readonly #paint: () => void;
  #index?: FileIndex;
  #agent?: Agent;
  #query?: string;
  #items: Picker["items"] = [];
  #loading = false;
  #failed = false;

  constructor(paint: () => void) {
    this.#paint = paint;
  }
  close() {
    const index = this.#index;
    this.#index = this.#query = this.#agent = undefined;
    this.#items = [];
    if (index) void index.close();
  }

  update(agent: Agent | undefined, target: Target) {
    if (!agent || !target) {
      if (this.#agent) this.close();
      return;
    }
    if (agent !== this.#agent || this.#query?.[0] !== target.prefix)
      this.close();
    const term = target.prefix + target.query;
    if (term === this.#query) return;
    this.#agent = agent;
    this.#query = term;
    this.#loading = true;
    this.#failed = false;
    this.#items = [];
    const update = (items: Picker["items"]) => {
      this.#items = items;
      this.#loading = false;
      this.#paint();
    };
    const failed = () => {
      if (this.#agent !== agent || term !== this.#query) return;
      this.#failed = true;
      update([]);
    };
    if (target.prefix === "$") {
      void agent
        .skills()
        .then((rows) => {
          if (this.#agent !== agent || term !== this.#query) return;
          update(
            rows
              .filter((row) =>
                row.name.toLowerCase().includes(target.query.toLowerCase()),
              )
              .map((row) => ({
                label: "$" + row.name,
                value: "$" + row.name,
                hint: row.description,
              })),
          );
        })
        .catch(failed);
      return;
    }
    if (!this.#index) {
      const index = new FileIndex(
        agent.state.system,
        [agent.state.settings.root],
        (event) => {
          if (this.#index !== index) return;
          if (event.type === "complete") {
            this.#loading = false;
            this.#paint();
            return;
          }
          if ("@" + event.query !== this.#query) return;
          update(
            event.files
              .filter(
                (row) =>
                  safe(row.path) === row.path && !/[\r\n\t]/.test(row.path),
              )
              .map((row) => ({
                label: row.path,
                value: row.path,
                hint: row.match_type === "directory" ? "目录" : "文件",
              })),
          );
        },
        () => {
          if (this.#index !== index) return;
          this.#index = undefined;
          this.#failed = true;
          update([]);
        },
      );
      this.#index = index;
    }
    void this.#index.query(target.query).catch(failed);
  }

  pick(target: Target, selected: number): Picker | undefined {
    if (!target || target.prefix + target.query !== this.#query) return;
    return {
      title: this.#failed
        ? "检索失败"
        : target.prefix === "@"
          ? "选择文件"
          : "选择技能",
      source: "mention",
      loading: this.#loading,
      items: this.#items,
      selected: Math.min(selected, Math.max(0, this.#items.length - 1)),
    };
  }
}
