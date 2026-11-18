/**
 * Backend of the in-app explorer. One code path for every machine: each source is a WebDAV
 * driver. "This computer" calls the DAV handler in process (same drives, same server-lock
 * rules), a linked machine is called over the network with its stored pair token.
 */
import fs from "node:fs";
import http from "node:http";
import https from "node:https";
import { Readable, Transform } from "node:stream";
import { pipeline } from "node:stream/promises";
import { handleDav } from "./linked-dav.mjs";
import {
  baseName,
  describeFailure,
  encodeDavPath,
  joinDavPath,
  normalizeDavPath,
  parentDavPath,
  parseMultistatus,
  uniqueName,
} from "./explorer-dav.mjs";

export const SELF_ID = "self";

type Body = Readable | ReadableStream | Uint8Array | string | null | undefined;
export type DriverRequest = {
  headers?: Record<string, string>;
  body?: Body;
  /** Another virtual path, for COPY and MOVE. */
  destination?: string;
  timeoutMs?: number;
};
export type Driver = {
  id: string;
  name: string;
  phone?: boolean;
  /** Path prefix the host puts in hrefs: "/dav" on a computer, "" on a phone. */
  prefix: string;
  request: (method: string, davPath: string, opts?: DriverRequest) => Promise<Response>;
};

function toNode(body: Body): Readable | Buffer | null {
  if (body == null) return null;
  if (typeof body === "string") return Buffer.from(body);
  if (body instanceof Uint8Array) return Buffer.from(body);
  if (body instanceof Readable) return body;
  return Readable.fromWeb(body as never);
}

export async function loadFullAccess() {
  const { listEnabledDrives } = await import("./drive-access.server");
  const lock = await import("./server-lock.server");
  const policy = lock.readServerLock();
  const drives = await listEnabledDrives();
  const roots = drives
    .filter((drive) => lock.isPathAllowedByRoots(drive.path, policy.allowedRoots))
    .map((drive) => ({ path: drive.path, name: drive.label || drive.id }));
  return {
    roots,
    policy: {
      allowUpload: policy.allowUpload,
      allowDelete: policy.allowDelete,
      allowRename: policy.allowRename,
      allowCreateFolder: policy.allowCreateFolder,
    },
  };
}

type DavResult = {
  status: number;
  headers: Record<string, string>;
  body?: unknown;
  perform?: () => Promise<DavResult>;
  writeTo?: string;
  filePath?: string;
  fileStart?: number;
  fileEnd?: number;
};

/** Turn a DAV handler result into a Response: stream files out, stream uploads to disk. */
export async function davResultToResponse(first: DavResult, reqBody?: Body, onProgress?: (bytes: number) => void): Promise<Response> {
  let result = first;
  if (typeof result.perform === "function") {
    try {
      result = await result.perform();
    } catch {
      result = { status: 500, headers: { "content-type": "text/plain" }, body: Buffer.from("Could not finish that.") };
    }
  }
  if (result.writeTo) {
    const target = String(result.writeTo);
    const temp = `${target}.drivebay-part`;
    const source = toNode(reqBody);
    try {
      if (source && !(source instanceof Buffer)) {
        const counter = new Transform({
          transform(chunk, _enc, cb) {
            onProgress?.(chunk.length);
            cb(null, chunk);
          },
        });
        await pipeline(source, counter, fs.createWriteStream(temp));
      } else {
        await fs.promises.writeFile(temp, source ?? new Uint8Array());
        onProgress?.(source ? source.length : 0);
      }
      await fs.promises.rename(temp, target);
    } catch (err) {
      await fs.promises.rm(temp, { force: true }).catch(() => {});
      const code = (err as { code?: string })?.code;
      const status = code === "ENOSPC" ? 507 : code === "EACCES" || code === "EPERM" ? 403 : 409;
      return new Response(code === "ENOSPC" ? "Out of space." : "Could not write that file.", { status, headers: { "content-type": "text/plain" } });
    }
  }
  if (result.filePath) {
    const stream = fs.createReadStream(String(result.filePath), { start: result.fileStart ?? 0, end: result.fileEnd });
    return new Response(Readable.toWeb(stream) as unknown as ReadableStream, { status: result.status, headers: result.headers });
  }
  const raw = result.body;
  const bytes = raw instanceof Uint8Array ? new Uint8Array(raw) : new TextEncoder().encode(String(raw ?? ""));
  const noBody = result.status === 204 || result.status === 205 || result.status === 304;
  return new Response(noBody ? null : bytes, { status: result.status, headers: result.headers });
}

