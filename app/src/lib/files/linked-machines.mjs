/**
 * Linked machines for one Mesa and Moon login.
 * The cloud record is connection info only. Pair tokens, codes, folders,
 * and passwords stay on the machine that owns them.
 */

import crypto from "node:crypto";
import path from "node:path";
import { isTailnetAddress } from "./tailnet.mjs";
import { mountPlan, unmountPlan, volumeLabel } from "./phone-drive.mjs";

export const CLOUD_KEYS = [
  "machineId",
  "displayName",
  "type",
  "tailscaleHost",
  "lanAddress",
  "port",
  "publicKey",
  "lastSeen",
  "hidden",
  "directInternet",
  "publicHost",
];

export const MACHINE_TYPES = ["pc", "mac", "linux", "phone"];

export const ONLINE_MS = 120_000;

export const DIRECT_INTERNET_WARNING =
  "Direct internet opens this port on the public network. Anyone who can reach that port can try to connect. Your files stay on this machine and do not pass through Mesa and Moon servers. This is less safe than Tailscale. Turn it on only if you forwarded the port yourself.";

const CODE_TTL_MS = 10 * 60 * 1000;
const MAX_CODE_FAILURES = 5;

export function machineType(platform) {
  if (platform === "darwin") return "mac";
  if (platform === "linux") return "linux";
  if (platform === "android") return "phone";
  return "pc";
}

export function newMachineId() {
  return crypto.randomUUID();
}

export function newMachineKeys() {
  const { publicKey, privateKey } = crypto.generateKeyPairSync("ed25519");
  return {
    publicKey: publicKey.export({ type: "spki", format: "der" }).toString("base64"),
    privateKey: privateKey.export({ type: "pkcs8", format: "der" }).toString("base64"),
  };
}

export function hashSecret(secret, salt) {
  return crypto.createHash("sha256").update(String(salt)).update("\0").update(String(secret)).digest("hex");
}

function secretsEqual(a, b) {
  const left = Buffer.from(String(a));
  const right = Buffer.from(String(b));
  if (left.length !== right.length) return false;
  return crypto.timingSafeEqual(left, right);
}

function cleanText(value, max) {
  return String(value ?? "")
    .replace(/[\r\n\0]/g, " ")
    .trim()
    .slice(0, max);
}

function cleanHost(value) {
  let host = cleanText(value, 253).replace(/^\[|\]$/g, "");
  if (!host || /[\s/\\]/.test(host)) return "";
  return host;
}

/**
 * Accept a cloud body only when every key is connection info.
 * A password, token, code, or folder list refuses the whole body.
 */
export function sanitizeRegistration(input) {
  if (!input || typeof input !== "object" || Array.isArray(input)) {
    return { ok: false, error: "Machine record is not an object." };
  }
  const extra = Object.keys(input).filter((key) => !CLOUD_KEYS.includes(key));
  if (extra.length) return { ok: false, error: "That record is not connection info." };
  const machineId = cleanText(input.machineId, 64);
  if (!/^[A-Za-z0-9_-]{8,64}$/.test(machineId)) return { ok: false, error: "Machine id is invalid." };
  const displayName = cleanText(input.displayName, 80);
  if (!displayName) return { ok: false, error: "Display name is required." };
  const type = String(input.type || "");
  if (!MACHINE_TYPES.includes(type)) return { ok: false, error: "Machine type is invalid." };
  const port = Number(input.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535) return { ok: false, error: "Port is invalid." };
  const publicKey = cleanText(input.publicKey, 4096);
  if (publicKey.length < 16) return { ok: false, error: "Public key is required." };
  const lastSeen = cleanText(input.lastSeen, 40);
  if (!Number.isFinite(Date.parse(lastSeen))) return { ok: false, error: "Last seen is invalid." };
  const directInternet = input.directInternet === true;
  return {
    ok: true,
    machine: {
      machineId,
      displayName,
      type,
      tailscaleHost: cleanHost(input.tailscaleHost),
      lanAddress: cleanHost(input.lanAddress),
      port,
      publicKey,
      lastSeen,
      hidden: input.hidden === true,
      directInternet,
      publicHost: directInternet ? cleanHost(input.publicHost) : "",
    },
  };
}

