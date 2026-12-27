// Port of OpenAI Codex rust-v0.180.0 tui/src/app/{recap,recap_history}.rs
// and context-fragments/src/recap_prompt.rs (Apache-2.0).
import { assets } from "../assets.ts";
import type { Turn } from "../turn.ts";
import { record, textOf } from "../types.ts";
import type { SavedTurn } from "./history.ts";
import { proposalParts } from "./proposal.ts";
import { structuredReply } from "./structured.ts";

const prefix = assets.prompts["recap/prefix"]!;
const budget = 8192 * 4 - Buffer.byteLength(prefix);
const omission = "[Earlier exchanges omitted]\n\n";
const marker = "\n[... excerpted ...]\n";
const maxSummary = 700;
const maxAction = 200;
const schema = {
  type: "object",
  properties: {
    summary: { type: "string", minLength: 1, maxLength: maxSummary },
    next_action: { type: ["string", "null"], maxLength: maxAction },
  },
  required: ["summary", "next_action"],
  additionalProperties: false,
};
type Field = [label: string, value: string];

// Only the chat transcript is eligible. Skip command output, plans, summaries,
// images and injected context. Consecutive user inputs are one request.
function exchanges(turns: SavedTurn[]) {
  const rows: Field[][] = [];
  let requests: string[] = [];
  let answers: string[] = [];
  let answered = 0;
  const push = () => {
    const fields: Field[] = [
      [
        answers.length ? "User" : "Pending user request",
        requests.reverse().join("\n\n"),
      ],
    ];
    if (answers.length) {
      fields.push(["Assistant", answers.reverse().join("\n\n")]);
      answered++;
    }
    rows.push(fields);
    requests = [];
    answers = [];
  };
  for (let i = turns.length - 1; i >= 0; i--) {
    const turn = turns[i]!;
    for (let j = turn.messages.length - 1; j >= 0; j--) {
      const item = turn.messages[j]!;
      if (
        item.type !== "message" ||
        (item.role !== "user" && item.role !== "assistant")
      )
        continue;
      const raw = textOf(item);
      const value = (
        turn.planMode && item.role === "assistant"
          ? proposalParts(raw).visible
          : raw
      ).trim();
      if (!value) continue;
      if (item.role === "assistant" && requests.length) {
        push();
        if (answered === 8) return rows.reverse();
      }
      (item.role === "user" ? requests : answers).push(value);
    }
  }
  if (requests.length) push();
  return rows.reverse();
}

function excerpt(value: string, bytes: number) {
  if (Buffer.byteLength(value) <= bytes) return value;
  const buf = Buffer.from(value);
  const room = bytes - marker.length;
  let head = room < 0 ? bytes : Math.floor(room / 2);
  let tail = buf.length - (room - head);
  while (head && (buf[head]! & 0xc0) === 0x80) head--;
  if (room < 0) return buf.toString("utf8", 0, head);
  while (tail < buf.length && (buf[tail]! & 0xc0) === 0x80) tail++;
  return buf.toString("utf8", 0, head) + marker + buf.toString("utf8", tail);
}

export function recapPrompt(turns: SavedTurn[]) {
  const rows = exchanges(turns);
  if (!rows.length) return;
  const blocks = rows.map((row) =>
    row.map(([label, value]) => label + ": " + value).join("\n\n"),
  );
  let bytes = blocks.reduce((n, block) => n + Buffer.byteLength(block) + 2, -2);
  if (bytes <= budget) return prefix + blocks.join("\n\n");

  // Retain the latest answer together with any pending correction.
  const retain = rows.at(-1)!.length === 1 ? 2 : 1;
  let start = 0;
  while (bytes > budget - omission.length && start < blocks.length - retain) {
    bytes -= Buffer.byteLength(blocks[start++]!) + 2;
  }
  const omitted = start ? omission : "";
  let remaining = budget - omitted.length;
  if (bytes <= remaining)
    return prefix + omitted + blocks.slice(start).join("\n\n");
  const fields = rows.slice(start).flat();
  remaining -= fields.reduce((n, [label]) => n + label.length + 4, -2);
  const body = fields.map(([label, value], i) => {
    const share = Math.floor(remaining / (fields.length - i));
    const reserved = fields
      .slice(i + 1)
      .reduce(
        (n, [, later]) => n + Math.min(Buffer.byteLength(later), share),
        0,
      );
    const part = excerpt(value, remaining - reserved);
    remaining -= Buffer.byteLength(part);
    return label + ": " + part;
  });
  return prefix + omitted + body.join("\n\n");
}

export function parseRecap(raw: string) {
  let result: unknown;
  try {
    result = JSON.parse(raw);
  } catch {
    return;
  }
  if (
    !record(result) ||
    Object.keys(result).length !== 2 ||
    typeof result.summary !== "string" ||
    !(result.next_action === null || typeof result.next_action === "string")
  )
    return;
  const summary = result.summary.trim();
  const next = result.next_action?.trim() || null;
  if (
    !summary ||
    [...summary].length > maxSummary ||
    (next && [...next].length > maxAction)
  )
    return;
  return { summary, next };
}

export async function recap(turn: Turn) {
  const input = recapPrompt(await turn.history.turns());
  if (!input) throw Error("还没有可供回顾的对话");
  const reply = await structuredReply(turn, input, schema);
  const result = parseRecap(reply);
  if (!result) throw Error("模型未返回有效的会话回顾");
  return result;
}
