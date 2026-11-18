/**
 * Small helpers shared by the explorer server code and its tests:
 * PROPFIND parsing (names, sizes, dates, drive sizes), path joins, unique names.
 */

function xmlUnescape(value) {
  return String(value)
    .replace(/&lt;/g, "<")
    .replace(/&gt;/g, ">")
    .replace(/&quot;/g, '"')
    .replace(/&apos;/g, "'")
    .replace(/&amp;/g, "&");
}

export function encodeDavPath(path) {
  return normalizeDavPath(path)
    .split("/")
    .filter(Boolean)
    .map(encodeURIComponent)
    .join("/");
}

export function normalizeDavPath(path) {
  const parts = [];
  for (const part of String(path || "/").split("/")) {
    if (!part || part === ".") continue;
    if (part === "..") {
      parts.pop();
      continue;
    }
    parts.push(part);
  }
  return "/" + parts.join("/");
}

export function joinDavPath(folder, name) {
  const base = normalizeDavPath(folder);
  return base === "/" ? `/${name}` : `${base}/${name}`;
}

export function parentDavPath(path) {
  const clean = normalizeDavPath(path);
  if (clean === "/") return null;
  const parts = clean.split("/").filter(Boolean);
  parts.pop();
  return "/" + parts.join("/");
}

export function baseName(path) {
  return normalizeDavPath(path).split("/").filter(Boolean).pop() || "";
}

/** "report.pdf" taken -> "report (2).pdf". */
export function uniqueName(name, taken) {
  if (!taken.has(name)) return name;
  const dot = name.lastIndexOf(".");
  const stem = dot > 0 ? name.slice(0, dot) : name;
  const ext = dot > 0 ? name.slice(dot) : "";
  for (let i = 2; i < 10000; i += 1) {
    const next = `${stem} (${i})${ext}`;
    if (!taken.has(next)) return next;
  }
  return `${stem} (${Date.now()})${ext}`;
}

function prop(block, name) {
  const m = new RegExp(`<[\\w.-]*:?${name}[^>]*>([\\s\\S]*?)<\\/[\\w.-]*:?${name}>`, "i").exec(block);
  return m ? m[1] : "";
}

/**
 * Parse a multistatus body. [prefix] is the DAV prefix of the host ("/dav" or ""), [requested] the
 * decoded path that was listed. Returns { self, entries } with decoded virtual paths.
 */
export function parseMultistatus(xml, prefix, requested) {
  const want = normalizeDavPath(requested);
  const blocks = String(xml || "").split(/<[\w.-]*:?response[>\s]/i).slice(1);
  const rows = [];
  for (const block of blocks) {
    const href = xmlUnescape(prop(block, "href")).trim();
    if (!href) continue;
    let pathname = href;
    try {
      pathname = new URL(href, "http://x/").pathname;
    } catch {
      /* keep raw */
    }
    let decoded = pathname;
    try {
      decoded = decodeURIComponent(pathname);
    } catch {
      /* keep raw */
    }
    let virtual = decoded;
    if (prefix && (virtual === prefix || virtual.startsWith(`${prefix}/`))) virtual = virtual.slice(prefix.length) || "/";
    virtual = normalizeDavPath(virtual);
    const resource = prop(block, "resourcetype");
    const directory = /collection/i.test(resource);
    const size = Number(prop(block, "getcontentlength")) || 0;
    const modifiedText = xmlUnescape(prop(block, "getlastmodified")).trim();
    const modified = modifiedText ? Date.parse(modifiedText) : NaN;
    const freeText = prop(block, "quota-available-bytes");
    const usedText = prop(block, "quota-used-bytes");
    const free = freeText === "" ? null : Number(freeText);
    const used = usedText === "" ? null : Number(usedText);
    const quota = free != null && used != null && Number.isFinite(free) && Number.isFinite(used) ? { free, used, total: free + used } : null;
    const access = /rw/i.test(prop(block, "drivebay-access")) ? "rw" : /ro/i.test(prop(block, "drivebay-access")) ? "ro" : "";
    const nameProp = xmlUnescape(prop(block, "displayname")).trim();
    rows.push({
      path: virtual,
      name: virtual === "/" ? nameProp || "Storage" : baseName(virtual),
      directory,
      size: directory ? 0 : size,
      modified: Number.isFinite(modified) ? modified : null,
      quota,
      access,
    });
  }
  const self = rows.find((row) => row.path === want) || null;
  const entries = rows.filter((row) => row.path !== want);
  return { self, entries };
}

export function sortEntries(entries, key = "name", dir = "asc") {
  const sign = dir === "desc" ? -1 : 1;
  const out = [...entries];
  out.sort((a, b) => {
    if (a.directory !== b.directory) return a.directory ? -1 : 1;
    let cmp = 0;
    if (key === "size") cmp = (a.size || 0) - (b.size || 0);
    else if (key === "modified") cmp = (a.modified || 0) - (b.modified || 0);
    else if (key === "type") cmp = extOf(a.name).localeCompare(extOf(b.name)) || a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: "base" });
    else cmp = a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: "base" });
    return cmp * sign;
  });
  return out;
}

export function extOf(name) {
  const dot = String(name || "").lastIndexOf(".");
  return dot > 0 ? name.slice(dot + 1).toLowerCase() : "";
}

export function describeFailure(status, body = "") {
  const text = String(body || "").trim().split("\n")[0].slice(0, 200);
  if (status === 0 || status == null) return { code: "offline", message: "Could not reach that machine. Is it on, and on your network or Tailscale?" };
  if (status === 401) return { code: "unauthorized", message: "That machine no longer trusts this computer. Join it again from My machines." };
  if (status === 403) return { code: "denied", message: text || "That machine does not allow this." };
  if (status === 404) return { code: "missing", message: "That item is gone. Refresh the folder." };
  if (status === 405) return { code: "denied", message: "That machine does not allow this here." };
  if (status === 409) return { code: "conflict", message: text && text !== "Cannot create" ? text : "Could not do that here. The name may be taken, or the folder is missing." };
  if (status === 412) return { code: "exists", message: "Something with that name is already there." };
  if (status === 413) return { code: "toolarge", message: "That file is too big for the machine to accept." };
  if (status === 507) return { code: "space", message: "That machine is out of space." };
  if (status === 504) return { code: "offline", message: "That machine stopped answering." };
  if (status >= 500) return { code: "server", message: `That machine had a problem (HTTP ${status}).${text ? ` ${text}` : ""}` };
  return { code: "error", message: `Could not do that (HTTP ${status}).` };
}