export function visibleMachines(machines, selfId) {
  const self = String(selfId || "");
  return (Array.isArray(machines) ? machines : []).filter((row) => {
    const clean = sanitizeRegistration(row);
    if (!clean.ok) return false;
    return !clean.machine.hidden || clean.machine.machineId === self;
  }).map((row) => sanitizeRegistration(row).machine);
}

export function isOnline(lastSeen, now = Date.now()) {
  const seen = Date.parse(lastSeen);
  if (!Number.isFinite(seen)) return false;
  const delta = now - seen;
  if (delta < -5000) return false;
  return delta <= ONLINE_MS;
}

function hostLiteral(host) {
  return host.includes(":") && !host.startsWith("[") ? `[${host}]` : host;
}

function isIpv6Host(host) {
  return String(host || "").includes(":");
}

/**
 * Every reachable address, IPv4 Tailscale first, then IPv6 Tailscale, then LAN.
 * A public address is used only when this machine recorded that the owner opened the port.
 */
export function connectionCandidates(machine) {
  const rawAddresses = Array.isArray(machine?.addresses) ? machine.addresses : [];
  const rest = machine && typeof machine === "object" ? { ...machine } : machine;
  if (rest && typeof rest === "object") delete rest.addresses;
  const clean = sanitizeRegistration(rest);
  if (!clean.ok) return [];
  const row = clean.machine;
  const pathName = row.type === "phone" ? "/" : "/dav/";
  const classified = classifyAddresses(rawAddresses);
  const seen = new Set();
  const out = [];
  const add = (host, via, risk = false) => {
    const cleaned = cleanHost(host) || String(host || "").trim();
    if (!cleaned || seen.has(cleaned)) return;
    seen.add(cleaned);
    out.push({
      url: `http://${hostLiteral(cleaned)}:${row.port}${pathName}`,
      via,
      risk: risk === true,
      host: cleaned,
    });
  };
  const tailscale = [row.tailscaleHost, classified.tailscaleHost, ...rawAddresses]
    .map((host) => cleanHost(host) || String(host || "").trim())
    .filter((host) => host && isTailnetAddress(host));
  for (const host of tailscale.filter((item) => !isIpv6Host(item))) add(host, "tailscale");
  for (const host of tailscale.filter((item) => isIpv6Host(item))) add(host, "tailscale");
  const lan = [row.lanAddress, classified.lanAddress, ...rawAddresses]
    .map((host) => cleanHost(host) || String(host || "").trim())
    .filter((host) => host && isLan(host));
  for (const host of lan) add(host, "lan");
  if (row.directInternet && row.publicHost) add(row.publicHost, "public", true);
  return out;
}

/**
 * Tailscale, then LAN. A public address is used only when this machine
 * recorded that the owner opened the port. Prefers an IPv4 Tailscale address
 * when both v4 and v6 are listed, because some peers cannot reach the v6 path.
 */
export function connectionUrl(machine) {
  return connectionCandidates(machine)[0] || { url: "", via: "", risk: false };
}

export function classifyAddresses(addresses) {
  let tailscaleHost = "";
  let tailscaleV6 = "";
  let lanAddress = "";
  for (const raw of addresses || []) {
    const host = cleanHost(raw);
    if (!host) continue;
    if (isTailnetAddress(host)) {
      if (!isIpv6Host(host) && !tailscaleHost) tailscaleHost = host;
      else if (isIpv6Host(host) && !tailscaleV6) tailscaleV6 = host;
      continue;
    }
    if (!lanAddress && isLan(host)) lanAddress = host;
  }
  return { tailscaleHost: tailscaleHost || tailscaleV6, lanAddress };
}

function isLan(host) {
  if (isTailnetAddress(host)) return false;
  const parts = host.split(".");
  if (parts.length !== 4) return false;
  const nums = parts.map((part) => Number(part));
  if (nums.some((n) => !Number.isInteger(n) || n < 0 || n > 255)) return false;
  const [a, b] = nums;
  if (a === 10 || (a === 192 && b === 168)) return true;
  return a === 172 && b >= 16 && b <= 31;
}

export function safeMountName(name, machineId = "") {
  const base = cleanText(name, 40).replace(/[^A-Za-z0-9._ -]+/g, "").trim().replace(/\s+/g, " ");
  const stem = base || "Machine";
  const suffix = cleanText(machineId, 8).slice(0, 4);
  return suffix ? `${stem} ${suffix}`.trim() : stem;
}

