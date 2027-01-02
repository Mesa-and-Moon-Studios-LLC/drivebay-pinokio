/**
 * Moving the network folders (Shared + each person's private folder) to a new main device.
 *
 * Two choices, both started on the NEW main device by the owner:
 *  - "move":  copy every file from the old main device over the admin link, check every file's size and
 *             SHA-256, switch the main device, and only then ask the old device to delete its copy.
 *             Any failure before the switch stops here. The old copy is untouched and it stays the main device.
 *  - "empty": create empty Shared and per-person folders here and switch. The old folders are left alone.
 * Members keep reaching the old main device until the switch; nothing is deleted before the copy is verified.
 */

import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { loadIdentity, loadLinkedTokens } from "./linked-store.mjs";
import { ensureNetworkFolders, loadMembersState, networkFolderRoot } from "./linked-members.mjs";

export const CHUNK_BYTES = 4 * 1024 * 1024;
const STAGING = ".incoming-move";
const ROOTS = ["Shared", "Users"];
const running = new Set();

function stateFile(home) {
  return path.join(home, "network-move.json");
}

export function loadMoveState(home) {
  try {
    return JSON.parse(fs.readFileSync(stateFile(home), "utf8"));
  } catch {
    return null;
  }
}

function saveMoveState(home, patch) {
  const next = { ...(loadMoveState(home) || {}), ...patch, updatedAt: Date.now() };
  fs.writeFileSync(stateFile(home), JSON.stringify(next, null, 2));
  return next;
}

/** What the settings page may see. No paths outside the folder names, no tokens. */
export function publicMoveStatus(home) {
  const s = loadMoveState(home);
  if (!s) return null;
  return {
    id: s.id || "", mode: s.mode || "", phase: s.phase || "", sourceName: s.sourceName || "",
    total: s.total || 0, done: s.done || 0, bytes: s.bytes || 0, totalBytes: s.totalBytes || 0,
    error: s.error || "", note: s.note || "", oldRemoved: s.oldRemoved === true,
    startedAt: s.startedAt || 0, finishedAt: s.finishedAt || 0,
  };
}

function sha256File(file) {
  const hash = crypto.createHash("sha256");
  const fd = fs.openSync(file, "r");
  try {
    const buf = Buffer.allocUnsafe(1024 * 1024);
    let n;
    while ((n = fs.readSync(fd, buf, 0, buf.length, null)) > 0) hash.update(buf.subarray(0, n));
  } finally {
    fs.closeSync(fd);
  }
  return hash.digest("hex");
}

/** A relative path under Shared/ or Users/ with no way out of the folder. */
export function safeRel(rel) {
  const text = String(rel || "");
  if (!text || text.includes("\0") || text.includes("\\") || text.startsWith("/") || /^[A-Za-z]:/.test(text)) return "";
  const parts = text.split("/");
  if (parts.some((p) => !p || p === "." || p === "..")) return "";
  if (!ROOTS.includes(parts[0])) return "";
  return parts.join("/");
}

/** Regular files and folders only; links are skipped so a link can never lead outside. */
export function scanNetworkFolders(home, root = networkFolderRoot(home)) {
  const dirs = [];
  const files = [];
  const walk = (abs, rel) => {
    let entries = [];
    try {
      entries = fs.readdirSync(abs, { withFileTypes: true });
    } catch {
      return;
    }
    entries.sort((a, b) => (a.name < b.name ? -1 : 1));
    for (const entry of entries) {
      const childRel = rel ? `${rel}/${entry.name}` : entry.name;
      const childAbs = path.join(abs, entry.name);
      if (entry.isSymbolicLink()) continue;
      if (entry.isDirectory()) {
        dirs.push(childRel);
        walk(childAbs, childRel);
      } else if (entry.isFile()) {
        files.push({ rel: childRel, size: fs.statSync(childAbs).size, sha256: sha256File(childAbs) });
      }
    }
  };
  for (const name of ROOTS) {
    if (fs.existsSync(path.join(root, name))) {
      dirs.push(name);
      walk(path.join(root, name), name);
    }
  }
  return { dirs, files };
}

