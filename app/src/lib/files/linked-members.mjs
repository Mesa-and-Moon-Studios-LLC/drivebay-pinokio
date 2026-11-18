/**
 * Invited users (members) on a DriveBay network.
 * Owner devices remain trusted admins. Invited people use a separate user
 * join password, must be approved on a trusted admin device, and only see
 * the Shared folder (read-only by default), their private folder (read and
 * write), and any extra folders the owner grants. Enforcement happens here
 * and on the file server, not only in the UI.
 */

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { newDek, unwrapDek, unwrapWithPassphrase, wrapDek, wrapWithPassphrase } from "./linked-crypto.mjs";
import { loadAccount, loadFirebaseConfig, writePrivate } from "./linked-store.mjs";

export const USER_JOIN_KIND = "user-join";
export const SHARED_FOLDER_NAME = "Shared";
export const PRIVATE_FOLDER_LABEL = "My folder";

export function newUjk() {
  return newDek();
}

export function membersPath(home) {
  return home ? path.join(home, "members.json") : "";
}

export function networkFolderRoot(home) {
  return home ? path.join(home, "network-folders") : "";
}

export function sharedFolderPath(home) {
  return path.join(networkFolderRoot(home), "Shared");
}

export function privateFolderPath(home, memberKey) {
  const id = safeMemberDir(memberKey);
  return path.join(networkFolderRoot(home), "Users", id);
}

export function safeMemberDir(memberKey) {
  const raw = String(memberKey || "").trim();
  const cleaned = raw.replace(/[^A-Za-z0-9_-]/g, "").slice(0, 80);
  return cleaned || "member";
}

export function defaultMemberGrants() {
  return [
    { machineId: "*", path: "shared", kind: "shared", access: "ro", remoteAccess: false },
    { machineId: "*", path: "private", kind: "private", access: "rw", remoteAccess: false },
  ];
}

export function loadMembersState(home) {
  const file = membersPath(home);
  if (!file || !fs.existsSync(file)) {
    return { userJoinSet: false, ujkWrap: null, members: {} };
  }
  try {
    const parsed = JSON.parse(fs.readFileSync(file, "utf8"));
    if (!parsed || typeof parsed !== "object") return { userJoinSet: false, ujkWrap: null, members: {} };
    return {
      userJoinSet: parsed.userJoinSet === true,
      ujkWrap: parsed.ujkWrap && typeof parsed.ujkWrap === "object" ? parsed.ujkWrap : null,
      members: parsed.members && typeof parsed.members === "object" ? parsed.members : {},
    };
  } catch {
    return { userJoinSet: false, ujkWrap: null, members: {} };
  }
}

export function saveMembersState(home, state) {
  return writePrivate(membersPath(home), {
    userJoinSet: state?.userJoinSet === true,
    ujkWrap: state?.ujkWrap || null,
    members: state?.members || {},
  });
}

const ujkCache = new Map();

export function clearUjk(home) {
  if (home) ujkCache.delete(path.resolve(home));
  else ujkCache.clear();
}

export function loadUjk(home, dek) {
  if (!home) return null;
  const key = path.resolve(home);
  if (ujkCache.has(key)) return ujkCache.get(key);
  const state = loadMembersState(home);
  if (!state.ujkWrap || !dek) return null;
  try {
    const opened = unwrapLocalUjk(dek, state.ujkWrap);
    ujkCache.set(key, opened);
    return opened;
  } catch {
    return null;
  }
}

function unwrapLocalUjk(dek, wrap) {
  return unwrapDek(Buffer.from(dek), wrap.nonce, wrap.wrappedDek || wrap.wrappedKey);
}

export function cacheUjk(home, ujk) {
  if (home && ujk) ujkCache.set(path.resolve(home), ujk);
  return ujk;
}

export function ensureNetworkFolders(home, memberKey = "") {
  const root = networkFolderRoot(home);
  if (!root) return { ok: false, error: "This machine has no data folder." };
  fs.mkdirSync(sharedFolderPath(home), { recursive: true });
  if (memberKey) fs.mkdirSync(privateFolderPath(home, memberKey), { recursive: true });
  return { ok: true, shared: sharedFolderPath(home), private: memberKey ? privateFolderPath(home, memberKey) : "" };
}

