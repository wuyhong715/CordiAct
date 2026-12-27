// Adapted from OpenAI Codex rust-v0.180.0 cli/src/{plugin_cmd,marketplace_cmd}.rs.
import {
  Catalog,
  marketplaceSource,
  pluginSelection,
  type Settings,
  type System,
  type PluginSource,
} from "@cordiact/agent";
import type { Args } from "./args.ts";
import { safe } from "./terminal.ts";
function table(rows: string[][]) {
  const widths = rows[0]!.map((_, n) =>
    rows.reduce((max, row) => Math.max(max, row[n]!.length), 0),
  );
  return rows
    .map((row) =>
      row
        .map((item, n) =>
          n === row.length - 1 ? item : item.padEnd(widths[n]!),
        )
        .join("  "),
    )
    .join("\n");
}
function describe(src: PluginSource) {
  if (src.source === "local") return src.path;
  const parts = src.source === "npm" ? [src.package] : [src.url];
  for (const key of src.source === "npm"
    ? ["version", "registry"]
    : ["path", "ref", "sha"]) {
    const value = (src as Record<string, string>)[key];
    if (value) parts.push(key + " `" + value + "`");
  }
  return parts.join(", ");
}
function errors(
  items: { marketplaceName: string; path: string; message: string }[],
) {
  if (items.length)
    throw Error(
      "failed to load marketplace(s):\n" +
        items
          .map(
            (x) =>
              "- `" + x.marketplaceName + "` at " + x.path + ": " + x.message,
          )
          .join("\n"),
    );
}
export async function plugin(
  args: Args,
  c: Settings,
  system: System,
  signal: AbortSignal,
) {
  const { route, v } = args;
  const value = args.words.at(-1)!;
  const manager = new Catalog(system, c, args.init, signal);
  const render = (data: unknown, output: string) =>
    v.json ? JSON.stringify(data, null, 2) : safe(output);
  switch (route) {
    case "plugin add": {
      const result = await manager.install(
        pluginSelection(value, v.marketplace).pluginId,
      );
      return render(
        result,
        "Added plugin `" +
          result.name +
          "` from marketplace `" +
          result.marketplaceName +
          "`.\nInstalled plugin root: " +
          result.installedPath,
      );
    }
    case "plugin remove": {
      const result = await manager.remove(
        pluginSelection(value, v.marketplace).pluginId,
      );
      return render(
        result,
        "Removed plugin `" +
          result.name +
          "` from marketplace `" +
          result.marketplaceName +
          "`.",
      );
    }
    case "plugin marketplace add": {
      const result = await manager.addMarket(value, v.ref, v.sparse);
      const src =
        (await manager.markets(result.marketplaceName)).markets[0]?.source
          ?.source ?? value;
      const title = result.alreadyAdded
        ? "Marketplace `" + result.marketplaceName + "` is already added from "
        : "Added marketplace `" + result.marketplaceName + "` from ";
      return render(
        result,
        title + src + ".\nInstalled marketplace root: " + result.installedRoot,
      );
    }
    case "plugin marketplace remove": {
      const result = await manager.removeMarket(value);
      return render(
        result,
        "Removed marketplace `" +
          result.marketplaceName +
          "`." +
          (result.installedRoot
            ? "\nRemoved installed marketplace root: " + result.installedRoot
            : ""),
      );
    }
    case "plugin marketplace list": {
      const result = await manager.markets();
      errors(result.errors);
      const marketplaces = result.markets.map((m) => ({
        name: m.name,
        root: m.root,
        marketplaceSource: marketplaceSource(m),
      }));
      return render(
        { marketplaces },
        marketplaces.length
          ? table([
              ["MARKETPLACE", "ROOT"],
              ...marketplaces.map((m) => [m.name, m.root]),
            ])
          : "No plugin marketplaces in scope.",
      );
    }
    case "plugin marketplace upgrade": {
      const name = args.words[2];
      const result = await manager.upgrade(name);
      if (result.errors.length)
        throw Error(
          result.errors
            .map(
              (e) =>
                "Failed to upgrade marketplace `" +
                e.marketplaceName +
                "`: " +
                e.message,
            )
            .join("\n") +
            "\n" +
            result.errors.length +
            " upgrade failure(s) occurred.",
        );
      const roots = result.upgradedRoots;
      const title = !result.selectedMarketplaces.length
        ? "No configured Git marketplaces to upgrade."
        : !roots.length
          ? name
            ? "Marketplace `" + name + "` is already up to date."
            : "All configured Git marketplaces are already up to date."
          : name
            ? "Upgraded marketplace `" +
              name +
              "` to the latest configured revision."
            : "Upgraded " + roots.length + " marketplace(s).";
      return render(
        result,
        [
          title,
          ...roots.map((root) => "Installed marketplace root: " + root),
        ].join("\n"),
      );
    }
    case "plugin list": {
      const { catalogs, errors: issues } = await manager.list(v.marketplace);
      errors(issues);
      const entries = catalogs.flatMap((c) => c.plugins.map((p) => p.row));
      const data = {
        installed: entries.filter((p) => p.installed),
        available: v.available ? entries.filter((p) => !p.installed) : [],
      };
      if (!catalogs.length)
        return render(
          data,
          v.marketplace
            ? "No plugins found in marketplace `" + v.marketplace + "`."
            : "No marketplace plugins found.",
        );
      return render(
        data,
        catalogs
          .map(
            ({ market, plugins }) =>
              "Marketplace `" +
              market.name +
              "`\n" +
              market.path +
              "\n\n" +
              table([
                ["PLUGIN", "STATUS", "VERSION", "SOURCE"],
                ...plugins.map(({ row: p }) => [
                  p.pluginId,
                  !p.installed
                    ? "not installed"
                    : p.enabled
                      ? "installed, enabled"
                      : "installed, disabled",
                  p.installed ? (p.version ?? "") : "",
                  describe(p.source),
                ]),
              ]),
          )
          .join("\n\n"),
      );
    }
    default:
      throw Error("invalid plugin operation");
  }
}
