/** A filtered snapshot. Unreviewed notes are only returned by manageMemory(). */
export interface MemoryNote {
  id: number;
  text: string;
  source: string;
  turn: string;
  origin: "manual" | "user" | "model";
  pending: boolean;
  pinned: boolean;
  changed: number;
  used: number;
  hits: number;
}
export interface MemoryPage {
  status: {
    enabled: boolean;
    learn: "off" | "review" | "auto";
    chat: "default" | "read" | "off";
    saved: number;
    pending: number;
  };
  records: MemoryNote[];
  message: string;
}
export interface MemoryEffect {
  /** At most six IDs from the supplied page, up to 3072 bytes in total. */
  recall: number[];
  /** Literal user text. The host rechecks the source before saving. */
  learn: string[];
  /** Model-derived suggestions always go to review. */
  proposals: string[];
}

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