export function removePrivateFolder(home, memberKey) {
  const dir = privateFolderPath(home, memberKey);
  if (!dir || !fs.existsSync(dir)) return { ok: true, missing: true };
  fs.rmSync(dir, { recursive: true, force: true });
  return { ok: true };
}

/**
 * Folders a user grant may see on this host. Never includes another user's
 * private folder, and never falls back to the whole drive.
 */
export function foldersForUserGrant(home, grant, selfId = "") {
  const memberKey = String(grant?.memberKey || grant?.peerId || "");
  const listed = Array.isArray(grant?.folders) && grant.folders.length ? grant.folders : defaultMemberGrants();
  const hostId = selfId || "";
  const folders = [];
  const seen = new Set();
  for (const row of listed) {
    const machineId = String(row.machineId || "*");
    if (machineId !== "*" && hostId && machineId !== hostId) continue;
    const kind = row.kind || (row.path === "shared" ? "shared" : row.path === "private" ? "private" : "custom");
    let folderPath = "";
    let name = "";
    if (kind === "shared" || row.path === "shared") {
      folderPath = sharedFolderPath(home);
      name = SHARED_FOLDER_NAME;
    } else if (kind === "private" || row.path === "private") {
      if (!memberKey) continue;
      folderPath = privateFolderPath(home, memberKey);
      name = PRIVATE_FOLDER_LABEL;
    } else {
      folderPath = String(row.path || "").trim();
      name = String(row.name || path.basename(folderPath.replace(/[\\/]+$/, "")) || "Folder");
    }
    if (!folderPath) continue;
    const key = folderPath.toLowerCase();
    if (seen.has(key)) continue;
    seen.add(key);
    folders.push({
      path: folderPath,
      name,
      access: row.access === "rw" ? "rw" : "ro",
      kind,
    });
  }
  if (memberKey) ensureNetworkFolders(home, memberKey);
  return { folders, remoteAccess: grant?.remoteAccess === true };
}

export function userGrantAllowsRemote(grant) {
  return grant?.scope === "user" && grant?.remoteAccess === true;
}

export function isUserGrant(grant) {
  return grant?.scope === "user" || grant?.role === "user";
}

export function isAdminGrant(grant) {
  return grant?.scope === "full" && grant?.role !== "user";
}

export function setLocalMember(home, member) {
  const state = loadMembersState(home);
  const key = String(member.memberKey || "");
  if (!key) return state;
  state.members[key] = {
    email: String(member.email || ""),
    memberUid: String(member.memberUid || ""),
    provider: String(member.provider || ""),
    status: String(member.status || "invited"),
    keepFolder: member.keepFolder !== false,
    grants: Array.isArray(member.grants) && member.grants.length ? member.grants : defaultMemberGrants(),
  };
  saveMembersState(home, state);
  if (member.status === "active" || member.status === "invited") {
    ensureNetworkFolders(home, key);
  }
  return state;
}

export function localMember(home, memberKey) {
  return loadMembersState(home).members?.[memberKey] || null;
}

export function applyRemovedMember(home, memberKey, keepFolder) {
  const state = loadMembersState(home);
  if (state.members[memberKey]) {
    state.members[memberKey] = { ...state.members[memberKey], status: "revoked", keepFolder: keepFolder !== false };
  }
  saveMembersState(home, state);
  if (keepFolder === false) removePrivateFolder(home, memberKey);
  return state;
}

/**
 * Create or rotate the user join key and wrap it with the user password
 * (for invited people) and with the account DEK (for the owner's devices).
 * The password and the key are not stored in plaintext.
 */
