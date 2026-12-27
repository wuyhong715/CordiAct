// Port of exec/src/lib.rs::{decode_prompt_bytes,read_prompt_from_stdin,
// resolve_prompt_with_stdin_context} from Codex rust-v0.180.0 (Apache-2.0).
import type { Args } from "./args.ts";
export async function stdin(max = 16 * 1024 * 1024) {
  const parts: Buffer[] = [];
  let size = 0;
  for await (const chunk of process.stdin) {
    const bytes = Buffer.from(chunk);
    size += bytes.length;
    if (size > max) throw Error("stdin is too large");
    parts.push(bytes);
  }
  return Buffer.concat(parts, size);
}

export function decodePrompt(bytes: Buffer) {
  if (bytes.subarray(0, 3).toString("hex") === "efbbbf")
    bytes = bytes.subarray(3);
  if (["fffe0000", "0000feff"].includes(bytes.subarray(0, 4).toString("hex")))
    throw Error("Unsupported UTF-32 BOM");
  const bom = bytes.subarray(0, 2).toString("hex");
  const encoding =
    bom === "fffe" ? "utf-16le" : bom === "feff" ? "utf-16be" : "utf-8";
  try {
    return new TextDecoder(encoding, { fatal: true, ignoreBOM: true }).decode(
      encoding === "utf-8" ? bytes : bytes.subarray(2),
    );
  } catch {
    throw Error("Failed to read prompt from stdin (invalid " + encoding + ")");
  }
}

export async function readPrompt(args: Args) {
  const prompt = args.positional;
  if (args.interactive) return prompt;
  if (args.command === "review" && prompt !== "-") return prompt;
  if (args.command === "fork" && !args.words.length) {
    if (args.v.image?.length)
      throw Error("Forking with images requires a prompt");
    return "";
  }
  const required = prompt === "-" || !args.words.length;
  if (process.stdin.isTTY && prompt !== "-") {
    if (required) throw Error("请指定提示词或使用 - 从 stdin 读取");
    return prompt;
  }
  const extra = decodePrompt(await stdin());
  if (required) {
    if (!extra.trim()) throw Error("No prompt provided via stdin.");
    return extra;
  }
  if (!extra.trim()) return prompt;
  return (
    prompt +
    "\n\n<stdin>\n" +
    extra +
    (extra.endsWith("\n") ? "" : "\n") +
    "</stdin>"
  );
}
