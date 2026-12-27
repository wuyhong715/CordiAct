// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/tools/handlers/
// apply_patch.rs, view_image.rs, plan.rs and plan_spec.rs (Apache-2.0).
import { isAbsolute, relative, sep } from "node:path";
import { directSpec } from "../assets.ts";
import { object, string } from "../types.ts";
import type { Turn } from "../turn.ts";
import { functionSpec, type Definition } from "./router.ts";
import type { Execution } from "./shell.ts";

interface Change {
  path: string;
  kind: "add" | "delete" | "update";
  move_path?: string | null;
}
export function editTools(turn: Turn): Definition[] {
  return [
    {
      spec: directSpec("apply_patch"),
      run: async (raw, inv) => {
        const patch = string(raw, "patch");
        const changes = await turn.system.call<Change[]>(
          "patch/parse",
          { patch },
          inv.signal,
        );
        const id = turn.next();
        const item = {
          id,
          type: "file_change",
          changes: changes.map(({ path, kind }) => ({ path, kind })),
        };
        turn.item("item.started", { ...item, status: "in_progress" });
        let success = false;
        try {
          const outside = (path: string) => {
            const part = relative(turn.settings.root, path);
            return (
              part === ".." || part.startsWith(".." + sep) || isAbsolute(part)
            );
          };
          const escalated =
            turn.settings.sandbox !== "danger-full-access" &&
            (turn.settings.sandbox === "read-only" ||
              changes.some(
                (c) => outside(c.path) || (c.move_path && outside(c.move_path)),
              ));
          if (
            (escalated || turn.settings.approval === "untrusted") &&
            !(await turn.approve(
              {
                kind: "patch",
                title: escalated ? "在沙盒外应用补丁" : "应用补丁",
                detail: patch,
                unsandboxed: escalated,
              },
              inv.signal,
            ))
          ) {
            throw Error("approval request failed");
          }
          const result = await turn.system.call<Execution>(
            "patch/apply",
            { patch, escalated },
            inv.signal,
          );
          success = result.exit_code === 0;
          return {
            output: `Exit code: ${result.exit_code}\nWall time: ${result.wall_time.toFixed(1)} seconds\nOutput:\n${result.output}`,
            value: {},
            failed: !success,
          };
        } finally {
          turn.item("item.completed", {
            ...item,
            status: success ? "completed" : "failed",
          });
        }
      },
    },
    {
      spec: directSpec("view_image"),
      parallel: true,
      run: async (raw, inv) => {
        const input = object(raw);
        const path = string(input.path, "path");
        const image = await turn.system.call<{ url: string }>(
          "image/read",
          { path, detail: input.detail },
          inv.signal,
        );
        const [header, data] = image.url.split(",", 2);
        return {
          output: [{ type: "input_image", image_url: image.url }],
          value: {
            content: [{ type: "image", data, mimeType: header!.slice(5, -7) }],
          },
        };
      },
    },
  ];
}

export function planTools(turn: Turn): Definition[] {
  if (!turn.options.interactive && turn.settings.features?.plan_tool !== true)
    return [];
  return [
    {
      spec: functionSpec(
        "update_plan",
        "Updates the task plan.\nProvide an optional explanation and a list of plan items, each with a step and status.\nAt most one step can be in_progress at a time.\n",
        {
          explanation: {
            type: "string",
            description: "Optional explanation for this plan update.",
          },
          plan: {
            type: "array",
            description: "The list of steps",
            items: {
              type: "object",
              properties: {
                step: { type: "string", description: "Step text." },
                status: {
                  type: "string",
                  enum: ["pending", "in_progress", "completed"],
                  description: "Step status.",
                },
              },
              required: ["step", "status"],
              additionalProperties: false,
            },
          },
        },
        ["plan"],
      ),
      run: async (raw) => {
        const plan = object(raw).plan;
        if (!Array.isArray(plan)) throw Error("expected a list of steps");
        let active = false;
        const items = plan.map((row) => {
          const { step, status } = object(row);
          if (!["completed", "pending", "in_progress"].includes(string(status)))
            throw Error("invalid plan step");
          if (status === "in_progress") {
            if (active) throw Error("at most one step may be in progress");
            active = true;
          }
          return { text: string(step), completed: status === "completed" };
        });
        const type = turn.planId ? "item.updated" : "item.started";
        turn.planId ??= turn.next();
        turn.item(type, { id: turn.planId, type: "todo_list", items });
        turn.planItems = items;
        return { output: "Plan updated", value: {} };
      },
    },
  ];
}
