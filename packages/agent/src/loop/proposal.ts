// TypeScript port of OpenAI Codex rust-v0.180.0 utils/stream-parser/src/
// {tagged_line_parser,proposed_plan}.rs and core/src/session/turn.rs (Apache-2.0).
import { randomUUIDv7 } from "node:crypto";
import type { Interaction } from "../types.ts";

const OPEN = "<proposed_plan>";
const CLOSE = "</proposed_plan>";
type Segment = { kind: "text" | "plan" | "start" | "end"; value: string };

// A tag must occupy its own line. Only a still-ambiguous prefix waits for
// the next chunk. Normal prose is forwarded before the line is complete.
export class PlanParser {
  #inside = false;
  #candidate = true;
  #prefix = "";
  push(chunk: string, final = false): Segment[] {
    const segments: Segment[] = [];
    const emit = (kind: Segment["kind"], value = "") => {
      const tail = segments.at(-1);
      if (tail?.kind === kind) tail.value += value;
      else segments.push({ kind, value });
    };
    const flush = (line: string) => {
      const tag = line.trim();
      if (!this.#inside && tag === OPEN) {
        this.#inside = true;
        emit("start");
      } else if (this.#inside && tag === CLOSE) {
        this.#inside = false;
        emit("end");
      } else if (line) emit(this.#inside ? "plan" : "text", line);
    };
    let start = 0;
    while (start < chunk.length) {
      const end = chunk.indexOf("\n", start);
      const part = chunk.slice(start, end < 0 ? undefined : end + 1);
      if (!this.#candidate) emit(this.#inside ? "plan" : "text", part);
      else {
        const line = this.#prefix + part;
        this.#prefix = "";
        if (end !== -1) flush(line);
        else {
          const token = line.trim();
          if (
            line.length <= 65536 &&
            (OPEN.startsWith(token) || CLOSE.startsWith(token))
          ) {
            this.#prefix = line;
            break;
          }
          emit(this.#inside ? "plan" : "text", line);
        }
      }
      this.#candidate = end !== -1;
      if (end === -1) break;
      start = end + 1;
    }
    if (final) {
      flush(this.#prefix);
      if (this.#inside) emit("end");
      this.#inside = false;
      this.#prefix = "";
      this.#candidate = true;
    }
    return segments;
  }
}

export function proposalParts(value: string) {
  let visible = "";
  let plan: string | undefined;
  for (const segment of new PlanParser().push(value, true)) {
    if (segment.kind === "start") plan = "";
    if (segment.kind === "plan") plan = (plan ?? "") + segment.value;
    if (segment.kind === "text") visible += segment.value;
  }
  return { visible, plan };
}

export class ProposalStream {
  readonly #parser = new PlanParser();
  readonly #ui: Interaction;
  readonly #messageId?: string;
  readonly #phase?: string;
  #planId?: string;
  #started = false;
  #leading = "";
  constructor(ui: Interaction, messageId?: string, phase?: string) {
    this.#ui = ui;
    this.#messageId = messageId;
    this.#phase = phase;
  }
  push(chunk: string, final = false) {
    for (const { kind, value } of this.#parser.push(chunk, final)) {
      if (kind === "text") {
        if (!this.#started && !value.trim()) {
          this.#leading += value;
          continue;
        }
        this.#started = true;
        this.#ui.delta(this.#leading + value, this.#messageId, this.#phase);
        this.#leading = "";
      } else if (kind === "start" && !this.#planId) {
        this.#planId = randomUUIDv7();
        this.#ui.plan?.({ type: "start", id: this.#planId });
      } else if (kind === "plan" && this.#planId) {
        this.#ui.plan?.({ type: "delta", id: this.#planId, text: value });
      }
    }
  }
  complete(value: string) {
    this.push("", true);
    // Deltas may include earlier drafts. Only the last plan in the completed
    // message is authoritative, including when a provider sent no deltas.
    const { plan } = proposalParts(value);
    if (plan !== undefined || this.#planId)
      this.#ui.plan?.({
        type: "complete",
        id: this.#planId ?? randomUUIDv7(),
        text: plan ?? "",
      });
  }
}
