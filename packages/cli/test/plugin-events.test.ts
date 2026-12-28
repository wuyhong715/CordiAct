import { describe, expect, it } from "vitest";
import { pluginRequest } from "../src/server/plugins.ts";
import type { Catalog } from "@cordiact/agent";

describe("plugin transaction notifications", () => {
  it("publishes a completion event after enabling a plugin", async () => {
    const events: [string, unknown][] = [];
    const manager = {
      setEnabled: async (id: string, enabled: boolean) => ({
        pluginId: id,
        enabled,
      }),
    } as unknown as Catalog;

    const response = await pluginRequest(
      manager,
      "plugin/setEnabled",
      { id: "demo@local", enabled: true },
      (method, params) => events.push([method, params]),
    );
    expect(response.result).toEqual({ pluginId: "demo@local", enabled: true });
    expect(events).toEqual([]);
    response.after?.();

    expect(events).toHaveLength(1);
    expect(events[0]?.[0]).toBe("plugin/transaction/completed");
    expect(events[0]?.[1]).toMatchObject({
      operation: "plugin/setEnabled",
      status: "completed",
      result: { pluginId: "demo@local", enabled: true },
    });
    expect(
      (events[0]?.[1] as { transactionId?: unknown }).transactionId,
    ).toEqual(expect.any(String));
  });

  it("publishes a redacted failure event when a transaction is rejected", async () => {
    const events: [string, unknown][] = [];
    const manager = {
      setEnabled: async () => {
        throw Error("Bearer secret-token at /tmp/private/plugin");
      },
      settings: { home: "/tmp/private" },
    } as unknown as Catalog;
    await expect(
      pluginRequest(
        manager,
        "plugin/setEnabled",
        { id: "demo@local", enabled: true },
        (method, params) => events.push([method, params]),
      ),
    ).rejects.toThrow("secret-token");
    expect(events).toHaveLength(1);
    expect(events[0]?.[0]).toBe("plugin/transaction/failed");
    expect(events[0]?.[1]).toMatchObject({
      operation: "plugin/setEnabled",
      status: "failed",
      reason: "Bearer <redacted> at <home>/plugin",
    });
  });
});
