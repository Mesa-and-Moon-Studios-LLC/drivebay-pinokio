import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { newDek, userJoinProof, signUserJoin } from "../app/src/lib/files/linked-crypto.mjs";
import { approveLocalRequest, handleLinkedHttp, revokeLocalGrant } from "../app/src/lib/files/linked-http.mjs";
import { evaluateAssignment, resetAssignmentChecks, sweepAssignedGrants } from "../app/src/lib/files/linked-assign.mjs";
import { newMachineKeys, randomToken } from "../app/src/lib/files/linked-machines.mjs";
import { loadPairState, saveIdentity } from "../app/src/lib/files/linked-store.mjs";
import {
  cacheUjk,
  defaultMemberGrants,
  foldersForUserGrant,
  memberFolderState,
  ensureNetworkFolders,
  newUjk,
  privateFolderPath,
  setLocalMember,
  sharedFolderPath,
} from "../app/src/lib/files/linked-members.mjs";

const HOST = "host-machine-mini1";
const OTHER_HOST = "host-machine-pc001";
const MEMBER = "mbr_projects0000000000000000000";
const PHONE = "user-phone-projects1";

function setup() {
  resetAssignmentChecks();
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-home-"));
  const secretDrive = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-secret-"));
  fs.writeFileSync(path.join(secretDrive, "secret.txt"), "classified");
  saveIdentity(home, { machineId: HOST, displayName: "Aaron's Mac Mini", ...newMachineKeys() });
  const ujk = newUjk();
  cacheUjk(home, ujk);
  setLocalMember(home, { memberKey: MEMBER, email: "projects@mesaandmoon.com", memberUid: "uid-projects", provider: "google.com", status: "active", grants: defaultMemberGrants() });
  ensureNetworkFolders(home, MEMBER);
  fs.writeFileSync(path.join(sharedFolderPath(home), "welcome.txt"), "hello");
  fs.writeFileSync(path.join(privateFolderPath(home, MEMBER), "notes.txt"), "mine");
  const peerKeys = newMachineKeys();
  const cloud = {
    status: "active",
    deviceStatus: "approved",
    deviceKey: peerKeys.publicKey,
    deviceMember: MEMBER,
    machines: [{ machineId: HOST, source: "assigned" }],
    grants: defaultMemberGrants(),
    down: false,
    lastInput: null,
    notFound: false,
  };
  const lookup = async (_home, input) => {
    cloud.lastInput = input;
    if (cloud.down) return { ok: false, error: "Could not reach the cloud." };
    if (cloud.notFound) return { ok: false, status: 404, error: "That account has not been invited." };
    return {
      ok: true,
      member: { memberKey: MEMBER, status: cloud.status, grants: cloud.grants },
      machines: cloud.machines,
      device: { machineId: input.machineId, memberKey: cloud.deviceMember, publicKey: cloud.deviceKey, status: cloud.deviceStatus },
    };
  };
  const lookupMember = async () => ({
    ok: true, role: "user", memberKey: MEMBER, email: "projects@mesaandmoon.com", memberUid: "uid-projects",
    publicKey: peerKeys.publicKey, grants: defaultMemberGrants(), remoteAccess: false,
  });
  const joinDeps = { dek: newDek(), ujk, lookupMember, hostId: HOST };
  const assignDeps = { lookup, ttlMs: 0 };
  const fullAccess = { roots: [{ path: secretDrive, name: "Macintosh HD" }], policy: {} };
  return { home, ujk, peerKeys, cloud, joinDeps, assignDeps, fullAccess };
}

function body(ctx, overrides = {}) {
  const secret = randomToken();
  const parts = { hostId: HOST, peerId: PHONE, secret };
  return {
    machineId: PHONE, displayName: "SM-S938U1", secret, role: "user",
    email: "projects@mesaandmoon.com", memberKey: MEMBER, memberUid: "uid-projects",
    publicKey: ctx.peerKeys.publicKey,
    proof: userJoinProof(ctx.ujk, parts),
    signature: signUserJoin(ctx.peerKeys.privateKey, parts),
    ...overrides,
  };
}

