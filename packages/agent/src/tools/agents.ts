// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/tools/handlers/
// multi_agents and multi_agents_v2, and exec/src/exec_events.rs (Apache-2.0).
import { randomInt, randomUUIDv7 } from "node:crypto";
import { assets, modelInfo, catalogModels } from "../assets.ts";
import { agentVersion, agentLimit } from "../loop/agent-policy.ts";
import { History } from "../loop/history.ts";
import { message, text } from "../loop/context.ts";
import { Turn, type SessionState } from "../turn.ts";
import {
  aborted,
  errorText,
  integer,
  object,
  record,
  string,
  type Dict,
  type InputItem,
  type Interaction,
} from "../types.ts";
import type { Definition, Outcome } from "./router.ts";

type Status =
  | "pending_init"
  | "running"
  | "interrupted"
  | "completed"
  | "errored"
  | "shutdown";
interface Member {
  state: SessionState;
  id: string;
  path: string;
  status: Status;
  nickname: string;
  task: string;
  progress: string;
  message: string | null;
  run?: Promise<void>;
  controller?: AbortController;
}

function activity(
  parent: Turn,
  member: Member,
  kind: "started" | "completed" | "interrupted" | "interacted",
  id: string,
) {
  const { options, settings } = member.state;
  parent.ui.agentActivity?.({
    type: "subAgentActivity",
    id,
    kind,
    agentThreadId: member.id,
    agentPath: member.path,
    model: kind === "started" ? options.model : null,
    reasoningEffort:
      kind === "started"
        ? (options.effort ??
          settings.effort ??
          modelInfo(options.model, settings).default_reasoning_level ??
          null)
        : null,
  });
}

function packet(
  type: string,
  recipient: string,
  author: string,
  value: string,
): InputItem {
  return {
    type: "agent_message",
    id: "amsg_" + randomUUIDv7(),
    author,
    recipient,
    content: [
      text(
        `Message Type: ${type}\nTask name: ${recipient}\nSender: ${author}\nPayload:\n${value}`,
      ),
    ],
  };
}
function body(request: Dict) {
  if (typeof request.message === "string" && request.message.trim())
    return request.message;
  if (Array.isArray(request.items)) {
    const parts = request.items.map((item) => {
      if (!record(item) || item.type !== "text")
        throw Error("only text agent messages are supported");
      return string(item.text);
    });
    if (parts.length) return parts.join("\n");
  }
  throw Error("missing task message");
}
const answer = (value: unknown): Outcome => ({
  output: JSON.stringify(value),
  value,
});
function wireStatus(member: Member) {
  return member.message !== null
    ? { [member.status]: member.message }
    : member.status;
}
function agentUI(
  parent: Turn,
  path: string,
  read: () => Member | undefined,
): Interaction {
  const ui = parent.ui;
  return {
    event(e) {
      const member = read();
      if (!member || !("item" in e)) return;
      const { item } = e;
      if (item.type === "command_execution")
        member.progress = "$ " + String(item.command);
      else if (item.type === "agent_message")
        member.progress = String(item.text);
      else if (item.type === "mcp_tool_call")
        member.progress = String(item.server) + " · " + String(item.tool);
    },
    delta(value) {
      const member = read();
      if (member) member.progress = (member.progress + value).slice(-8000);
    },
    notice: (s) => ui.notice(path + "  " + s),
    approve: (req, signal) =>
      ui.approve({ ...req, title: path + " · " + req.title }, signal),
    ask: (question, choices, signal) =>
      ui.ask(path + " · " + question, choices, signal),
  };
}
export async function closeSessions(state: SessionState) {
  const ids = [...state.processes.keys()];
  state.processes.clear();
  for (const session_id of ids)
    await state.system.call("process/close", { session_id }).catch(() => {});
}