export function localDriver(): Driver {
  return {
    id: SELF_ID,
    name: "This computer",
    prefix: "/dav",
    async request(method, davPath, opts = {}) {
      const headers: Record<string, string> = { ...(opts.headers || {}) };
      if (opts.destination) headers.destination = `/dav${encodeDavPath(opts.destination) ? "/" + encodeDavPath(opts.destination) : ""}`;
      const isPut = method === "PUT";
      const buffered = isPut ? null : toNode(opts.body);
      const result = await handleDav({
        method,
        urlPath: `/dav${encodeDavPath(davPath) ? "/" + encodeDavPath(davPath) : "/"}`,
        headers,
        body: buffered instanceof Buffer ? buffered : Buffer.alloc(0),
        pairState: { tokens: [] },
        remoteIsPrivate: true,
        directInternet: false,
        publicWrite: true,
        shares: [],
        fullAccess: await loadFullAccess(),
        serverMode: true,
        trusted: true,
      } as never);
      return davResultToResponse(result as DavResult, isPut ? opts.body : undefined);
    },
  };
}

function nodeRequest(url: URL, method: string, headers: Record<string, string>, body: Readable | Buffer | null, timeoutMs: number): Promise<Response> {
  return new Promise((resolve, reject) => {
    const lib = url.protocol === "https:" ? https : http;
    const out = { ...headers };
    if (body instanceof Buffer) out["content-length"] = String(body.length);
    else if (!body && !["GET", "HEAD", "OPTIONS"].includes(method)) out["content-length"] = "0";
    const req = lib.request(url, { method, headers: out, agent: false }, (res) => {
      req.setTimeout(0);
      const status = res.statusCode || 502;
      const hdrs = new Headers();
      for (const [key, value] of Object.entries(res.headers)) {
        if (Array.isArray(value)) for (const v of value) hdrs.append(key, v);
        else if (value != null) hdrs.set(key, String(value));
      }
      const noBody = status === 204 || status === 205 || status === 304 || method === "HEAD";
      if (noBody) {
        res.resume();
        resolve(new Response(null, { status, headers: hdrs }));
        return;
      }
      resolve(new Response(Readable.toWeb(res) as unknown as ReadableStream, { status, headers: hdrs }));
    });
    // Connect and response-header patience. A running transfer clears this once the headers arrive.
    req.setTimeout(timeoutMs, () => req.destroy(Object.assign(new Error("timeout"), { code: "ETIMEDOUT" })));
    req.on("error", reject);
    if (body instanceof Buffer) req.end(body);
    else if (body) {
      const stream = body as Readable;
      stream.on("error", (err: Error) => req.destroy(err));
      stream.pipe(req);
    } else req.end();
  });
}

type Saved = { token?: string; url?: string };
let machineCache: { at: number; machines: Array<Record<string, unknown>> } | null = null;

async function homeDir(): Promise<string> {
  const store = await import("./linked-store.mjs");
  const fromEnv = store.machineHome();
  if (fromEnv) return fromEnv;
  const settings = await import("./settings.server");
  return settings.resolveDataDir();
}

async function liveMachines(home: string): Promise<Array<Record<string, unknown>>> {
  if (machineCache && Date.now() - machineCache.at < 20_000) return machineCache.machines;
  const cloud = await import("./linked-cloud.mjs");
  try {
    const listed = await Promise.race([
      cloud.fetchMachines(home),
      new Promise<{ ok: false; machines: [] }>((resolve) => setTimeout(() => resolve({ ok: false, machines: [] }), 6000)),
    ]);
    if (listed.ok) {
      machineCache = { at: Date.now(), machines: (listed.machines || []) as Array<Record<string, unknown>> };
      return machineCache.machines;
    }
  } catch {
    /* fall back to the last list or the saved address */
  }
  return machineCache?.machines || [];
}

export type SourceInfo = { id: string; name: string; kind: "self" | "desktop" | "phone"; platform: string };

