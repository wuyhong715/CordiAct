// Adapted from OpenAI Codex rust-v0.180.0, codex-rs/core/src/tools/handlers/
// tool_search.rs and tool_search_spec.rs (Apache-2.0).
import { assets } from "../assets.ts";
import { integer, object, string, type ToolSpec } from "../types.ts";
import type { Definition } from "./router.ts";

const tokens = (v: string): string[] =>
  v.toLowerCase().match(/[\p{Letter}\p{Number}]+/gu) ?? [];
export function namespaceDescription(ns: string) {
  if (ns.startsWith("mcp__")) return "Tools in the " + ns + " namespace.";
  const source = [
    ...assets.tools.code,
    assets.permissions.request,
    assets.memories,
    assets.auxiliary.collaboration,
    ...assets.auxiliary.deferred,
  ].find((s) => s.name === ns);
  return source?.description ?? "External tools for " + ns;
}

// Rank only the registry's eligible tools. A match cannot add a missing handler.
export function searchTools(
  request: unknown,
  definitions: Definition[],
): ToolSpec[] {
  const data = object(request);
  const query = string(data.query, "query").toLowerCase().trim();
  const limit = integer(data.limit, 8, 1, 128);
  const terms = new Set(tokens(query));
  const docs = definitions
    .filter((def) => def.deferred && def.namespace && !def.hidden)
    .map((def) => {
      const name = def.spec.name!;
      const words = tokens(
        [
          def.namespace,
          name,
          def.spec.description ?? "",
          def.namespaceDescription ?? namespaceDescription(def.namespace!),
        ].join(" "),
      );
      const counts = new Map<string, number>();
      for (const word of words) counts.set(word, (counts.get(word) ?? 0) + 1);
      return { def, name, counts, size: words.length, score: 0 };
    });
  const avg =
    docs.reduce((n, d) => n + d.size, 0) / Math.max(1, docs.length) || 1;
  const requested = new Set(query.split(/[^\p{Letter}\p{Number}_-]+/u));
  for (const term of terms) {
    const count = docs.filter((d) => d.counts.has(term)).length;
    const idf = Math.log(1 + (docs.length - count + 0.5) / (count + 0.5));
    for (const doc of docs) {
      const freq = doc.counts.get(term) ?? 0;
      doc.score +=
        (idf * freq * 2.2) / (freq + 1.2 * (0.25 + (0.75 * doc.size) / avg));
    }
  }
  for (const item of docs) {
    if (requested.has(item.name)) item.score += 100;
    if (requested.has(item.def.namespace!)) item.score += 20;
  }
  const matches = docs
    .filter((x) => x.score > 0)
    .sort((a, b) => b.score - a.score)
    .slice(0, limit);
  const grouped = new Map<string, ToolSpec>();
  for (const { def } of matches) {
    const ns = def.namespace!;
    if (!grouped.has(ns))
      grouped.set(ns, {
        type: "namespace",
        name: ns,
        description: def.namespaceDescription ?? namespaceDescription(ns),
        tools: [],
      });
    grouped.get(ns)!.tools!.push({ ...def.spec, defer_loading: true });
  }
  return [...grouped.values()];
}
