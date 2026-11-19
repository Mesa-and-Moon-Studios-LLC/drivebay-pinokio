/**
 * WebDAV and machine pairing. These requests are not the file-browser session.
 * Another Drivebay machine calls them directly.
 */
import fs from "node:fs";
import { Readable } from "node:stream";
import { pipeline } from "node:stream/promises";
import { handleLinkedHttp } from "../../src/lib/files/linked-http.mjs";
import { machineHome } from "../../src/lib/files/linked-store.mjs";
import { readReachMode, resolveDataDir, resolvePublicAccessFile } from "../../src/lib/files/settings.server";
import { readEntitlements } from "../../src/lib/license/license-store.mjs";
import { buildTimestamp } from "../../src/lib/license/build-info.mjs";

function currentEntitlementsSync() {
  return readEntitlements(machineHome() || resolveDataDir(), { buildTs: buildTimestamp() });
}

/**
 * Drives a trusted own machine may browse: the same enabled drives the local file browser
 * shows, narrowed by the server-lock allowed roots, with the server-lock write switches.
 */
async function loadFullAccess() {
  const { listEnabledDrives } = await import("../../src/lib/files/drive-access.server");
  const lock = await import("../../src/lib/files/server-lock.server");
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

type LinkedEvent = {
  url: URL;
  req: Request;
  context?: { clientAddress?: string };
  node?: { req?: { socket?: { remoteAddress?: string | null } } };
};

function remoteAddress(event: LinkedEvent): string {
  const socket = event.node?.req?.socket?.remoteAddress;
  if (socket) return socket;
  if (event.context?.clientAddress) return event.context.clientAddress;
  return "";
}

export default async function linkedDavMiddleware(event: LinkedEvent, next: () => Promise<unknown>) {
  const path = event.url.pathname;
  if (path !== "/dav" && !path.startsWith("/dav/") && !path.startsWith("/api/link/")) return next();
  const method = (event.req.method || "GET").toUpperCase();
  const isDav = path === "/dav" || path.startsWith("/dav/");
  // A DAV upload streams to disk after the checks pass. Everything else is small JSON or XML.
  const streamUpload = isDav && method === "PUT";
  let body: Uint8Array = new Uint8Array();
  if (!streamUpload && method !== "GET" && method !== "HEAD" && method !== "OPTIONS") {
    try {
      body = new Uint8Array(await event.req.arrayBuffer());
    } catch {
      body = new Uint8Array();
    }
  }
  const headers: Record<string, string> = {};
  event.req.headers.forEach((value, key) => {
    headers[key] = value;
  });
  let result = await handleLinkedHttp({
    method,
    path,
    headers,
    body: Buffer.from(body),
    remoteAddress: remoteAddress(event),
    home: machineHome() || resolveDataDir(),
    accessFile: resolvePublicAccessFile(),
    reachMode: readReachMode(),
    fullAccess: loadFullAccess,
    serverMode: true,
    entitlements: () => currentEntitlementsSync(),
  });
  if (!result) return next();
  if (typeof result.perform === "function") {
    try {
      result = await result.perform();
    } catch {
      result = { status: 500, headers: { "content-type": "text/plain" }, body: Buffer.from("Could not finish that.") };
    }
  }
  if (result.writeTo && event.req.body) {
    // Write through a temp file so a dropped upload never truncates the old file.
    const target = String(result.writeTo);
    const temp = `${target}.drivebay-part`;
    try {
      await pipeline(Readable.fromWeb(event.req.body as never), fs.createWriteStream(temp));
      await fs.promises.rename(temp, target);
    } catch (err) {
      await fs.promises.rm(temp, { force: true }).catch(() => {});
      const code = (err as { code?: string })?.code;
      const status = code === "ENOSPC" ? 507 : code === "EACCES" || code === "EPERM" ? 403 : 409;
      return new Response(code === "ENOSPC" ? "Out of space." : "Could not write that file.", { status, headers: { "content-type": "text/plain" } });
    }
  } else if (result.writeTo) {
    await fs.promises.writeFile(String(result.writeTo), new Uint8Array());
  }
  if (result.filePath) {
    const stream = fs.createReadStream(String(result.filePath), { start: result.fileStart ?? 0, end: result.fileEnd });
    return new Response(Readable.toWeb(stream) as unknown as ReadableStream, { status: result.status, headers: result.headers });
  }
  const raw = result.body;
  const bytes = raw instanceof Uint8Array ? new Uint8Array(raw) : new TextEncoder().encode(String(raw ?? ""));
  // A 204 (DELETE) or 205/304 cannot carry a body: new Response(bytes, { status: 204 }) throws and the
  // client saw a 500 even though the delete had worked.
  const noBody = result.status === 204 || result.status === 205 || result.status === 304;
  return new Response(noBody ? null : bytes, { status: result.status, headers: result.headers });
}