export function setUserJoinPassword(home, passphrase, dek) {
  const password = String(passphrase || "");
  if (password.length < 8) return { ok: false, error: "Use at least 8 characters for the user join password." };
  if (!dek) return { ok: false, error: "Unlock the machine list on this computer first." };
  let ujk = loadUjk(home, dek);
  if (!ujk) ujk = newUjk();
  const passWrap = wrapWithPassphrase(ujk, password);
  const dekWrap = wrapDek(ujk, Buffer.from(dek));
  const state = loadMembersState(home);
  state.userJoinSet = true;
  state.ujkWrap = { nonce: dekWrap.nonce, wrappedDek: dekWrap.wrappedDek };
  saveMembersState(home, state);
  cacheUjk(home, ujk);
  return {
    ok: true,
    wraps: [
      { ...passWrap, kind: "passphrase", wrappedKey: passWrap.wrappedDek },
      {
        wrapId: crypto.randomUUID(),
        kind: "dek",
        alg: "aes-256-gcm",
        wrappedKey: dekWrap.wrappedDek,
        wrappedDek: dekWrap.wrappedDek,
        nonce: dekWrap.nonce,
        salt: "",
        params: {},
      },
    ],
  };
}

/** Unlock the user join key with the invited-user password. */
export function unlockUserJoinKey(wraps, passphrase) {
  const list = Array.isArray(wraps) ? wraps : wraps ? [wraps] : [];
  const pass = list.find((row) => row?.kind === "passphrase") || list[0];
  if (!pass) return { ok: false, error: "No user join password is set yet." };
  try {
    const ujk = unwrapWithPassphrase({ ...pass, wrappedDek: pass.wrappedDek || pass.wrappedKey }, passphrase);
    return { ok: true, ujk };
  } catch {
    return { ok: false, error: "The user join password did not match." };
  }
}

export function unlockUserJoinKeyWithDek(home, dek, wraps = []) {
  const local = loadUjk(home, dek);
  if (local) return { ok: true, ujk: local };
  const dekWrap = (wraps || []).find((row) => row?.kind === "dek");
  if (!dekWrap || !dek) return { ok: false, error: "The user join key is not on this machine yet." };
  try {
    const ujk = unwrapDek(Buffer.from(dek), dekWrap.nonce, dekWrap.wrappedKey || dekWrap.wrappedDek);
    cacheUjk(home, ujk);
    const state = loadMembersState(home);
    state.userJoinSet = true;
    state.ujkWrap = { nonce: dekWrap.nonce, wrappedDek: dekWrap.wrappedKey || dekWrap.wrappedDek };
    saveMembersState(home, state);
    return { ok: true, ujk };
  } catch {
    return { ok: false, error: "Could not open the user join key." };
  }
}

async function cloudCall(home, { method = "GET", body, fetchImpl = fetch } = {}) {
  const config = loadFirebaseConfig(home);
  if (!config?.ready || !config.cloudApi) {
    return { ok: false, error: "Mesa and Moon sign-in is not configured on this machine." };
  }
  const cloud = await import("./linked-cloud.mjs");
  const account = loadAccount(home);
  if (!account?.idToken) return { ok: false, error: "Sign in to Mesa and Moon on this machine first." };
  // Refresh if the helper exists; otherwise use the saved token.
  let token = account.idToken;
  if (typeof cloud.refreshFirebase === "function" && account.refreshToken && account.expiresAt && account.expiresAt < Date.now() + 60_000) {
    try {
      const next = await cloud.refreshFirebase(config, account.refreshToken, fetchImpl);
      if (next?.idToken) token = next.idToken;
    } catch {
      /* use the current token */
    }
  }
  const res = await fetchImpl(`${config.cloudApi}/members.php`, {
    method,
    headers: {
      authorization: `Bearer ${token}`,
      ...(body ? { "content-type": "application/json" } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  let data = null;
  try {
    data = await res.json();
  } catch {
    data = null;
  }
  if (!res.ok) {
    return { ok: false, error: data?.error || "The Mesa and Moon cloud did not accept that request.", status: res.status, data };
  }
  return { ok: true, ...(data || {}) };
}

export async function fetchPeople(home, fetchImpl = fetch) {
  const result = await cloudCall(home, { method: "GET", fetchImpl });
  if (result.ok && Array.isArray(result.members)) {
    for (const member of result.members) {
      if (member?.memberKey) setLocalMember(home, member);
    }
  }
  return result;
}

export async function invitePerson(home, { email, provider = "" }, fetchImpl = fetch) {
  const result = await cloudCall(home, { method: "POST", body: { action: "invite", email, provider }, fetchImpl });
  if (result.ok && result.member) setLocalMember(home, result.member);
  return result;
}

export async function acceptInvite(home, ownerUid = "", fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "accept", ownerUid }, fetchImpl });
}

export async function publishUserJoinWraps(home, wraps, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "set-user-join", wraps }, fetchImpl });
}

