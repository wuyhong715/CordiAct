import { stripVTControlCharacters } from "node:util";
// Strip untrusted terminal control bytes, OSC, and bidirectional overrides even
// when an escape sequence has been split across stream deltas.
export const safe = (value: unknown) =>
  stripVTControlCharacters(String(value)).replace(
    /[\x00-\x08\x0b-\x1f\x7f-\x9f\u202a-\u202e\u2066-\u2069]/g,
    "",
  );
export const line = (value: unknown) => safe(value).replace(/\s+/g, " ").trim();