export async function listSources(includePeers: boolean): Promise<SourceInfo[]> {
  const out: SourceInfo[] = [{ id: SELF_ID, name: "This computer", kind: "self", platform: "" }];
  if (!includePeers) return out;
  const home = await homeDir();
  const store = await import("./linked-store.mjs");
  const tokens = store.loadLinkedTokens(home) as Record<string, Saved & { name?: string; type?: string }>;
  const ids = Object.keys(tokens).filter((id) => tokens[id]?.token);
  if (!ids.length) return out;
  const machines = await liveMachines(home);
  for (const id of ids) {
    const m = machines.find((row) => row.machineId === id) as { displayName?: string; name?: string; type?: string; platform?: string } | undefined;
    const saved = tokens[id];
    out.push({
      id,
      name: String(m?.displayName || m?.name || saved?.name || id.slice(0, 8)),
      kind: (m?.type || saved?.type) === "phone" ? "phone" : "desktop",
      platform: String(m?.platform || ""),
    });
  }
  return out;
}

export async function peerDriver(machineId: string): Promise<Driver | null> {
  const home = await homeDir();
  const store = await import("./linked-store.mjs");
  const linked = await import("./linked-machines.mjs");
  const saved = (store.loadLinkedTokens(home) as Record<string, Saved & { type?: string; name?: string }>)[machineId];
  if (!saved?.token) return null;
  const machines = await liveMachines(home);
  const machine = machines.find((row) => row.machineId === machineId);
  const candidates: Array<{ url: string }> = machine ? linked.connectionCandidates(machine) : [];
  if (saved.url && !candidates.some((c) => c.url === saved.url)) candidates.push({ url: saved.url });
  if (!candidates.length) return null;
  const isPhone = (machine?.type || saved.type) === "phone";
  const prefix = isPhone ? "" : "/dav";
  const auth = `Basic ${Buffer.from(`drivebay:${saved.token}`).toString("base64")}`;
  let good = 0;
  const name = String((machine as { displayName?: string } | undefined)?.displayName || saved.name || machineId.slice(0, 8));
  const urlFor = (origin: string, davPath: string) => {
    const enc = encodeDavPath(davPath);
    return new URL(`${origin}${prefix}/${enc}`);
  };
  return {
    id: machineId,
    name,
    phone: isPhone,
    prefix,
    async request(method, davPath, opts = {}) {
      const headers: Record<string, string> = { ...(opts.headers || {}), authorization: auth };
      const body = toNode(opts.body);
      let lastError: unknown = null;
      // A stream body cannot be replayed, so only the first address is tried for those.
      const tries = body && !(body instanceof Buffer) ? [good] : [good, ...candidates.map((_, i) => i).filter((i) => i !== good)];
      for (const index of tries) {
        const origin = new URL(candidates[index].url).origin;
        const h = { ...headers };
        if (opts.destination) h.destination = urlFor(origin, opts.destination).toString();
        try {
          const res = await nodeRequest(urlFor(origin, davPath), method, h, body, opts.timeoutMs ?? 15_000);
          good = index;
          return res;
        } catch (err) {
          lastError = err;
        }
      }
      throw lastError || new Error("unreachable");
    },
  };
}

export async function getDriver(id: string, allowPeers: boolean): Promise<Driver | null> {
  if (!id || id === SELF_ID) return localDriver();
  if (!allowPeers) return null;
  return peerDriver(id);
}

/** Run a driver request and map network failures to the status-0 "offline" case. */
export async function tryRequest(driver: Driver, method: string, davPath: string, opts?: DriverRequest): Promise<Response> {
  try {
    return await driver.request(method, davPath, opts);
  } catch {
    return new Response("offline", { status: 504 });
  }
}

const LIST_BODY = `<?xml version="1.0"?><propfind xmlns="DAV:"><prop><resourcetype/><getcontentlength/><getlastmodified/><displayname/><quota-available-bytes/><quota-used-bytes/></prop></propfind>`;

async function propfind(driver: Driver, path: string, depth: "0" | "1") {
  let res: Response;
  try {
    res = await driver.request("PROPFIND", path, { headers: { depth, "content-type": "application/xml; charset=utf-8" }, body: LIST_BODY, timeoutMs: 12_000 });
  } catch {
    return { ok: false as const, failure: describeFailure(0) };
  }
  if (res.status !== 207 && !res.ok) {
    return { ok: false as const, failure: describeFailure(res.status, await res.text().catch(() => "")), status: res.status };
  }
  const xml = await res.text();
  return { ok: true as const, xml };
}