export function manifestHash({ dirs, files }) {
  const h = crypto.createHash("sha256");
  for (const d of [...dirs].sort()) h.update(`d\0${d}\n`);
  for (const f of [...files].sort((a, b) => (a.rel < b.rel ? -1 : 1))) h.update(`f\0${f.rel}\0${f.size}\0${f.sha256}\n`);
  return h.digest("hex");
}

/** Host side: the list the new main device copies from. */
export function networkManifest(home) {
  const scanned = scanNetworkFolders(home);
  return {
    ok: true,
    dirs: scanned.dirs,
    files: scanned.files,
    count: scanned.files.length,
    totalBytes: scanned.files.reduce((n, f) => n + f.size, 0),
    manifestHash: manifestHash(scanned),
  };
}

/** Host side: one chunk of one file. */
export function networkChunk(home, rel, offset, length) {
  const safe = safeRel(rel);
  if (!safe) return { ok: false, status: 400, error: "That path is not part of the network folders." };
  const root = path.resolve(networkFolderRoot(home));
  const abs = path.resolve(root, ...safe.split("/"));
  if (!abs.startsWith(root + path.sep)) return { ok: false, status: 400, error: "That path is not part of the network folders." };
  let st;
  try {
    st = fs.lstatSync(abs);
  } catch {
    return { ok: false, status: 404, error: "Missing" };
  }
  if (!st.isFile()) return { ok: false, status: 404, error: "Missing" };
  const start = Math.max(0, Math.floor(Number(offset) || 0));
  const want = Math.min(CHUNK_BYTES, Math.max(0, Math.floor(Number(length) || CHUNK_BYTES)));
  const buf = Buffer.alloc(Math.max(0, Math.min(want, st.size - start)));
  if (buf.length) {
    const fd = fs.openSync(abs, "r");
    try {
      fs.readSync(fd, buf, 0, buf.length, start);
    } finally {
      fs.closeSync(fd);
    }
  }
  return { ok: true, data: buf, size: st.size };
}

/**
 * Host side: delete the old copy, but only if it still matches what the new main device verified.
 * Anything added or changed since the manifest keeps the old copy in place.
 */
export function retireNetworkFolders(home, expectedHash) {
  const scanned = scanNetworkFolders(home);
  if (!expectedHash || manifestHash(scanned) !== expectedHash) {
    return { ok: false, status: 409, error: "The old folders changed after they were copied, so they were kept." };
  }
  const root = networkFolderRoot(home);
  let removed = 0;
  for (const f of scanned.files) {
    fs.rmSync(path.join(root, ...f.rel.split("/")), { force: true });
    removed += 1;
  }
  for (const d of [...scanned.dirs].sort((a, b) => b.length - a.length)) {
    try {
      fs.rmdirSync(path.join(root, ...d.split("/")));
    } catch {
      /* not empty or already gone */
    }
  }
  return { ok: true, removed };
}

function uniqueName(dir, rel, tag) {
  const ext = path.posix.extname(rel);
  const stem = rel.slice(0, rel.length - ext.length);
  let n = 0;
  for (;;) {
    const candidate = `${stem} (from ${tag}${n ? ` ${n + 1}` : ""})${ext}`;
    if (!fs.existsSync(path.join(dir, ...candidate.split("/")))) return candidate;
    n += 1;
  }
}

function fail(home, error, extra = {}) {
  return saveMoveState(home, { phase: "failed", error, finishedAt: Date.now(), ...extra });
}

/**
 * Run on the new main device. `setMain(machineId)` switches the main device in the cloud and must return {ok}.
 * `fetchImpl(url, init)` talks to the old main device (fetch in production).
 */
