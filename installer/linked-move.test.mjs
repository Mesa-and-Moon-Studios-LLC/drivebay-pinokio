import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { handleLinkedHttp } from "../app/src/lib/files/linked-http.mjs";
import { addGrant, newMachineKeys, randomSalt, randomToken } from "../app/src/lib/files/linked-machines.mjs";
import { loadPairState, saveIdentity, savePairState } from "../app/src/lib/files/linked-store.mjs";
import { ensureNetworkFolders, networkFolderRoot, privateFolderPath, setLocalMember, sharedFolderPath } from "../app/src/lib/files/linked-members.mjs";
import { loadMoveState, publicMoveStatus, runMainDeviceMove, safeRel, scanNetworkFolders } from "../app/src/lib/files/linked-move.mjs";

const OLD = "old-main-machine01";
const NEW = "new-main-machine01";
const MEMBER = "mbr_projects0000000000000000000";
const MEMBER2 = "mbr_second000000000000000000000";

// Test data only. Nothing here is a real user's folder.
function makeOldMain() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-move-old-"));
  saveIdentity(home, { machineId: OLD, displayName: "Old PC", ...newMachineKeys() });
  for (const key of [MEMBER, MEMBER2]) setLocalMember(home, { memberKey: key, email: `${key}@example.com`, status: "active" });
  ensureNetworkFolders(home, MEMBER);
  ensureNetworkFolders(home, MEMBER2);
  fs.writeFileSync(path.join(sharedFolderPath(home), "welcome.txt"), "hello everyone");
  fs.mkdirSync(path.join(sharedFolderPath(home), "docs", "empty-dir"), { recursive: true });
  fs.writeFileSync(path.join(sharedFolderPath(home), "docs", "plan.txt"), "plan");
  fs.writeFileSync(path.join(sharedFolderPath(home), "big.bin"), crypto.randomBytes(9 * 1024 * 1024)); // more than two chunks
  fs.writeFileSync(path.join(privateFolderPath(home, MEMBER), "notes.txt"), "mine");
  fs.writeFileSync(path.join(privateFolderPath(home, MEMBER2), "other.txt"), "theirs");
  const token = randomToken();
  const salt = randomSalt();
  savePairState(home, addGrant(loadPairState(home), { peerId: NEW, name: "New Mac", token, tokenSalt: salt, now: Date.now(), scope: "full" }));
  return { home, token };
}

function makeNewMain() {
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "db-move-new-"));
  saveIdentity(home, { machineId: NEW, displayName: "New Mac", ...newMachineKeys() });
  for (const key of [MEMBER, MEMBER2]) setLocalMember(home, { memberKey: key, email: `${key}@example.com`, status: "active" });
  return home;
}

// A fetch that goes straight into the old machine's handler, with hooks to break things.
function link(old, hooks = {}) {
  const calls = [];
  const fetchImpl = async (url, init) => {
    const pathName = new URL(url).pathname;
    const payload = JSON.parse(init.body || "{}");
    calls.push({ path: pathName, payload });
    if (hooks.before) await hooks.before(pathName, payload);
    const res = await handleLinkedHttp({
      method: "POST", path: pathName,
      headers: { ...init.headers },
      body: Buffer.from(init.body || "{}"),
      remoteAddress: "100.64.0.9", home: old.home,
    });
    let body = Buffer.from(res.body);
    if (hooks.after) body = (await hooks.after(pathName, payload, body, res)) || body;
    return { ok: res.status >= 200 && res.status < 300, status: res.status, json: async () => JSON.parse(body.toString("utf8")), arrayBuffer: async () => body.buffer.slice(body.byteOffset, body.byteOffset + body.length) };
  };
  return { fetchImpl, calls };
}

const resolveFor = (old) => async () => ({ origin: "http://100.64.0.1:8765", token: old.token });
const tree = (home) => Object.fromEntries(scanNetworkFolders(home).files.map((f) => [f.rel, f.sha256]));

test("move: copies, verifies every file, switches, then deletes the old copy", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const before = tree(old.home);
  assert.ok(Object.keys(before).length >= 5);
  const events = [];
  const { fetchImpl } = link(old, { before: (p) => { if (p.endsWith("/retire")) events.push("retire"); } });
  const result = await runMainDeviceMove(home, {
    mode: "move", sourceId: OLD, sourceName: "Old PC", fetchImpl, resolveSource: resolveFor(old),
    setMain: async (id) => { events.push(`switch:${id}:oldStillThere=${Object.keys(tree(old.home)).length}`); return { ok: true }; },
  });
  assert.equal(result.ok, true, result.state?.error);
  assert.deepEqual(tree(home), before, "every file arrived with the same checksum");
  assert.ok(fs.existsSync(path.join(networkFolderRoot(home), "Shared", "docs", "empty-dir")), "empty folders come over too");
  assert.deepEqual(events[0], `switch:${NEW}:oldStillThere=${Object.keys(before).length}`, "the switch happens while the old copy is still complete");
  assert.equal(events[1], "retire");
  assert.deepEqual(tree(old.home), {}, "the old copy is deleted after the switch");
  assert.equal(publicMoveStatus(home).phase, "done");
  assert.equal(publicMoveStatus(home).oldRemoved, true);
  assert.equal(fs.existsSync(path.join(networkFolderRoot(home), ".incoming-move")), false, "staging is cleaned up");
});

