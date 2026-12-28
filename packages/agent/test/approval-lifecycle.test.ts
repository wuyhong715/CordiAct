import { describe, expect, it } from "vitest";
import {
  ApprovalLifecycle,
  type ApprovalLifecycleStatus,
} from "../src/approval-lifecycle.ts";
import { Plugins } from "../src/plugins.ts";
import { Turn, type SessionState } from "../src/turn.ts";
import type { ApprovalRequest } from "../src/types.ts";

const request: ApprovalRequest = {
  kind: "command",
  title: "Run command",
  detail: "echo ok",
  command: "echo ok",
  cwd: "/workspace",
  unsandboxed: false,
  sourceId: "call-1",
};

describe("approval lifecycle", () => {
  it("tracks requested, terminal states, and ignores repeated terminal transitions", () => {
    const lifecycle = new ApprovalLifecycle();
    const statuses: ApprovalLifecycleStatus[] = [];
    lifecycle.on((event) => statuses.push(event.status));

    lifecycle.request("approved", request);
    lifecycle.transition("approved", "approved");
    const repeated = lifecycle.transition("approved", "denied");
    lifecycle.request("cancelled", request);
    lifecycle.transition("cancelled", "cancelled");
    lifecycle.request("expired", request);
    lifecycle.transition("expired", "expired");
    lifecycle.request("failed", request);
    lifecycle.transition("failed", "failed", "reviewer failed");

    expect(repeated.status).toBe("approved");
    expect(statuses).toEqual([
      "requested",
      "approved",
      "requested",
      "cancelled",
      "requested",
      "expired",
      "requested",
      "failed",
    ]);
    expect(lifecycle.state("approved")).toBe("approved");
    expect(lifecycle.get("failed")?.reason).toBe("reviewer failed");
    expect(lifecycle.snapshot()).toHaveLength(8);
  });

  it("isolates listener failures and supports explicit cleanup", () => {
    const lifecycle = new ApprovalLifecycle();
    const seen: string[] = [];
    lifecycle.on(() => {
      throw Error("observer failed");
    });
    lifecycle.on((event) => seen.push(event.status));
    lifecycle.request("one", request);
    lifecycle.transition("one", "denied");
    expect(seen).toEqual(["requested", "denied"]);
    lifecycle.clear();
    expect(lifecycle.snapshot()).toEqual([]);
    expect(lifecycle.state("one")).toBeUndefined();
  });

  it("bridges lifecycle events while preserving the legacy approval fields", async () => {
    const plugins = new Plugins();
    const seen: { approved: boolean; kind: string }[] = [];
    plugins.events.on("approval", (event) =>
      seen.push({ approved: event.approved, kind: event.kind }),
    );
    plugins.approvals.request("approval-1", request);
    plugins.approvals.transition("approval-1", "approved");
    expect(seen).toEqual([
      { approved: false, kind: "command" },
      { approved: true, kind: "command" },
    ]);
    await plugins.close();
  });

  it("keeps approval_policy=never non-interactive while exposing a denied state", async () => {
    const plugins = new Plugins();
    const state = {
      settings: { approval: "never" },
      options: { interactive: true },
      history: {},
      plugins,
      interaction: {
        async approve() {
          throw Error("UI approval must not be called");
        },
      },
    } as unknown as SessionState;
    const turn = new Turn(state, new AbortController().signal, "turn-1");

    await expect(turn.approve(request)).resolves.toBe(false);
    expect(plugins.approvals.snapshot().map((event) => event.status)).toEqual([
      "requested",
      "denied",
    ]);
    await plugins.close();
  });

  it("marks an aborted approval as cancelled without reaching the UI", async () => {
    const plugins = new Plugins();
    const controller = new AbortController();
    controller.abort();
    const state = {
      settings: { approval: "on-request" },
      options: { interactive: true },
      history: {},
      plugins,
      interaction: {
        async approve() {
          throw Error("UI approval must not be called");
        },
      },
    } as unknown as SessionState;
    const turn = new Turn(state, controller.signal, "turn-2");

    await expect(turn.approve(request, controller.signal)).rejects.toThrow();
    expect(plugins.approvals.snapshot().map((event) => event.status)).toEqual([
      "requested",
      "cancelled",
    ]);
    await plugins.close();
  });
});
