import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const dir = path.join(root, "android/app/src/main/java/com/lordstryfe/drivebay");
const panel = fs.readFileSync(path.join(dir, "MesaPanel.kt"), "utf8");
const members = fs.readFileSync(path.join(dir, "MesaMembers.kt"), "utf8");

test("the phone lets the owner assign a person to other machines through the owner-only cloud action", () => {
  assert.match(members, /"set-member-machines"/);
  assert.match(panel, /Machines this person can use/);
  assert.match(panel, /MesaMembers\.assignableMachines\(machines, member\)/);
  // The approving machine is never offered as a checkbox: it stays locked.
  assert.match(members, /if \(id\.isBlank\(\) \|\| id in approved\) continue/);
});

test("the member side only auto-joins machines it was assigned, after its device is approved", () => {
  assert.match(panel, /row\.optBoolean\("assignedToMe"\)/);
  assert.match(panel, /row\.optString\("myDeviceStatus"\) == "approved"/);
  assert.match(panel, /autoJoinAssigned\(activity, lastMachines\)/);
  // It sends a normal user join request; it never calls the approve endpoint.
  const auto = panel.slice(panel.indexOf("private fun autoJoinAssigned"), panel.indexOf("private fun joinUserMachine"));
  assert.match(auto, /sendUserJoinRequest/);
  assert.equal(/link\/approve|approveRequest/.test(auto), false);
});

test("the phone shows the main device (computers only) and per-machine Shared / private switches", () => {
  assert.match(panel, /Change main device/);
  assert.match(members, /"set-main-device"/);
  assert.match(panel, /it\.optString\("type"\) != "phone"/);
  assert.match(panel, /Shared and private folder, per machine/);
  assert.match(panel, /Nothing is deleted/);
  assert.match(members, /fun trustedMachineIds/);
});
