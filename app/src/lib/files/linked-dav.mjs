/**
 * WebDAV for the folders this machine chose to share.
 * An empty list exposes nothing. Read-only folders reject writes.
 * The real disk path never appears in a listing name.
 */

import fs from "node:fs";
import path from "node:path";
import { grantForToken, normalizeShares, verifyPairToken } from "./linked-machines.mjs";

const WRITE_METHODS = new Set(["PUT", "DELETE", "MKCOL", "MOVE", "COPY"]);

const MIME = {
  png: "image/png", jpg: "image/jpeg", jpeg: "image/jpeg", gif: "image/gif", webp: "image/webp", bmp: "image/bmp",
  svg: "image/svg+xml", ico: "image/x-icon", avif: "image/avif", heic: "image/heic",
  mp4: "video/mp4", m4v: "video/mp4", mov: "video/quicktime", webm: "video/webm", mkv: "video/x-matroska", avi: "video/x-msvideo",
  mp3: "audio/mpeg", wav: "audio/wav", flac: "audio/flac", aac: "audio/aac", ogg: "audio/ogg", m4a: "audio/mp4",
  pdf: "application/pdf", json: "application/json", xml: "application/xml", zip: "application/zip",
  txt: "text/plain; charset=utf-8", md: "text/plain; charset=utf-8", log: "text/plain; charset=utf-8", csv: "text/csv; charset=utf-8",
  html: "text/plain; charset=utf-8", css: "text/css; charset=utf-8", js: "text/plain; charset=utf-8", ts: "text/plain; charset=utf-8",
};

export function mimeForName(name) {
  const ext = String(name || "").toLowerCase().split(".").pop();
  return MIME[ext] || "application/octet-stream";
}

/** Parse a single "bytes=a-b" range. null = no range, "bad" = unsatisfiable. */
export function parseRange(header, size) {
  const text = String(header || "").trim();
  if (!text) return null;
  const m = /^bytes=(\d*)-(\d*)$/i.exec(text);
  if (!m || (m[1] === "" && m[2] === "")) return null;
  let start;
  let end;
  if (m[1] === "") {
    const n = Number(m[2]);
    if (n <= 0) return "bad";
    start = Math.max(0, size - n);
    end = size - 1;
  } else {
    start = Number(m[1]);
    end = m[2] === "" ? size - 1 : Math.min(Number(m[2]), size - 1);
  }
  if (start >= size || start > end) return "bad";
  return { start, end };
}

/** statfs of a drive with a time limit, so a dead network drive cannot stall a listing. */
async function quotaOf(dir, ms = 2000) {
  try {
    const stats = await Promise.race([
      fs.promises.statfs(dir),
      new Promise((resolve) => setTimeout(() => resolve(null), ms)),
    ]);
    if (!stats) return null;
    const total = Number(stats.blocks) * Number(stats.bsize);
    const free = Number(stats.bavail) * Number(stats.bsize);
    if (!Number.isFinite(total) || total <= 0) return null;
    return { total, free, used: Math.max(0, total - free) };
  } catch {
    return null;
  }
}

async function existsWithin(target, ms = 2000) {
  try {
    const st = await Promise.race([
      fs.promises.stat(target),
      new Promise((resolve) => setTimeout(() => resolve(null), ms)),
    ]);
    return st || null;
  } catch {
    return null;
  }
}

