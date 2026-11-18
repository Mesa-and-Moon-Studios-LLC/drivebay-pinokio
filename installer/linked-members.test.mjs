import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { buildEnvelope, joinProof, newDek, signJoin, userJoinProof, signUserJoin } from "../app/src/lib/files/linked-crypto.mjs";
import { pollRemote, requestRemote } from "../app/src/lib/files/linked-connect.mjs";
import { approveLocalRequest, handleLinkedHttp } from "../app/src/lib/files/linked-http.mjs";
import { newMachineKeys, randomToken } from "../app/src/lib/files/linked-machines.mjs";
import { saveAccount, saveIdentity, savePairState } from "../app/src/lib/files/linked-store.mjs";
import {
  cacheUjk,
  defaultMemberGrants,
  ensureNetworkFolders,
  foldersForUserGrant,
  joinInvitedNetwork,
  loadInviteeUjk,
  newUjk,
  openMemberDirectory,
  privateFolderPath,
  publishMemberDirectory,
  saveInviteeUjk,
  setLocalMember,
  setUserJoinPassword,
  sharedFolderPath,
  unlockUserJoinKey,
} from "../app/src/lib/files/linked-members.mjs";

function tmp(prefix) {
  return fs.mkdtempSync(path.join(os.tmpdir(), prefix));
}