export type ListedEntry = {
  path: string;
  name: string;
  directory: boolean;
  size: number;
  modified: number | null;
};
export type Volume = { name: string; path: string; total: number | null; free: number | null; used: number | null; access: string };

export async function listFolder(driver: Driver, path: string) {
  const norm = normalizeDavPath(path);
  const got = await propfind(driver, norm, "1");
  if (!got.ok) return got;
  let parsed = parseMultistatus(got.xml, driver.prefix, norm);
  // A host that answers with the other style of href still parses.
  if (!parsed.self && !parsed.entries.length) parsed = parseMultistatus(got.xml, driver.prefix ? "" : "/dav", norm);
  return { ok: true as const, ...parsed };
}

/** Drives of a machine with used/free sizes. A phone has a single root volume. */
export async function listVolumes(driver: Driver, phone: boolean): Promise<Volume[]> {
  const root = await listFolder(driver, "/");
  if (!root.ok) return [];
  const volumes: Volume[] = [];
  const rootQuota = root.self?.quota;
  if (phone || (!root.entries.some((e) => e.directory) && rootQuota)) {
    volumes.push({ name: "Phone storage", path: "/", total: rootQuota?.total ?? null, free: rootQuota?.free ?? null, used: rootQuota?.used ?? null, access: root.self?.access || "" });
    return volumes;
  }
  for (const entry of root.entries) {
    if (!entry.directory) continue;
    volumes.push({
      name: entry.name,
      path: entry.path,
      total: entry.quota?.total ?? null,
      free: entry.quota?.free ?? null,
      used: entry.quota?.used ?? null,
      access: entry.access || "",
    });
  }
  return volumes;
}

export async function homePath(driver: Driver, phone: boolean): Promise<string> {
  if (phone) return "/";
  const root = await listFolder(driver, "/");
  if (!root.ok) return "/";
  const home = root.entries.find((e) => e.directory && e.name.toLowerCase() === "home");
  return home ? home.path : "/";
}

// ---------------------------------------------------------------- transfers

export type Job = {
  id: string;
  state: "running" | "done" | "error" | "cancelled";
  label: string;
  mode: "copy" | "move";
  bytesDone: number;
  bytesTotal: number;
  filesDone: number;
  filesTotal: number;
  current: string;
  error: string;
  errorCode: string;
  startedAt: number;
  finishedAt: number;
  cancel: boolean;
  /** Where each finished top-level item landed. */
  results: Array<{ from: string; to: string }>;
};
const jobs = new Map<string, Job>();

export function getJob(id: string): Job | null {
  return jobs.get(id) || null;
}
export function cancelJob(id: string): boolean {
  const job = jobs.get(id);
  if (!job) return false;
  job.cancel = true;
  return true;
}

export type TransferItem = { src: string; path: string };
export type TransferRequest = { items: TransferItem[]; dest: { src: string; path: string }; mode: "copy" | "move" };

class Cancelled extends Error {}
class Failure extends Error {
  code: string;
  constructor(code: string, message: string) {
    super(message);
    this.code = code;
  }
}

async function failFrom(res: Response): Promise<Failure> {
  const body = await res.text().catch(() => "");
  const info = describeFailure(res.status, body);
  return new Failure(info.code, info.message);
}

async function sizeTree(driver: Driver, path: string, job: Job, depth = 0): Promise<void> {
  if (job.cancel) throw new Cancelled();
  const got = await listFolder(driver, path);
  if (!got.ok) throw new Failure(got.failure.code, got.failure.message);
  if (got.self && !got.self.directory) {
    job.bytesTotal += got.self.size;
    job.filesTotal += 1;
    return;
  }
  if (depth > 40) return;
  for (const entry of got.entries) {
    if (entry.directory) await sizeTree(driver, entry.path, job, depth + 1);
    else {
      job.bytesTotal += entry.size;
      job.filesTotal += 1;
    }
  }
}

