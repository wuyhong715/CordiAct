// Adapted from Codex rust-v0.180.0 tui/src/status/rate_limits.rs.
import { type Agent, statusLimits } from "@cordiact/agent";
import { line } from "./sanitize.ts";

function duration(minutes: number | null, index: number) {
  if (minutes == null || minutes <= 0 || !Number.isSafeInteger(minutes))
    return index === 0 ? "主要额度" : "次要额度";
  if (minutes % 1440 === 0) return minutes / 1440 + " 天";
  if (minutes % 60 === 0) return minutes / 60 + " 小时";
  return minutes + " 分钟";
}

function reset(seconds: number | null) {
  if (seconds == null) return "";
  const d = new Date(seconds * 1000);
  if (!Number.isFinite(d.valueOf())) return "";
  return (
    "  " +
    d.toLocaleString("zh-CN", {
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    }) +
    " 重置"
  );
}

export async function usageLines(agent: Agent, signal: AbortSignal) {
  const { rows, stale } = await statusLimits(agent.state, signal);
  const lines: string[] = [];
  for (const limit of rows.slice(0, 8)) {
    const name = line(limit.limitName || limit.limitId || "codex").slice(0, 60);
    for (const [index, window] of [limit.primary, limit.secondary].entries()) {
      if (!window) continue;
      const left = Math.max(0, Math.min(100, 100 - window.usedPercent));
      lines.push(
        `  ${name} · ${duration(window.windowDurationMins, index)}  剩余 ${left}%${reset(window.resetsAt)}`,
      );
    }
    const spend = limit.individualLimit;
    if (spend) {
      const cap =
        spend.limit === "unlimited" ? "无上限" : line(spend.limit).slice(0, 36);
      const unit = spend.unit === "usd" ? "USD" : "积分";
      lines.push(
        `  ${name} · 已用 ${line(spend.used).slice(0, 36)} / ${cap} ${unit}${reset(spend.resetsAt)}`,
      );
    }
    if (limit.rateLimitReachedType || limit.spendControlReached)
      lines.push(`  ${name} · 已达到用量限制`);
  }
  if (stale)
    lines.push(
      lines.length
        ? "  额度刷新失败，显示当前会话上次收到的值"
        : "  额度暂时不可用",
    );
  return lines;
}
