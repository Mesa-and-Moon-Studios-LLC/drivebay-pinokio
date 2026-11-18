import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { joinProof, newDek, signJoin, userJoinProof, signUserJoin } from "../app/src/lib/files/linked-crypto.mjs";
import { approveLocalRequest, handleLinkedHttp } from "../app/src/lib/files/linked-http.mjs";
import { newMachineKeys, randomToken } from "../app/src/lib/files/linked-machines.mjs";
import { saveIdentity, savePairState } from "../app/src/lib/files/linked-store.mjs";
import {
  cacheUjk,
  defaultMemberGrants,
  ensureNetworkFolders,
  foldersForUserGrant,
  newUjk,
  privateFolderPath,
  setLocalMember,
  setUserJoinPassword,
  sharedFolderPath,
} from "../app/src/lib/files/linked-members.mjs";

function tmp(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function setup() {
  const home = tmp("db-member-home-");
  const secretDrive = tmp("db-member-secret-");
  fs.writeFileSync(path.join(secretDrive, "secret.txt"), "classified");
  const hostKeys = newMachineKeys();
  saveIdentity(home, { machineId: "host-machine-0001", displayName: "Mac", ...hostKeys });
  const dek = newDek();
  const ujk = newUjk();
  cacheUjk(home, ujk);
  const memberKey = "mbr_alex000000000000000000000000";
  setLocalMember(home, {
    memberKey,
    email: "alex@gmail.com",
    memberUid: "firebase-alex",
    provider: "google.com",
    status: "active",
    grants: defaultMemberGrants(),
  });
  ensureNetworkFolders(home, memberKey);
  fs.writeFileSync(path.join(sharedFolderPath(home), "welcome.txt"), "hello");
  fs.writeFileSync(path.join(privateFolderPath(home, memberKey), "notes.txt"), "mine");
  const peerKeys = newMachineKeys();
  const peer = { machineId: "user-phone-0002", publicKey: peerKeys.publicKey, email: "alex@gmail.com", memberKey };
  const lookupMember = async () => ({
    ok: true,
    role: "user",
    memberKey,
    email: "alex@gmail.com",
    memberUid: "firebase-alex",
    publicKey: peer.publicKey,
    grants: defaultMemberGrants(),
    remoteAccess: false,
  });
  const joinDeps = { dek, ujk, lookupMember, hostId: "host-machine-0001" };
  const fullAccess = {
    roots: [{ path: secretDrive, name: "Macintosh HD" }],
    policy: { allowUpload: true, allowDelete: true, allowRename: true, allowCreateFolder: true },
  };
  const adminKeys = newMachineKeys();
  const admin = { machineId: "admin-phone-0003", publicKey: adminKeys.publicKey };
  return { home, secretDrive, dek, ujk, peer, peerKeys, memberKey, joinDeps, fullAccess, admin, adminKeys };
}

function userBody(ctx, overrides = {}) {
  const secret = overrides.secret || randomToken();
  const parts = { hostId: "host-machine-0001", peerId: ctx.peer.machineId, secret };
  return {
    machineId: ctx.peer.machineId,
    displayName: "Alex phone",
    secret,
    role: "user",
    email: "alex@gmail.com",
    memberKey: ctx.memberKey,
    memberUid: "firebase-alex",
    publicKey: ctx.peer.publicKey,
    proof: userJoinProof(overrides.ujk || ctx.ujk, parts),
    signature: signUserJoin(overrides.privateKey || ctx.peerKeys.privateKey, parts),
    ...overrides.extra,
  };
}

function adminBody(ctx, overrides = {}) {
  const secret = overrides.secret || randomToken();
  const parts = { hostId: "host-machine-0001", peerId: overrides.peerId || ctx.admin.machineId, secret };
  return {
    machineId: overrides.peerId || ctx.admin.machineId,
    displayName: "Admin phone",
    secret,
    proof: joinProof(overrides.dek || ctx.dek, parts),
    signature: signJoin(overrides.privateKey || ctx.adminKeys.privateKey, parts),
    ...overrides.extra,
  };
}

const post = (ctx, pathName, body, headers = {}, remoteAddress = "100.64.0.9") =>
  handleLinkedHttp({
    method: "POST",
    path: pathName,
    headers: { "content-type": "application/json", ...headers },
    body: Buffer.from(JSON.stringify(body)),
    remoteAddress,
    home: ctx.home,
    fullAccess: ctx.fullAccess,
    joinDeps: ctx.joinDeps,
  });

const get = (ctx, pathName, headers = {}, remoteAddress = "100.64.0.9") =>
  handleLinkedHttp({
    method: "GET",
    path: pathName,
    headers,
    body: Buffer.alloc(0),
    remoteAddress,
    home: ctx.home,
    fullAccess: ctx.fullAccess,
    joinDeps: ctx.joinDeps,
  });

const json = (res) => JSON.parse(Buffer.from(res.body).toString("utf8"));

const dav = (ctx, token, method, urlPath, { remoteAddress = "100.64.0.9", body, headers = {} } = {}) =>
  handleLinkedHttp({
    method,
    path: urlPath,
    headers: { authorization: `Basic ${Buffer.from(`drivebay:${token}`).toString("base64")}`, depth: "1", ...headers },
    body: body ? Buffer.from(body) : Buffer.alloc(0),
    remoteAddress,
    home: ctx.home,
    fullAccess: ctx.fullAccess,
    joinDeps: ctx.joinDeps,
  });

async function joinUser(ctx) {
  const body = userBody(ctx);
  const asked = await post(ctx, "/api/link/request", body);
  assert.equal(asked.status, 200, json(asked).error || "request failed");
  const payload = json(asked);
  assert.equal(payload.role, "user");
  assert.equal(payload.granted, false);
  const approved = approveLocalRequest(ctx.home, payload.id);
  assert.equal(approved.ok, true);
  assert.equal(approved.role, "user");
  const polled = await post(ctx, "/api/link/poll", { id: payload.id, secret: body.secret });
  assert.equal(polled.status, 200, json(polled).error || "poll failed");
  const token = json(polled).token;
  assert.equal(json(polled).scope, "user");
  return token;
}

function auth(token) {
  return { authorization: `Basic ${Buffer.from(`drivebay:${token}`).toString("base64")}` };
}

test("a user cannot read outside their grants", async () => {
  const ctx = setup();
  const token = await joinUser(ctx);
  const listed = await dav(ctx, token, "PROPFIND", "/dav/");
  assert.equal(listed.status, 207);
  const xml = Buffer.from(listed.body).toString("utf8");
  assert.match(xml, /Shared/);
  assert.match(xml, /My folder/);
  assert.doesNotMatch(xml, /Macintosh HD/);
  assert.doesNotMatch(xml, /secret\.txt/);
  const secret = await dav(ctx, token, "GET", "/dav/Macintosh%20HD/secret.txt");
  assert.equal(secret.status, 404);
  const escaped = await dav(ctx, token, "GET", "/dav/Shared/../../secret.txt");
  assert.ok([400, 403, 404].includes(escaped.status), `escape status ${escaped.status}`);
});

test("a user cannot write to a read-only grant", async () => {
  const ctx = setup();
  const token = await joinUser(ctx);
  const put = await dav(ctx, token, "PUT", "/dav/Shared/new.txt", { body: "nope" });
  assert.equal(put.status, 403);
  const del = await dav(ctx, token, "DELETE", "/dav/Shared/welcome.txt");
  assert.equal(del.status, 403);
  assert.equal(fs.readFileSync(path.join(sharedFolderPath(ctx.home), "welcome.txt"), "utf8"), "hello");
  const privatePut = await dav(ctx, token, "PUT", "/dav/My%20folder/hello.txt", { body: "ok" });
  assert.equal(privatePut.status, 201);
  assert.equal(fs.readFileSync(path.join(privateFolderPath(ctx.home, ctx.memberKey), "hello.txt"), "utf8"), "ok");
});

test("a user cannot approve a join", async () => {
  const ctx = setup();
  const token = await joinUser(ctx);
  const pending = await get(ctx, "/api/link/pending", auth(token));
  assert.equal(pending.status, 403);
  const approved = await post(ctx, "/api/link/approve", { id: "req-does-not-matter", attestation: { approverId: ctx.peer.machineId } }, auth(token));
  assert.equal(approved.status, 403);
  const invited = await post(ctx, "/api/link/people/invite", { email: "other@gmail.com" }, auth(token));
  assert.equal(invited.status, 403);
});

test("the user join password cannot create an admin", async () => {
  const ctx = setup();
  // User proof sent on the admin join path is refused (different HMAC context / key).
  const secret = randomToken();
  const parts = { hostId: "host-machine-0001", peerId: ctx.peer.machineId, secret };
  const asAdmin = await post(ctx, "/api/link/request", {
    machineId: ctx.peer.machineId,
    displayName: "Alex phone",
    secret,
    proof: userJoinProof(ctx.ujk, parts),
    signature: signUserJoin(ctx.peerKeys.privateKey, parts),
  });
  assert.equal(asAdmin.status, 403);
  // Admin proof sent on the user path is refused.
  const userSecret = randomToken();
  const userParts = { hostId: "host-machine-0001", peerId: ctx.peer.machineId, secret: userSecret };
  const asUserWithAdmin = await post(ctx, "/api/link/request", {
    machineId: ctx.peer.machineId,
    displayName: "Alex phone",
    secret: userSecret,
    role: "user",
    email: "alex@gmail.com",
    memberKey: ctx.memberKey,
    publicKey: ctx.peer.publicKey,
    proof: joinProof(ctx.dek, userParts),
    signature: signJoin(ctx.peerKeys.privateKey, userParts),
  });
  assert.equal(asUserWithAdmin.status, 403);
  assert.equal(json(asUserWithAdmin).role, "user");
  // A successful user join still cannot be approved as full.
  const token = await joinUser(ctx);
  const listed = await dav(ctx, token, "PROPFIND", "/dav/");
  const xml = Buffer.from(listed.body).toString("utf8");
  assert.doesNotMatch(xml, /Macintosh HD/);
});

test("foldersForUserGrant never includes another user's private folder or the whole drive", () => {
  const ctx = setup();
  const other = "mbr_other00000000000000000000000";
  ensureNetworkFolders(ctx.home, other);
  const resolved = foldersForUserGrant(ctx.home, {
    scope: "user",
    memberKey: ctx.memberKey,
    folders: defaultMemberGrants(),
  });
  const names = resolved.folders.map((row) => row.name);
  assert.deepEqual(names, ["Shared", "My folder"]);
  assert.equal(resolved.folders[0].access, "ro");
  assert.equal(resolved.folders[1].access, "rw");
  assert.ok(!resolved.folders.some((row) => row.path === privateFolderPath(ctx.home, other)));
  assert.ok(!resolved.folders.some((row) => row.path === ctx.secretDrive));
});

test("setUserJoinPassword rejects short passwords and wraps a distinct key", () => {
  const ctx = setup();
  const short = setUserJoinPassword(ctx.home, "short", ctx.dek);
  assert.equal(short.ok, false);
  const set = setUserJoinPassword(ctx.home, "a-user-pass", ctx.dek);
  assert.equal(set.ok, true);
  assert.ok(set.wraps.some((row) => row.kind === "passphrase"));
  assert.ok(set.wraps.some((row) => row.kind === "dek"));
});