async function copyTree(from: Driver, fromPath: string, to: Driver, toPath: string, job: Job, depth = 0): Promise<void> {
  if (job.cancel) throw new Cancelled();
  const got = await listFolder(from, fromPath);
  if (!got.ok) throw new Failure(got.failure.code, got.failure.message);
  const isDir = got.self ? got.self.directory : got.entries.length > 0;
  if (isDir) {
    if (depth > 40) throw new Failure("conflict", "Folders are nested too deep to copy.");
    job.current = baseName(fromPath);
    const mk = await tryRequest(to, "MKCOL", toPath);
    if (mk.status !== 201 && mk.status !== 405) throw await failFrom(mk);
    for (const entry of got.entries) {
      await copyTree(from, entry.path, to, joinDavPath(toPath, entry.name), job, depth + 1);
    }
    return;
  }
  job.current = baseName(fromPath);
  const size = got.self?.size ?? 0;
  const get = await tryRequest(from, "GET", fromPath, { timeoutMs: 20_000 });
  if (!get.ok) throw await failFrom(get);
  const headers: Record<string, string> = { "content-type": "application/octet-stream" };
  headers["content-length"] = String(Number(get.headers.get("content-length")) || size);
  let source: Readable;
  if (get.body) source = Readable.fromWeb(get.body as never);
  else source = Readable.from([]);
  const counter = new Transform({
    transform(chunk, _enc, cb) {
      if (job.cancel) return cb(new Cancelled());
      job.bytesDone += chunk.length;
      cb(null, chunk);
    },
  });
  source.on("error", (err) => counter.destroy(err));
  const piped = source.pipe(counter);
  let put: Response;
  try {
    put = await tryRequest(to, "PUT", toPath, { headers, body: piped, timeoutMs: 30_000 });
  } catch (err) {
    if (job.cancel) throw new Cancelled();
    throw err;
  }
  if (job.cancel) {
    await tryRequest(to, "DELETE", toPath).catch(() => {});
    throw new Cancelled();
  }
  if (put.status !== 201 && put.status !== 204 && put.status !== 200) throw await failFrom(put);
  job.filesDone += 1;
}

async function takenNames(driver: Driver, folder: string): Promise<Set<string>> {
  const got = await listFolder(driver, folder);
  if (!got.ok) throw new Failure(got.failure.code, got.failure.message);
  return new Set(got.entries.map((e) => e.name));
}

async function runJob(job: Job, req: TransferRequest, drivers: Map<string, Driver>) {
  try {
    const dest = drivers.get(req.dest.src)!;
    const destFolder = normalizeDavPath(req.dest.path);
    for (const item of req.items) {
      const srcPath = normalizeDavPath(item.path);
      if (item.src === req.dest.src && (destFolder === srcPath || destFolder.startsWith(`${srcPath}/`))) {
        throw new Failure("conflict", "A folder cannot be put inside itself.");
      }
    }
    const taken = await takenNames(dest, destFolder);
    const plan: Array<{ item: TransferItem; name: string; target: string; same: boolean }> = [];
    for (const item of req.items) {
      const from = drivers.get(item.src)!;
      const same = item.src === req.dest.src;
      const srcPath = normalizeDavPath(item.path);
      const parent = parentDavPath(srcPath);
      if (req.mode === "move" && same && parent === destFolder) continue;
      if (same && (destFolder === srcPath || destFolder.startsWith(`${srcPath}/`))) {
        throw new Failure("conflict", "Cannot put a folder inside itself.");
      }
      const name = uniqueName(baseName(srcPath), taken);
      taken.add(name);
      plan.push({ item, name, target: joinDavPath(destFolder, name), same });
      void from;
    }
    for (const step of plan) {
      const from = drivers.get(step.item.src)!;
      if (!step.same) await sizeTree(from, normalizeDavPath(step.item.path), job);
      else job.filesTotal += 1;
    }
    for (const step of plan) {
      if (job.cancel) throw new Cancelled();
      const from = drivers.get(step.item.src)!;
      const srcPath = normalizeDavPath(step.item.path);
      job.current = step.name;
      if (step.same) {
        const method = req.mode === "move" ? "MOVE" : "COPY";
        const res = await tryRequest(from, method, srcPath, { destination: step.target, headers: { overwrite: "F" }, timeoutMs: 3_600_000 });
        if (res.status !== 201 && res.status !== 204 && res.status !== 200) throw await failFrom(res);
        job.filesDone += 1;
      } else {
        await copyTree(from, srcPath, dest, step.target, job);
        if (req.mode === "move") {
          const del = await tryRequest(from, "DELETE", srcPath, { timeoutMs: 120_000 });
          if (del.status !== 204 && del.status !== 200 && del.status !== 404) {
            throw new Failure("partial", `Copied, but could not remove the original: ${(await failFrom(del)).message}`);
          }
        }
      }
      job.results.push({ from: srcPath, to: step.target });
    }
    job.state = "done";
  } catch (err) {
    if (err instanceof Cancelled) job.state = "cancelled";
    else {
      job.state = "error";
      job.error = err instanceof Failure ? err.message : "The transfer stopped.";
      job.errorCode = err instanceof Failure ? err.code : "error";
    }
  } finally {
    job.finishedAt = Date.now();
    job.current = "";
    // Keep a finished job around long enough for the page to read its result.
    setTimeout(() => jobs.delete(job.id), 10 * 60_000).unref?.();
  }
}

