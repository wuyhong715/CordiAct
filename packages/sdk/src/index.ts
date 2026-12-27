import type {
  MemoryPage,
  MemoryService,
  MemoryEffect,
  TeamRequest,
  TeamBoard,
  Teammate,
} from "./collaboration.ts";
export type * from "./collaboration.ts";
/** Public API for CordiAct extensions. Runtime services are injected by the host. */
export const API_VERSION = 1 as const;
export type Json =
  string | number | boolean | null | Json[] | { [key: string]: Json };
export type Parameters = { [name: string]: Json };
export type Capability =
  "read" | "write" | "command" | "model" | "mcp" | "memory" | "team";
export type Mode = "plan" | "code";
export type Permission =
  "read-only" | "manual" | "workspace" | "review" | "full";
export interface ExecutionPolicy {
  readonly sandbox: "read-only" | "workspace-write" | "danger-full-access";
  readonly approval: "deny" | "always" | "on-request" | "never";
  readonly approver: "user" | "model";
}
export type Provider = "offline" | "api" | "chatgpt";

export interface ExtensionManifest {
  api: typeof API_VERSION;
  id: string;
  entry: "plugin.mjs";
  capabilities: Capability[];
  provides: string[];
  requires?: string[];
}

export type Operation =
  | { kind: "list"; path: string; offset?: number }
  | {
      kind: "read";
      path: string;
      start_line?: number;
      count?: number;
      frontmatter?: boolean;
      /** A missing ordinary file yields { missing: true }. Other errors still fail. */
      optional?: boolean;
    }
  | { kind: "search"; path: string; query: string }
  | { kind: "changes"; checkpoint?: string }
  | { kind: "restore"; checkpoint: string }
  | { kind: "create"; path: string; text: string }
  | {
      kind: "edit";
      path: string;
      revision: string;
      old_text: string;
      new_text: string;
    }
  | ({ kind: "command"; program: string; args: string[] } & (
      | { scope?: "default" | "read-only" | "workspace"; justification?: never }
      | { scope: "host"; justification: string }
    ))
  | { kind: "mcp"; server: string; tool: string; arguments: Parameters };
export interface Receipt {
  id: string;
  status: "ok" | "failed" | "denied" | "conflict" | "unknown";
  value: Parameters;
  error?: string;
}
export interface ToolSpec {
  name: string;
  description: string;
  parameters: Parameters;
}
export interface Call {
  id: string;
  name: string;
  arguments: string;
}
export interface Reply {
  step: string;
  text: string;
  calls: Call[];
}
export interface TextMessage {
  role: "user" | "assistant";
  content: string;
}
export type Message =
  | TextMessage
  | { role: "response"; step: string }
  | { role: "tool"; id: string; content: string };
export interface Request {
  instructions: string;
  messages: Message[];
  tools: ToolSpec[];
}
export interface Task {
  id: string;
  prompt: string;
  mode: Mode;
  /** Informational. Only native controls can select a policy. The host enforces it. */
  readonly permissions?: Permission;
  readonly policy?: ExecutionPolicy;
  provider: Provider;
  model: string;
  history: TextMessage[];
  /** Only native user controls can revise this advisory plan. It never grants authority. */
  plan?: { readonly revision: string; readonly text: string };
  maxSteps: number;
  /** Host-enforced intersection for all plugins sharing this instance. */
  capabilities?: readonly Capability[] | null;
  action?: string;
  mcp: ToolSpec[];
  memory?: MemoryPage | null;
  teammate?: Teammate | null;
}

export interface Turn extends Task {
  readonly signal: AbortSignal;
  /** Same key and arguments identify one operation throughout a turn. */
  perform(key: string, operation: Operation): Promise<Receipt>;
  request(input: Request): Promise<Reply>;
  progress(text: string, kind?: "plan" | "progress"): Promise<void>;
  tools(): readonly ToolSpec[];
  dispatch(call: Call): Promise<string>;
  /** Executes only the current explicit user memory action. No free-form writes. */
  manageMemory(): Promise<MemoryPage>;
  /** One proposal per ordinary turn, committed only on successful completion. */
  stageMemory(effect: MemoryEffect): Promise<void>;
  /** Only the host can issue work. Teammates may query and send messages. */
  coordinate(op: TeamRequest): Promise<TeamBoard | null>;
}
export type Loop = (turn: Turn) => Promise<string>;
export type Around = (turn: Turn, next: Loop) => Promise<string>;
export interface Services {
  loop: Loop;
  /** Separate post-turn extraction + consolidation. No Turn or operation access. */
  memory: MemoryService;
  /** Handles the lead's /team action. Rust validates the originating command. */
  team: Loop;
  context: (turn: Turn) => Promise<Pick<Request, "instructions" | "messages">>;
  model: (turn: Turn, input: Request) => Promise<Reply>;
}
export interface Tool extends ToolSpec {
  capability: Capability;
  run(turn: Turn, args: Parameters, key: string): Promise<Receipt>;
}
export interface Action {
  id: string;
  title: string;
  description: string;
  run: Loop;
}
export interface Activation {
  provide<K extends keyof Services>(name: K, service: Services[K]): void;
  get<K extends keyof Services>(name: K): Services[K];
  /** Wrap each turn. Call next with a derived turn to add scoped context or tools. */
  around(hook: Around): void;
  action(action: Action): void;
  tool(tool: Tool): void;
  /** Called on deactivation, also when subsequent activation fails. */
  onDispose(fn: () => void | Promise<void>): void;
}
export interface Plugin {
  id: string;
  provides?: readonly (keyof Services)[];
  requires?: readonly (keyof Services)[];
  activate(ctx: Activation): void | Promise<void>;
}
export function definePlugin(plugin: Plugin): Plugin {
  return plugin;
}
