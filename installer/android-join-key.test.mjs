import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const panel = fs.readFileSync(path.join(root, "android/app/src/main/java/com/lordstryfe/drivebay/MesaPanel.kt"), "utf8");

test("the invited join sends the phone's real public key, never a blank vault entry", () => {
  // 3.39.0 read a vault entry nothing ever wrote, so the server saw a blank key ("device key invalid").
  assert.equal(panel.includes('"mesa-machine-public"'), false);
  const calls = panel.match(/publicKey\(activity\)/g) || [];
  assert.ok(calls.length >= 3, "register, invited registration, and the host request all use publicKey(activity)");
  assert.match(panel, /val publicKey = publicKey\(activity\)\n\s+val registered = MesaMembers\.registerDevice/);
  assert.match(panel, /\.put\("publicKey", publicKey\(activity\)\)/);
});