export function linkedMountPoint(home, label) {
  const folder = String(label || "Machine").replace(/[\\/]/g, "").trim() || "Machine";
  return path.join(home || "", "Drivebay", folder);
}

export function linkedMountPlan({
  machine,
  secret,
  letter = "P",
  home,
  platform = process.platform,
  env,
  tools,
  takenLabels = [],
} = {}) {
  const target = connectionUrl(machine);
  if (!target.url) return { ok: false, error: "That machine has no Tailscale or LAN address." };
  if (target.risk && machine?.directInternet !== true) {
    return { ok: false, error: DIRECT_INTERNET_WARNING };
  }
  const clean = sanitizeRegistration(machine);
  const rawName = clean.ok ? clean.machine.displayName : "Machine";
  const label = volumeLabel(rawName, {
    taken: takenLabels,
    id: clean.ok ? clean.machine.machineId : "",
  }) || "Machine";
  const mountPoint = platform === "win32" ? "" : linkedMountPoint(home, label);
  const plan = mountPlan({
    platform,
    url: target.url,
    secret,
    letter,
    home,
    env,
    tools,
    mountPoint: mountPoint || undefined,
    allowPublic: target.risk,
    user: "drivebay",
    volumeName: label,
  });
  if (!plan.ok) return plan;
  return { ...plan, volumeLabel: label, userFacing: label, via: target.via, risk: target.risk, url: target.url };
}

export function linkedUnmountPlan(saved, options = {}) {
  if (!saved?.url) return { ok: false, error: "That machine is not mounted on this PC." };
  return unmountPlan({
    ...options,
    url: saved.url,
    method: saved.method,
    letter: saved.letter,
    mountPoint: saved.mountPoint,
    allowPublic: saved.via === "public",
    user: "drivebay",
  });
}

export function freshPairState() {
  return { code: null, grants: {}, pending: [] };
}

export function issueCode(state, { code, salt, now }) {
  return {
    ...state,
    code: {
      hash: hashSecret(code, salt),
      salt: String(salt),
      expiresAt: Number(now) + CODE_TTL_MS,
      failures: 0,
    },
  };
}

export function redeemCode(state, { code, peerId, name, now, token, tokenSalt }) {
  const current = state?.code;
  if (!current) return { ok: false, error: "This machine has no pairing code.", state };
  if (Number(now) > Number(current.expiresAt)) return { ok: false, error: "That pairing code expired.", state };
  if (current.failures >= MAX_CODE_FAILURES) {
    return { ok: false, error: "That pairing code is locked. Show a new code on this machine.", state };
  }
  if (!secretsEqual(hashSecret(code, current.salt), current.hash)) {
    return {
      ok: false,
      error: "That pairing code was refused.",
      state: { ...state, code: { ...current, failures: current.failures + 1 } },
    };
  }
  const id = cleanText(peerId, 64) || "peer";
  const granted = addGrant(state, { peerId: id, name, token, tokenSalt, now });
  return { ok: true, token: String(token), state: { ...granted, code: null } };
}

export function grantScopeOf(scope, role = "") {
  if (role === "user" || scope === "user") return "user";
  if (scope === "full") return "full";
  return "shares";
}

export function addGrant(state, { peerId, name, token, tokenSalt, now, scope = "shares", publicKey = "", role = "", memberKey = "", email = "", folders = null, remoteAccess = false, assigned = false }) {
  const resolved = grantScopeOf(scope, role);
  return {
    ...state,
    grants: {
      ...(state.grants || {}),
      [peerId]: {
        tokenHash: hashSecret(token, tokenSalt),
        salt: String(tokenSalt),
        name: cleanText(name, 80),
        createdAt: Number(now) || Date.now(),
        // "full" = every drive this machine shows locally (own machines that joined with the
        // admin join password and were approved). "user" = invited user, only granted folders.
        // "shares" = only the shared-folder list (6-digit code).
        scope: resolved,
        role: resolved === "user" ? "user" : resolved === "full" ? "admin" : "",
        memberKey: resolved === "user" ? cleanText(memberKey, 64) : "",
        email: resolved === "user" ? cleanText(email, 254) : "",
        folders: resolved === "user" && Array.isArray(folders) ? folders : undefined,
        remoteAccess: resolved === "user" && remoteAccess === true,
        // The owner assigned this member to this machine, so the grant follows that assignment (see linked-assign.mjs).
        assigned: resolved === "user" && assigned === true,
        publicKey: resolved === "full" || resolved === "user" ? cleanText(publicKey, 4096) : "",
      },
    },
  };
}

