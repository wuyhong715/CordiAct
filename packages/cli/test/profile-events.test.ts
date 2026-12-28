import { mkdtemp } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { profileRequest } from "../src/server/profiles.ts";

describe("profile transaction notifications", () => {
  it("reports a failed transaction before returning the RPC error", async () => {
    const home = await mkdtemp(join(tmpdir(), "cordiact-profile-events-"));
    const events: [string, unknown][] = [];
    await expect(
      profileRequest(
        { home } as never,
        "profile/transaction",
        { name: "default", operation: "invalid" },
        (method, params) => events.push([method, params]),
      ),
    ).rejects.toThrow("unknown profile transaction");
    expect(events).toHaveLength(1);
    expect(events[0]?.[0]).toBe("plugin/transaction/failed");
    expect(events[0]?.[1]).toMatchObject({
      operation: "invalid",
      status: "failed",
    });
  });
});
