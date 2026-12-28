import { createHash, randomUUID } from "node:crypto";
import {
  access,
  lstat,
  mkdir,
  open,
  readFile,
  rename,
  rm,
  unlink,
  writeFile,
} from "node:fs/promises";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { parse as parseYaml } from "yaml";

/** The fixed Codex compatibility surface exposed by the Rust kernel. */
export interface CompositionTarget {
  provide(service: string, provider: unknown): void;
  tools(id: string, factory: unknown): void;
  load(path: string): Promise<void>;
}

export type BundleSource =
  | {
      type: "npm";
      package: string;
      version: string;
      registry?: string;
      integrity?: string;
    }
  | {
      type: "git";
      url: string;
      commit: string;
      subdir?: string;
      integrity?: string;
    }
  | { type: "local"; path: string };

export interface BundleRef {
  id: string;
  source: BundleSource;
  enabled?: boolean;
}

export interface ProfileManifest {
  format: 1 | "cordiact.profile/v1";
  name: string;
  codex: string;
  bundles: BundleRef[];
  patch?: Record<string, unknown>;
}

export interface BundleLayer {
  id: string;
  order: number;
  enabled: boolean;
  source: BundleSource;
  capabilities: string[];
  entry?: string;
}

export interface BundleManifest {
  format: 1 | "cordiact.bundle/v1";
  id: string;
  version: string;
  compatibleCodex: string;
  layers: BundleLayer[];
  entry?: string;
}

export interface ResolvedBundle {
  ref: BundleRef;
  root: string;
  manifest: BundleManifest;
  digest: string;
}

export type CompositionStatus =
  | { status: "applied"; profile: string; digest: string }
  | { status: "restart-required"; reason: string; changed: string[] }
  | { status: "failed"; reason: string; restored: boolean };

const identifier = (value: unknown, field: string) => {
  if (typeof value !== "string" || !/^[a-z][a-z0-9._-]{0,127}$/.test(value))
    throw Error(`invalid ${field}`);
  return value;
};

function source(value: unknown): BundleSource {
  if (!value || typeof value !== "object") throw Error("invalid bundle source");
  const raw = value as Record<string, unknown>;
  switch (raw.type) {
    case "npm":
      if (
        typeof (raw.package ?? raw.name) !== "string" ||
        !/^(@[\w.-]+\/)?[\w.-]+$/.test(String(raw.package ?? raw.name)) ||
        typeof raw.version !== "string" ||
        !/^[\w.+-]+$/.test(raw.version)
      )
        throw Error("npm bundle sources require an exact package version");
      return {
        type: "npm",
        package: String(raw.package ?? raw.name),
        version: raw.version,
        ...(typeof raw.registry === "string" ? { registry: raw.registry } : {}),
        ...(typeof raw.integrity === "string"
          ? { integrity: raw.integrity }
          : {}),
      };
    case "git":
      if (
        typeof raw.url !== "string" ||
        !/^https:\/\//.test(raw.url) ||
        typeof raw.commit !== "string" ||
        !/^[0-9a-f]{40}$/.test(raw.commit)
      )
        throw Error("git bundle sources require an HTTPS URL and full commit");
      return {
        type: "git",
        url: raw.url,
        commit: raw.commit,
        ...(typeof raw.subdir === "string" ? { subdir: raw.subdir } : {}),
        ...(typeof raw.integrity === "string"
          ? { integrity: raw.integrity }
          : {}),
      };
    case "local":
      if (typeof raw.path !== "string" || !isAbsolute(raw.path))
        throw Error("local bundle sources require an absolute path");
      return { type: "local", path: resolve(raw.path) };
    default:
      throw Error("unsupported bundle source");
  }
}

export function parseProfile(value: unknown): ProfileManifest {
  if (!value || typeof value !== "object")
    throw Error("invalid profile manifest");
  const raw = value as Record<string, unknown>;
  if (raw.format !== 1 && raw.format !== "cordiact.profile/v1")
    throw Error("unsupported profile format");
  const bundles = raw.bundles;
  if (!Array.isArray(bundles) || bundles.length > 256)
    throw Error("profile bundles must be an array");
  return {
    format: raw.format as 1 | "cordiact.profile/v1",
    name: identifier(raw.name, "profile name"),
    codex: typeof raw.codex === "string" ? raw.codex : "*",
    bundles: bundles.map((item) => {
      if (!item || typeof item !== "object") throw Error("invalid bundle ref");
      const ref = item as Record<string, unknown>;
      return {
        id: identifier(ref.id, "bundle id"),
        source: source(ref.source),
        enabled: ref.enabled !== false,
      };
    }),
    ...(raw.patch && typeof raw.patch === "object" && !Array.isArray(raw.patch)
      ? { patch: raw.patch as Record<string, unknown> }
      : {}),
  };
}

