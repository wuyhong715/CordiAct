// Port of Codex rust-v0.180.0 app-server-protocol/src/protocol/v2/account.rs,
// app-server/src/request_processors/account_processor.rs and memories/write/src/guard.rs.
import type { RateLimitSnapshot } from "@codex-v2/RateLimitSnapshot";
import type { RateLimitWindow } from "@codex-v2/RateLimitWindow";
import type { GetAccountRateLimitsResponse } from "@codex-v2/GetAccountRateLimitsResponse";
import type { Requests } from "../system.ts";
import type { SessionState } from "../turn.ts";

interface Window {
  used_percent: number;
  window_minutes: number | null;
  resets_at: number | null;
}
export interface WireLimits {
  limit_id: string | null;
  limit_name?: string | null;
  normal_model_slug?: string | null;
  primary?: Window | null;
  secondary?: Window | null;
  credits?: {
    has_credits: boolean;
    unlimited: boolean;
    balance: string | null;
  } | null;
  individual_limit?: {
    unit: "credit" | "usd";
    limit: string;
    used: string;
    remaining_percent: number;
    resets_at: number;
  } | null;
  spend_control_reached?: boolean | null;
  plan_type?: RateLimitSnapshot["planType"];
  rate_limit_reached_type?: RateLimitSnapshot["rateLimitReachedType"];
}
type Usage =
  | {
      status: "ok";
      snapshots: WireLimits[];
      ordinary_usage_allowed?: boolean | null;
      available_count?: number | null;
      account_id?: string | null;
    }
  | { status: "apiKey" | "unavailable" | "noAccount" };

// The generated TS types use bigint for Rust i64. The stdio JSON wire uses
// numbers, so only emit a count that JSON can represent without loss.
type UsageResponse = Omit<
  GetAccountRateLimitsResponse,
  "rateLimitResetCredits"
> & {
  rateLimitResetCredits: { availableCount: number; credits: null } | null;
};
function windowValue(value?: Window | null): RateLimitWindow | null {
  if (!value || !Number.isFinite(value.used_percent)) return null;
  const rounded =
    Math.sign(value.used_percent) * Math.round(Math.abs(value.used_percent));
  return {
    usedPercent: Math.min(2147483647, Math.max(-2147483648, rounded)),
    windowDurationMins: value.window_minutes,
    resetsAt: value.resets_at,
  };
}
export function snapshot(raw: WireLimits): RateLimitSnapshot {
  const spend = raw.individual_limit,
    credits = raw.credits;
  return {
    limitId: raw.limit_id,
    limitName: raw.limit_name ?? null,
    normalModelSlug: raw.normal_model_slug ?? null,
    primary: windowValue(raw.primary),
    secondary: windowValue(raw.secondary),
    credits: credits
      ? {
          hasCredits: credits.has_credits,
          unlimited: credits.unlimited,
          balance: credits.balance,
        }
      : null,
    individualLimit: spend
      ? {
          unit: spend.unit,
          limit: spend.limit,
          used: spend.used,
          remainingPercent: spend.remaining_percent,
          resetsAt: spend.resets_at,
        }
      : null,
    spendControlReached: raw.spend_control_reached ?? null,
    planType: raw.plan_type ?? null,
    rateLimitReachedType: raw.rate_limit_reached_type ?? null,
  };
}

// Account metadata is sparse in stream events. Keep it per logical session,
// off the model transcript, and never carry the cache to an isolated request.
const recent = new WeakMap<
  SessionState["history"],
  Map<string, RateLimitSnapshot>
>();
export function observeLimits(state: SessionState, data: WireLimits) {
  const current = snapshot(data);
  if (
    !current.primary &&
    !current.secondary &&
    !current.credits &&
    !current.individualLimit &&
    !current.rateLimitReachedType &&
    current.spendControlReached == null &&
    !current.planType
  )
    return;
  let rows = recent.get(state.history);
  if (!rows) recent.set(state.history, (rows = new Map()));
  const key = current.limitId ?? "codex";
  const old = rows.get(key);
  if (!old && rows.size >= 64) return;
  rows.set(
    key,
    old
      ? {
          ...current,
          limitName: current.limitName ?? old.limitName,
          normalModelSlug: current.normalModelSlug ?? old.normalModelSlug,
          primary: current.primary ?? old.primary,
          secondary: current.secondary ?? old.secondary,
          credits: current.credits ?? old.credits,
          individualLimit: current.individualLimit ?? old.individualLimit,
          planType: current.planType ?? old.planType,
        }
      : current,
  );
  state.interaction.rateLimits?.(current);
}

function preferred(values: WireLimits[]) {
  return values.find((s) => s.limit_id === "codex") ?? values[0];
}

export async function accountLimits(
  system: Requests,
  signal?: AbortSignal,
): Promise<
  { status: "ok"; response: UsageResponse } | Exclude<Usage, { status: "ok" }>
> {
  const data = await system.call<Usage>("account/limits", {}, signal);
  if (data.status !== "ok") return data;
  const main = preferred(data.snapshots);
  if (!main) throw Error("no usage snapshots returned");
  const count = data.available_count;
  return {
    status: "ok",
    response: {
      ordinaryUsageAllowed: data.ordinary_usage_allowed ?? null,
      rateLimits: snapshot(main),
      rateLimitsByLimitId: Object.fromEntries(
        data.snapshots.map((s) => [s.limit_id ?? "codex", snapshot(s)]),
      ),
      rateLimitResetCredits:
        count != null && Number.isSafeInteger(count) && count >= 0
          ? { availableCount: count, credits: null }
          : null,
      accountId: data.account_id ?? null,
      rateLimitUpsell: null,
    },
  };
}
export async function statusLimits(state: SessionState, signal: AbortSignal) {
  const rows = new Map(recent.get(state.history));
  let stale = false;
  try {
    const result = await accountLimits(state.system, signal);
    if (result.status === "ok")
      for (const [id, view] of Object.entries(
        result.response.rateLimitsByLimitId ?? {},
      ))
        if (view) rows.set(id, view);
  } catch {
    signal.throwIfAborted();
    stale = true;
  }
  return { rows: [...rows.values()], stale };
}

// Match the release's startup guard. A missing or unavailable account reading
// does not disable memories. Never use rounded, display-only percentages here.
export async function memoryQuota(
  system: Requests,
  minimum: number,
  signal: AbortSignal,
) {
  const result = await system
    .call<Usage>("account/limits", {}, signal)
    .catch(() => null);
  signal.throwIfAborted();
  if (result?.status !== "ok") return true;
  const limit = preferred(result.snapshots);
  if (!limit) return true;
  const maximum = 100 - Math.min(100, Math.max(0, minimum));
  return (
    limit.rate_limit_reached_type == null &&
    [limit.primary, limit.secondary].every(
      (w) =>
        !w || (Number.isFinite(w.used_percent) && w.used_percent <= maximum),
    )
  );
}