function xmlEscape(value) {
  return String(value)
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

export function parseBasic(header) {
  const text = String(header || "");
  const match = /^Basic\s+([A-Za-z0-9+/=]+)$/i.exec(text.trim());
  if (!match) return null;
  let decoded = "";
  try {
    decoded = Buffer.from(match[1], "base64").toString("utf8");
  } catch {
    return null;
  }
  const split = decoded.indexOf(":");
  if (split < 1) return null;
  return { user: decoded.slice(0, split), password: decoded.slice(split + 1) };
}

export function davAuthorized(header, pairState) {
  const parsed = parseBasic(header);
  if (!parsed || parsed.user !== "drivebay") return false;
  return verifyPairToken(pairState, parsed.password);
}

function decodePath(raw) {
  try {
    return decodeURIComponent(String(raw || "").split("?")[0]);
  } catch {
    return null;
  }
}

export function davParts(urlPath, prefix = "/dav") {
  const decoded = decodePath(urlPath);
  if (decoded == null || decoded.includes("\0")) return null;
  let rest = decoded;
  if (rest === prefix) rest = "/";
  else if (rest.startsWith(`${prefix}/`)) rest = rest.slice(prefix.length);
  else if (prefix && rest !== "/") return null;
  const parts = rest.split("/").filter((part) => part.length > 0);
  if (parts.some((part) => part === "." || part === "..")) return null;
  return parts;
}

function inside(root, candidate) {
  const base = path.resolve(root);
  const target = path.resolve(candidate);
  const rel = path.relative(base, target);
  return rel === "" || (!rel.startsWith("..") && !path.isAbsolute(rel));
}

function realInside(root, candidate) {
  let base = root;
  let target = candidate;
  try {
    base = fs.realpathSync(root);
  } catch {
    return null;
  }
  try {
    target = fs.realpathSync(candidate);
  } catch {
    const parent = path.dirname(candidate);
    try {
      const parentReal = fs.realpathSync(parent);
      if (!inside(base, parentReal)) return null;
      target = path.resolve(parentReal, path.basename(candidate));
    } catch {
      return null;
    }
  }
  if (!inside(base, target)) return null;
  return target;
}

function findShare(shares, parts) {
  if (!parts.length) return null;
  return shares.folders.find((folder) => folder.name === parts[0]) || null;
}

function httpDate(ms) {
  return new Date(ms || Date.now()).toUTCString();
}

function propfindXml(prefix, nodes) {
  const body = [
    '<?xml version="1.0" encoding="utf-8"?>',
    '<d:multistatus xmlns:d="DAV:">',
  ];
  for (const node of nodes) {
    const href = node.href.endsWith("/") || !node.directory ? node.href : `${node.href}/`;
    body.push("<d:response><d:href>");
    body.push(xmlEscape(href));
    body.push("</d:href><d:propstat><d:prop>");
    body.push(`<d:displayname>${xmlEscape(node.name)}</d:displayname>`);
    body.push(node.directory ? "<d:resourcetype><d:collection/></d:resourcetype>" : "<d:resourcetype/>");
    body.push(`<d:getcontentlength>${node.directory ? 0 : node.size}</d:getcontentlength>`);
    body.push(`<d:getlastmodified>${xmlEscape(httpDate(node.mtimeMs))}</d:getlastmodified>`);
    if (node.quota) body.push(quotaXml(node.quota));
    if (node.access) body.push(`<d:drivebay-access xmlns:d="DAV:">${node.access === "rw" ? "rw" : "ro"}</d:drivebay-access>`);
    body.push("</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>");
  }
  body.push("</d:multistatus>");
  return Buffer.from(body.join(""), "utf8");
}

function text(status, message, extra = {}) {
  const body = Buffer.from(message || "", "utf8");
  return {
    status,
    headers: {
      "content-type": "text/plain; charset=utf-8",
      "cache-control": "no-store",
      "content-length": String(body.length),
      ...extra,
    },
    body,
  };
}

function locate(shares, parts) {
  if (!parts.length) return { kind: "root" };
  const share = findShare(shares, parts);
  if (!share) return { kind: "missing" };
  const rel = parts.slice(1);
  const candidate = path.resolve(share.path, ...rel);
  const real = realInside(share.path, rel.length ? candidate : share.path);
  if (!real) return { kind: "escape" };
  return { kind: "file", share, real, rel };
}

export function handleDav({
  method,
  urlPath,
  headers = {},
  body = Buffer.alloc(0),
  shares,
  pairState,
  prefix = "/dav",
  remoteIsPrivate = true,
  directInternet = false,
  displayName = "Drivebay",
  publicWrite = true,
  fullAccess = null,
  serverMode = false,
  trusted = false,
  foldersForGrant = null,
}) {
  const verb = String(method || "GET").toUpperCase();
  const allow = "OPTIONS, PROPFIND, GET, HEAD, PUT, DELETE, MKCOL, MOVE, COPY, LOCK, UNLOCK";
  if (verb === "OPTIONS") {
    return {
      status: 200,
      headers: { DAV: "1, 2", Allow: allow, "content-length": "0", "cache-control": "no-store" },
      body: Buffer.alloc(0),
    };
  }
  // `trusted` is this machine's own signed-in file browser calling in-process. It skips the
  // network and grant checks but still gets the same drives and the same server-lock policy.
  if (!trusted && !directInternet && !remoteIsPrivate) {
    return text(403, "This machine only accepts Tailscale or LAN connections.");
  }
  const headerMap = {};
  for (const [key, value] of Object.entries(headers || {})) headerMap[key.toLowerCase()] = value;
  if (!trusted && !davAuthorized(headerMap.authorization, pairState)) {
    return text(401, "Sign in required", { "WWW-Authenticate": 'Basic realm="Drivebay"' });
  }
  // A trusted own machine (joined with the join password and approved here) gets every
  // drive this machine shows locally. It is checked here on every request, against the
  // grant behind this token, and only for Tailscale or LAN peers. Everyone else gets the shared list.
  const grant = trusted ? { scope: "full" } : grantForToken(pairState, parseBasic(headerMap.authorization)?.password || "");
  // Invited users never receive whole-drive access, even on Tailscale or LAN.
  let full = null;
  let normalized;
  if (grant?.scope === "user" || grant?.role === "user") {
    const resolved = typeof foldersForGrant === "function" ? foldersForGrant(grant) : { folders: grant.folders || [] };
    normalized = normalizeShares({ folders: resolved?.folders || [] });
  } else {
    full = grant?.scope === "full" && (remoteIsPrivate || trusted) && fullAccess && Array.isArray(fullAccess.roots) && fullAccess.roots.length
      ? fullAccess
      : null;
    normalized = full
      ? normalizeShares({ folders: full.roots.map((root) => ({ path: root.path, name: root.name, access: "rw" })) })
      : normalizeShares(shares);
  }
  const policy = full?.policy || {};
  const parts = davParts(urlPath, prefix);
  if (!parts) return text(400, "Bad path");
  const depth = String(headerMap.depth || "1").trim().toLowerCase();
  if (verb === "PROPFIND" && depth === "infinity") return text(403, "Depth infinity is not allowed");
  const where = locate(normalized, parts);
  if (where.kind === "escape") return text(403, "That path is not shared.");
  if (where.kind === "missing") return text(404, "Missing");

  if (WRITE_METHODS.has(verb)) {
    if (!publicWrite) return text(403, "Remote access is read-only.");
    if (where.kind === "root") return text(403, full ? "Pick a drive first." : "Nothing is shared at the root.");
    if (where.share.access !== "rw") return text(403, "That folder is read-only.");
    if (full) {
      if (verb === "COPY" && policy.allowUpload === false) return text(403, "Copying here is turned off on this machine.");
      if (verb === "PUT" && policy.allowUpload === false) return text(403, "Uploads are turned off on this machine.");
      if (verb === "DELETE" && policy.allowDelete === false) return text(403, "Delete is turned off on this machine.");
      if (verb === "MOVE" && policy.allowRename === false) return text(403, "Rename and move are turned off on this machine.");
      if (verb === "MKCOL" && policy.allowCreateFolder === false) return text(403, "New folders are turned off on this machine.");
    }
  }

  if (verb === "PROPFIND") return serverMode ? propfindAsync(prefix, normalized, parts, where, depth, displayName) : propfind(prefix, normalized, parts, where, depth, displayName);
  if (verb === "GET" || verb === "HEAD") return readFile(where, verb === "HEAD", headerMap.range, serverMode);
  if (verb === "PUT") return putFile(where, body, serverMode);
  if (verb === "COPY") return copyPath(normalized, where, headerMap.destination, headerMap.overwrite, prefix);
  if (verb === "DELETE") return deletePath(where);
  if (verb === "MKCOL") return mkcol(where);
  if (verb === "MOVE") return movePath(normalized, where, headerMap.destination, prefix, headerMap.overwrite);
  if (verb === "LOCK") return lock(prefix, parts);
  if (verb === "UNLOCK") return { status: 204, headers: { "content-length": "0" }, body: Buffer.alloc(0) };
  return text(405, "Method not allowed", { Allow: allow });
}

function nodeInfo(real, name, href) {
  const st = fs.statSync(real);
  return {
    name,
    href,
    directory: st.isDirectory(),
    size: st.isDirectory() ? 0 : st.size,
    mtimeMs: st.mtimeMs,
  };
}

/** PROPFIND with drive sizes. Runs off the request thread so a slow drive cannot stall the server. */
function propfindAsync(prefix, shares, parts, where, depth, displayName = "Drivebay") {
  const atRoot = where.kind === "root";
  const atShare = where.kind === "file" && where.rel.length === 0;
  if (!atRoot && !atShare) return propfind(prefix, shares, parts, where, depth, displayName);
  return {
    status: 207,
    headers: {},
    body: Buffer.alloc(0),
    perform: async () => {
      if (atRoot) {
        const rootName = String(displayName || "Drivebay").replace(/[\r\n\0]/g, " ").trim().slice(0, 80) || "Drivebay";
        const nodes = [{ name: rootName, href: `${prefix}/`, directory: true, size: 0, mtimeMs: Date.now() }];
        if (depth !== "0") {
          const found = await Promise.all(
            shares.folders.map(async (folder) => {
              const st = await existsWithin(folder.path);
              if (!st) return null;
              const quota = await quotaOf(folder.path);
              return {
                name: folder.name,
                href: `${prefix}/${encodeURIComponent(folder.name)}/`,
                directory: true,
                size: 0,
                mtimeMs: st.mtimeMs,
                quota,
                access: folder.access,
              };
            }),
          );
          for (const node of found) if (node) nodes.push(node);
        }
        return xml(propfindXml(prefix, nodes));
      }
      const base = propfind(prefix, shares, parts, where, depth, displayName);
      if (base.status !== 207) return base;
      const quota = await quotaOf(where.share.path);
      if (!quota) return base;
      const textBody = base.body.toString("utf8");
      const first = textBody.indexOf("</d:prop>");
      if (first < 0) return base;
      const injected = textBody.slice(0, first) + quotaXml(quota) + textBody.slice(first);
      return xml(Buffer.from(injected, "utf8"));
    },
  };
}

function quotaXml(quota) {
  return `<d:quota-available-bytes>${quota.free}</d:quota-available-bytes><d:quota-used-bytes>${quota.used}</d:quota-used-bytes>`;
}

function propfind(prefix, shares, parts, where, depth, displayName = "Drivebay") {
  if (where.kind === "root") {
    const rootName = String(displayName || "Drivebay").replace(/[\r\n\0]/g, " ").trim().slice(0, 80) || "Drivebay";
    const self = { name: rootName, href: `${prefix}/`, directory: true, size: 0, mtimeMs: Date.now() };
    const nodes = [self];
    if (depth !== "0") {
      for (const folder of shares.folders) {
        if (!fs.existsSync(folder.path)) continue;
        nodes.push({
          name: folder.name,
          href: `${prefix}/${encodeURIComponent(folder.name)}/`,
          directory: true,
          size: 0,
          mtimeMs: fs.statSync(folder.path).mtimeMs,
        });
      }
    }
    const body = propfindXml(prefix, nodes);
    return xml(body);
  }
  if (!fs.existsSync(where.real)) return text(404, "Missing");
  const href = `${prefix}/${parts.map(encodeURIComponent).join("/")}`;
  let self;
  try {
    self = nodeInfo(where.real, parts[parts.length - 1] || where.share.name, href);
  } catch {
    return text(404, "Missing");
  }
  const nodes = [self];
  if (depth !== "0" && self.directory) {
    let children = [];
    try {
      children = fs.readdirSync(where.real);
    } catch {
      children = [];
    }
    for (const name of children) {
      if (name === "." || name === "..") continue;
      const child = path.join(where.real, name);
      if (!realInside(where.share.path, child)) continue;
      try {
        nodes.push(nodeInfo(child, name, `${href.replace(/\/$/, "")}/${encodeURIComponent(name)}`));
      } catch {
        /* skip a child that disappeared */
      }
    }
  }
  return xml(propfindXml(prefix, nodes));
}

function xml(body) {
  return {
    status: 207,
    headers: {
      "content-type": "application/xml; charset=utf-8",
      "content-length": String(body.length),
      "cache-control": "no-store",
    },
    body,
  };
}

function readFile(where, head, rangeHeader, serverMode = false) {
  if (where.kind !== "file" || !fs.existsSync(where.real)) return text(404, "Missing");
  const st = fs.statSync(where.real);
  if (st.isDirectory()) return text(405, "Folder");
  const type = mimeForName(path.basename(where.real));
  const base = {
    "content-type": type,
    "accept-ranges": "bytes",
    "cache-control": "no-store",
    "last-modified": httpDate(st.mtimeMs),
  };
  const range = parseRange(rangeHeader, st.size);
  if (range === "bad") {
    return { status: 416, headers: { ...base, "content-range": `bytes */${st.size}`, "content-length": "0" }, body: Buffer.alloc(0) };
  }
  const start = range ? range.start : 0;
  const end = range ? range.end : st.size - 1;
  const length = st.size === 0 ? 0 : end - start + 1;
  return {
    status: range ? 206 : 200,
    headers: {
      ...base,
      "content-length": String(length),
      ...(range ? { "content-range": `bytes ${start}-${end}/${st.size}` } : {}),
    },
    body: head || length === 0 || serverMode ? Buffer.alloc(0) : fs.readFileSync(where.real).subarray(start, end + 1),
    // The server streams this file from disk instead of reading it into memory.
    filePath: head || length === 0 ? undefined : where.real,
    fileStart: start,
    fileEnd: end,
  };
}

function putFile(where, body, serverMode = false) {
  if (where.kind !== "file" || !where.rel.length) return text(409, "Cannot write");
  const parent = path.dirname(where.real);
  if (!realInside(where.share.path, parent)) return text(403, "That path is not shared.");
  try {
    if (fs.existsSync(where.real) && fs.statSync(where.real).isDirectory()) return text(409, "That name is a folder.");
  } catch {
    /* fall through to the write */
  }
  fs.mkdirSync(parent, { recursive: true });
  // The caller streams the upload to this path (through a temp file) so big files never sit in memory.
  if (serverMode) return { ...text(201, ""), writeTo: where.real };
  fs.writeFileSync(where.real, body);
  return text(201, "");
}

function deletePath(where) {
  if (where.kind !== "file" || !where.rel.length) return text(403, "That folder is the share itself.");
  if (!fs.existsSync(where.real)) return text(404, "Missing");
  fs.rmSync(where.real, { recursive: true, force: false });
  return { status: 204, headers: { "content-length": "0" }, body: Buffer.alloc(0) };
}

function mkcol(where) {
  if (where.kind !== "file" || !where.rel.length) return text(409, "Cannot create");
  if (fs.existsSync(where.real)) return text(409, "Cannot create");
  const parent = path.dirname(where.real);
  if (!fs.existsSync(parent)) return text(409, "Cannot create");
  fs.mkdirSync(where.real);
  return text(201, "");
}

function destinationParts(destination, prefix) {
  const raw = String(destination || "");
  const pathOnly = raw.includes("://") ? raw.slice(raw.indexOf("/", raw.indexOf("://") + 3)) : raw;
  return davParts(pathOnly, prefix);
}

function copyPath(shares, where, destination, overwrite, prefix) {
  if (!destination) return text(400, "Missing Destination");
  const parts = destinationParts(destination, prefix);
  if (!parts) return text(400, "Bad Destination");
  const target = locate(shares, parts);
  if (target.kind !== "file" || target.share.access !== "rw" || !target.rel.length) return text(403, "That path is not shared.");
  if (where.kind !== "file" || !fs.existsSync(where.real)) return text(404, "Missing");
  if (target.real === where.real || target.real.startsWith(where.real + path.sep)) return text(409, "Cannot copy a folder into itself.");
  const exists = fs.existsSync(target.real);
  if (exists && String(overwrite || "T").toUpperCase() === "F") return text(412, "Already exists");
  return {
    status: 201,
    headers: {},
    body: Buffer.alloc(0),
    perform: async () => {
      try {
        await fs.promises.mkdir(path.dirname(target.real), { recursive: true });
        await fs.promises.cp(where.real, target.real, { recursive: true, force: true, errorOnExist: false });
        return text(exists ? 204 : 201, "");
      } catch (err) {
        return text(err?.code === "ENOSPC" ? 507 : 409, "Could not copy.");
      }
    },
  };
}

function movePath(shares, where, destination, prefix, overwrite) {
  if (!destination) return text(400, "Missing Destination");
  const raw = String(destination);
  const pathOnly = raw.includes("://") ? raw.slice(raw.indexOf("/", raw.indexOf("://") + 3)) : raw;
  const parts = davParts(pathOnly, prefix);
  if (!parts) return text(400, "Bad Destination");
  const target = locate(shares, parts);
  if (target.kind !== "file" || target.share.access !== "rw" || !target.rel.length) {
    return text(403, "That path is not shared.");
  }
  if (where.kind !== "file") return text(404, "Missing");
  if (fs.existsSync(target.real) && String(overwrite || "T").toUpperCase() === "F") return text(412, "Already exists");
  fs.mkdirSync(path.dirname(target.real), { recursive: true });
  try {
    fs.renameSync(where.real, target.real);
  } catch (err) {
    if (err?.code !== "EXDEV") return text(409, "Could not move.");
    fs.cpSync(where.real, target.real, { recursive: true, force: true });
    fs.rmSync(where.real, { recursive: true, force: true });
  }
  return text(201, "");
}

function lock(prefix, parts) {
  const token = `opaquelocktoken:${parts.join("-") || "root"}`;
  const xmlBody = Buffer.from(
    `<?xml version="1.0" encoding="utf-8"?><d:prop xmlns:d="DAV:"><d:lockdiscovery><d:activelock><d:locktype><d:write/></d:locktype><d:lockscope><d:exclusive/></d:lockscope><d:depth>0</d:depth><d:timeout>Second-3600</d:timeout><d:locktoken><d:href>${prefix}/${token}</d:href></d:locktoken></d:activelock></d:lockdiscovery></d:prop>`,
    "utf8",
  );
  return {
    status: 200,
    headers: {
      "content-type": "application/xml; charset=utf-8",
      "lock-token": `<${token}>`,
      "content-length": String(xmlBody.length),
    },
    body: xmlBody,
  };
}