const call = (ctx, method, pathName, payload, headers = {}) =>
  handleLinkedHttp({
    method, path: pathName,
    headers: { "content-type": "application/json", ...headers },
    body: payload ? Buffer.from(JSON.stringify(payload)) : Buffer.alloc(0),
    remoteAddress: "100.64.0.9", home: ctx.home, fullAccess: ctx.fullAccess,
    joinDeps: ctx.joinDeps, assignDeps: ctx.assignDeps,
  });
const json = (res) => JSON.parse(Buffer.from(res.body).toString("utf8"));
const auth = (token) => ({ authorization: `Basic ${Buffer.from(`drivebay:${token}`).toString("base64")}`, depth: "1" });

async function join(ctx) {
  const b = body(ctx);
  const asked = await call(ctx, "POST", "/api/link/request", b);
  assert.equal(asked.status, 200, json(asked).error);
  return { b, answer: json(asked) };
}

async function token(ctx, joined) {
  const polled = await call(ctx, "POST", "/api/link/poll", { id: joined.answer.id, secret: joined.b.secret });
  assert.equal(polled.status, 200);
  return json(polled).token;
}

test("default: a machine the person is not assigned to still waits for a human approval", async () => {
  const ctx = setup();
  ctx.cloud.machines = [{ machineId: OTHER_HOST, source: "approved" }];
  const joined = await join(ctx);
  assert.equal(joined.answer.granted, false);
  assert.equal(Object.keys(loadPairState(ctx.home).grants || {}).length, 0);
  assert.equal(ctx.cloud.lastInput.machineId, PHONE);
});

test("an assigned machine accepts the person's approved device without a second approval, user role only", async () => {
  const ctx = setup();
  const joined = await join(ctx);
  assert.equal(joined.answer.granted, true);
  assert.equal(joined.answer.role, "user");
  const t = await token(ctx, joined);
  const grant = loadPairState(ctx.home).grants[PHONE];
  assert.equal(grant.scope, "user");
  assert.equal(grant.role, "user");
  assert.equal(grant.assigned, true);
  const listed = await call(ctx, "PROPFIND", "/dav/", null, auth(t));
  const xml = Buffer.from(listed.body).toString("utf8");
  assert.match(xml, /Shared/);
  assert.match(xml, /My folder/);
  assert.doesNotMatch(xml, /Macintosh HD/);
  const put = await call(ctx, "PUT", "/dav/Shared/x.txt", null, auth(t));
  assert.equal(put.status, 403);
  assert.equal((await call(ctx, "GET", "/api/link/pending", null, auth(t))).status, 403);
  assert.equal((await call(ctx, "POST", "/api/link/people/invite", { email: "x@gmail.com" }, auth(t))).status, 403);
});

test("assignment never works for a device the owner has not approved, a wrong key, or someone else's device", async () => {
  for (const [label, change] of [
    ["pending device", (c) => { c.cloud.deviceStatus = "pending"; }],
    ["revoked device", (c) => { c.cloud.deviceStatus = "revoked"; }],
    ["key mismatch", (c) => { c.cloud.deviceKey = newMachineKeys().publicKey; }],
    ["another member's device", (c) => { c.cloud.deviceMember = "mbr_someone_else000000000000000"; }],
    ["person not active", (c) => { c.cloud.status = "invited"; }],
    ["assigned elsewhere only", (c) => { c.cloud.machines = [{ machineId: OTHER_HOST, source: "assigned" }]; }],
    ["only an approved row here", (c) => { c.cloud.machines = [{ machineId: HOST, source: "approved" }]; }],
    ["cloud unreachable", (c) => { c.cloud.down = true; }],
  ]) {
    const ctx = setup();
    change(ctx);
    const joined = await join(ctx);
    assert.equal(joined.answer.granted, false, label);
    assert.equal(Object.keys(loadPairState(ctx.home).grants || {}).length, 0, label);
  }
});

test("the cloud, not the joining device, decides: a request that claims to be assigned gains nothing", async () => {
  const ctx = setup();
  ctx.cloud.machines = [];
  const b = body(ctx, { assigned: true, granted: true, scope: "user", machines: [{ machineId: HOST, source: "assigned" }] });
  const asked = await call(ctx, "POST", "/api/link/request", b);
  assert.equal(json(asked).granted, false);
});

