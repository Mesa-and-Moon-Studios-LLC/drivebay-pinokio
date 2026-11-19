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
import { buildEnvelope, newDek, openEnvelope, unwrapDek, unwrapWithPassphrase, wrapDek, wrapWithPassphrase } from "./linked-crypto.mjs";
import { loadAccount, loadFirebaseConfig, loadIdentity, writePrivate } from "./linked-store.mjs";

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
    return { userJoinSet: false, ujkWrap: null, members: {}, inviteeUjkWraps: {} };
  }
  try {
    const parsed = JSON.parse(fs.readFileSync(file, "utf8"));
    if (!parsed || typeof parsed !== "object") return { userJoinSet: false, ujkWrap: null, members: {}, inviteeUjkWraps: {} };
    return {
      userJoinSet: parsed.userJoinSet === true,
      ujkWrap: parsed.ujkWrap && typeof parsed.ujkWrap === "object" ? parsed.ujkWrap : null,
      members: parsed.members && typeof parsed.members === "object" ? parsed.members : {},
      inviteeUjkWraps:
        parsed.inviteeUjkWraps && typeof parsed.inviteeUjkWraps === "object" ? parsed.inviteeUjkWraps : {},
    };
  } catch {
    return { userJoinSet: false, ujkWrap: null, members: {}, inviteeUjkWraps: {} };
  }
}

export function saveMembersState(home, state) {
  return writePrivate(membersPath(home), {
    userJoinSet: state?.userJoinSet === true,
    ujkWrap: state?.ujkWrap || null,
    members: state?.members || {},
    inviteeUjkWraps: state?.inviteeUjkWraps || {},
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
  const kindOf = (row) => row.kind || (row.path === "shared" ? "shared" : row.path === "private" ? "private" : "custom");
  // A row for this machine alone decides Shared / the private folder here, over the all-machines row.
  // access "none" means the owner switched that folder off on this machine; nothing is deleted.
  const here = new Set();
  for (const row of listed) {
    const k = kindOf(row);
    if ((k === "shared" || k === "private") && hostId && String(row.machineId || "*") === hostId) here.add(k);
  }
  for (const row of listed) {
    const machineId = String(row.machineId || "*");
    if (machineId !== "*" && hostId && machineId !== hostId) continue;
    const kind = kindOf(row);
    if (row.access === "none") continue;
    if ((kind === "shared" || kind === "private") && machineId === "*" && here.has(kind)) continue;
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

/** Whether Shared / the private folder are on for this person on one machine (a machine row beats the all-machines row). */
export function memberFolderState(grants, machineId) {
  const list = Array.isArray(grants) && grants.length ? grants : defaultMemberGrants();
  const out = {};
  for (const kind of ["shared", "private"]) {
    const rows = list.filter((row) => (row.kind || (row.path === kind ? kind : "")) === kind || row.path === kind);
    const own = rows.find((row) => String(row.machineId || "*") === machineId);
    const all = rows.find((row) => String(row.machineId || "*") === "*");
    const row = own || all;
    out[kind] = !!row && row.access !== "none";
  }
  return out;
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
  // The computer that sends the first invite becomes the main device (the cloud ignores this once one is chosen).
  const result = await cloudCall(home, { method: "POST", body: { action: "invite", email, provider, machineId: loadIdentity(home)?.machineId || "" }, fetchImpl });
  if (result.ok && result.member) setLocalMember(home, result.member);
  return result;
}

/** Owner: choose the main device. The cloud refuses a phone or anything that is not one of the owner's computers. */
export async function setMainDevice(home, machineId, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "set-main-device", machineId }, fetchImpl });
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

/** Tell the cloud this machine approved (or forgot) a person's device. Informational: the People list shows it locked. */
export async function noteMachineApproved(home, memberKey, machineId, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "note-machine-approved", memberKey, machineId }, fetchImpl });
}

export async function noteMachineForgotten(home, memberKey, machineId, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "note-machine-forgotten", memberKey, machineId }, fetchImpl });
}

