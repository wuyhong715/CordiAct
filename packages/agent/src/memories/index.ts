// Adapted from OpenAI Codex 0.180.0 memories/write/src/start.rs and
// ext/memories/src/{extension,prompts}.rs (Apache-2.0).
import type { SessionState } from "../turn.ts";
import { memoryQuota } from "../loop/rate-limits.ts";
import { phaseOne } from "./extract.ts";
import { phaseTwo } from "./consolidate.ts";
import { render, template, type Pipeline } from "./model.ts";
import { Workspace } from "./store.ts";
import { clip, fragments } from "./tools.ts";

export interface Memory {
  workspace: Workspace;
  instructions: string[];
  close: () => Promise<void>;
}

function readContext(w: Workspace) {
  if (!w.config.use_memories) return [];
  const summary = clip(w.summary().trim(), 10000);
  if (!summary) return [];
  const instructions = render(template(w, "read_path"), {
    base_path: w.root,
    memory_summary: summary,
  });
  const access =
    "This private workspace is available through the memories tools, with relative paths. Do not use the shell to access it.";
  return [...fragments(instructions), access];
}
async function generate(p: Pipeline) {
  await p.workspace.writer(async () => {
    await phaseOne(p);
    p.signal.throwIfAborted();
    await phaseTwo(p);
  });
}

export async function startMemories(
  state: SessionState,
): Promise<Memory | undefined> {
  const { history, settings, options } = state;
  const c = settings.memories;
  if (
    !c ||
    !history.path ||
    options.ephemeral ||
    state.path !== "/root" ||
    (!c.use_memories && !c.generate_memories)
  ) {
    history.configureMemory();
    return;
  }
  const ctrl = new AbortController();
  const opened: Workspace[] = [];
  try {
    const identity = await state.system.call<{
      scope: string;
      chatgpt: boolean;
    }>("memory/scope");
    const w = await Workspace.open(
      settings.home,
      identity.scope,
      c,
      state.system,
    );
    opened.push(w);
    if (c.version === "v1" && c.dual_write && c.generate_memories)
      opened.push(
        await Workspace.open(
          settings.home,
          identity.scope,
          { ...c, version: "v2" },
          state.system,
        ),
      );
    // Exec jobs can use prior context but are never treated as interactive
    // user evidence. Never mine history from before the feature was enabled.
    history.configureMemory(
      c.generate_memories && options.interactive ? identity.scope : undefined,
    );
    const instructions = readContext(w);
    // Both stores read the same locked rollout files during a v1 -> v2
    // transition. Finish one pass before claiming the same sessions again.
    const run = async () => {
      if (!c.generate_memories) return;
      if (identity.chatgpt) {
        try {
          if (
            !(await memoryQuota(
              state.system,
              c.min_rate_limit_remaining_percent,
              ctrl.signal,
            ))
          ) {
            state.interaction.notice("账户剩余额度不足，已跳过本次记忆整理。");
            return;
          }
        } catch {
          // Session closed during the account read.
          return;
        }
      }
      for (const workspace of opened) {
        if (ctrl.signal.aborted) return;
        try {
          await generate({
            state,
            workspace,
            ...identity,
            signal: ctrl.signal,
          });
        } catch {
          if (!ctrl.signal.aborted)
            state.interaction.notice("记忆整理未完成，保留上一次成功的摘要。");
        }
      }
    };
    const task = run();
    return {
      workspace: w,
      instructions,
      async close() {
        const timer = setTimeout(() => ctrl.abort(), 2500);
        timer.unref();
        try {
          await task;
        } finally {
          clearTimeout(timer);
          for (const ws of opened) ws.close();
        }
      },
    };
  } catch (e) {
    history.configureMemory();
    for (const w of opened) w.close();
    if ((e as NodeJS.ErrnoException).code !== "ENOENT")
      state.interaction.notice(
        "无法打开当前项目的私有记忆，已跳过本次记忆处理。",
      );
    return;
  }
}
