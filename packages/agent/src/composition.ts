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
  realpath,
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

interface OrderedPatch {
  id: string;
  target: string;
  operation: "replace" | "extend" | "observe";
  plugin: string;
  before?: string;
  after?: string;
}

export interface BundleLayer {
  id: string;
  order: number;
  enabled: boolean;
  source: BundleSource;
  capabilities: string[];
  entry?: string;
  before?: string;
  after?: string;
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
const byteCompare = (a: string, b: string) =>
  Buffer.compare(Buffer.from(a), Buffer.from(b));

function source(value: unknown): BundleSource {
  if (!value || typeof value !== "object") throw Error("invalid bundle source");
  const raw = value as Record<string, unknown>;
  switch (raw.type) {
    case "npm":
      if (
        typeof (raw.package ?? raw.name) !== "string" ||
        !/^(@[\w.-]+\/)?[\w.-]+$/.test(String(raw.package ?? raw.name)) ||
        typeof raw.version !== "string" ||
        !/^[\w.+-]+$/.test(raw.version) ||
        typeof raw.integrity !== "string" ||
        !/^sha256-[A-Za-z0-9+/=_-]+$/.test(raw.integrity)
      )
        throw Error(
          "npm bundle sources require an exact package version and sha256 integrity",
        );
      return {
        type: "npm",
        package: String(raw.package ?? raw.name),
        version: raw.version,
        ...(typeof raw.registry === "string" ? { registry: raw.registry } : {}),
        integrity: raw.integrity,
      };
    case "git":
      if (
        typeof raw.url !== "string" ||
        !/^https:\/\//.test(raw.url) ||
        typeof raw.commit !== "string" ||
        !/^[0-9a-f]{40}$/.test(raw.commit) ||
        typeof raw.integrity !== "string" ||
        !/^sha256-[A-Za-z0-9+/=_-]+$/.test(raw.integrity)
      )
        throw Error(
          "git bundle sources require an HTTPS URL, full commit and sha256 integrity",
        );
      return {
        type: "git",
        url: raw.url,
        commit: raw.commit,
        ...(typeof raw.subdir === "string" ? { subdir: raw.subdir } : {}),
        integrity: raw.integrity,
      };
    case "local":
      if (typeof raw.path !== "string" || !isAbsolute(raw.path))
        throw Error("local bundle sources require an absolute path");
      return { type: "local", path: resolve(raw.path) };
    default:
      throw Error("unsupported bundle source");
  }
}

function patches(value: unknown): Record<string, unknown> | undefined {
  if (value == null) return undefined;
  if (!value || typeof value !== "object" || Array.isArray(value))
    throw Error("profile patch must be an object");
  const raw = value as Record<string, unknown>;
  if (raw.patches == null) return { ...raw };
  if (!Array.isArray(raw.patches) || raw.patches.length > 256)
    throw Error("profile patches must be an array");
  const items = raw.patches.map((item): OrderedPatch => {
    if (!item || typeof item !== "object" || Array.isArray(item))
      throw Error("invalid profile patch");
    const patch = item as Record<string, unknown>;
    const operation = patch.operation;
    if (
      operation !== "replace" &&
      operation !== "extend" &&
      operation !== "observe"
    )
      throw Error("invalid profile patch operation");
    return {
      id: identifier(patch.id, "patch id"),
      target: identifier(patch.target, "patch target"),
      operation,
      plugin: identifier(patch.plugin, "patch plugin"),
      ...(patch.before == null
        ? {}
        : { before: identifier(patch.before, "patch before") }),
      ...(patch.after == null
        ? {}
        : { after: identifier(patch.after, "patch after") }),
    };
  });
  return { ...raw, patches: items };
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
    ...(raw.patch == null ? {} : { patch: patches(raw.patch)! }),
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
        ...(layer.before == null
          ? {}
          : { before: identifier(layer.before, "layer before") }),
        ...(layer.after == null
          ? {}
          : { after: identifier(layer.after, "layer after") }),
      };
    }),
  };
}

async function readJson(path: string) {
  return JSON.parse(await readFile(path, "utf8")) as unknown;
}

