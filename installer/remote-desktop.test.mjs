import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import {
  defaultRemoteDesktopFlag,
  readRemoteDesktopFlagFile,
  remoteDesktopFlagPath,
  writeRemoteDesktopFlagFile,
} from "../app/src/lib/remote-desktop/flag.mjs";
import { gateRemoteDesktop, gateTunnelToken } from "../app/src/lib/remote-desktop/gate.mjs";
import { handleRemoteDesktopHttp } from "../app/src/lib/remote-desktop/http.mjs";
import { startRfbServer } from "../app/src/lib/remote-desktop/rfb-server.mjs";
import { stubFrame } from "../app/src/lib/remote-desktop/capture.mjs";
import {
  consumeRemoteDesktopToken,
  mintRemoteDesktopToken,
  peekRemoteDesktopToken,
  resetRemoteDesktopTokens,
} from "../app/src/lib/remote-desktop/tokens.mjs";
import { decodeWebSocketFrames, encodeWebSocketFrame } from "../app/src/lib/remote-desktop/websocket.mjs";
import { killRemoteDesktopSessions } from "../app/src/lib/remote-desktop/runtime.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

function tempDir() {
  return fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-remote-"));
}

test("remote desktop stays off until this PC turns it on", () => {
  assert.deepEqual(defaultRemoteDesktopFlag(), { enabled: false });
  const dir = tempDir();
  const file = remoteDesktopFlagPath(dir);
  assert.equal(readRemoteDesktopFlagFile(file).enabled, false);
  writeRemoteDesktopFlagFile(file, true);
  assert.equal(readRemoteDesktopFlagFile(file).enabled, true);
  writeRemoteDesktopFlagFile(file, false);
  assert.equal(readRemoteDesktopFlagFile(file).enabled, false);
});

test("auth gating matches the Drivebay session lock", () => {
  assert.equal(gateRemoteDesktop({ enabled: true, sessionUserId: null, purpose: "status" }).status, 401);
  assert.equal(gateRemoteDesktop({ enabled: true, sessionUserId: null, purpose: "open" }).status, 401);
  assert.equal(gateRemoteDesktop({ enabled: false, sessionUserId: "u1", purpose: "open" }).status, 403);
  assert.equal(gateRemoteDesktop({ enabled: true, sessionUserId: "u1", purpose: "open" }).ok, true);
  assert.equal(
    gateRemoteDesktop({ enabled: true, sessionUserId: "u1", bearer: "db_abc", purpose: "open" }).status,
    403,
  );
  assert.equal(
    gateRemoteDesktop({ enabled: true, sessionUserId: "u1", pcAdmin: false, purpose: "admin" }).status,
    403,
  );
  assert.equal(
    gateRemoteDesktop({ enabled: false, sessionUserId: "u1", pcAdmin: true, purpose: "admin" }).ok,
    true,
  );
  assert.equal(
    gateRemoteDesktop({ purpose: "kill-local", loopback: false, androidApp: false }).status,
    403,
  );
  assert.equal(gateRemoteDesktop({ purpose: "kill-local", loopback: true, androidApp: false }).ok, true);
  assert.equal(gateRemoteDesktop({ purpose: "kill-local", loopback: true, androidApp: true }).status, 403);
});

test("tunnel tokens are short-lived, bound to the session, and one-time", () => {
  resetRemoteDesktopTokens();
  const now = 1_700_000_000_000;
  const minted = mintRemoteDesktopToken("user-a", now, 60_000);
  const peeked = peekRemoteDesktopToken(minted.token, now);
  assert.equal(gateTunnelToken(peeked, "user-a", now).ok, true);
  assert.equal(gateTunnelToken(peeked, "user-b", now).status, 403);
  assert.equal(gateTunnelToken(peeked, "user-a", now + 60_001).status, 401);
  assert.equal(consumeRemoteDesktopToken(minted.token, "user-a", now)?.userId, "user-a");
  assert.equal(consumeRemoteDesktopToken(minted.token, "user-a", now), null);
  assert.equal(gateTunnelToken(peekRemoteDesktopToken(minted.token, now), "user-a", now).ok, false);
});