export const GRANT_SCOPES = ["shares", "full", "user"];

/** Which grant a pair token belongs to, or null. */
export function grantForToken(state, token) {
  for (const [peerId, grant] of Object.entries(state?.grants || {})) {
    if (!grant?.salt || !grant.tokenHash) continue;
    if (secretsEqual(hashSecret(token, grant.salt), grant.tokenHash)) {
      const scope = grantScopeOf(grant.scope, grant.role);
      return {
        peerId,
        scope,
        role: scope === "user" ? "user" : scope === "full" ? "admin" : "",
        name: grant.name || "",
        publicKey: grant.publicKey || "",
        memberKey: grant.memberKey || "",
        email: grant.email || "",
        folders: Array.isArray(grant.folders) ? grant.folders : undefined,
        remoteAccess: grant.remoteAccess === true,
        assigned: grant.assigned === true,
      };
    }
  }
  return null;
}

/** Forget a trusted or paired machine. Its token stops working on the next request. */
export function revokeGrant(state, peerId) {
  const grants = { ...(state?.grants || {}) };
  if (!Object.prototype.hasOwnProperty.call(grants, peerId)) return { ok: false, error: "That machine is not paired.", state };
  delete grants[peerId];
  return { ok: true, state: { ...state, grants } };
}

export function verifyPairToken(state, token) {
  const grants = Object.values(state?.grants || {});
  for (const grant of grants) {
    if (!grant?.salt || !grant.tokenHash) continue;
    if (secretsEqual(hashSecret(token, grant.salt), grant.tokenHash)) return true;
  }
  return false;
}

export function startRequest(state, { id, fromId, name, secret, salt, now, verified = false, publicKey = "", role = "", memberKey = "", email = "", folders = null, remoteAccess = false, assigned = false }) {
  const pending = (state.pending || []).filter((row) => Number(now) - Number(row.at) < CODE_TTL_MS).slice(-19);
  pending.push({
    id: cleanText(id, 64),
    fromId: cleanText(fromId, 64),
    name: cleanText(name, 80),
    secretHash: hashSecret(secret, salt),
    salt: String(salt),
    at: Number(now),
    token: "",
    tokenSalt: "",
    // True only when the join password proof and the device key were checked on this host.
    verified: verified === true,
    publicKey: verified === true ? cleanText(publicKey, 4096) : "",
    role: role === "user" ? "user" : "",
    memberKey: role === "user" ? cleanText(memberKey, 64) : "",
    email: role === "user" ? cleanText(email, 254) : "",
    folders: role === "user" && Array.isArray(folders) ? folders : undefined,
    remoteAccess: role === "user" && remoteAccess === true,
    assigned: role === "user" && verified === true && assigned === true,
  });
  return { ...state, pending };
}

export function approveRequest(state, id, { token, tokenSalt, now }) {
  const pending = (state.pending || []).map((row) => {
    if (row.id !== id || row.token) return row;
    return { ...row, token: String(token), tokenSalt: String(tokenSalt) };
  });
  const row = pending.find((item) => item.id === id && item.token === String(token));
  if (!row) return { ok: false, error: "That approval request is gone.", state };
  // A user join is always scope "user", even when the user password checked out.
  const scope = grantScopeOf(row.role === "user" ? "user" : row.verified === true ? "full" : "shares", row.role);
  const granted = addGrant({ ...state, pending: pending.map((item) => (item === row ? { ...item, scope } : item)) }, {
    peerId: row.fromId || id,
    name: row.name,
    token,
    tokenSalt,
    now,
    scope,
    role: row.role,
    memberKey: row.memberKey,
    email: row.email,
    folders: row.folders,
    remoteAccess: row.remoteAccess === true,
    assigned: row.assigned === true,
    publicKey: row.publicKey,
  });
  return { ok: true, state: granted };
}

