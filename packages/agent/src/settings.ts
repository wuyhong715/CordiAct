import type { Settings } from "./types.ts";

/** Recursively patch plain settings objects while replacing arrays atomically. */
export type SettingsPatch<T = Settings> = T extends readonly unknown[]
  ? T
  : T extends object
    ? { [K in keyof T]?: SettingsPatch<T[K]> }
    : T;

export interface SettingsLayers {
  /** The complete runtime settings returned by initialize. */
  defaults: Settings;
  user?: SettingsPatch;
  project?: SettingsPatch;
  profile?: SettingsPatch;
  bundle?: SettingsPatch;
  cli?: SettingsPatch;
  thread?: SettingsPatch;
  turn?: SettingsPatch;
}

/** Higher entries override lower entries in this order. */
export const settingsPrecedence = [
  "defaults",
  "user",
  "project",
  "profile",
  "bundle",
  "cli",
  "thread",
  "turn",
] as const;

function plain(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === "object" && !Array.isArray(value);
}

function merge(base: unknown, patch: unknown): unknown {
  if (!plain(base) || !plain(patch)) return structuredClone(patch);
  const result: Record<string, unknown> = structuredClone(base);
  for (const [key, value] of Object.entries(patch)) {
    result[key] = Object.hasOwn(result, key)
      ? merge(result[key], value)
      : structuredClone(value);
  }
  return result;
}

/**
 * Resolve the settings snapshot used by a session without mutating any input.
 * Arrays such as MCP servers are replaced by the higher layer, while nested
 * objects such as features, agents and permissions are merged by key.
 */
export function resolveEffectiveSettings(layers: SettingsLayers): Settings {
  let result = structuredClone(layers.defaults);
  for (const name of settingsPrecedence.slice(1)) {
    const patch = layers[name];
    if (patch) result = merge(result, patch) as Settings;
  }
  return result;
}
