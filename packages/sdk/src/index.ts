// Public TS extension surface for the 0.181.0-alpha.32 port. Plugins are trusted client code.
export type Json =
  null | boolean | string | number | Json[] | { [key: string]: Json };
export type Parameters = {
  type: "object";
  properties: Record<string, unknown>;
  required?: string[];
  additionalProperties?: boolean;
};
export type Sandbox = "read-only" | "workspace-write" | "danger-full-access";
export type Approval = "never" | "on-request" | "on-failure" | "untrusted";
export interface ToolContext {
  readonly threadId: string;
  readonly cwd: string;
  readonly signal: AbortSignal;
  readonly sandbox: Sandbox;
}
export interface ToolCall {
  readonly name: string;
  readonly input: unknown;
  readonly callId: string;
  readonly nested: boolean;
}
export interface ToolCallContext extends ToolContext {
  readonly call: ToolCall;
}
export interface ToolCallResult {
  readonly output: unknown;
  readonly value?: unknown;
  readonly failed?: boolean;
}
export type ToolMiddleware = (
  context: ToolCallContext,
  next: () => Promise<ToolCallResult>,
) => ToolCallResult | Promise<ToolCallResult>;
export interface Tool {
  readonly name: string;
  readonly description: string;
  readonly parameters: Parameters;
  readonly readOnly?: boolean;
  run(
    input: Record<string, unknown>,
    context: ToolContext,
  ): Json | Promise<Json>;
}
export interface Activation {
  tool(tool: Tool): void;
  onEvent(listener: (event: Readonly<Record<string, unknown>>) => void): void;
  /** Subscribe to a named runtime event. The host owns event ordering. */
  on(
    name: string,
    listener: (event: unknown) => unknown | Promise<unknown>,
  ): void;
  capability(name: string, provider: unknown): void;
  decorateCapability(
    name: string,
    decorator: (provider: unknown) => unknown,
  ): void;
  /** Wrap every tool execution in registration order. */
  toolMiddleware(middleware: ToolMiddleware): void;
  dispose(handler: () => void | Promise<void>): void;
}
export interface Plugin {
  readonly id: string;
  activate(activation: Activation): void | Promise<void>;
}
export const definePlugin = (plugin: Plugin): Plugin => plugin;

export type BundleCapability =
  | "llm"
  | "sessions"
  | "systemPrompt"
  | "tools"
  | "agents"
  | "agentLoop"
  | "approvals"
  | "ui";
export interface BundleManifest {
  readonly format: "cordiact.bundle/v1";
  readonly id: string;
  readonly version: string;
  readonly source?: Readonly<Record<string, unknown>>;
  readonly compatibility?: Readonly<{
    node?: string;
    sdk?: string;
    cordex?: string;
  }>;
  readonly capabilities?: readonly BundleCapability[];
  readonly entry: string;
  readonly files?: readonly { path: string; sha256: string }[];
}
export const defineBundle = (bundle: BundleManifest): BundleManifest => bundle;