export function denyRequest(state, id) {
  const pending = state?.pending || [];
  const row = pending.find((item) => item.id === id && !item.token);
  if (!row) return { ok: false, error: "That approval request is gone.", state };
  return { ok: true, state: { ...state, pending: pending.filter((item) => item !== row) } };
}

export function pollRequest(state, { id, secret }) {
  if (!(state.pending || []).some((row) => row.id === id)) {
    return { ok: false, missing: true, error: "That approval request is gone.", state };
  }
  let token = "";
  let scope = "shares";
  const pending = [];
  for (const row of state.pending || []) {
    if (row.id === id && row.token && secretsEqual(hashSecret(secret, row.salt), row.secretHash)) {
      token = row.token;
      scope = grantScopeOf(row.scope, row.role);
      continue;
    }
    pending.push(row);
  }
  if (!token) return { ok: false, error: "This machine has not approved that request yet.", state };
  return { ok: true, token, scope, state: { ...state, pending } };
}

export function publicPairState(state) {
  return {
    codeActive: Boolean(state?.code) && state.code.failures < MAX_CODE_FAILURES,
    pending: (state?.pending || [])
      .filter((row) => !row.token)
      .map((row) => ({
        id: row.id,
        fromId: row.fromId,
        name: row.name,
        at: row.at,
        join: row.verified === true,
        role: row.role === "user" ? "user" : "",
        email: row.email || "",
        memberKey: row.memberKey || "",
      })),
    grants: Object.entries(state?.grants || {}).map(([id, grant]) => ({
      id,
      name: grant.name || "",
      createdAt: grant.createdAt || 0,
      scope: grantScopeOf(grant.scope, grant.role),
      role: grant.role === "user" ? "user" : grantScopeOf(grant.scope, grant.role) === "full" ? "admin" : "",
      email: grant.email || "",
      memberKey: grant.memberKey || "",
      assigned: grant.assigned === true,
    })),
  };
}

export function normalizeShares(raw) {
  const folders = [];
  const seen = new Set();
  for (const row of raw?.folders || []) {
    const folderPath = String(row?.path ?? "").trim();
    if (!folderPath || folderPath.includes("\0")) continue;
    let name = safeMountName(row?.name || path.basename(folderPath.replace(/[\\/]+$/, "")));
    const key = name.toLowerCase();
    if (seen.has(key)) {
      let n = 2;
      while (seen.has(`${name} ${n}`.toLowerCase())) n += 1;
      name = `${name} ${n}`;
    }
    seen.add(name.toLowerCase());
    folders.push({
      path: folderPath,
      name,
      access: row?.access === "rw" ? "rw" : "ro",
    });
  }
  const directInternet = raw?.directInternet === true;
  return {
    hidden: raw?.hidden === true,
    directInternet,
    publicHost: directInternet ? cleanHost(raw?.publicHost) : "",
    folders,
  };
}

export function randomCode() {
  return String(crypto.randomInt(0, 1_000_000)).padStart(6, "0");
}

export function randomToken() {
  return `dbp_${crypto.randomBytes(32).toString("hex")}`;
}

/** Pairing request ids stay inside the 64-character cloud and pair-state limit. */
export function randomRequestId() {
  return crypto.randomBytes(16).toString("hex");
}

const DRIVE_LETTERS = "PQRSTUVWXYZDEFGHIJKLMNOAB";

/** Each linked machine gets its own Windows letter. C is never used. */
export function pickDriveLetter(records, machineId, requested = "P", blocked = []) {
  const used = new Set(
    [...(blocked || [])]
      .map((item) => String(item || "").toUpperCase().replace(":", "").slice(0, 1))
      .filter((letter) => /^[A-Z]$/.test(letter)),
  );
  used.add("C");
  for (const [id, row] of Object.entries(records || {})) {
    if (id === machineId) continue;
    const letter = String(row?.letter || "").toUpperCase().replace(":", "").slice(0, 1);
    if (/^[A-Z]$/.test(letter)) used.add(letter);
  }
  const requestedText = String(requested || "P").toUpperCase().replace(":", "").trim();
  const want = requestedText.length === 1 ? requestedText : "P";
  if (/^[A-Z]$/.test(want) && !used.has(want)) return want;
  for (const letter of DRIVE_LETTERS) {
    if (!used.has(letter)) return letter;
  }
  return "P";
}

export function randomSalt() {
  return crypto.randomBytes(16).toString("hex");
}