export function parseBundle(value: unknown): BundleManifest {
  if (!value || typeof value !== "object")
    throw Error("invalid bundle manifest");
  const raw = value as Record<string, unknown>;
  if (raw.format !== 1 && raw.format !== "cordiact.bundle/v1")
    throw Error("unsupported bundle format");
  if (typeof raw.version !== "string" || !/^[\w.+-]+$/.test(raw.version))
    throw Error("invalid bundle version");
  const layers = Array.isArray(raw.layers)
    ? raw.layers
    : [
        {
          id: `${String(raw.id)}.default`,
          order: 0,
          enabled: true,
          entry: raw.entry,
          capabilities: raw.capabilities,
          source: raw.source,
        },
      ];
  if (!Array.isArray(layers) || layers.length > 256)
    throw Error("bundle layers must be an array");
  return {
    format: raw.format as 1 | "cordiact.bundle/v1",
    id: identifier(raw.id, "bundle id"),
    version: String(raw.version),
    compatibleCodex:
      typeof raw.compatibleCodex === "string"
        ? raw.compatibleCodex
        : raw.compatibility && typeof raw.compatibility === "object"
          ? typeof (raw.compatibility as Record<string, unknown>).cordex ===
            "string"
            ? String((raw.compatibility as Record<string, unknown>).cordex)
            : "*"
          : "*",
    entry: typeof raw.entry === "string" ? raw.entry : undefined,
    layers: layers.map((item, index) => {
      if (!item || typeof item !== "object")
        throw Error("invalid bundle layer");
      const layer = item as Record<string, unknown>;
      const capabilities = layer.capabilities;
      return {
        id: identifier(layer.id ?? `${raw.id}.${index}`, "layer id"),
        order: typeof layer.order === "number" ? layer.order : index,
        enabled: layer.enabled !== false,
        source: source(layer.source ?? { type: "local", path: "/" }),
        capabilities:
          Array.isArray(capabilities) &&
          capabilities.every((x) => typeof x === "string")
            ? [...new Set(capabilities)]
            : [],
        entry: typeof layer.entry === "string" ? layer.entry : undefined,
      };
    }),
  };
}

async function readJson(path: string) {
  return JSON.parse(await readFile(path, "utf8")) as unknown;
}

async function digest(root: string) {
  const hash = createHash("sha256");
  const manifestPath = join(root, "bundle.json");
  const manifest = await readFile(manifestPath);
  hash.update(manifest);
  const raw = JSON.parse(manifest.toString("utf8")) as Record<string, unknown>;
  if (Array.isArray(raw.files)) {
    for (const item of raw.files) {
      if (!item || typeof item !== "object")
        throw Error("invalid bundle file entry");
      const file = item as Record<string, unknown>;
      if (typeof file.path !== "string" || typeof file.sha256 !== "string")
        throw Error("bundle files require path and sha256");
      const path = resolve(root, file.path);
      if (!path.startsWith(root + "/"))
        throw Error("bundle file escapes its root");
      const status = await lstat(path);
      if (!status.isFile() || status.isSymbolicLink())
        throw Error("bundle files cannot be symlinks");
      const actual = createHash("sha256")
        .update(await readFile(path))
        .digest("hex");
      if (actual !== file.sha256)
        throw Error(`bundle file checksum mismatch: ${file.path}`);
      hash.update(`${file.path}\0${actual}\n`);
    }
  }
  return hash.digest("hex");
}

async function atomicJson(path: string, value: unknown) {
  await mkdir(dirname(path), { recursive: true, mode: 0o700 });
  const temp = `${path}.${process.pid}.${randomUUID()}.tmp`;
  await writeFile(temp, JSON.stringify(value, null, 2) + "\n", {
    mode: 0o600,
    flag: "wx",
  });
  await rename(temp, path);
}

/**
 * Loads and applies ordered profile layers. The class owns only composition
 * metadata. Rust remains the authority for sandbox, credentials and storage.
 */
export class RuntimeComposition {
  readonly profileDir: string;
  readonly codexVersion: string;
  constructor(profileDir: string, codexVersion: string) {
    this.profileDir = resolve(profileDir);
    this.codexVersion = codexVersion;
  }

  async profile(): Promise<ProfileManifest> {
    const packagePath = join(this.profileDir, "package.json");
    const patchPath = join(this.profileDir, "cordis.patch.yml");
    const pkg = parseProfile(await readJson(packagePath));
    try {
      const patch = parseYaml(await readFile(patchPath, "utf8")) as unknown;
      if (patch && typeof patch === "object" && !Array.isArray(patch))
        pkg.patch = { ...pkg.patch, ...(patch as Record<string, unknown>) };
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    }
    return pkg;
  }

  async resolve(): Promise<ResolvedBundle[]> {
    const profile = await this.profile();
    if (!compatible(profile.codex, this.codexVersion))
      throw Error(
        `profile ${profile.name} is incompatible with Codex ${this.codexVersion}`,
      );
    const result: ResolvedBundle[] = [];
    for (const ref of profile.bundles) {
      if (ref.enabled === false) continue;
      const root =
        ref.source.type === "local"
          ? ref.source.path
          : join(this.profileDir, "bundles", ref.id);
      const manifest = parseBundle(await readJson(join(root, "bundle.json")));
      if (manifest.id !== ref.id)
        throw Error(`bundle id mismatch for ${ref.id}`);
      if (!compatible(manifest.compatibleCodex, this.codexVersion))
        throw Error(
          `bundle ${ref.id} is incompatible with Codex ${this.codexVersion}`,
        );
      result.push({ ref, root, manifest, digest: await digest(root) });
    }
    return result;
  }

