/** Project and route scoped data. Normal turns receive only active records. */
export interface MemoryNote {
  id: number;
  text: string;
  source: string;
  turn: string;
  sources: string[];
  origin: "manual" | "user" | "model" | "legacy";
  pinned: boolean;
  changed: number;
  used: number;
  hits: number;
}
export interface MemoryPage {
  status: {
    enabled: boolean;
    learn: "off" | "auto";
    chat: "default" | "read" | "off";
    saved: number;
    model: string;
    running: number;
    /** Outcome of the most recently queued eligible turn, never its text. */
    last:
      | ""
      | "local"
      | "model"
      | "fallback"
      | "empty"
      | "excluded"
      | "interrupted"
      | "cancelled"
      | "queued"
      | "extract"
      | "merge";
    calls: number;
    updates: number;
  };
  records: MemoryNote[];
  message: string;
}
export interface MemoryEffect {
  recall: number[];
  /** A literal subset of the user prompt for the offline fallback. */
  learn: string[];
  /** The host may queue extraction only for opted-in, eligible successful turns. */
  generate: boolean;
}
export interface MemoryJob {
  source: { turn: string; user: string; answer: string };
  records: MemoryNote[];
}
export type GenerateMemory = (
  phase: "extract" | "merge",
  instructions: string,
  content: string,
) => Promise<string>;
export interface MemoryWrite {
  text: string;
  /** IDs of unlocked generated records being consolidated. Empty to insert. */
  replaces: number[];
  /** Verbatim supporting quotes from the redacted source. */
  evidence: string[];
}
export type MemoryService = (
  job: MemoryJob,
  generate: GenerateMemory,
) => Promise<{ writes: MemoryWrite[] }>;

export interface Member {
  name: string;
  role: string;
  plan: boolean;
  stopped?: boolean;
}
export interface Assignment {
  owner: string;
  text: string;
  after: number[];
}
export interface TeamTask extends Assignment {
  number: number;
  attempt: number;
  status:
    | "pending"
    | "blocked"
    | "running"
    | "done"
    | "failed"
    | "cancelled"
    | "interrupted";
  result: string;
}
export interface TeamMessage {
  seq: number;
  from: string;
  to: string;
  text: string;
}
export interface TeamBoard {
  id: string;
  goal: string;
  members: Member[];
  tasks: TeamTask[];
  messages: TeamMessage[];
}
export interface Teammate {
  team: string;
  goal: string;
  member: Member;
  task: TeamTask;
  roster: Member[];
  dependencies: TeamTask[];
  previous: TeamTask[];
}
export type TeamSignal =
  | { kind: "msg"; to: string; text: string }
  | { kind: "stop"; name: string }
  | { kind: "cancel"; number: number };

export type TeamRequest =
  | { kind: "board" | "run" | "close" }
  | { kind: "new"; goal: string; members: Member[]; tasks: Assignment[] }
  | { kind: "add"; member: Member }
  | { kind: "task"; task: Assignment }
  | { kind: "claim"; number: number; name: string }
  | { kind: "start"; name: string }
  | { kind: "retry"; number: number }
  | { kind: "signal"; signal: TeamSignal };
