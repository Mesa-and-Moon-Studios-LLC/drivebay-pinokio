import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { joinProof, newDek, signJoin, wrapWithDeviceKey } from "../app/src/lib/files/linked-crypto.mjs";
import { handleLinkedHttp } from "../app/src/lib/files/linked-http.mjs";
import { newMachineKeys, randomToken } from "../app/src/lib/files/linked-machines.mjs";
import { saveIdentity, loadPairState } from "../app/src/lib/files/linked-store.mjs";
import { saveVaultFile } from "../app/src/lib/files/linked-vault.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const read = (rel) => fs.readFileSync(path.join(root, rel), "utf8");

function host() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-join-notify-"));
  const hostKeys = newMachineKeys();
  const joinerKeys = newMachineKeys();
  const dek = newDek();
  saveIdentity(home, { machineId: "host-pc-000000001", displayName: "PC", ...hostKeys });
  saveVaultFile(home, {
    version: 2,
    hasPassphrase: true,
    hasRecovery: true,
    hasPasskey: false,
    deviceWrap: wrapWithDeviceKey(dek, hostKeys.privateKey, "host-pc-000000001"),
    createdAt: new Date().toISOString(),
  });
  const joinDeps = { dek, lookupPeer: async (_h, id) => (id === "phone-joiner-000002" ? { machineId: id, publicKey: joinerKeys.publicKey } : null) };
  return { home, dek, joinerKeys, joinDeps };
}

async function ask(h, secret) {
  const parts = { hostId: "host-pc-000000001", peerId: "phone-joiner-000002", secret };
  const res = await handleLinkedHttp({
    method: "POST",
    path: "/api/link/request",
    body: Buffer.from(JSON.stringify({
      machineId: "phone-joiner-000002",
      displayName: "SM-S918U1",
      secret,
      proof: joinProof(h.dek, parts),
      signature: signJoin(h.joinerKeys.privateKey, parts),
    })),
    remoteAddress: "100.64.0.9",
    home: h.home,
    joinDeps: h.joinDeps,
  });
  assert.equal(res.status, 200);
  return JSON.parse(Buffer.from(res.body).toString()).id;
}

const call = (h, method, p, remoteAddress, body) =>
  handleLinkedHttp({ method, path: p, body: body ? Buffer.from(JSON.stringify(body)) : Buffer.alloc(0), remoteAddress, home: h.home, joinDeps: h.joinDeps });
const json = (res) => JSON.parse(Buffer.from(res.body).toString());

async function poll(h, id, secret) {
  return call(h, "POST", "/api/link/poll", "100.64.0.9", { id, secret });
}

test("the tray can list and approve this computer's join requests from loopback only", async () => {
  const h = host();
  const secret = randomToken();
  const id = await ask(h, secret);

  assert.equal((await call(h, "GET", "/api/link/tray/pending", "100.64.0.9")).status, 403);
  assert.equal((await call(h, "POST", "/api/link/tray/approve", "192.168.1.20", { id })).status, 403);

  const listed = await call(h, "GET", "/api/link/tray/pending", "127.0.0.1");
  assert.equal(listed.status, 200);
  assert.equal(json(listed).pending.length, 1);
  assert.equal(json(listed).pending[0].name, "SM-S918U1");

  const waiting = await poll(h, id, secret);
  assert.equal(waiting.status, 409);

  const approved = await call(h, "POST", "/api/link/tray/approve", "127.0.0.1", { id });
  assert.equal(approved.status, 200);
  const collected = await poll(h, id, secret);
  assert.equal(collected.status, 200);
  assert.equal(json(collected).scope, "full");
  assert.equal(json(await call(h, "GET", "/api/link/tray/pending", "127.0.0.1")).pending.length, 0);
});

test("the tray can deny this computer's join request", async () => {
  const h = host();
  const secret = randomToken();
  const id = await ask(h, secret);
  assert.equal((await call(h, "POST", "/api/link/tray/deny", "100.64.0.9", { id })).status, 403);
  assert.equal((await call(h, "POST", "/api/link/tray/deny", "127.0.0.1", { id })).status, 200);
  const gone = await poll(h, id, secret);
  assert.equal(gone.status, 409);
  assert.equal(json(gone).missing, true);
  assert.equal((loadPairState(h.home).pending || []).length, 0);
});

test("tray notification source: message, button order Deny, Approve, Review, C# 5", () => {
  const cs = read("installer/tray/JoinNotify.cs");
  assert.ok(cs.includes("is trying to join your network."));
  const deny = cs.indexOf('content=\\"Deny\\"');
  const approve = cs.indexOf('content=\\"Approve\\"');
  const review = cs.indexOf('content=\\"Review\\"');
  assert.ok(deny > 0 && deny < approve && approve < review);
  for (const ch of cs) assert.ok(ch.charCodeAt(0) <= 127, "non-ASCII in tray source");
  assert.equal(cs.includes("?.”"), false);
  assert.equal(/[^?]\?\./.test(cs), false);
  const tray = read("installer/tray/DrivebayTray.cs");
  assert.ok(tray.includes("JoinNotify.Tick()"));
  assert.ok(tray.includes("JoinNotify.IsJoinLaunch(args)"));
});

test("Android join notification: shade notification with Deny, Approve, Review, receiver not exported", () => {
  const kt = read("android/app/src/main/java/com/lordstryfe/drivebay/JoinRequestNotifier.kt");
  assert.ok(kt.includes('" is trying to join your network."'));
  const deny = kt.indexOf('.addAction(0, "Deny"');
  const approve = kt.indexOf('.addAction(0, "Approve"');
  const review = kt.indexOf('.addAction(0, "Review"');
  assert.ok(deny > 0 && deny < approve && approve < review);
  assert.equal(kt.includes("AlertDialog"), false);
  const manifest = read("android/app/src/main/AndroidManifest.xml");
  assert.match(manifest, /android\.permission\.POST_NOTIFICATIONS/);
  assert.match(manifest, /android:name="\.JoinRequestReceiver"\s+android:exported="false"/);
  const panel = read("android/app/src/main/java/com/lordstryfe/drivebay/MesaPanel.kt");
  assert.equal(panel.includes("Join this phone from that phone"), false);
  assert.ok(panel.includes("MesaSponsor.localPendingJson()"));
});