export async function runMainDeviceMove(home, { mode, sourceId = "", sourceName = "", setMain, fetchImpl = fetch, resolveSource } = {}) {
  const selfId = loadIdentity(home)?.machineId || "";
  if (!home || !selfId) return { ok: false, error: "This machine has not registered yet." };
  if (mode !== "move" && mode !== "empty") return { ok: false, error: "Choose to move the folders or start with empty ones." };
  if (running.has(home)) return { ok: false, error: "A move is already running." };
  running.add(home);
  const id = crypto.randomBytes(6).toString("hex");
  try {
    saveMoveState(home, { id, mode, phase: "starting", sourceName, total: 0, done: 0, bytes: 0, totalBytes: 0, error: "", note: "", oldRemoved: false, startedAt: Date.now(), finishedAt: 0 });
    if (mode === "empty") {
      ensureNetworkFolders(home);
      for (const [memberKey, row] of Object.entries(loadMembersState(home).members || {})) {
        if (row?.status !== "revoked") ensureNetworkFolders(home, memberKey);
      }
      saveMoveState(home, { phase: "switching" });
      const switched = await setMain(selfId);
      if (!switched?.ok) return { ok: false, state: fail(home, switched?.error || "Could not switch the main device.") };
      return { ok: true, state: saveMoveState(home, { phase: "done", note: "Empty folders were created here. The old folders were left on the old main device.", finishedAt: Date.now() }) };
    }

    // ---- move ----
    const source = resolveSource ? await resolveSource(sourceId) : null;
    if (!source?.origin || !source.token) {
      return { ok: false, state: fail(home, "This computer has no admin link to the old main device. Link it first, or start with empty folders.") };
    }
    const call = async (pathName, body) => {
      const res = await fetchImpl(`${source.origin}${pathName}`, {
        method: "POST",
        headers: { authorization: `Bearer ${source.token}`, "content-type": "application/json", accept: "*/*" },
        body: JSON.stringify(body || {}),
        signal: AbortSignal.timeout(120000),
      });
      return res;
    };
    saveMoveState(home, { phase: "listing" });
    let manifest;
    try {
      const res = await call("/api/link/network-folders/manifest", {});
      if (!res.ok) throw new Error(`The old main device answered ${res.status}.`);
      manifest = await res.json();
    } catch (err) {
      return { ok: false, state: fail(home, `Could not read the old main device: ${err?.message || err}`) };
    }
    const files = (manifest.files || []).filter((f) => safeRel(f.rel));
    if (files.length !== (manifest.files || []).length) return { ok: false, state: fail(home, "The old main device listed a path outside its network folders. Nothing was copied.") };
    const root = networkFolderRoot(home);
    const stage = path.join(root, STAGING);
    saveMoveState(home, { phase: "copying", total: files.length, done: 0, bytes: 0, totalBytes: manifest.totalBytes || 0 });

    // ---- copy (resumable: a staged file that already matches is kept) ----
    let doneBytes = 0;
    for (const [i, f] of files.entries()) {
      const target = path.join(stage, ...f.rel.split("/"));
      fs.mkdirSync(path.dirname(target), { recursive: true });
      const alreadyThere = fs.existsSync(target) && fs.statSync(target).size === f.size && sha256File(target) === f.sha256;
      if (!alreadyThere) {
        const part = `${target}.part`;
        try {
          fs.rmSync(part, { force: true });
          const fd = fs.openSync(part, "w");
          try {
            let offset = 0;
            do {
              const res = await call("/api/link/network-folders/chunk", { rel: f.rel, offset, length: CHUNK_BYTES });
              if (!res.ok) throw new Error(`${f.rel}: the old main device answered ${res.status}.`);
              const data = Buffer.from(await res.arrayBuffer());
              if (!data.length && offset < f.size) throw new Error(`${f.rel}: the copy stopped early.`);
              fs.writeSync(fd, data);
              offset += data.length;
            } while (offset < f.size);
          } finally {
            fs.closeSync(fd);
          }
          if (fs.statSync(part).size !== f.size || sha256File(part) !== f.sha256) throw new Error(`${f.rel}: the copy does not match (size or checksum).`);
          fs.renameSync(part, target);
        } catch (err) {
          fs.rmSync(part, { force: true });
          return { ok: false, state: fail(home, `Copy stopped, the old folders were not touched: ${err?.message || err}`) };
        }
      }
      doneBytes += f.size;
      saveMoveState(home, { done: i + 1, bytes: doneBytes });
    }

    // ---- verify the staged copy against the manifest ----
    saveMoveState(home, { phase: "verifying" });
    for (const f of files) {
      const target = path.join(stage, ...f.rel.split("/"));
      if (!fs.existsSync(target) || fs.statSync(target).size !== f.size || sha256File(target) !== f.sha256) {
        return { ok: false, state: fail(home, `Verification failed for ${f.rel}. The old folders were not touched.`) };
      }
    }

    // ---- merge into place (never overwrite a different file here; keep both) ----
    saveMoveState(home, { phase: "merging" });
    const finalRel = new Map();
    try {
      for (const d of manifest.dirs || []) if (safeRel(d)) fs.mkdirSync(path.join(root, ...d.split("/")), { recursive: true });
      for (const f of files) {
        const staged = path.join(stage, ...f.rel.split("/"));
        let rel = f.rel;
        const dest = path.join(root, ...rel.split("/"));
        if (fs.existsSync(dest)) {
          if (fs.statSync(dest).size === f.size && sha256File(dest) === f.sha256) {
            finalRel.set(f.rel, rel);
            fs.rmSync(staged, { force: true });
            continue;
          }
          rel = uniqueName(root, f.rel, sourceName || "old main device");
        }
        const out = path.join(root, ...rel.split("/"));
        fs.mkdirSync(path.dirname(out), { recursive: true });
        fs.renameSync(staged, out);
        finalRel.set(f.rel, rel);
      }
    } catch (err) {
      return { ok: false, state: fail(home, `Could not place the copied folders: ${err?.message || err}. The old folders were not touched.`) };
    }
    for (const f of files) {
      const out = path.join(root, ...finalRel.get(f.rel).split("/"));
      if (!fs.existsSync(out) || fs.statSync(out).size !== f.size || sha256File(out) !== f.sha256) {
        return { ok: false, state: fail(home, `Verification failed after placing ${f.rel}. The old folders were not touched.`) };
      }
    }
    fs.rmSync(stage, { recursive: true, force: true });
    ensureNetworkFolders(home);
    for (const [memberKey, row] of Object.entries(loadMembersState(home).members || {})) {
      if (row?.status !== "revoked") ensureNetworkFolders(home, memberKey);
    }

    // ---- switch ----
    saveMoveState(home, { phase: "switching" });
    const switched = await setMain(selfId);
    if (!switched?.ok) {
      return { ok: false, state: fail(home, `${switched?.error || "Could not switch the main device."} The old main device is still the main device and its folders are untouched.`) };
    }

    // ---- remove the old copy (only now, and only if it still matches what was verified) ----
    saveMoveState(home, { phase: "removing-old" });
    try {
      const res = await call("/api/link/network-folders/retire", { manifestHash: manifest.manifestHash });
      const answer = await res.json().catch(() => ({}));
      if (!res.ok || !answer.ok) {
        return { ok: true, state: saveMoveState(home, { phase: "done", oldRemoved: false, note: `This is now the main device. The old copy was kept: ${answer.error || `the old main device answered ${res.status}`}.`, finishedAt: Date.now() }) };
      }
    } catch (err) {
      return { ok: true, state: saveMoveState(home, { phase: "done", oldRemoved: false, note: `This is now the main device. The old copy was kept because the old main device could not be reached: ${err?.message || err}.`, finishedAt: Date.now() }) };
    }
    return { ok: true, state: saveMoveState(home, { phase: "done", oldRemoved: true, note: "Folders moved and checked. The old copy was deleted.", finishedAt: Date.now() }) };
  } finally {
    running.delete(home);
  }
}

/** The admin link to another of the owner's machines, from linked-tokens.json. */
export function sourceFromLinks(home, machineId) {
  const row = loadLinkedTokens(home)?.[machineId];
  if (!row?.token || row.scope !== "full" || !row.url) return null;
  try {
    return { origin: new URL(row.url).origin, token: row.token };
  } catch {
    return null;
  }
}