export async function savePeopleGrants(home, memberKey, grants, fetchImpl = fetch) {
  const result = await cloudCall(home, { method: "POST", body: { action: "set-grants", memberKey, grants }, fetchImpl });
  if (result.ok) {
    const state = loadMembersState(home);
    if (state.members[memberKey]) {
      state.members[memberKey].grants = result.grants || grants;
      saveMembersState(home, state);
    }
  }
  return result;
}

export async function removePerson(home, memberKey, keepFolder, fetchImpl = fetch) {
  const result = await cloudCall(home, { method: "POST", body: { action: "remove", memberKey, keepFolder: keepFolder !== false }, fetchImpl });
  if (result.ok) applyRemovedMember(home, memberKey, keepFolder);
  return result;
}

export async function registerMemberDevice(home, payload, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "register-device", ...payload }, fetchImpl });
}

export async function lookupMembership(home, input, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "membership", ...input }, fetchImpl });
}

export async function markDeviceApproved(home, machineId, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "approve-device", machineId }, fetchImpl });
}

export function publicPeople(home) {
  const state = loadMembersState(home);
  const members = Object.entries(state.members || {}).map(([memberKey, row]) => ({
    memberKey,
    email: row.email || "",
    memberUid: row.memberUid || "",
    provider: row.provider || "",
    status: row.status || "invited",
    keepFolder: row.keepFolder !== false,
    grants: Array.isArray(row.grants) ? row.grants : defaultMemberGrants(),
  }));
  return { userJoinSet: state.userJoinSet === true, members };
}

async function defaultLookupMember(home, { email, memberUid, memberKey, peerId }) {
  const state = loadMembersState(home);
  let member = null;
  if (memberKey && state.members[memberKey]) member = { memberKey, ...state.members[memberKey] };
  if (!member && email) {
    const found = Object.entries(state.members).find(([, row]) => String(row.email || "").toLowerCase() === String(email).toLowerCase());
    if (found) member = { memberKey: found[0], ...found[1] };
  }
  if (!member && memberUid) {
    const found = Object.entries(state.members).find(([, row]) => row.memberUid === memberUid);
    if (found) member = { memberKey: found[0], ...found[1] };
  }
  if (member && (member.status === "revoked")) return { ok: false, reason: "revoked" };
  if (member) {
    return {
      ok: true,
      role: "user",
      memberKey: member.memberKey,
      email: member.email,
      memberUid: member.memberUid || "",
      provider: member.provider || "",
      grants: member.grants || defaultMemberGrants(),
      publicKey: member.publicKey || "",
      remoteAccess: (member.grants || []).some((row) => row.remoteAccess === true),
    };
  }
  try {
    const cloud = await lookupMembership(home, { email, memberUid, memberKey, machineId: peerId });
    if (!cloud.ok || !cloud.member) return { ok: false, reason: "not-invited" };
    setLocalMember(home, cloud.member);
    return {
      ok: true,
      role: "user",
      memberKey: cloud.member.memberKey,
      email: cloud.member.email,
      memberUid: cloud.member.memberUid || "",
      provider: cloud.member.provider || "",
      grants: cloud.member.grants || defaultMemberGrants(),
      publicKey: cloud.device?.publicKey || "",
      remoteAccess: (cloud.member.grants || []).some((row) => row.remoteAccess === true),
    };
  } catch {
    return { ok: false, reason: "not-invited" };
  }
}

export { defaultLookupMember };
