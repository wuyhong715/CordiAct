import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { constants } from "node:fs";
import { chmod, mkdir, open, readFile } from "node:fs/promises";
import { basename, extname, normalize, relative, resolve } from "node:path";
import type {
  IncomingHttpHeaders,
  IncomingMessage,
  ServerResponse,
} from "node:http";

const MIME: Record<string, string> = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
};

async function privateToken(path: string) {
  await mkdir(resolve(path, ".."), { recursive: true, mode: 0o700 });
  try {
    const value = (await readFile(path, "utf8")).trim();
    if (/^[A-Za-z0-9_-]{43}$/.test(value)) return value;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "ENOENT") throw error;
  }
  const value = randomBytes(32).toString("base64url");
  const fd = await open(
    path,
    constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL,
    0o600,
  );
  try {
    await fd.writeFile(value + "\n");
    await fd.sync();
  } finally {
    await fd.close();
  }
  await chmod(path, 0o600);
  return value;
}

function tokenFrom(
  headers: IncomingHttpHeaders,
  url: URL,
  allowQuery: boolean,
) {
  const auth = headers.authorization;
  if (auth?.startsWith("Bearer ")) return auth.slice(7);
  const cookie = headers.cookie?.match(/(?:^|;\s*)cordiact_token=([^;]+)/)?.[1];
  return cookie ?? (allowQuery ? url.searchParams.get("token") : null) ?? "";
}

export class WebHost {
  readonly root: string;
  readonly tokenPath: string;
  readonly token: string;
  readonly origins: ReadonlySet<string>;
  private constructor(
    root: string,
    tokenPath: string,
    token: string,
    origins: ReadonlySet<string>,
  ) {
    this.root = resolve(root);
    this.tokenPath = tokenPath;
    this.token = token;
    this.origins = origins;
  }
  static async open(root: string, tokenPath: string, origins: string[] = []) {
    return new WebHost(
      root,
      tokenPath,
      await privateToken(tokenPath),
      new Set(origins),
    );
  }
  authorize(headers: IncomingHttpHeaders, rawUrl = "/", allowQuery = true) {
    const url = new URL(rawUrl, "http://127.0.0.1");
    const supplied = tokenFrom(headers, url, allowQuery);
    const a = Buffer.from(supplied);
    const b = Buffer.from(this.token);
    return a.length === b.length && timingSafeEqual(a, b);
  }
  originAllowed(origin: string | undefined) {
    return !origin || this.origins.has(origin);
  }
  allowOrigin(origin: string) {
    (this.origins as Set<string>).add(origin);
  }
  async request(req: IncomingMessage, res: ServerResponse) {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");
    if (url.pathname === "/healthz" || url.pathname === "/readyz") {
      res.statusCode = 200;
      res.end("ok");
      return true;
    }
    if (!this.originAllowed(req.headers.origin)) {
      res.statusCode = 403;
      res.end();
      return true;
    }
    if (!this.authorize(req.headers, req.url)) {
      res.statusCode = 401;
      res.setHeader("WWW-Authenticate", "Bearer");
      res.end();
      return true;
    }
    const requested = decodeURIComponent(
      url.pathname === "/" ? "/index.html" : url.pathname,
    );
    const path = resolve(this.root, "." + normalize(requested));
    const rel = relative(this.root, path);
    if (rel.startsWith("..") || normalize(rel).startsWith("..")) {
      res.statusCode = 404;
      res.end();
      return true;
    }
    const body = await readFile(path).catch(() => undefined);
    if (!body) {
      res.statusCode = 404;
      res.end();
      return true;
    }
    res.statusCode = 200;
    res.setHeader(
      "Content-Type",
      MIME[extname(basename(path))] ?? "application/octet-stream",
    );
    res.setHeader(
      "Cache-Control",
      path.endsWith("index.html")
        ? "no-store"
        : "public, max-age=31536000, immutable",
    );
    if (url.searchParams.has("token"))
      res.setHeader(
        "Set-Cookie",
        `cordiact_token=${this.token}; HttpOnly; SameSite=Strict; Path=/`,
      );
    res.end(body);
    return true;
  }
  static digest(value: string) {
    return createHash("sha256").update(value).digest("hex");
  }
}