test("unassigning removes access on the very next request", async () => {
  const ctx = setup();
  const t = await token(ctx, await join(ctx));
  assert.equal((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).status, 207);
  ctx.cloud.machines = [];
  const after = await call(ctx, "PROPFIND", "/dav/", null, auth(t));
  assert.equal(after.status, 401);
  assert.equal(loadPairState(ctx.home).grants?.[PHONE], undefined);
});

test("removing the person, revoking the device, or changing its key also ends assigned access", async () => {
  for (const change of [
    (c) => { c.cloud.notFound = true; },
    (c) => { c.cloud.status = "revoked"; },
    (c) => { c.cloud.deviceStatus = "revoked"; },
    (c) => { c.cloud.deviceKey = newMachineKeys().publicKey; },
  ]) {
    const ctx = setup();
    const t = await token(ctx, await join(ctx));
    change(ctx);
    assert.equal((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).status, 401);
  }
});

test("if the cloud cannot be reached, an assigned person keeps what they had", async () => {
  const ctx = setup();
  const t = await token(ctx, await join(ctx));
  ctx.cloud.down = true;
  assert.equal((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).status, 207);
  assert.ok(loadPairState(ctx.home).grants[PHONE]);
});

test("an assigned person picks up the owner's changed folders, and a machine-specific grant stays on its machine", async () => {
  const ctx = setup();
  const extra = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-extra-"));
  const elsewhere = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-else-"));
  fs.writeFileSync(path.join(extra, "photos.txt"), "p");
  fs.writeFileSync(path.join(elsewhere, "other.txt"), "o");
  const t = await token(ctx, await join(ctx));
  ctx.cloud.grants = [
    ...defaultMemberGrants(),
    { machineId: HOST, path: extra, kind: "custom", access: "ro", name: "Photos" },
    { machineId: OTHER_HOST, path: elsewhere, kind: "custom", access: "ro", name: "OnlyOnThePC" },
  ];
  const listed = await call(ctx, "PROPFIND", "/dav/", null, auth(t));
  const xml = Buffer.from(listed.body).toString("utf8");
  assert.match(xml, /Photos/);
  assert.doesNotMatch(xml, /OnlyOnThePC/);
  assert.doesNotMatch(xml, /Macintosh HD/);
});

test("a device the owner approved by hand here is not turned into an assignment grant", async () => {
  const ctx = setup();
  ctx.cloud.machines = [];
  const first = await join(ctx);
  assert.equal(first.answer.granted, false);
  assert.equal(approveLocalRequest(ctx.home, first.answer.id).ok, true);
  assert.equal(loadPairState(ctx.home).grants[PHONE].assigned, false);
  ctx.cloud.machines = [{ machineId: HOST, source: "assigned" }];
  const again = await join(ctx);
  assert.equal(again.answer.granted, true);
  assert.equal(loadPairState(ctx.home).grants[PHONE].assigned, false, "stays a hand-approved grant");
  ctx.cloud.machines = [];
  await sweepAssignedGrants(ctx.home, { ttlMs: 0, lookup: ctx.assignDeps.lookup });
  assert.ok(loadPairState(ctx.home).grants[PHONE], "unassigning does not remove a hand-approved device");
});

test("evaluateAssignment is strict about every field", () => {
  const good = {
    ok: true,
    member: { memberKey: MEMBER, status: "active", grants: defaultMemberGrants() },
    machines: [{ machineId: HOST, source: "assigned" }],
    device: { machineId: PHONE, memberKey: MEMBER, publicKey: "key-abc", status: "approved" },
  };
  const args = { selfId: HOST, peerId: PHONE, publicKey: "key-abc" };
  assert.equal(evaluateAssignment(good, args).ok, true);
  assert.equal(evaluateAssignment({ ...good, device: { ...good.device, memberKey: "" } }, args).ok, false);
  assert.equal(evaluateAssignment({ ...good, device: null }, args).ok, false);
  assert.equal(evaluateAssignment(good, { ...args, selfId: OTHER_HOST }).ok, false);
  assert.equal(evaluateAssignment(null, args).ok, false);
});

test("forgetting an assigned device here removes the grant; it can come back only while still assigned", async () => {
  const ctx = setup();
  await token(ctx, await join(ctx));
  assert.equal(revokeLocalGrant(ctx.home, PHONE).ok, true);
  assert.equal(loadPairState(ctx.home).grants?.[PHONE], undefined);
  ctx.cloud.machines = [];
  const again = await join(ctx);
  assert.equal(again.answer.granted, false);
});

