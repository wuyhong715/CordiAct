import { mkdtemp, mkdir, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { describe, expect, it } from "vitest";
import {
  ProfileStore,
  RuntimeComposition,
  parseBundle,
  parseProfile,
} from "../src/composition.ts";

describe("profile and bundle composition", () => {
  it("validates manifests and keeps deterministic layer order", async () => {
    expect(
      parseProfile({ format: 1, name: "default", bundles: [] }),
    ).toMatchObject({
      name: "default",
      codex: "*",
    });
    const root = await mkdtemp(join(tmpdir(), "cordiact-composition-"));
    const bundle = join(root, "bundle");
    await mkdir(bundle, { recursive: true });
    await writeFile(
      join(bundle, "bundle.json"),
      JSON.stringify({
        format: 1,
        id: "demo",
        version: "1.0.0",
        compatibleCodex: "*",
        layers: [
          { id: "late", order: 20, entry: "late.mjs" },
          { id: "early", order: 10, entry: "early.mjs", after: "late" },
        ],
      }),
    );
    const profile = join(root, "profile");
    await mkdir(profile, { recursive: true });
    await writeFile(
      join(profile, "package.json"),
      JSON.stringify({
        format: 1,
        name: "default",
        codex: "*",
        bundles: [{ id: "demo", source: { type: "local", path: bundle } }],
      }),
    );
    const runtime = new RuntimeComposition(profile, "0.181.0-alpha.32");
    expect((await runtime.layers()).map((layer) => layer.id)).toEqual([
      "late",
      "early",
    ]);
    expect(
      parseBundle({ format: 1, id: "demo", version: "1", layers: [] }).id,
    ).toBe("demo");
  });

  it("honors explicit layer dependencies and validates profile seams", async () => {
    expect(
      parseProfile({
        format: "cordiact.profile/v1",
        name: "dev",
        bundles: [],
        patch: {
          patches: [
            {
              id: "tools-extra",
              target: "tools",
              operation: "extend",
              plugin: "codex.defaults",
            },
          ],
        },
      }).patch,
    ).toMatchObject({ patches: [{ id: "tools-extra", target: "tools" }] });
    expect(() =>
      parseProfile({
        format: 1,
        name: "dev",
        bundles: [],
        patch: {
          patches: [
            {
              id: "bad",
              target: "tools",
              operation: "replace-all",
              plugin: "codex.defaults",
            },
          ],
        },
      }),
    ).toThrow("invalid profile patch operation");
    expect(() =>
      parseProfile({
        format: 1,
        name: "dev",
        bundles: [
          {
            id: "remote",
            source: {
              type: "git",
              url: "https://example.invalid/plugin.git",
              commit: "0123456789012345678901234567890123456789",
            },
          },
        ],
      }),
    ).toThrow("sha256 integrity");
  });

  it("commits valid profile edits and restores invalid edits", async () => {
    const root = await mkdtemp(join(tmpdir(), "cordiact-profile-"));
    const manager = new ProfileStore(root, "0.181.0-alpha.32");
    const first = await manager.transact("default", (profile) => ({
      ...profile,
      bundles: [],
    }));
    expect(first.status).toBe("committed");
    const failed = await manager.transact("default", () => {
      throw Error("activation failed");
    });
    expect(failed.status).toBe("rolled-back");
    expect((await manager.read("default")).name).toBe("default");
  });
});
