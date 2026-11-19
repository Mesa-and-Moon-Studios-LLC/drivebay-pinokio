/**
 * Machine assignment for invited users (3.39.2).
 *
 * Default: an invited user's device is trusted only on the machine whose owner approved it.
 * The owner can also assign the person to other machines (Settings, My devices, People). A machine
 * that is assigned accepts that person's already-approved devices without a second approval. A machine
 * that is not assigned keeps asking for an approval, exactly as before.
 *
 * The cloud says who is assigned where. This module asks it and decides. It never trusts the joining
 * device's own word about assignment, never creates an admin grant, and never widens folder access:
 * the folders are the owner's grants for that person.
 */

import { loadIdentity, loadPairState, savePairState } from "./linked-store.mjs";
import { revokeGrant } from "./linked-machines.mjs";
import { lookupMembership } from "./linked-members.mjs";

/** How long a successful check is reused. A removed assignment bites on the first request after this. */
export const ASSIGNMENT_RECHECK_MS = 15_000;

const lastChecked = new Map();

function sameJson(a, b) {
  return JSON.stringify(a ?? null) === JSON.stringify(b ?? null);
}

/**
 * Pure decision on one cloud lookup answer.
 * @returns {{ok: true, grants: object[], remoteAccess: boolean} | {ok: false, reason: string}}
 */
export function evaluateAssignment(answer, { selfId, peerId, publicKey = "" }) {
  const base = evaluateMemberDevice(answer, { peerId, publicKey });
  if (!base.ok) return base;
  const machines = Array.isArray(answer.machines) ? answer.machines : [];
  const here = machines.find((row) => row?.machineId === selfId && (row.source === "assigned" || row.source === "main"));
  if (!selfId || !here) return { ok: false, reason: "not-assigned" };
  return base;
}

/** The person is active, and this device is registered to them, approved, and carries the key we hold. */
export function evaluateMemberDevice(answer, { peerId, publicKey = "" }) {
  if (!answer?.ok || !answer.member) return { ok: false, reason: "not-invited" };
  const member = answer.member;
  if (member.status !== "active") return { ok: false, reason: "not-active" };
  const device = answer.device;
  if (!device?.machineId || device.machineId !== peerId) return { ok: false, reason: "device-unknown" };
  if (device.memberKey && device.memberKey !== member.memberKey) return { ok: false, reason: "device-not-theirs" };
  if (!device.memberKey) return { ok: false, reason: "device-not-theirs" };
  if (device.status !== "approved") return { ok: false, reason: "device-not-approved" };
  if (!device.publicKey || (publicKey && device.publicKey !== publicKey)) return { ok: false, reason: "bad-device-key" };
  const grants = Array.isArray(member.grants) ? member.grants : [];
  return { ok: true, grants, remoteAccess: grants.some((row) => row?.remoteAccess === true), publicKey: device.publicKey };
}

/** A cloud answer that proves the person is not allowed here, as opposed to "could not ask". */
function isDefinitiveNo(answer) {
  if (answer?.ok) return true;
  return answer?.status === 404 || answer?.status === 403;
}

export async function defaultLookup(home, input) {
  try {
    return await lookupMembership(home, input);
  } catch {
    return { ok: false, error: "Could not reach the Mesa and Moon cloud." };
  }
}

/**
 * A join request from an invited user's device. Called after the user join password and the device
 * signature already checked out. Answers whether this machine is assigned so it can grant at once.
 */
export async function checkAssignedJoin({
  home,
  memberKey,
  peerId,
  publicKey,
  selfId = loadIdentity(home)?.machineId || "",
  lookup = defaultLookup,
}) {
  if (!memberKey || !peerId || !publicKey || !selfId) return { ok: false, reason: "missing" };
  // Always a fresh question, never the local member cache.
  const answer = await lookup(home, { memberKey, machineId: peerId });
  return evaluateAssignment(answer, { selfId, peerId, publicKey });
}

/**
 * Re-check every assigned grant on this machine. A grant whose assignment was removed, whose person was
 * removed, or whose device was revoked or changed is deleted, so its token stops working on the next
 * request. Grants that are still assigned pick up the owner's current folder list. If the cloud cannot
 * be reached nothing changes.
 * @returns {Promise<{checked: number, revoked: string[], updated: string[]}>}
 */
export async function sweepAssignedGrants(home, { now = Date.now(), ttlMs = ASSIGNMENT_RECHECK_MS, lookup = defaultLookup, selfId = "" } = {}) {
  const result = { checked: 0, revoked: [], updated: [] };
  if (!home) return result;
  let state = loadPairState(home);
  // Assigned grants are re-checked and can be revoked. Hand-approved user grants only pick up the owner's
  // current folders (Shared / private switches per machine); they are never revoked from here.
  const assigned = Object.entries(state?.grants || {}).filter(([, grant]) => grant && (grant.scope === "user" || grant.role === "user"));
  if (!assigned.length) return result;
  const last = lastChecked.get(home) || 0;
  if (ttlMs > 0 && now - last < ttlMs && last <= now) return result;
  lastChecked.set(home, now);
  const here = selfId || loadIdentity(home)?.machineId || "";
  for (const [peerId, grant] of assigned) {
    let answer;
    try {
      answer = await lookup(home, { memberKey: grant.memberKey, machineId: peerId });
    } catch {
      continue;
    }
    result.checked += 1;
    if (!answer?.ok && !isDefinitiveNo(answer)) continue;
    const isAssigned = grant.assigned === true;
    const verdict = isAssigned
      ? evaluateAssignment(answer, { selfId: here, peerId, publicKey: grant.publicKey || "" })
      : evaluateMemberDevice(answer, { peerId, publicKey: grant.publicKey || "" });
    state = loadPairState(home);
    if (!verdict.ok && !isAssigned) continue;
    if (!verdict.ok) {
      const dropped = revokeGrant(state, peerId);
      if (dropped.ok) {
        savePairState(home, dropped.state);
        result.revoked.push(peerId);
      }
      continue;
    }
    const current = state.grants?.[peerId];
    if (!current || (current.assigned === true) !== isAssigned) continue;
    if (!sameJson(current.folders, verdict.grants) || (current.remoteAccess === true) !== verdict.remoteAccess) {
      savePairState(home, {
        ...state,
        grants: { ...state.grants, [peerId]: { ...current, folders: verdict.grants, remoteAccess: verdict.remoteAccess } },
      });
      result.updated.push(peerId);
    }
  }
  return result;
}

export function resetAssignmentChecks() {
  lastChecked.clear();
}
