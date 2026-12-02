/** A script tool receives one UTF-8 text argument and synchronously returns text. */
export type TextTool = (text: string) => string;

export interface AgentSkill {
  name: string;
  description: string;
  body: string;
}

export interface AgentContribution {
  skills?: readonly AgentSkill[];
  context?: string;
  beforeTool?: readonly BeforeToolDeclaration[];
  beforeTurn?: BeforeTurnDeclaration;
  subagents?: readonly SubagentPresetDeclaration[];
  presets?: readonly SessionPresetDeclaration[];
}

export interface SubagentPresetDeclaration {
  name: string;
  title: string;
  instructions: string;
  tools: readonly string[];
}

export interface BeforeToolDeclaration {
  name: string;
  tools: readonly string[];
  entry: string;
}

export interface WorkflowStepDeclaration { title: string; entry: string }
export interface WorkflowDeclaration { name: string; title: string; steps: readonly WorkflowStepDeclaration[] }

export interface BeforeToolRequest {
  toolId: string;
  suppliedParameters: readonly string[];
  argumentCount: number;
}

export type BeforeToolPolicy = (request: Readonly<BeforeToolRequest>) => 'continue' | 'block';

export interface BeforeTurnDeclaration { name: string; entry: string }
export interface BeforeTurnRequest { hasText: boolean; attachmentCount: number }
export type BeforeTurnPolicy = (request: Readonly<BeforeTurnRequest>) => 'continue' | 'block';

export interface SearchRequest {
  query: string;
  maxResults: number;
}

export interface SearchResult {
  content?: string;
  sources: readonly { url: string; title?: string; snippet?: string }[];
}

export type SearchProvider = (request: Readonly<SearchRequest>) => SearchResult;

export interface ConversationViews {
  messages?: readonly { event: 'user.message' | 'assistant.message'; title: string; lines: readonly string[] }[];
  toolResults?: readonly { tool: string; title: string; lines: readonly string[] }[];
}

export interface WorkbenchControl {
  id: string;
  label: string;
  content: string;
  initiallyExpanded?: boolean;
  action?: string;
}

export type ClientComponentNode =
  | { text: string }
  | { action: string }
  | { label: string; children: readonly ClientComponentNode[] };

export type ClientComponentDeclaration = {
  id: string;
  slot: 'session.toolbar' | 'composer.accessories' | 'workspace.sidebar' | 'session.inspector';
  label: string;
} & ({ nodes: readonly ClientComponentNode[]; entry?: never } | { entry: string; nodes?: never });

export interface ClientComponentInput {
  state: string;
  action: string | null;
  landscape: boolean;
}

export interface ClientComponentOutput {
  state: string;
  lines: readonly string[];
  actions?: readonly { id: string; label: string }[];
}

export type ClientComponent = (input: Readonly<ClientComponentInput>) => ClientComponentOutput;

export interface ModelProviderDeclaration {
  name: string;
  title: string;
  protocol: 'OPENAI_CHAT_COMPLETIONS' | 'OPENAI_RESPONSES' | 'ANTHROPIC_MESSAGES' | 'GEMINI_GENERATE_CONTENT';
  endpoint: string;
  models: readonly string[];
}

export type SettingValue = boolean | string;
export type StatefulTextTool = (text: string, state: string) => { text: string; state: string };
export type ConfiguredTextTool = (text: string, settings: Readonly<Record<string, SettingValue>>) => string;

export type SettingsField =
  | { id: string; label: string; type: 'boolean'; default: boolean }
  | { id: string; label: string; type: 'enum'; default: string; options: readonly string[] };

export interface SettingsPage {
  title: string;
  description: string;
  rows?: readonly { label: string; value: string }[];
}

export interface VerificationCase {
  name: string;
  passed: boolean;
  error?: string;
}

export interface VerificationReport {
  status: 'PASSED' | 'FAILED' | 'ERROR';
  revision: string;
  entry: string;
  cases: readonly VerificationCase[];
  error?: string;
}

export interface VerificationViewInput {
  report: VerificationReport;
  state: string;
  action: string | null;
}

export interface VerificationViewOutput extends ClientComponentOutput {
  openSource?: true;
}

export type VerificationView = (input: Readonly<VerificationViewInput>) => VerificationViewOutput;

export interface ClientContribution {
  settingsPage?: SettingsPage & { fields?: readonly SettingsField[] };
  workbenchPanel?: SettingsPage & { controls?: readonly WorkbenchControl[] };
  sessionActions?: readonly { id: string; label: string; command: string }[];
  conversation?: ConversationViews;
  components?: readonly ClientComponentDeclaration[];
  verificationView?: { title: string; entry: string };
}

interface ToolDeclarationIdentity { name: string; description: string }

export type ToolDeclaration = ToolDeclarationIdentity & (
  | { kind: 'static_text'; text: string }
  | { kind: 'text_transform'; operation: 'trim' | 'uppercase' | 'lowercase' }
  | { kind?: 'text_script'; entry: string } & ({ useSettings?: true; useState?: never } | { useState: true; useSettings?: never })
);

export interface CommandDeclaration {
  name: string;
  aliases: readonly string[];
  description: string;
  text: string;
}

export interface SessionPresetDeclaration {
  name: string;
  title: string;
  instructions: string;
  tools: readonly string[];
}

export interface ExtensionManifest {
  id: string;
  version: string;
  title: string;
  description: string;
  tools?: readonly ToolDeclaration[];
  commands?: readonly CommandDeclaration[];
  client?: ClientContribution;
  agent?: AgentContribution;
  providers?: {
    search?: readonly { name: string; title: string; entry: string }[];
    model?: readonly ModelProviderDeclaration[];
  };
  workflows?: readonly WorkflowDeclaration[];
}
