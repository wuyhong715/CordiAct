import { describe, expect, it } from "vitest";
import { CapabilityRegistry, defaults } from "../src/index.ts";

type Capabilities = { llm: (value: string) => string };

describe("capability registry", () => {
  it("uses defaults and supports replacement and decoration", () => {
    const registry = new CapabilityRegistry<Capabilities>();
    registry.provide("llm", (value) => value.toUpperCase());
    expect(registry.get("llm")("ok")).toBe("OK");
    const restore = registry.decorate(
      "llm",
      (provider) => (value) => "[" + provider(value) + "]",
    );
    expect(registry.get("llm")("ok")).toBe("[OK]");
    restore();
    expect(registry.get("llm")("ok")).toBe("OK");
    registry.replace("llm", (value) => value + "!");
    expect(registry.get("llm")("ok")).toBe("ok!");
  });

  it("reports unknown capabilities explicitly", () => {
    const registry = new CapabilityRegistry<Capabilities>();
    expect(() => registry.get("llm")).toThrow("unknown capability");
    expect(() => registry.replace("llm", (value) => value)).toThrow(
      "unknown capability",
    );
  });

  it("registers current runtime providers without changing defaults", () => {
    const plugins = defaults();
    expect(plugins.capabilities.has("llm")).toBe(true);
    expect(plugins.capabilities.has("systemPrompt")).toBe(true);
    expect(plugins.capabilities.has("tools")).toBe(true);
    expect(plugins.capabilities.get("llm")).toBe(plugins.get("sample"));
  });
});