function writeCloudConfig(home, cloudApi = "https://example.test/drivebay/api") {
  fs.writeFileSync(
    path.join(home, "mesa-firebase.json"),
    JSON.stringify({ apiKey: "test-key", projectId: "test-project", cloudApi }),
  );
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


test("invitee can open a UJK-encrypted member directory and reload the key on this device", () => {
  const home = tmp("db-member-invitee-");
  const keys = newMachineKeys();
  saveIdentity(home, { machineId: "user-machine-0001", displayName: "Alex", ...keys });
  const ujk = newUjk();
  const machine = {
    machineId: "host-machine-0001",
    lastSeen: new Date().toISOString(),
    displayName: "Aaron PC",
    type: "pc",
    port: 8765,
    publicKey: "pub",
    hidden: false,
  };
  const sealed = buildEnvelope(ujk, machine);
  assert.equal(sealed.ok, true);
  const opened = openMemberDirectory(ujk, [sealed.envelope]);
  assert.equal(opened.length, 1);
  assert.equal(opened[0].displayName, "Aaron PC");
  const hidden = buildEnvelope(ujk, { ...machine, machineId: "host-hidden-0002", hidden: true });
  assert.equal(openMemberDirectory(ujk, [hidden.envelope]).length, 0);
  assert.equal(saveInviteeUjk(home, "owner-uid-1", ujk), true);
  const loaded = loadInviteeUjk(home, "owner-uid-1");
  assert.ok(loaded);
  assert.equal(openMemberDirectory(loaded, [sealed.envelope])[0].displayName, "Aaron PC");
});

test("user join password wraps a key that cannot satisfy an admin join proof", () => {
  const ctx = setup();
  const set = setUserJoinPassword(ctx.home, "a-user-pass", ctx.dek);
  assert.equal(set.ok, true);
  const opened = unlockUserJoinKey(set.wraps, "a-user-pass");
  assert.equal(opened.ok, true);
  const parts = { hostId: "host-machine-0001", peerId: "user-phone-0002", secret: "secret-1" };
  const adminProof = joinProof(ctx.dek, parts);
  const userProof = userJoinProof(opened.ujk, parts);
  assert.notEqual(userProof, adminProof);
  assert.equal(unlockUserJoinKey(set.wraps, "wrong-password").ok, false);
});

test("host heartbeat publish posts a UJK envelope as action=directory", async () => {
  const ctx = setup();
  setUserJoinPassword(ctx.home, "a-user-pass", ctx.dek);
  writeCloudConfig(ctx.home);
  saveAccount(ctx.home, { uid: "owner-1", idToken: "token-1", email: "aaron@gmail.com" });
  const posts = [];
  const fetchImpl = async (url, opts = {}) => {
    posts.push({ url, method: opts.method || "GET", body: opts.body ? JSON.parse(opts.body) : null });
    return { ok: true, status: 200, json: async () => ({ ok: true }) };
  };
  const result = await publishMemberDirectory(ctx.home, 8765, fetchImpl);
  assert.equal(result.ok, true);
  const directory = posts.find((row) => row.body?.action === "directory");
  assert.ok(directory);
  assert.equal(directory.body.envelopes[0].envelopeVersion, 2);
  assert.ok(directory.body.envelopes[0].ciphertext);
});

test("joinInvitedNetwork unlocks the user password, registers the device, and requests a user join", async () => {
  const home = tmp("db-member-join-");
  const keys = newMachineKeys();
  saveIdentity(home, { machineId: "user-machine-0001", displayName: "Alex PC", ...keys });
  writeCloudConfig(home);
  saveAccount(home, { uid: "alex-uid", idToken: "token-alex", email: "alex@gmail.com" });
  const ownerHome = tmp("db-owner-home-");
  const ownerKeys = newMachineKeys();
  saveIdentity(ownerHome, { machineId: "host-machine-0001", displayName: "Aaron PC", ...ownerKeys });
  const dek = newDek();
  const set = setUserJoinPassword(ownerHome, "a-user-pass", dek);
  const opened = unlockUserJoinKey(set.wraps, "a-user-pass");
  const lastSeen = new Date().toISOString();
  const sealed = buildEnvelope(opened.ujk, {
    machineId: "host-machine-0001",
    lastSeen,
    displayName: "Aaron PC",
    type: "pc",
    port: 8765,
    publicKey: ownerKeys.publicKey,
    lanAddress: "192.168.1.10",
    hidden: false,
  });
  const calls = [];
  const fetchImpl = async (url, opts = {}) => {
    const body = opts.body ? JSON.parse(opts.body) : null;
    calls.push({ url: String(url), method: opts.method || "GET", body });
    if (String(url).includes("members.php") && (!opts.method || opts.method === "GET")) {
      return {
        ok: true,
        status: 200,
        json: async () => ({
          ok: true,
          members: [],
          memberships: [
            {
              ownerUid: "owner-1",
              wraps: set.wraps.filter((row) => row.kind === "passphrase"),
              directory: [sealed.envelope],
              member: {
                memberKey: "mbr_alex000000000000000000000000",
                email: "alex@gmail.com",
                status: "active",
                grants: defaultMemberGrants(),
                devices: [],
              },
            },
          ],
        }),
      };
    }
    if (body?.action === "accept" || body?.action === "register-device") {
      return { ok: true, status: 200, json: async () => ({ ok: true }) };
    }
    if (String(url).includes("/api/link/request")) {
      return { ok: true, status: 200, json: async () => ({ id: "req-1", join: true }) };
    }
    return { ok: true, status: 200, json: async () => ({ ok: true }) };
  };
  const result = await joinInvitedNetwork(home, { ownerUid: "owner-1", passphrase: "a-user-pass" }, fetchImpl);
  assert.equal(result.ok, true);
  assert.equal(result.pending, true);
  assert.ok(result.message.toLowerCase().includes("waiting"));
  assert.ok(calls.some((row) => row.body?.action === "accept"));
  assert.ok(calls.some((row) => row.body?.action === "register-device"));
  const joinReq = calls.find((row) => String(row.url).includes("/api/link/request"));
  assert.ok(joinReq);
  assert.equal(joinReq.body.role, "user");
  assert.equal(joinReq.body.userJoin, true);
  assert.equal(joinReq.body.email, "alex@gmail.com");
  assert.ok(loadInviteeUjk(home, "owner-1"));
});

test("requestRemote includes user join fields and pollRemote returns user scope", async () => {
  const posts = [];
  const fetchImpl = async (url, opts = {}) => {
    posts.push({ url: String(url), body: JSON.parse(opts.body) });
    if (String(url).includes("/request")) return { ok: true, json: async () => ({ id: "req-9", join: true }) };
    return { ok: true, json: async () => ({ token: "tok-user", scope: "user" }) };
  };
  const asked = await requestRemote({
    url: "http://127.0.0.1:8765/dav",
    machineId: "user-machine-0001",
    displayName: "Alex",
    secret: "secret-1",
    proof: "proof",
    signature: "sig",
    role: "user",
    email: "alex@gmail.com",
    memberKey: "mbr_alex",
    publicKey: "pub",
    fetchImpl,
  });
  assert.equal(asked.ok, true);
  assert.equal(posts[0].body.role, "user");
  assert.equal(posts[0].body.email, "alex@gmail.com");
  const polled = await pollRemote({ url: "http://127.0.0.1:8765/dav", id: "req-9", secret: "secret-1", fetchImpl });
  assert.equal(polled.ok, true);
  assert.equal(polled.scope, "user");
});