// ---- member side (the invited person's own desktop) ----
import { buildEnvelope } from "../app/src/lib/files/linked-crypto.mjs";
import { autoJoinAssignedMachines, fetchMemberMachines, saveInviteeUjk, setUserJoinPassword, unlockUserJoinKey } from "../app/src/lib/files/linked-members.mjs";
import { loadLinkedTokens, saveAccount } from "../app/src/lib/files/linked-store.mjs";

function memberSetup({ deviceStatus = "approved", machines }) {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-member-"));
  saveIdentity(home, { machineId: "user-machine-0001", displayName: "Projects PC", ...newMachineKeys() });
  fs.writeFileSync(path.join(home, "mesa-firebase.json"), JSON.stringify({ apiKey: "k", projectId: "p", cloudApi: "https://example.test/drivebay/api" }));
  saveAccount(home, { uid: "uid-projects", idToken: "token-projects", email: "projects@mesaandmoon.com" });
  const ownerHome = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-owner-"));
  const set = setUserJoinPassword(ownerHome, "a-user-pass", newDek());
  const ujk = unlockUserJoinKey(set.wraps, "a-user-pass").ujk;
  saveInviteeUjk(home, "owner-1", ujk);
  const seal = (machineId, displayName) =>
    buildEnvelope(ujk, { machineId, lastSeen: new Date().toISOString(), displayName, type: "mac", port: 8765, publicKey: newMachineKeys().publicKey, lanAddress: "192.168.1.10", hidden: false }).envelope;
  const memberships = [
    {
      ownerUid: "owner-1",
      directory: [seal("host-machine-mini1", "Aaron's Mac Mini"), seal("host-machine-pc001", "Aaron's PC")],
      member: { memberKey: MEMBER, email: "projects@mesaandmoon.com", status: "active", grants: defaultMemberGrants(), machines, devices: [{ machineId: "user-machine-0001", status: deviceStatus }] },
    },
  ];
  const requests = [];
  const fetchImpl = async (url, opts = {}) => {
    const b = opts.body ? JSON.parse(opts.body) : null;
    if (String(url).includes("/api/link/request")) {
      requests.push({ url: String(url), body: b });
      return { ok: true, status: 200, json: async () => ({ id: `req-${requests.length}`, join: true, granted: true }) };
    }
    if (String(url).includes("members.php")) return { ok: true, status: 200, json: async () => ({ ok: true, members: [], memberships }) };
    return { ok: true, status: 200, json: async () => ({ ok: true }) };
  };
  return { home, memberships, fetchImpl, requests };
}

test("per-machine switches: private off here hides it here only, Shared off hides Shared, and nothing is deleted", async () => {
  const ctx = setup();
  const t = await token(ctx, await join(ctx));
  const mine = path.join(privateFolderPath(ctx.home, MEMBER), "notes.txt");
  const list = async () => Buffer.from((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).body).toString("utf8");
  assert.match(await list(), /My folder/);
  // Private off on this machine (a row for this machine beats the all-machines row).
  ctx.cloud.grants = [...defaultMemberGrants(), { machineId: HOST, path: "private", kind: "private", access: "none" }];
  let xml = await list();
  assert.doesNotMatch(xml, /My folder/);
  assert.match(xml, /Shared/);
  assert.ok(fs.existsSync(mine), "the private folder's files are still there");
  // Private off on another machine does not touch this one.
  ctx.cloud.grants = [...defaultMemberGrants(), { machineId: OTHER_HOST, path: "private", kind: "private", access: "none" }];
  assert.match(await list(), /My folder/);
  // Shared off here.
  ctx.cloud.grants = [...defaultMemberGrants(), { machineId: HOST, path: "shared", kind: "shared", access: "none" }];
  xml = await list();
  assert.doesNotMatch(xml, /Shared/);
  assert.match(xml, /My folder/);
  // Both off: nothing listed, never the whole drive and never the default fallback.
  ctx.cloud.grants = [...defaultMemberGrants(), { machineId: HOST, path: "shared", kind: "shared", access: "none" }, { machineId: HOST, path: "private", kind: "private", access: "none" }];
  xml = await list();
  assert.doesNotMatch(xml, /Shared|My folder|Macintosh HD/);
  // Turning it back on restores it.
  ctx.cloud.grants = defaultMemberGrants();
  assert.match(await list(), /My folder/);
  assert.equal(fs.readFileSync(mine, "utf8"), "mine");
});

