// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/session/turn.rs
// and codex-rs/exec/src/event_processor_with_jsonl_output.rs (Apache-2.0).
import { randomUUID, randomUUIDv7 as nodeRandomUUIDv7 } from "node:crypto";

// Node 22 can load the alpha32 source but does not expose randomUUIDv7 yet.
// Keep IDs valid in local development while Node 26 remains the supported runtime.
const randomUUIDv7 =
  typeof nodeRandomUUIDv7 === "function" ? nodeRandomUUIDv7 : randomUUID;
import { activity } from "./loop/activities.ts";
import { modelInfo } from "./assets.ts";
import { TurnDiff } from "./loop/diff.ts";
import type { Requests } from "./system.ts";
import { approvalHook } from "./hooks/runtime.ts";
import type { History } from "./loop/history.ts";
import type { Plugins } from "./plugins.ts";
import type { AgentGroup } from "./tools/agents.ts";
import type { Router } from "./tools/router.ts";
import {
  zeroUsage,
  type Interaction,
  type SessionOptions,
  type Permissions,
  type Settings,
  type ApprovalRequest,
  type ThreadEvent,
  type InputItem,
  type Dict,
  type DisplayDetails,
} from "./types.ts";

export interface SessionState {
  memory?: import("./memories/index.ts").Memory;
  readonly system: Requests;
  readonly plugins: Plugins;
  readonly settings: Settings;
  readonly options: SessionOptions;
  readonly history: History;
  readonly interaction: Interaction;
  readonly storage: Map<string, string>;
  readonly grants: Permissions[];
  readonly processes: Map<number, import("./tools/background.ts").ShellTask>;
  processLifecycle?: import("./tools/background.ts").ProcessLifecycle;
  readonly nextItem: () => string;
  readonly installation: string;
  group: AgentGroup;
  readonly path: string;
  readonly agentRole?: string;
  readonly parentTranscript?: string;
  readonly rootTurnId?: string;
}
export class Turn {
  readonly id: string;
  readonly grants: Permissions[] = [];
  readonly diff?: TurnDiff;
  readonly scopedProcesses = new Set<number>();
  get permissions() {
    return [...this.state.grants, ...this.grants];
  }
  lastUsage?: Partial<ReturnType<typeof zeroUsage>>;
  readonly toolsId = "at_" + randomUUIDv7();
  readonly usage = zeroUsage();
  readonly state: SessionState;
  readonly signal: AbortSignal;
  initial?: InputItem;
  auxiliary?: import("./loop/user-shell.ts").AuxiliaryCommands;
  explicitSkills: import("./types.ts").SkillSelection[] = [];
  inspecting = false;
  currentInputs = 1;
  router!: Router;
  context: InputItem[] = [];
  last = "";
  planId?: string;
  planItems?: { text: string; completed: boolean }[];
  lastTokens = 0;
  steps = 0;
  goalTimestamp = performance.now();
  goalChanges: InputItem[] = [];
  readonly reviewOutcomes: boolean[] = [];
  reviewBlock?: string;
  constructor(
    state: SessionState,
    signal: AbortSignal,
    id: string = randomUUIDv7(),
  ) {
    this.id = id;
    this.state = state;
    this.signal = signal;
    if (state.interaction.diff)
      this.diff = new TurnDiff(state.settings.root, state.system);
  }
  get history() {
    return this.state.history;
  }
  get options() {
    return this.state.options;
  }
  get settings() {
    return this.state.settings;
  }
  get model() {
    return modelInfo(this.options.model, this.settings);
  }
  get code() {
    return (
      !this.options.structured &&
      !this.options.reviewerFor &&
      this.options.memoryFor !== "extraction" &&
      this.model.tool_mode === "code_mode_only"
    );
  }
  get system() {
    return this.state.system;
  }
  get ui() {
    return this.state.interaction;
  }
  next() {
    return this.state.nextItem();
  }
  emit(event: ThreadEvent, sourceId?: string, details?: DisplayDetails) {
    this.history.recordEvent(event);
    this.state.plugins.emit(event);
    this.ui.event(event, {
      turnId: this.id,
      rootTurnId: this.state.rootTurnId,
      sourceId,
      lastUsage: this.lastUsage,
      details,
    });
  }
  item(
    type: "item.started" | "item.completed" | "item.updated",
    item: Dict & { type: string; id: string },
    sourceId?: string,
    details?: DisplayDetails,
  ) {
    if (type === "item.completed") {
      const visible = activity(item, sourceId, details);
      if (visible) this.history.recordActivity(visible);
    }
    this.emit({ type, item }, sourceId, details);
  }
  get automatic() {
    return (
      this.settings.reviewer === "auto_review" &&
      this.settings.approval !== "never" &&
      !this.options.reviewerFor
    );
  }
  async approve(request: ApprovalRequest, signal = this.signal) {
    const id = randomUUIDv7();
    this.state.plugins.approvals.request(id, request);
    const finish = (
      status: Exclude<
        import("./approval-lifecycle.ts").ApprovalLifecycleStatus,
        "requested"
      >,
      reason?: string,
    ) => {
      this.state.plugins.approvals.transition(id, status, reason);
      return status === "approved";
    };
    try {
      if (this.settings.approval === "never" || this.options.reviewerFor)
        return finish("denied", "approval policy");
      signal.throwIfAborted();
      const decision = await approvalHook(this, request);
      if (decision != null)
        return finish(decision ? "approved" : "denied", "hook");
      if (this.automatic && !request.userOnly) {
        const answer = await this.state.plugins.get("guardian")(
          this,
          request,
          signal,
        );
        return finish(answer ? "approved" : "denied", "automatic reviewer");
      }
      if (!this.options.interactive)
        return finish("denied", "non-interactive session");
      const answer = await this.ui.approve(request, signal);
      signal.throwIfAborted();
      return finish(answer ? "approved" : "denied", "user");
    } catch (error) {
      finish(
        signal.aborted ? "cancelled" : "failed",
        error instanceof Error ? error.message : String(error),
      );
      throw error;
    }
  }
}
