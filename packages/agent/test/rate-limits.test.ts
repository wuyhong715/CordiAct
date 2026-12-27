import { describe, expect, it } from "vitest";
import {
  accountLimits,
  memoryQuota,
  observeLimits,
  snapshot,
  statusLimits,
  type WireLimits,
} from "../src/loop/rate-limits.ts";
import type { Requests } from "../src/system.ts";
import type { SessionState } from "../src/turn.ts";

const signal = new AbortController().signal;
const windowValue = (used_percent: number) => ({
  used_percent,
  window_minutes: 300,
  resets_at: null,
});
function system(...snapshots: WireLimits[]): Requests {
  return {
    async call<T>(method: string) {
      expect(method).toBe("account/limits");
      return { status: "ok", snapshots, available_count: 1 } as T;
    },
  };
}

describe("Codex account quota", () => {
  it("prefers the codex bucket, rounds only the editor view and preserves nulls", async () => {
    const api = system(
      { limit_id: "other", primary: windowValue(100) },
      {
        limit_id: "codex",
        primary: windowValue(75),
        secondary: windowValue(74.5),
      },
    );
    const data = await accountLimits(api);
    if (data.status !== "ok") throw Error("missing limits");
    expect(data.response.rateLimits.primary?.usedPercent).toBe(75);
    expect(data.response.rateLimits.secondary?.usedPercent).toBe(75);
    expect(data.response.rateLimitsByLimitId?.other?.primary?.usedPercent).toBe(
      100,
    );
    expect(data.response.rateLimitResetCredits).toEqual({
      availableCount: 1,
      credits: null,
    });
    expect(data.response.ordinaryUsageAllowed).toBeNull();
    expect(await memoryQuota(api, 25, signal)).toBe(true);
    const near = { limit_id: "codex", primary: windowValue(75.001) };
    expect(snapshot(near).primary?.usedPercent).toBe(75);
    expect(await memoryQuota(system(near), 25, signal)).toBe(false);
  });
  it("blocks generation on a depleted secondary window or an explicit denial", async () => {
    expect(
      await memoryQuota(
        system({ limit_id: "other", secondary: windowValue(82) }),
        25,
        signal,
      ),
    ).toBe(false);
    expect(
      await memoryQuota(
        system({
          limit_id: "codex",
          rate_limit_reached_type: "rate_limit_reached",
        }),
        0,
        signal,
      ),
    ).toBe(false);
    expect(
      await memoryQuota(
        system({ limit_id: "codex", primary: windowValue(0) }),
        110,
        signal,
      ),
    ).toBe(true);
  });
  it("treats missing data as unknown, but honors abort", async () => {
    const missing: Requests = {
      async call() {
        throw Error("offline");
      },
    };
    expect(await memoryQuota(missing, 25, signal)).toBe(true);
    expect(await memoryQuota(system(), 25, signal)).toBe(true);
    await expect(
      memoryQuota(missing, 25, AbortSignal.abort()),
    ).rejects.toThrow();
  });
  it("keeps sparse updates in just the current session and drops empty transport snapshots", async () => {
    const seen: unknown[] = [];
    const state = {
      history: {},
      interaction: { rateLimits: (value: unknown) => seen.push(value) },
      system: {
        async call() {
          throw Error("offline");
        },
      },
    } as unknown as SessionState;
    observeLimits(state, { limit_id: "codex" });
    expect(seen).toHaveLength(0);
    observeLimits(state, {
      limit_id: "codex",
      primary: windowValue(25),
      plan_type: "plus",
    });
    observeLimits(state, { limit_id: "codex", secondary: windowValue(125) });
    expect(seen).toHaveLength(2);
    // Goal continuations replace options on a shallow copy of the session.
    const latest = await statusLimits({ ...state }, signal);
    expect(latest.stale).toBe(true);
    expect(latest.rows[0]?.planType).toBe("plus");
    expect(latest.rows[0]?.primary?.usedPercent).toBe(25);
    expect(latest.rows[0]?.secondary?.usedPercent).toBe(125);
    const isolated = { ...state, history: {} as SessionState["history"] };
    expect((await statusLimits(isolated, signal)).rows).toHaveLength(0);
  });
});