test("HTTP handlers refuse unsigned, disabled, and non-admin enable calls", async () => {
  resetRemoteDesktopTokens();
  await killRemoteDesktopSessions();
  const dir = tempDir();
  const base = {
    dataDir: dir,
    bearer: null,
    androidApp: false,
    loopback: false,
    pcAdmin: false,
    body: {},
  };

  const signedOut = await handleRemoteDesktopHttp({
    ...base,
    method: "GET",
    path: "/api/remote-desktop/status",
    sessionUserId: null,
  });
  assert.equal(signedOut.status, 401);

  const disabled = await handleRemoteDesktopHttp({
    ...base,
    method: "POST",
    path: "/api/remote-desktop/session",
    sessionUserId: "user-a",
  });
  assert.equal(disabled.status, 403);

  const remoteEnable = await handleRemoteDesktopHttp({
    ...base,
    method: "POST",
    path: "/api/remote-desktop/enable",
    sessionUserId: "user-a",
    body: { enabled: true },
  });
  assert.equal(remoteEnable.status, 403);
  assert.equal(readRemoteDesktopFlagFile(remoteDesktopFlagPath(dir)).enabled, false);

  const enabled = await handleRemoteDesktopHttp({
    ...base,
    method: "POST",
    path: "/api/remote-desktop/enable",
    sessionUserId: "user-a",
    pcAdmin: true,
    loopback: true,
    body: { enabled: true },
  });
  assert.equal(enabled.status, 200);

  const opened = await handleRemoteDesktopHttp({
    ...base,
    method: "POST",
    path: "/api/remote-desktop/session",
    sessionUserId: "user-a",
  });
  assert.equal(opened.status, 200);
  const payload = JSON.parse(opened.body);
  assert.equal(typeof payload.token, "string");
  assert.ok(payload.expiresAt > Date.now());

  const tokenBlocked = await handleRemoteDesktopHttp({
    ...base,
    method: "POST",
    path: "/api/remote-desktop/session",
    sessionUserId: "user-a",
    bearer: "db_not_a_session",
  });
  assert.equal(tokenBlocked.status, 403);
});

test("RFB server binds to localhost and speaks RFB 3.8", async () => {
  process.env.DRIVEBAY_REMOTE_CAPTURE = "stub";
  await assert.rejects(() => startRfbServer({ host: "0.0.0.0" }), /localhost/);
  const server = await startRfbServer({
    host: "127.0.0.1",
    capture: async () => stubFrame(64, 48),
    pointer: async () => {},
    key: async () => {},
  });
  try {
    assert.equal(server.host, "127.0.0.1");
    const { createConnection } = await import("node:net");
    const banner = await new Promise((resolve, reject) => {
      const socket = createConnection({ host: "127.0.0.1", port: server.port }, () => {});
      socket.once("data", (chunk) => {
        socket.end();
        resolve(chunk.toString("ascii"));
      });
      socket.once("error", reject);
    });
    assert.equal(banner, "RFB 003.008\n");
  } finally {
    await server.close();
  }
});

test("websocket frames round-trip a masked client payload", () => {
  const payload = Buffer.from("RFB 003.008\n");
  const mask = Buffer.from([1, 2, 3, 4]);
  const header = Buffer.alloc(2 + 4 + payload.length);
  header[0] = 0x82;
  header[1] = 0x80 | payload.length;
  mask.copy(header, 2);
  for (let i = 0; i < payload.length; i += 1) header[6 + i] = payload[i] ^ mask[i % 4];
  const decoded = decodeWebSocketFrames(header);
  assert.equal(decoded.frames.length, 1);
  assert.equal(decoded.frames[0].payload.toString("ascii"), "RFB 003.008\n");
  const encoded = encodeWebSocketFrame(2, payload);
  assert.equal(encoded[0], 0x82);
});

test("vendored noVNC stays an unmodified MPL library", () => {
  const license = fs.readFileSync(path.join(root, "app/public/novnc/LICENSE.txt"), "utf8");
  assert.match(license, /MPL 2.0/);
  assert.equal(fs.existsSync(path.join(root, "app/public/novnc/core/rfb.js")), true);
  const rfb = fs.readFileSync(path.join(root, "app/public/novnc/core/rfb.js"), "utf8");
  assert.match(rfb, /Licensed under MPL 2.0/);
});
