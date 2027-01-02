import assert from "node:assert/strict";
import { createPrivateKey, createPublicKey } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { mintLicenseKey, mintReceipt } from "../app/src/lib/license/license-codec.mjs";
import {
  activateLicense,
  linkLicenseToAccount,
  listAccountLicenses,
  loadLicenseRecord,
  readEntitlements,
  restoreAccountLicense,
  storedLicenseId,
  unlinkAccountLicense,
} from "../app/src/lib/license/license-store.mjs";

const DAY = 86400;
const NOW = 1_800_000_000;
const SEED = Buffer.from("js-account-test-seed-not-for-prod".padEnd(32, "_").slice(0, 32)).toString("hex");
const PKCS8 = Buffer.from("302e020100300506032b657004220420", "hex");
const PUB = createPublicKey(createPrivateKey({ key: Buffer.concat([PKCS8, Buffer.from(SEED, "hex")]), format: "der", type: "pkcs8" }))
  .export({ format: "der", type: "spki" })
  .subarray(-32)
  .toString("hex");

const tmp = () => fs.mkdtempSync(path.join(os.tmpdir(), "dbay-acct-"));

/** A fake license server with accounts: signed-in uid comes from the bearer token "token-<uid>". */
function accountServer() {
  const license = mintLicenseKey({ edition: "pro", seats: 3, issued: NOW, expires: null, updatesUntil: NOW + 365 * DAY, offline: false, label: "" }, SEED);
  const links = new Map(); // uid -> licenseId
  const devices = new Set();
  const calls = [];
  const fetchImpl = async (url, init) => {
    const action = new URL(url).searchParams.get("action");
    const body = JSON.parse(init.body);
    const auth = init.headers.authorization || "";
    calls.push({ action, auth });
    const reply = (status, data) => ({ ok: status < 400, status, json: async () => data });
    const uid = auth.startsWith("Bearer token-") ? auth.slice("Bearer token-".length) : "";
    const grant = () => {
      devices.add(body.machineId);
      return {
        ok: true,
        linked: true,
        licenseKey: license.key,
        receipt: mintReceipt({ licenseId: license.license.id, machineId: body.machineId, issuedAt: NOW, validUntil: NOW + 30 * DAY }, SEED),
        license: { seatsUsed: devices.size },
      };
    };
    if (["link", "account", "unlink"].includes(action) && !uid) return reply(401, { error: "Sign in first.", code: "unauthorized" });
    if (action === "link") {
      for (const [other, id] of links) if (id === license.license.id && other !== uid) return reply(409, { error: "That license is linked to another account.", code: "linked_elsewhere" });
      links.set(uid, license.license.id);
      return reply(200, grant());
    }
    if (action === "account") {
      if (!links.has(uid)) return reply(200, { ok: true, linked: false, licenses: [] });
      if (!body.machineId) return reply(200, { ok: true, licenses: [{ id: links.get(uid), edition: "pro" }] });
      return reply(200, grant());
    }
    if (action === "unlink") {
      const had = links.delete(uid);
      return reply(200, { ok: true, unlinked: had });
    }
    if (action === "activate") return reply(200, { ...grant(), linked: false });
    return reply(400, { error: "?" });
  };
  return { fetchImpl, license, links, calls };
}

const ctx = (server, machineId, uid) => ({
  machineId,
  name: machineId,
  platform: "pc",
  version: "3.39.0",
  now: NOW + 5,
  publicKeys: [PUB],
  fetchImpl: server.fetchImpl,
  api: "https://license.invalid/api",
  token: uid ? `token-${uid}` : "",
});

test("linking needs a signed-in account and sends the Mesa and Moon token", async () => {
  const server = accountServer();
  const home = tmp();
  const out = await linkLicenseToAccount(home, server.license.key, ctx(server, "machine-link-0001", ""));
  assert.equal(out.code, "signed_out");
  assert.equal(server.calls.length, 0, "no network call without a sign-in");
  const ok = await linkLicenseToAccount(home, server.license.key, ctx(server, "machine-link-0001", "alice"));
  assert.equal(ok.ok, true);
  assert.equal(ok.linked, true);
  assert.equal(server.calls[0].auth, "Bearer token-alice");
  assert.equal(loadLicenseRecord(home).key, server.license.key);
});

test("a license follows the account to a second device with no code typed", async () => {
  const server = accountServer();
  const first = tmp();
  await linkLicenseToAccount(first, server.license.key, ctx(server, "machine-link-0001", "alice"));
  const second = tmp();
  const none = await restoreAccountLicense(second, ctx(server, "machine-link-0002", "bob"));
  assert.deepEqual([none.ok, none.linked], [true, false], "another account has nothing to restore");
  assert.equal(loadLicenseRecord(second), null);
  const got = await restoreAccountLicense(second, ctx(server, "machine-link-0002", "alice"));
  assert.equal(got.ok && got.linked, true);
  const ent = readEntitlements(second, { machineId: "machine-link-0002", publicKeys: [PUB], now: NOW + 6, buildTs: NOW });
  assert.equal(ent.edition, "pro");
  assert.equal(storedLicenseId(loadLicenseRecord(second), [PUB]), server.license.license.id);
});

test("restore leaves a license that already works alone and needs a sign-in", async () => {
  const server = accountServer();
  const home = tmp();
  await activateLicense(home, server.license.key, ctx(server, "machine-link-0003", ""));
  const before = server.calls.length;
  const skipped = await restoreAccountLicense(home, ctx(server, "machine-link-0003", "alice"));
  assert.equal(skipped.skipped, "active");
  assert.equal(server.calls.length, before, "no call when this machine already has a working license");
  const out = await restoreAccountLicense(tmp(), ctx(server, "machine-link-0004", ""));
  assert.equal(out.code, "signed_out");
});

test("a license linked to someone else is refused, and unlink frees it", async () => {
  const server = accountServer();
  await linkLicenseToAccount(tmp(), server.license.key, ctx(server, "machine-link-0005", "alice"));
  const refused = await linkLicenseToAccount(tmp(), server.license.key, ctx(server, "machine-link-0006", "bob"));
  assert.equal(refused.ok, false);
  assert.equal(refused.code, "linked_elsewhere");
  const list = await listAccountLicenses(ctx(server, "machine-link-0005", "alice"));
  assert.equal(list.licenses.length, 1);
  const un = await unlinkAccountLicense(ctx(server, "machine-link-0005", "alice"), server.license.license.id);
  assert.equal(un.unlinked, true);
  const now = await linkLicenseToAccount(tmp(), server.license.key, ctx(server, "machine-link-0006", "bob"));
  assert.equal(now.ok, true);
});

test("plain activation still works signed out and never links", async () => {
  const server = accountServer();
  const out = await activateLicense(tmp(), server.license.key, ctx(server, "machine-link-0007", ""));
  assert.equal(out.ok, true);
  assert.equal(out.linked, false);
  assert.equal(server.links.size, 0);
});