  async layers(): Promise<BundleLayer[]> {
    const bundles = await this.resolve();
    return bundles
      .flatMap((bundle) =>
        bundle.manifest.layers
          .filter((layer) => layer.enabled)
          .map((layer) => ({
            ...layer,
            source: { type: "local", path: bundle.root } as BundleSource,
          })),
      )
      .sort((a, b) => a.order - b.order || a.id.localeCompare(b.id));
  }

  async apply(target: CompositionTarget): Promise<CompositionStatus> {
    const profile = await this.profile();
    const bundles = await this.resolve();
    const changed = bundles.filter((x) =>
      x.manifest.layers.some((l) =>
        l.capabilities.some((c) =>
          ["rust", "sandbox", "credentials", "storage"].includes(c),
        ),
      ),
    );
    if (changed.length)
      return {
        status: "restart-required",
        reason: "Rust-owned capability changed",
        changed: changed.map((x) => x.ref.id),
      };
    try {
      for (const bundle of bundles) {
        for (const layer of [...bundle.manifest.layers]
          .filter((x) => x.enabled)
          .sort((a, b) => a.order - b.order || a.id.localeCompare(b.id))) {
          const entry = layer.entry ?? bundle.manifest.entry;
          if (!entry) continue;
          const path = resolve(bundle.root, entry);
          if (!path.startsWith(bundle.root + "/"))
            throw Error("bundle entry escapes its root");
          const entryStat = await lstat(path);
          if (!entryStat.isFile() || entryStat.isSymbolicLink())
            throw Error("bundle entry must be a regular file");
          await target.load(path);
        }
      }
      return {
        status: "applied",
        profile: profile.name,
        digest: createHash("sha256")
          .update(JSON.stringify(bundles.map((x) => x.digest)))
          .digest("hex"),
      };
    } catch (error) {
      return {
        status: "failed",
        reason: error instanceof Error ? error.message : String(error),
        restored: true,
      };
    }
  }
}

function compatible(range: string, version: string) {
  if (range === "*" || range === version) return true;
  const major = /^([0-9]+)/.exec(version)?.[1];
  return !!major && (range === `${major}.x` || range === `^${major}`);
}

export interface ProfileTransactionResult {
  operationId: string;
  status: "committed" | "rolled-back";
  profile: ProfileManifest;
  reason?: string;
}

/** Atomic profile edits shared by CLI and the local Web host. */
export class ProfileStore {
  constructor(
    readonly root: string,
    readonly codexVersion: string,
  ) {}
  private profilePath(name: string) {
    identifier(name, "profile name");
    return join(this.root, "profiles", name);
  }
  async read(name: string) {
    return new RuntimeComposition(
      this.profilePath(name),
      this.codexVersion,
    ).profile();
  }
  async transact(
    name: string,
    edit: (
      profile: ProfileManifest,
    ) => ProfileManifest | Promise<ProfileManifest>,
  ) {
    const dir = this.profilePath(name);
    await mkdir(dir, { recursive: true, mode: 0o700 });
    const lockPath = join(dir, ".transaction.lock");
    let lock: Awaited<ReturnType<typeof open>> | undefined;
    const deadline = Date.now() + 2000;
    while (!lock) {
      try {
        lock = await open(lockPath, "wx", 0o600);
      } catch (error) {
        if (
          (error as NodeJS.ErrnoException).code !== "EEXIST" ||
          Date.now() >= deadline
        )
          throw error;
        await new Promise((resolvePromise) => setTimeout(resolvePromise, 25));
      }
    }
    const path = join(dir, "package.json");
    const previous = await readJson(path).catch(() => ({
      format: 1,
      name,
      codex: this.codexVersion,
      bundles: [],
    }));
    const operationId = randomUUID();
    try {
      const next = parseProfile(await edit(parseProfile(previous)));
      await atomicJson(path, next);
      return {
        operationId,
        status: "committed",
        profile: next,
      } satisfies ProfileTransactionResult;
    } catch (error) {
      await atomicJson(path, previous).catch(() => undefined);
      return {
        operationId,
        status: "rolled-back",
        profile: parseProfile(previous),
        reason: error instanceof Error ? error.message : String(error),
      } satisfies ProfileTransactionResult;
    } finally {
      await lock.close().catch(() => undefined);
      await unlink(lockPath).catch(() => undefined);
    }
  }
  async remove(name: string) {
    await rm(this.profilePath(name), { recursive: true, force: true });
  }
  async exists(name: string) {
    return access(this.profilePath(name)).then(
      () => true,
      () => false,
    );
  }
}