test("move: a corrupted chunk is caught, nothing is switched or deleted, and a retry resumes", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const before = tree(old.home);
  let broke = true;
  const bad = link(old, {
    after: (p, payload, body) => {
      if (broke && p.endsWith("/chunk") && payload.rel === "Shared/welcome.txt") return Buffer.from("HELLO EVERYONE"); // same size, wrong bytes
      return null;
    },
  });
  let switched = 0;
  const first = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, fetchImpl: bad.fetchImpl, resolveSource: resolveFor(old), setMain: async () => { switched += 1; return { ok: true }; } });
  assert.equal(first.ok, false);
  assert.match(loadMoveState(home).error, /does not match|old folders were not touched/);
  assert.equal(switched, 0, "no switch");
  assert.deepEqual(tree(old.home), before, "the old copy is intact");
  assert.equal(fs.existsSync(path.join(networkFolderRoot(home), "Shared", "welcome.txt")), false, "nothing was placed");
  broke = false;
  const good = link(old);
  const second = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, fetchImpl: good.fetchImpl, resolveSource: resolveFor(old), setMain: async () => ({ ok: true }) });
  assert.equal(second.ok, true, second.state?.error);
  assert.deepEqual(tree(home), before);
  // The staged files that already matched were not downloaded a second time.
  const chunkRels = good.calls.filter((c) => c.path.endsWith("/chunk")).map((c) => c.payload.rel);
  assert.equal(chunkRels.includes("Shared/big.bin"), false, "the 9 MB file that already matched was not downloaded again");
  assert.equal(chunkRels.includes("Shared/welcome.txt"), true);
});

test("move: an interrupted copy leaves the old copy intact and does not switch", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const before = tree(old.home);
  let n = 0;
  const flaky = link(old, { before: (p) => { if (p.endsWith("/chunk") && ++n === 3) throw new Error("connection lost"); } });
  let switched = 0;
  const result = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, fetchImpl: flaky.fetchImpl, resolveSource: resolveFor(old), setMain: async () => { switched += 1; return { ok: true }; } });
  assert.equal(result.ok, false);
  assert.match(loadMoveState(home).error, /connection lost/);
  assert.equal(loadMoveState(home).phase, "failed");
  assert.equal(switched, 0);
  assert.deepEqual(tree(old.home), before);
});

test("move: if the cloud switch fails, the old main device stays main and keeps its folders", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const before = tree(old.home);
  const { fetchImpl, calls } = link(old);
  const result = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, fetchImpl, resolveSource: resolveFor(old), setMain: async () => ({ ok: false, error: "The main device must be one of your own computers." }) });
  assert.equal(result.ok, false);
  assert.match(loadMoveState(home).error, /still the main device/);
  assert.deepEqual(tree(old.home), before);
  assert.equal(calls.some((c) => c.path.endsWith("/retire")), false, "nothing was asked to be deleted");
});

test("move: files that changed on the old machine after the check are kept, not deleted", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const { fetchImpl } = link(old, { before: (p) => { if (p.endsWith("/retire")) fs.writeFileSync(path.join(sharedFolderPath(old.home), "late.txt"), "added during the move"); } });
  const result = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, fetchImpl, resolveSource: resolveFor(old), setMain: async () => ({ ok: true }) });
  assert.equal(result.ok, true);
  assert.equal(publicMoveStatus(home).oldRemoved, false);
  assert.match(publicMoveStatus(home).note, /kept/);
  assert.ok(fs.existsSync(path.join(sharedFolderPath(old.home), "late.txt")));
  assert.ok(fs.existsSync(path.join(sharedFolderPath(old.home), "welcome.txt")));
});