export async function startTransfer(req: TransferRequest, allowPeers: boolean): Promise<{ ok: true; id: string } | { ok: false; code: string; message: string }> {
  const ids = new Set<string>([req.dest.src, ...req.items.map((i) => i.src)]);
  const drivers = new Map<string, Driver>();
  for (const id of ids) {
    const d = await getDriver(id, allowPeers);
    if (!d) return { ok: false, code: "unknown", message: "That machine is not linked on this computer." };
    drivers.set(id, d);
  }
  const id = Math.random().toString(36).slice(2, 10) + Date.now().toString(36);
  const job: Job = {
    id,
    state: "running",
    label: req.mode === "move" ? "Moving" : "Copying",
    mode: req.mode,
    bytesDone: 0,
    bytesTotal: 0,
    filesDone: 0,
    filesTotal: 0,
    current: "",
    error: "",
    errorCode: "",
    startedAt: Date.now(),
    finishedAt: 0,
    cancel: false,
    results: [],
  };
  jobs.set(id, job);
  void runJob(job, req, drivers);
  return { ok: true, id };
}

// ---------------------------------------------------------------- search

export async function searchFolder(driver: Driver, root: string, query: string, budgetMs = 8000) {
  const q = query.trim().toLowerCase();
  const hits: ListedEntry[] = [];
  const started = Date.now();
  const queue: Array<{ path: string; depth: number }> = [{ path: normalizeDavPath(root), depth: 0 }];
  let scanned = 0;
  let truncated = false;
  while (queue.length) {
    if (Date.now() - started > budgetMs || hits.length >= 300 || scanned > 400) {
      truncated = true;
      break;
    }
    const next = queue.shift()!;
    const got = await listFolder(driver, next.path);
    scanned += 1;
    if (!got.ok) continue;
    for (const entry of got.entries) {
      if (entry.name.toLowerCase().includes(q)) {
        hits.push({ path: entry.path, name: entry.name, directory: entry.directory, size: entry.size, modified: entry.modified });
      }
      if (entry.directory && next.depth < 6) queue.push({ path: entry.path, depth: next.depth + 1 });
    }
  }
  return { hits, truncated };
}

// ---------------------------------------------------------------- request guard and listing

export async function explorerGuard(request: Request): Promise<{ peers: boolean } | Response> {
  const { getSessionUser, authConfigured, DEV_USER_ID } = await import("@/lib/auth/verify.server");
  const user = await getSessionUser();
  if (authConfigured && !user) return new Response("Unauthorized", { status: 401 });
  if (!authConfigured && !user && !DEV_USER_ID) return new Response("Unauthorized", { status: 401 });
  if (request.method !== "GET" && request.method !== "HEAD") {
    const site = request.headers.get("sec-fetch-site");
    if (site && site !== "same-origin" && site !== "none") return new Response("Forbidden", { status: 403 });
  }
  const host = await import("./host-request.server");
  return { peers: host.isPcAdminRequest() };
}

export function jsonResponse(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
}

const volumeCache = new Map<string, { at: number; volumes: Volume[] }>();

export async function cachedVolumes(driver: Driver, fresh = false): Promise<Volume[]> {
  const hit = volumeCache.get(driver.id);
  if (!fresh && hit && Date.now() - hit.at < 30_000) return hit.volumes;
  const volumes = await listVolumes(driver, driver.phone === true);
  if (volumes.length) volumeCache.set(driver.id, { at: Date.now(), volumes });
  return volumes;
}

/** What the signed-in user may change on this machine's own drives. */
export async function selfPolicy() {
  const lock = await import("./server-lock.server");
  const p = lock.readServerLock();
  return { allowUpload: p.allowUpload, allowDelete: p.allowDelete, allowRename: p.allowRename, allowCreateFolder: p.allowCreateFolder };
}