async function digest(root: string) {
  const rootStatus = await lstat(root);
  if (
    !rootStatus.isDirectory() ||
    rootStatus.isSymbolicLink() ||
    (await realpath(root)) !== root
  )
    throw Error("bundle root must be a regular directory");
  const hash = createHash("sha256");
  const manifestPath = join(root, "bundle.json");
  const manifest = await readFile(manifestPath);
  hash.update(manifest);
  const raw = JSON.parse(manifest.toString("utf8")) as Record<string, unknown>;
  if (Array.isArray(raw.files)) {
    const files = raw.files
      .map((item) => {
        if (!item || typeof item !== "object")
          throw Error("invalid bundle file entry");
        const file = item as Record<string, unknown>;
        if (typeof file.path !== "string" || typeof file.sha256 !== "string")
          throw Error("bundle files require path and sha256");
        return file;
      })
      .sort((a, b) => byteCompare(String(a.path), String(b.path)));
    const paths = new Set<string>();
    for (const file of files) {
      const filePath = String(file.path);
      const expected = String(file.sha256);
      if (paths.has(filePath))
        throw Error("duplicate bundle file entry: " + filePath);
      paths.add(filePath);
      const path = resolve(root, filePath);
      if (!path.startsWith(root + "/"))
        throw Error("bundle file escapes its root");
      const status = await lstat(path);
      if (
        !status.isFile() ||
        status.isSymbolicLink() ||
        (await realpath(path)) !== path
      )
        throw Error("bundle files cannot be symlinks");
      const actual = createHash("sha256")
        .update(await readFile(path))
        .digest("hex");
      if (actual !== expected)
        throw Error(`bundle file checksum mismatch: ${filePath}`);
      hash.update(`${filePath}\0${actual}\n`);
    }
  }
  return hash.digest("hex");
}