test("move: a different file already on the new machine is kept next to the copied one", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  fs.mkdirSync(sharedFolderPath(home), { recursive: true });
  fs.writeFileSync(path.join(sharedFolderPath(home), "welcome.txt"), "something else that was already here");
  const { fetchImpl } = link(old);
  const result = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, sourceName: "Old PC", fetchImpl, resolveSource: resolveFor(old), setMain: async () => ({ ok: true }) });
  assert.equal(result.ok, true, result.state?.error);
  assert.equal(fs.readFileSync(path.join(sharedFolderPath(home), "welcome.txt"), "utf8"), "something else that was already here");
  assert.equal(fs.readFileSync(path.join(sharedFolderPath(home), "welcome (from Old PC).txt"), "utf8"), "hello everyone");
});

test("empty: creates empty Shared and per-person folders, switches, and leaves the old folders alone", async () => {
  const old = makeOldMain();
  const home = makeNewMain();
  const before = tree(old.home);
  let switchedTo = "";
  const { fetchImpl, calls } = link(old);
  const result = await runMainDeviceMove(home, { mode: "empty", sourceId: OLD, fetchImpl, resolveSource: resolveFor(old), setMain: async (id) => { switchedTo = id; return { ok: true }; } });
  assert.equal(result.ok, true);
  assert.equal(switchedTo, NEW);
  assert.deepEqual(fs.readdirSync(sharedFolderPath(home)), []);
  assert.deepEqual(fs.readdirSync(privateFolderPath(home, MEMBER)), []);
  assert.deepEqual(fs.readdirSync(privateFolderPath(home, MEMBER2)), []);
  assert.deepEqual(tree(old.home), before, "the old folders are not deleted");
  assert.equal(calls.length, 0, "the old machine is not even contacted");
  assert.equal(publicMoveStatus(home).oldRemoved, false);
  assert.match(publicMoveStatus(home).note, /old folders were left/);
});

test("move needs an admin link, and a bad mode does nothing", async () => {
  const home = makeNewMain();
  const noLink = await runMainDeviceMove(home, { mode: "move", sourceId: OLD, resolveSource: async () => null, setMain: async () => ({ ok: true }) });
  assert.equal(noLink.ok, false);
  assert.match(loadMoveState(home).error, /admin link/);
  const bad = await runMainDeviceMove(home, { mode: "delete-everything", setMain: async () => ({ ok: true }) });
  assert.equal(bad.ok, false);
});

test("the old machine only serves these endpoints to the owner's admin devices", async () => {
  const old = makeOldMain();
  const call = (pathName, body, headers = {}, addr = "100.64.0.9") =>
    handleLinkedHttp({ method: "POST", path: pathName, headers, body: Buffer.from(JSON.stringify(body || {})), remoteAddress: addr, home: old.home });
  const admin = { authorization: `Bearer ${old.token}` };
  assert.equal((await call("/api/link/network-folders/manifest", {}, admin)).status, 200);
  assert.equal((await call("/api/link/network-folders/manifest", {})).status, 403, "no token");
  assert.equal((await call("/api/link/network-folders/manifest", {}, { authorization: "Bearer not-a-token" })).status, 403);
  // An invited user's token is refused.
  const userToken = randomToken();
  savePairState(old.home, addGrant(loadPairState(old.home), { peerId: "user-phone-xyz1", name: "Phone", token: userToken, tokenSalt: randomSalt(), now: Date.now(), scope: "user", role: "user", memberKey: MEMBER }));
  for (const p of ["manifest", "chunk", "retire"]) {
    assert.equal((await call(`/api/link/network-folders/${p}`, { rel: "Shared/welcome.txt", manifestHash: "x" }, { authorization: `Bearer ${userToken}` })).status, 403, p);
  }
  assert.deepEqual(Object.keys(tree(old.home)).length > 0, true, "nothing was deleted by the refused calls");
  // Paths cannot leave the network folders.
  for (const rel of ["../machine-identity.json", "Shared/../../auth.secret", "/etc/passwd", "C:/Windows/win.ini", "Other/file", "Shared\\x"]) {
    assert.equal(safeRel(rel), "", rel);
    assert.equal((await call("/api/link/network-folders/chunk", { rel, offset: 0 }, admin)).status, 400, rel);
  }
  // A retire with the wrong hash deletes nothing.
  assert.equal((await call("/api/link/network-folders/retire", { manifestHash: "deadbeef" }, admin)).status, 409);
  assert.ok(Object.keys(tree(old.home)).length > 0);
});

test("links inside the network folders are never listed or followed", () => {
  const old = makeOldMain();
  const secret = path.join(old.home, "outside-secret.txt");
  fs.writeFileSync(secret, "secret");
  try {
    fs.symlinkSync(secret, path.join(sharedFolderPath(old.home), "link.txt"));
  } catch {
    return; // symlinks not available here
  }
  assert.equal(Object.keys(tree(old.home)).includes("Shared/link.txt"), false);
});