// A graph belongs to one client session. Child turns share a transport and
// session cache key but never share mutable model history or process handles.
export class AgentGroup {
  readonly #members = new Map<string, Member>();
  readonly #queues = new Map<string, InputItem[]>();
  readonly #wake = new Set<() => void>();
  readonly root: string;
  #closed = false;
  constructor(thread: string) {
    this.root = thread;
  }
  get members() {
    return [...this.#members.values()];
  }
  #signal() {
    for (const wake of this.#wake) wake();
  }
  #queue(id: string, packet: InputItem) {
    const list = this.#queues.get(id) ?? [];
    list.push(packet);
    this.#queues.set(id, list);
    this.#signal();
  }
  drain(id: string) {
    const list = this.#queues.get(id) ?? [];
    this.#queues.delete(id);
    return list;
  }
  #resolve(target: string, turn: Turn) {
    const absolute = target.startsWith("/")
      ? target
      : turn.state.path + "/" + target;
    const child = this.members.find(
      (v) => v.id === target || v.path === absolute,
    );
    if (!child || child.id === turn.history.id)
      throw Error("unknown agent " + target);
    return child;
  }
  #capacity(parent: Turn, existing?: Member) {
    const v2 = agentVersion(parent) === "v2";
    const used = this.members.filter(
      (m) => m !== existing && (v2 ? m.run != null : m.status !== "shutdown"),
    ).length;
    if (used >= agentLimit(parent) || (!existing && this.members.length >= 64))
      throw Error("agent limit reached");
  }
  direct(id: string, task: string, turnId: string) {
    const agent = this.#members.get(id);
    if (
      !agent ||
      agent.status === "shutdown" ||
      agent.state.options.agentVersion !== "v1"
    )
      throw Error("agent cannot accept direct input");
    const state = { ...agent.state, rootTurnId: turnId };
    this.#start(
      agent,
      new Turn(state, new AbortController().signal, turnId),
      task,
      false,
      true,
    );
  }
  #start(
    agent: Member,
    parent: Turn,
    task: string,
    first: boolean,
    direct = false,
  ) {
    if (this.#closed || agent.run) throw Error("agent is busy");
    this.#capacity(parent, agent);
    const controller = (agent.controller = new AbortController());
    const signal = AbortSignal.any([controller.signal, parent.signal]);
    const worker = new Turn(
      { ...agent.state, rootTurnId: parent.state.rootTurnId ?? parent.id },
      signal,
      direct ? parent.id : undefined,
    );
    agent.task = task;
    agent.progress = "";
    const v2 = agent.state.options.agentVersion === "v2";
    if (v2)
      worker.initial = packet(
        first ? "NEW_TASK" : "MESSAGE",
        agent.path,
        parent.state.path,
        task,
      );
    else agent.state.interaction.childInput?.(task);
    agent.status = "running";
    agent.message = null;
    const run = async () => {
      try {
        agent.message = await agent.state.plugins.get("loop")(worker, [
          text(task),
        ]);
        agent.status = "completed";
      } catch (e) {
        agent.status = signal.aborted ? "interrupted" : "errored";
        agent.message = signal.aborted ? null : errorText(e);
      } finally {
        await closeSessions(agent.state);
        agent.run = undefined;
        if (!this.#closed && !controller.signal.aborted && !direct) {
          if (v2 && agent.status === "completed")
            activity(
              parent,
              agent,
              "completed",
              "subagent-completed-" + worker.id,
            );
          const value = agent.message ?? agent.status;
          const result = v2
            ? packet("FINAL_ANSWER", parent.state.path, agent.path, value)
            : message(
                "user",
                text(
                  "<subagent_notification>\n" +
                    JSON.stringify({
                      agent_id: agent.id,
                      status: wireStatus(agent),
                    }) +
                    "\n</subagent_notification>",
                ),
              );
          this.#queue(parent.history.id, result);
        }
        this.#signal();
      }
    };
    agent.run = run();
  }
  async spawn(parent: Turn, request: Dict, callId: string) {
    if (this.#closed) throw aborted();
    const version = agentVersion(parent);
    if (version === "disabled") throw Error("subagents are disabled");
    const v2 = version === "v2";
    const config = parent.settings.agents;
    const depth = parent.state.path.split("/").length - 2;
    if (!v2 && depth >= (config?.max_depth ?? 1))
      throw Error("maximum agent depth reached");
    this.#capacity(parent);
    const task = body(request);
    const name = v2
      ? string(request.task_name, "task_name")
      : "agent_" + (this.#members.size + 1);
    if (!/^[a-z][a-z0-9_]{0,63}$/.test(name)) throw Error("invalid task_name");
    const path = parent.state.path + "/" + name;
    if (this.members.some((m) => m.path === path))
      throw Error("duplicate task_name");
    if (
      request.fork_turns != null &&
      !["all", "none"].includes(string(request.fork_turns))
    )
      throw Error("invalid fork_turns");
    const fork = v2
      ? request.fork_turns !== "none"
      : request.fork_context === true;
    if (fork && (request.model || request.reasoning_effort))
      throw Error(
        "a full fork inherits its parent's model and reasoning effort",
      );
    if (
      v2 &&
      config?.model_overrides === false &&
      (request.model != null || request.reasoning_effort != null)
    )
      throw Error("model overrides are disabled");
    const model =
      request.model == null
        ? fork
          ? parent.options.model
          : (config?.default_model ?? parent.options.model)
        : string(request.model);
    if (
      request.model &&
      !catalogModels(parent.settings).some(
        (m) => m.slug === model && m.visibility === "list",
      )
    )
      throw Error("unknown agent model");
    const effort =
      request.reasoning_effort == null
        ? fork
          ? parent.options.effort
          : (config?.default_effort ?? parent.options.effort)
        : string(request.reasoning_effort);
    const options: SessionState["options"] = {
      ...parent.options,
      agentVersion: version,
      parent: { threadId: parent.history.id, turnId: parent.id },
      effort,
      model,
      ephemeral: true,
      subagents: v2 || depth + 1 < (config?.max_depth ?? 1),
      schema: undefined,
    };
    const history = await History.create(
      parent.system,
      parent.settings,
      model,
      true,
    );
    history.inherit(parent.history, fork);
    parent.signal.throwIfAborted();
    if (this.#closed) throw aborted();
    let sequence = 0;
    const state: SessionState = {
      ...parent.state,
      options,
      history,
      path,
      agentRole:
        typeof request.agent_type === "string" ? request.agent_type : "default",
      parentTranscript: parent.history.path,
      rootTurnId: parent.state.rootTurnId ?? parent.id,
      interaction: agentUI(parent, path, () => this.#members.get(history.id)),
      processes: new Map(),
      storage: new Map(),
      grants: [],
      nextItem: () => "item_" + sequence++,
    };
    const taken = new Set(this.members.map((m) => m.nickname));
    const names = assets.prompts["agents/names"]!.split(/\r?\n/).filter(
      (n) => n && !taken.has(n),
    );
    const nickname = names.length ? names[randomInt(names.length)]! : name;
    const member: Member = {
      nickname,
      task,
      progress: "",
      state,
      path,
      id: history.id,
      message: null,
      status: "pending_init",
    };
    // Other branches can spawn while the history is being opened. Check
    // capacity and reserve the canonical path in the same synchronous step.
    if (this.members.some((m) => m.path === path))
      throw Error("duplicate task_name");
    this.#capacity(parent);
    if (parent.ui.child)
      member.state = {
        ...state,
        interaction: parent.ui.child(state, nickname),
      };
    this.#members.set(member.id, member);
    if (v2) activity(parent, member, "started", callId);
    this.#start(member, parent, task, true);
    return member;
  }
  async wait(turn: Turn, agents: Member[], ms: number) {
    const finished = () =>
      agentVersion(turn) === "v2"
        ? !!this.#queues.get(turn.history.id)?.length
        : agents.some((m) => !m.run);
    if (finished()) return true;
    turn.signal.throwIfAborted();
    return new Promise<boolean>((resolve, reject) => {
      const done = (ok: boolean) => {
        clearTimeout(timer);
        turn.signal.removeEventListener("abort", cancel);
        this.#wake.delete(wake);
        resolve(ok);
      };
      const wake = () => {
        if (finished()) done(true);
      };
      const cancel = () => {
        reject(aborted());
        done(false);
      };
      const timer = setTimeout(() => done(false), ms);
      turn.signal.addEventListener("abort", cancel, { once: true });
      this.#wake.add(wake);
    });
  }
  async invoke(
    turn: Turn,
    name: string,
    request: Dict,
    callId: string,
  ): Promise<Outcome> {
    const path = turn.state.path;
    const v2 = agentVersion(turn) === "v2";
    if (name === "list_agents") {
      const prefix =
        typeof request.path_prefix === "string" ? request.path_prefix : "";
      const agents = [
        { agent_name: "/root", agent_status: "running" },
        ...this.members.map((m) => ({
          agent_name: m.path,
          agent_status: wireStatus(m),
        })),
      ];
      turn.item("item.completed", {
        type: "tool_call",
        tool: "collaborationlist_agents",
        id: turn.next(),
      });
      return answer({
        agents: agents.filter((a) => a.agent_name.startsWith(prefix)),
      });
    }
    const item = {
      type: "collab_tool_call",
      id: turn.next(),
      tool: name === "wait_agent" ? "wait" : name,
      sender_thread_id: turn.history.id,
      receiver_thread_ids: [] as string[],
      prompt: v2 ? null : (request.message ?? null),
      agents_states: {} as Dict,
    };
    const details = { agentActivity: v2 && name !== "wait_agent" };
    const begin = () =>
      turn.item(
        "item.started",
        { ...item, status: "in_progress" },
        callId,
        details,
      );
    let started = false,
      success = false;
    const report = () => {
      started = true;
      begin();
    };
    const observe = (members: Member[]) => {
      item.agents_states = Object.fromEntries(
        members.map((m) => [m.id, { status: m.status, message: m.message }]),
      );
    };
    try {
      if (name === "spawn_agent") {
        if (!v2) report();
        const agent = await this.spawn(turn, request, callId);
        item.receiver_thread_ids = [agent.id];
        if (v2) report();
        else
          item.agents_states = {
            [agent.id]: { status: "pending_init", message: null },
          };
        success = true;
        return answer(
          v2
            ? { task_name: agent.path }
            : { agent_id: agent.id, nickname: agent.nickname },
        );
      }
      if (name === "wait_agent") {
        const targets = v2
          ? []
          : Array.isArray(request.targets)
            ? request.targets.map((t) => this.#resolve(string(t), turn))
            : [];
        if (!v2 && !targets.length) throw Error("targets cannot be empty");
        item.receiver_thread_ids = targets.map((m) => m.id);
        report();
        const c = turn.settings.agents;
        const duration = integer(
          request.timeout_ms,
          v2 ? (c?.wait_default ?? 30000) : 30000,
          0,
        );
        const ms = Math.max(
          v2 ? (c?.wait_min ?? 10000) : 10000,
          Math.min(v2 ? (c?.wait_max ?? 3600000) : 3600000, duration),
        );
        const ready = await this.wait(turn, targets, ms);
        success = true;
        if (v2) {
          if (ready) {
            const activity = {
              id: turn.next(),
              type: "sub_agent_activity",
              kind: "completed",
            };
            turn.item("item.started", activity);
            turn.item("item.completed", activity);
          }
          return answer({
            message: ready ? "Wait completed." : "Wait timed out.",
            timed_out: !ready,
          });
        }
        const done = targets.filter((m) => !m.run);
        observe(done);
        return answer({
          status: Object.fromEntries(done.map((m) => [m.id, wireStatus(m)])),
          timed_out: !ready,
        });
      }
      const target = string(request.target ?? request.id, "target");
      if (name === "send_message" && target === "/root" && path !== "/root") {
        this.#queue(this.root, packet("MESSAGE", "/root", path, body(request)));
        return answer({ delivered: true });
      }
      const agent = this.#resolve(target, turn);
      if (
        (name === "interrupt_agent" ||
          name === "close_agent" ||
          request.interrupt === true) &&
        path.startsWith(agent.path + "/")
      )
        throw Error("cannot interrupt an ancestor");
      item.receiver_thread_ids = [agent.id];
      report();
      let result: unknown;
      if (name === "close_agent" || name === "interrupt_agent") {
        const previous = wireStatus(agent);
        agent.controller?.abort();
        await agent.run;
        agent.status = name === "close_agent" ? "shutdown" : "interrupted";
        agent.message = null;
        if (v2) activity(turn, agent, "interrupted", callId);
        result = { previous_status: previous };
      } else if (name === "resume_agent") {
        if (agent.status === "shutdown") agent.status = "interrupted";
        result = { status: wireStatus(agent) };
      } else {
        const value = body(request);
        if (agent.status === "shutdown") throw Error("agent closed");
        if (request.interrupt === true) {
          agent.controller?.abort();
          await agent.run;
        }
        if (agent.run || name === "send_message") {
          this.#queue(
            agent.id,
            v2
              ? packet("MESSAGE", agent.path, path, value)
              : message("user", text(value)),
          );
        } else this.#start(agent, turn, value, false);
        result = { submission_id: randomUUIDv7() };
      }
      if (v2 && (name === "followup_task" || name === "send_message"))
        activity(turn, agent, "interacted", callId);
      if (!v2) observe([agent]);
      success = true;
      return answer(result);
    } finally {
      if (started)
        turn.item(
          "item.completed",
          {
            ...item,
            status: success ? "completed" : "failed",
          },
          callId,
          details,
        );
    }
  }
  async close() {
    this.#closed = true;
    for (const child of this.members) child.controller?.abort();
    await Promise.all(
      this.members.map(async (m) => {
        await m.run;
        await m.state.history.close();
      }),
    );
    this.#members.clear();
    this.#queues.clear();
  }
}

export function agentTools(turn: Turn): Definition[] {
  const version = agentVersion(turn);
  const v2 = version === "v2";
  const config = turn.settings.agents;
  if (version === "disabled" || (v2 && config?.disable_native_tools)) return [];
  const direct = turn.code && v2;
  const { list, collaboration, deferred } = assets.auxiliary;
  const ns = v2
    ? collaboration
    : deferred.find((n) => n.name === "multi_agent_v1")!;
  const describe: Definition = {
    spec: list,
    code: direct,
    namespace: direct ? "functions" : undefined,
    parallel: true,
    run: async () =>
      answer({
        models: catalogModels(turn.settings)
          .filter((m) => m.visibility === "list")
          .map((m) => ({
            model: m.slug,
            display_name: m.display_name,
            reasoning_efforts: m.supported_reasoning_levels,
            default_reasoning_effort: m.default_reasoning_level,
          })),
      }),
  };
  return [
    describe,
    ...ns
      .tools!.filter(
        (t) =>
          !(
            v2 &&
            ((t.name === "wait_agent" && config?.wait_enabled === false) ||
              (t.name === "send_message" && config?.disable_direct_message))
          ),
      )
      .map((original) => {
        const spec = structuredClone(original);
        if (
          v2 &&
          spec.name === "spawn_agent" &&
          config?.model_overrides === false
        ) {
          const props = object(object(spec.parameters).properties);
          delete props.model;
          delete props.reasoning_effort;
        }
        return spec;
      })
      .map((spec): Definition => ({
        spec,
        namespace: ns.name,
        code: direct,
        deferred: !v2,
        run: (raw, inv) =>
          turn.state.group.invoke(turn, spec.name!, object(raw), inv.callId),
      })),
  ];
}
