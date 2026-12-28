import { mkdtemp } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import { WebHost } from "../src/server/web-host.ts";

describe("local web host authentication", () => {
  it("uses a private bearer token and an explicit origin allowlist", async () => {
    const root = await mkdtemp(join(tmpdir(), "cordiact-web-"));
    const host = await WebHost.open(root, join(root, "token"), [
      "http://localhost:3000",
    ]);
    expect(host.authorize({ authorization: `Bearer ${host.token}` }, "/")).toBe(
      true,
    );
    expect(host.authorize({ authorization: "Bearer wrong" }, "/")).toBe(false);
    expect(
      host.authorize({}, `/?token=${encodeURIComponent(host.token)}`, false),
    ).toBe(false);
    expect(host.originAllowed("http://localhost:3000")).toBe(true);
    expect(host.originAllowed("http://evil.example")).toBe(false);
  });
});