/** Owner: also give this person access on these machines. Approving machine is kept; an empty list means the default. */
export async function saveMemberMachines(home, memberKey, machineIds, fetchImpl = fetch) {
  return cloudCall(home, { method: "POST", body: { action: "set-member-machines", memberKey, machineIds }, fetchImpl });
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

const inviteeUjkCache = new Map();

function inviteeCacheKey(home, ownerUid) {
  return `${path.resolve(home)}::${ownerUid}`;
}

export function cacheInviteeUjk(home, ownerUid, ujk) {
  if (home && ownerUid && ujk) inviteeUjkCache.set(inviteeCacheKey(home, ownerUid), ujk);
  return ujk;
}

export function clearInviteeUjk(home, ownerUid = "") {
  if (!home) {
    inviteeUjkCache.clear();
    return;
  }
  if (ownerUid) inviteeUjkCache.delete(inviteeCacheKey(home, ownerUid));
  else {
    const prefix = `${path.resolve(home)}::`;
    for (const key of inviteeUjkCache.keys()) {
      if (key.startsWith(prefix)) inviteeUjkCache.delete(key);
    }
  }
}

function inviteeWrapSecret(home) {
  const identity = loadIdentity(home);
  if (!identity?.privateKey) return null;
  return crypto.createHash("sha256").update("drivebay-invitee-ujk-v1").update(String(identity.privateKey)).digest();
}

/** Persist the unlocked user join key on an invitee device without storing the password. */
export function saveInviteeUjk(home, ownerUid, ujk) {
  const secret = inviteeWrapSecret(home);
  if (!home || !ownerUid || !ujk || !secret) return false;
  const wrap = wrapDek(ujk, secret);
  const state = loadMembersState(home);
  state.inviteeUjkWraps = { ...(state.inviteeUjkWraps || {}), [ownerUid]: { nonce: wrap.nonce, wrappedDek: wrap.wrappedDek } };
  saveMembersState(home, state);
  cacheInviteeUjk(home, ownerUid, ujk);
  return true;
}

export function loadInviteeUjk(home, ownerUid) {
  if (!home || !ownerUid) return null;
  const cached = inviteeUjkCache.get(inviteeCacheKey(home, ownerUid));
  if (cached) return cached;
  const secret = inviteeWrapSecret(home);
  const wrap = loadMembersState(home).inviteeUjkWraps?.[ownerUid];
  if (!secret || !wrap) return null;
  try {
    const ujk = unwrapDek(secret, wrap.nonce, wrap.wrappedDek || wrap.wrappedKey);
    cacheInviteeUjk(home, ownerUid, ujk);
    return ujk;
  } catch {
    return null;
  }
}

export function unlockedInviteeOwnerUids(home) {
  const state = loadMembersState(home);
  return Object.keys(state.inviteeUjkWraps || {}).filter((ownerUid) => loadInviteeUjk(home, ownerUid));
}

/** Encrypt this host into the member-visible directory (UJK, not the account DEK). */
export async function publishMemberDirectory(home, port, fetchImpl = fetch) {
  const vault = await import("./linked-vault.mjs");
  const cloud = await import("./linked-cloud.mjs");
  const dek = vault.loadDek(home);
  const opened = unlockUserJoinKeyWithDek(home, dek);
  if (!opened.ok || !opened.ujk) return { ok: true, skipped: true, reason: "no-ujk" };
  const record = cloud.registrationFor(home, port);
  if (!record.ok) return record;
  const built = buildEnvelope(opened.ujk, record.machine);
  if (!built.ok) return built;
  return cloudCall(home, { method: "POST", body: { action: "directory", envelopes: [built.envelope] }, fetchImpl });
}

export function openMemberDirectory(ujk, envelopes) {
  const machines = [];
  for (const row of Array.isArray(envelopes) ? envelopes : []) {
    const opened = openEnvelope(ujk, row);
    if (!opened.ok || !opened.machine || opened.machine.hidden === true) continue;
    machines.push(opened.machine);
  }
  return machines;
}

export function grantSummary(grants) {
  const list = Array.isArray(grants) && grants.length ? grants : defaultMemberGrants();
  return list.map((row) => {
    const kind = row.kind || (row.path === "shared" ? "shared" : row.path === "private" ? "private" : "custom");
    const name = kind === "shared" ? SHARED_FOLDER_NAME : kind === "private" ? PRIVATE_FOLDER_LABEL : row.name || row.path || "Folder";
    const access = row.access === "rw" ? "read and write" : "read only";
    return `${name} (${access})`;
  });
}

function memberDeviceStatus(member, home) {
  const identity = loadIdentity(home);
  const devices = Array.isArray(member?.devices) ? member.devices : [];
  const mine = devices.find((row) => row?.machineId && identity?.machineId && row.machineId === identity.machineId);
  return mine?.status || "";
}

export async function fetchMemberMachines(home, fetchImpl = fetch) {
  const people = await fetchPeople(home, fetchImpl);
  const memberships = Array.isArray(people.memberships) ? people.memberships : [];
  const machines = [];
  for (const row of memberships) {
    const ownerUid = String(row.ownerUid || "");
    const member = row.member || {};
    const grants = Array.isArray(member.grants) && member.grants.length ? member.grants : defaultMemberGrants();
    const ujk = loadInviteeUjk(home, ownerUid);
    if (!ujk || member.status !== "active" || !Array.isArray(row.directory)) continue;
    // The main device trusts a person's approved devices by default, the same as an assignment.
    const assignedIds = new Set((Array.isArray(member.machines) ? member.machines : []).filter((m) => m?.source === "assigned" || m?.source === "main").map((m) => m.machineId));
    const approvedIds = new Set((Array.isArray(member.machines) ? member.machines : []).filter((m) => m?.source === "approved").map((m) => m.machineId));
    for (const machine of openMemberDirectory(ujk, row.directory)) {
      machines.push({
        ...machine,
        assignedToMe: assignedIds.has(machine.machineId),
        approvedForMe: approvedIds.has(machine.machineId),
        networkRole: "user",
        ownerUid,
        memberKey: member.memberKey || "",
        grants,
        grantLabels: grantSummary(grants),
        memberStatus: member.status,
        deviceStatus: memberDeviceStatus(member, home),
      });
    }
  }
  // Machines the owner assigned this person to: ask to join them now. They accept this device without a second approval.
  void autoJoinAssignedMachines(home, memberships, fetchImpl).catch(() => {});
  return {
    ok: people.ok !== false,
    memberships,
    machines,
    error: people.error,
    unlockedOwnerUids: unlockedInviteeOwnerUids(home),
  };
}

const AUTO_JOIN_RETRY_MS = 60_000;

/**
 * For every machine the owner assigned this signed-in person to, send a user join request once this
 * device has been approved somewhere. An assigned machine answers granted at once; the saved request
 * is then collected like any other pending join. Nothing is sent for machines that are not assigned.
 */
export async function autoJoinAssignedMachines(home, memberships, fetchImpl = fetch) {
  const identity = loadIdentity(home);
  if (!identity?.machineId || !identity.privateKey || !identity.publicKey) return { asked: [] };
  const connect = await import("./linked-connect.mjs");
  const machinesMod = await import("./linked-machines.mjs");
  const { userJoinProof, signUserJoin } = await import("./linked-crypto.mjs");
  const store = await import("./linked-store.mjs");
  const account = loadAccount(home);
  const asked = [];
  for (const row of Array.isArray(memberships) ? memberships : []) {
    const member = row?.member || {};
    if (member.status !== "active") continue;
    if (memberDeviceStatus(member, home) !== "approved") continue;
    const ujk = loadInviteeUjk(home, String(row.ownerUid || ""));
    if (!ujk || !Array.isArray(row.directory)) continue;
    const assignedIds = new Set((Array.isArray(member.machines) ? member.machines : []).filter((m) => m?.source === "assigned").map((m) => m.machineId));
    if (!assignedIds.size) continue;
    for (const machine of openMemberDirectory(ujk, row.directory)) {
      if (!assignedIds.has(machine.machineId) || machine.machineId === identity.machineId) continue;
      const records = store.loadLinkedTokens(home);
      const have = records[machine.machineId];
      if (have?.token) continue;
      if (have?.pendingAt && Date.now() - Number(have.pendingAt) < AUTO_JOIN_RETRY_MS) continue;
      const candidates = machinesMod.connectionCandidates
        ? machinesMod.connectionCandidates(machine)
        : [machinesMod.connectionUrl(machine)].filter((item) => item?.url);
      for (const target of candidates) {
        if (!target?.url || target.risk) continue;
        const secret = machinesMod.randomToken();
        const parts = { hostId: machine.machineId, peerId: identity.machineId, secret };
        const req = await connect.requestRemote({
          url: target.url,
          machineId: identity.machineId,
          displayName: identity.displayName || "Drivebay",
          secret,
          proof: userJoinProof(ujk, parts),
          signature: signUserJoin(identity.privateKey, parts),
          role: "user",
          email: account?.email || member.email || "",
          memberKey: member.memberKey || "",
          memberUid: account?.uid || "",
          publicKey: identity.publicKey || "",
          fetchImpl,
        }).catch(() => ({ ok: false }));
        if (!req.ok) continue;
        const next = store.loadLinkedTokens(home);
        next[machine.machineId] = {
          ...(next[machine.machineId] || {}),
          pendingId: req.id,
          pendingSecret: secret,
          url: target.url,
          pendingAt: Date.now(),
          role: "user",
          ownerUid: row.ownerUid,
          memberKey: member.memberKey || "",
          scope: "user",
        };
        store.saveLinkedTokens(home, next);
        asked.push(machine.displayName || machine.machineId);
        break;
      }
    }
  }
  return { asked };
}

function platformType() {
  if (process.platform === "darwin") return "mac";
  if (process.platform === "win32") return "windows";
  return "linux";
}

/**
 * Accept an invite for the signed-in Google or Apple account, unlock the user
 * join key, register this device, and send join requests to the owner's machines.
 */
export async function joinInvitedNetwork(home, { ownerUid = "", passphrase } = {}, fetchImpl = fetch) {
  const people = await fetchPeople(home, fetchImpl);
  if (!people.ok && !(people.memberships || []).length) {
    return { ok: false, error: people.error || "Could not load invitations." };
  }
  const memberships = Array.isArray(people.memberships) ? people.memberships : [];
  const targets = ownerUid ? memberships.filter((row) => row.ownerUid === ownerUid) : memberships;
  if (!targets.length) return { ok: false, error: "No invitation for this account." };
  if (!ownerUid && targets.length > 1) {
    return { ok: false, error: "Choose which invitation to join." };
  }

  const accepted = await acceptInvite(home, ownerUid || targets[0].ownerUid, fetchImpl);
  if (!accepted.ok) return accepted;

  const refreshed = await fetchPeople(home, fetchImpl);
  const rows = (Array.isArray(refreshed.memberships) ? refreshed.memberships : []).filter((row) => {
    return !ownerUid || row.ownerUid === ownerUid;
  });
  const work = rows.length ? rows : targets;

  const identity = loadIdentity(home);
  if (!identity?.machineId || !identity.privateKey || !identity.publicKey) {
    return { ok: false, error: "This machine has not registered a device key yet." };
  }
  const account = loadAccount(home);
  const connect = await import("./linked-connect.mjs");
  const machinesMod = await import("./linked-machines.mjs");
  const { userJoinProof, signUserJoin } = await import("./linked-crypto.mjs");
  const store = await import("./linked-store.mjs");
  const asked = [];

  for (const row of work) {
    const wraps = Array.isArray(row.wraps) ? row.wraps : [];
    if (!wraps.length) {
      return { ok: false, error: "The owner has not set a user join password yet." };
    }
    const unlocked = unlockUserJoinKey(wraps, passphrase);
    if (!unlocked.ok) return unlocked;
    saveInviteeUjk(home, row.ownerUid, unlocked.ujk);

    const registered = await registerMemberDevice(
      home,
      {
        ownerUid: row.ownerUid,
        memberKey: row.member?.memberKey,
        machineId: identity.machineId,
        displayName: identity.displayName || "Drivebay",
        publicKey: identity.publicKey || "",
        type: platformType(),
      },
      fetchImpl,
    );
    if (!registered.ok) return registered;

    const opened = openMemberDirectory(unlocked.ujk, row.directory || []);
    for (const machine of opened) {
      if (!machine.machineId || machine.machineId === identity.machineId) continue;
      const candidates = machinesMod.connectionCandidates
        ? machinesMod.connectionCandidates(machine)
        : [machinesMod.connectionUrl(machine)].filter((item) => item?.url);
      for (const target of candidates) {
        if (!target?.url || target.risk) continue;
        const secret = machinesMod.randomToken();
        const parts = { hostId: machine.machineId, peerId: identity.machineId, secret };
        const req = await connect.requestRemote({
          url: target.url,
          machineId: identity.machineId,
          displayName: identity.displayName || "Drivebay",
          secret,
          proof: userJoinProof(unlocked.ujk, parts),
          signature: signUserJoin(identity.privateKey, parts),
          role: "user",
          email: account?.email || row.member?.email || "",
          memberKey: row.member?.memberKey || "",
          memberUid: account?.uid || "",
          publicKey: identity.publicKey || "",
          fetchImpl,
        });
        if (!req.ok) continue;
        const records = store.loadLinkedTokens(home);
        records[machine.machineId] = {
          ...(records[machine.machineId] || {}),
          pendingId: req.id,
          pendingSecret: secret,
          url: target.url,
          pendingAt: Date.now(),
          role: "user",
          ownerUid: row.ownerUid,
          memberKey: row.member?.memberKey || "",
          scope: "user",
        };
        store.saveLinkedTokens(home, records);
        asked.push(machine.displayName || "that machine");
        break;
      }
    }
  }

  return {
    ok: true,
    pending: true,
    asked: asked.length,
    names: asked,
    message: asked.length
      ? `Waiting for the owner to approve this join${asked.length === 1 ? ` on ${asked[0]}` : " on their machines"}.`
      : "The user password is saved. Waiting for the owner's machines to appear, and for the owner to approve this device.",
  };
}
