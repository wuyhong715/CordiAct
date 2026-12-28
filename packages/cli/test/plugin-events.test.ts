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
});