function integrityMatches(source: BundleSource, digestValue: string) {
  if (source.type === "local") return true;
  const expected = (source.integrity ?? "")
    .slice("sha256-".length)
    .replaceAll("-", "+")
    .replaceAll("_", "/");
  if (/^[0-9a-f]{64}$/i.test(expected))
    return expected.toLowerCase() === digestValue;
  const encoded = Buffer.from(digestValue, "hex").toString("base64");
  return expected.replace(/=+$/, "") === encoded.replace(/=+$/, "");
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

const seamTargets = new Set([
  "llm",
  "sessions",
  "systemPrompt",
  "tools",
  "agents",
  "agentLoop",
  "approvals",
  "ui",
]);

function validatePatchGraph(profile: ProfileManifest, bundleIds: Set<string>) {
  const entries = profile.patch?.patches;
  if (!Array.isArray(entries)) return;
  const ids = new Set<string>();
  for (const item of entries) {
    const patch = item as Partial<OrderedPatch>;
    if (ids.has(patch.id!)) throw Error("duplicate profile patch " + patch.id);
    ids.add(patch.id!);
    if (!seamTargets.has(patch.target!))
      throw Error("unknown profile patch target " + patch.target);
    if (patch.plugin !== "codex.defaults" && !bundleIds.has(patch.plugin!))
      throw Error("profile patch references unknown bundle " + patch.plugin);
    if (patch.before === patch.id || patch.after === patch.id)
      throw Error("profile patch cannot depend on itself");
    if (
      patch.before &&
      !entries.some((x) => (x as OrderedPatch).id === patch.before)
    )
      throw Error(
        "profile patch references unknown predecessor " + patch.before,
      );
    if (
      patch.after &&
      !entries.some((x) => (x as OrderedPatch).id === patch.after)
    )
      throw Error("profile patch references unknown dependency " + patch.after);
  }
  const edges = new Map<string, Set<string>>(
    entries.map((item) => [(item as OrderedPatch).id, new Set<string>()]),
  );
  const incoming = new Map<string, number>(
    entries.map((item) => [(item as OrderedPatch).id, 0]),
  );
  for (const item of entries as OrderedPatch[]) {
    if (item.before) {
      edges.get(item.id)!.add(item.before);
      incoming.set(item.before, incoming.get(item.before)! + 1);
    }
    if (item.after) {
      edges.get(item.after)!.add(item.id);
      incoming.set(item.id, incoming.get(item.id)! + 1);
    }
  }
  const queue = [...incoming.entries()]
    .filter(([, count]) => count === 0)
    .map(([id]) => id)
    .sort(byteCompare);
  let visited = 0;
  while (queue.length) {
    const id = queue.shift()!;
    visited++;
    for (const next of edges.get(id) ?? []) {
      const count = incoming.get(next)! - 1;
      incoming.set(next, count);
      if (count === 0) queue.push(next);
    }
    queue.sort(byteCompare);
  }
  if (visited !== entries.length)
    throw Error("profile patch ordering contains a cycle");
}

function orderedLayers(layers: BundleLayer[]) {
  const enabled = layers.filter((layer) => layer.enabled);
  const byId = new Map<string, BundleLayer>();
  for (const layer of enabled) {
    if (byId.has(layer.id)) throw Error("duplicate bundle layer " + layer.id);
    byId.set(layer.id, layer);
  }
  const edges = new Map<string, Set<string>>(
    enabled.map((layer) => [layer.id, new Set<string>()]),
  );
  const incoming = new Map<string, number>(
    enabled.map((layer) => [layer.id, 0]),
  );
  for (const layer of enabled) {
    if (layer.before) {
      if (!byId.has(layer.before))
        throw Error("unknown layer predecessor " + layer.before);
      edges.get(layer.id)!.add(layer.before);
      incoming.set(layer.before, incoming.get(layer.before)! + 1);
    }
    if (layer.after) {
      if (!byId.has(layer.after))
        throw Error("unknown layer dependency " + layer.after);
      edges.get(layer.after)!.add(layer.id);
      incoming.set(layer.id, incoming.get(layer.id)! + 1);
    }
  }
  const queue = enabled
    .filter((layer) => incoming.get(layer.id) === 0)
    .sort((a, b) => a.order - b.order || byteCompare(a.id, b.id))
    .map((layer) => layer.id);
  const result: BundleLayer[] = [];
  while (queue.length) {
    const id = queue.shift()!;
    result.push(byId.get(id)!);
    for (const next of edges.get(id) ?? []) {
      const count = incoming.get(next)! - 1;
      incoming.set(next, count);
      if (count === 0) queue.push(next);
    }
    queue.sort((a, b) => {
      const left = byId.get(a)!;
      const right = byId.get(b)!;
      return left.order - right.order || byteCompare(left.id, right.id);
    });
  }
  if (result.length !== enabled.length)
    throw Error("bundle layer ordering contains a cycle");
  return result;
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
        pkg.patch = patches({
          ...pkg.patch,
          ...(patch as Record<string, unknown>),
        });
    } catch (error) {
      if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
    }
    return pkg;
  }

  private async resolveManifest(
    profile: ProfileManifest,
  ): Promise<ResolvedBundle[]> {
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
      const digestValue = await digest(root);
      if (!integrityMatches(ref.source, digestValue))
        throw Error(`bundle source integrity mismatch for ${ref.id}`);
      result.push({ ref, root, manifest, digest: digestValue });
    }
    validatePatchGraph(profile, new Set(result.map((bundle) => bundle.ref.id)));
    return result;
  }

  async resolve(): Promise<ResolvedBundle[]> {
    return this.resolveManifest(await this.profile());
  }

  async validate(profile: ProfileManifest) {
    await this.resolveManifest(parseProfile(profile));
  }

  async layers(): Promise<BundleLayer[]> {
    const bundles = await this.resolve();
    return orderedLayers(
      bundles.flatMap((bundle) =>
        bundle.manifest.layers.map((layer) => ({
          ...layer,
          source: { type: "local", path: bundle.root } as BundleSource,
        })),
      ),
    );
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
      const layers = orderedLayers(
        bundles.flatMap((bundle) =>
          bundle.manifest.layers.map((layer) => ({
            ...layer,
            source: { type: "local", path: bundle.root } as BundleSource,
            entry: layer.entry ?? bundle.manifest.entry,
          })),
        ),
      );
      for (const layer of layers) {
        const root =
          layer.source.type === "local" ? layer.source.path : undefined;
        const bundle = bundles.find((candidate) => candidate.root === root);
        if (!bundle) throw Error("bundle layer has no owning bundle");
        const entry = layer.entry ?? bundle.manifest.entry;
        if (!entry) continue;
        const path = resolve(bundle.root, entry);
        if (!path.startsWith(bundle.root + "/"))
          throw Error("bundle entry escapes its root");
        const entryStat = await lstat(path);
        if (
          !entryStat.isFile() ||
          entryStat.isSymbolicLink() ||
          (await realpath(path)) !== path
        )
          throw Error("bundle entry must be a regular file");
        await target.load(path);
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
    validate?: (profile: ProfileManifest) => void | Promise<void>,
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
      await validate?.(next);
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
  async validate(name: string, profile: ProfileManifest) {
    return new RuntimeComposition(
      this.profilePath(name),
      this.codexVersion,
    ).validate(profile);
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