test("foldersForUserGrant and memberFolderState follow the machine row over the all-machines row", () => {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-assign-fs-"));
  const grant = { memberKey: MEMBER, folders: [...defaultMemberGrants(), { machineId: HOST, path: "private", kind: "private", access: "none" }, { machineId: OTHER_HOST, path: "shared", kind: "shared", access: "none" }] };
  const here = foldersForUserGrant(home, grant, HOST).folders.map((f) => f.kind);
  const there = foldersForUserGrant(home, grant, OTHER_HOST).folders.map((f) => f.kind);
  assert.deepEqual(here, ["shared"]);
  assert.deepEqual(there, ["private"]);
  assert.deepEqual(memberFolderState(grant.folders, HOST), { shared: true, private: false });
  assert.deepEqual(memberFolderState(grant.folders, OTHER_HOST), { shared: false, private: true });
  assert.deepEqual(memberFolderState(grant.folders, "some-third-machine"), { shared: true, private: true });
  assert.deepEqual(memberFolderState([], HOST), { shared: true, private: true });
});

test("the main device trusts the person's approved devices by default, but still not an unapproved one", async () => {
  const ctx = setup();
  ctx.cloud.machines = [{ machineId: HOST, source: "main" }];
  const joined = await join(ctx);
  assert.equal(joined.answer.granted, true);
  assert.equal(joined.answer.role, "user");
  const t = await token(ctx, joined);
  assert.match(Buffer.from((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).body).toString("utf8"), /Shared/);
  // No longer the main device: access ends on the next request.
  ctx.cloud.machines = [{ machineId: OTHER_HOST, source: "main" }];
  assert.equal((await call(ctx, "PROPFIND", "/dav/", null, auth(t))).status, 401);
  const ctx2 = setup();
  ctx2.cloud.machines = [{ machineId: HOST, source: "main" }];
  ctx2.cloud.deviceStatus = "pending";
  assert.equal((await join(ctx2)).answer.granted, false);
});

test("member side: only machines the owner assigned get a join request, and only once this device is approved", async () => {
  const ctx = memberSetup({ machines: [{ machineId: "host-machine-mini1", source: "assigned" }, { machineId: "host-machine-pc001", source: "approved" }] });
  const result = await autoJoinAssignedMachines(ctx.home, ctx.memberships, ctx.fetchImpl);
  assert.deepEqual(result.asked, ["Aaron's Mac Mini"]);
  assert.equal(ctx.requests.length, 1);
  assert.equal(ctx.requests[0].body.role, "user");
  assert.equal(ctx.requests[0].body.memberKey, MEMBER);
  assert.ok(loadLinkedTokens(ctx.home)["host-machine-mini1"].pendingId);
  // a second pass inside a minute does not ask again
  const again = await autoJoinAssignedMachines(ctx.home, ctx.memberships, ctx.fetchImpl);
  assert.equal(again.asked.length, 0);
});

test("member side: nothing is requested for a device the owner has not approved yet, or with no assignment", async () => {
  const pending = memberSetup({ deviceStatus: "pending", machines: [{ machineId: "host-machine-mini1", source: "assigned" }] });
  assert.equal((await autoJoinAssignedMachines(pending.home, pending.memberships, pending.fetchImpl)).asked.length, 0);
  const none = memberSetup({ machines: [{ machineId: "host-machine-pc001", source: "approved" }] });
  assert.equal((await autoJoinAssignedMachines(none.home, none.memberships, none.fetchImpl)).asked.length, 0);
  assert.equal(none.requests.length, 0);
});

test("member side: the machine list marks assigned machines by display name", async () => {
  const ctx = memberSetup({ machines: [{ machineId: "host-machine-mini1", source: "assigned" }] });
  const listed = await fetchMemberMachines(ctx.home, ctx.fetchImpl);
  const mini = listed.machines.find((row) => row.machineId === "host-machine-mini1");
  const pc = listed.machines.find((row) => row.machineId === "host-machine-pc001");
  assert.equal(mini.displayName, "Aaron's Mac Mini");
  assert.equal(mini.assignedToMe, true);
  assert.equal(pc.assignedToMe, false);
});
