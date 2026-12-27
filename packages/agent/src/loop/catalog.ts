// Port of OpenAI Codex rust-v0.180.0 models-manager/src/{manager,cache}.rs.
// Explicit provider catalogs replace the bundled seed. File catalogs have
// precedence. No discovery just because an unrelated command loaded config.
import type { Settings } from "../types.ts";
import type { ModelCatalog } from "../assets.ts";
import type { Requests } from "../system.ts";

export class MissingModel extends Error {
  constructor() {
    super(
      "No models are available. Set `model` explicitly or check your model catalog configuration.",
    );
  }
}

const refreshes = new WeakMap<Settings, Promise<void>>();
const lifetime = 300_000;
const loaded = new WeakMap<Settings, number>();

async function refresh(system: Requests, c: Settings, signal?: AbortSignal) {
  const originator = c.catalogOriginator ?? "cordiact";
  try {
    const cached = await system.call<
      (ModelCatalog & { fetched_at: string }) | null
    >("models/cache", { originator }, signal);
    const timestamp = cached && Date.parse(cached.fetched_at);
    if (
      cached &&
      timestamp &&
      timestamp <= Date.now() &&
      timestamp + lifetime >= Date.now()
    ) {
      c.modelCatalog = { models: cached.models };
      loaded.set(c, timestamp);
      return;
    }
    const now = Date.now();
    const data = await system.call<ModelCatalog>(
      "models/fetch",
      {
        originator,
        fetched_at: new Date(now).toISOString(),
      },
      signal,
    );
    c.modelCatalog = data;
    loaded.set(c, now);
  } catch {
    signal?.throwIfAborted();
    // The selected provider remains authoritative on failure. A user can
    // still supply a model by name, including a model absent from the list.
    c.modelCatalog ??= { models: [] };
  }
}

export async function ensureModels(
  system: Requests,
  c: Settings,
  signal?: AbortSignal,
) {
  if (!c.providerCatalog || (loaded.get(c) ?? 0) + lifetime >= Date.now())
    return;
  let active = refreshes.get(c);
  if (!active) {
    active = refresh(system, c, signal).finally(() => refreshes.delete(c));
    refreshes.set(c, active);
  }
  await active;
  signal?.throwIfAborted();
}
