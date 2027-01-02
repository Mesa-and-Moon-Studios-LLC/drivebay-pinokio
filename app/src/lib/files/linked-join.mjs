/**
 * Host side of "join this login": check the join password proof and the device key
 * before a pending request is marked as an own-machine join.
 * Nothing here stores or logs the password, the DEK, or a token.
 */

import { verifyJoinProof, verifyJoinSignature, verifyUserJoinProof, verifyUserJoinSignature } from "./linked-crypto.mjs";
import { loadIdentity } from "./linked-store.mjs";
import { loadDek } from "./linked-vault.mjs";
import { defaultLookupMember, loadUjk } from "./linked-members.mjs";

async function cloudPeer(home, peerId) {
  const cloud = await import("./linked-cloud.mjs");
  const listed = await cloud.fetchMachines(home);
  if (!listed?.ok || listed.needsUnlock) return null;
  return (listed.machines || []).find((row) => row?.machineId === peerId) || null;
}

/**
 * @returns {Promise<{ok: boolean, reason?: string}>}
 * ok means: the peer is a machine on this host's own login, it knows the join password,
 * and it owns the private key that matches the public key in the account directory.
 */
export async function verifyJoinRequest({
  home,
  peerId,
  secret,
  proof,
  signature,
  dek = loadDek(home),
  lookupPeer = cloudPeer,
  hostId = loadIdentity(home)?.machineId || "",
}) {
  if (!proof || !signature) return { ok: false, reason: "no-proof" };
  if (!dek) return { ok: false, reason: "host-locked" };
  if (!hostId) return { ok: false, reason: "host-unregistered" };
  const parts = { hostId, peerId, secret };
  if (!verifyJoinProof(dek, parts, proof)) return { ok: false, reason: "bad-password" };
  let peer = null;
  try {
    peer = await lookupPeer(home, peerId);
  } catch {
    peer = null;
  }
  if (!peer?.publicKey) return { ok: false, reason: "not-on-login" };
  if (!verifyJoinSignature(peer.publicKey, parts, signature)) return { ok: false, reason: "bad-device-key" };
  return { ok: true, publicKey: String(peer.publicKey) };
}

/**
 * Host side of an invited-user join. The user join password (UJK) is checked,
 * the invited Google or Apple account must match, and the result is always
 * role=user. This path never yields an admin grant.
 * @returns {Promise<{ok: boolean, reason?: string, role?: string, memberKey?: string, email?: string, publicKey?: string, grants?: object[], remoteAccess?: boolean}>}
 */
export async function verifyUserJoinRequest({
  home,
  peerId,
  secret,
  proof,
  signature,
  email = "",
  memberKey = "",
  memberUid = "",
  publicKey = "",
  ujk = null,
  dek = loadDek(home),
  lookupMember = defaultLookupMember,
  hostId = loadIdentity(home)?.machineId || "",
}) {
  if (!proof || !signature) return { ok: false, reason: "no-proof" };
  const key = ujk || loadUjk(home, dek);
  if (!key) return { ok: false, reason: "host-locked" };
  if (!hostId) return { ok: false, reason: "host-unregistered" };
  const parts = { hostId, peerId, secret };
  if (!verifyUserJoinProof(key, parts, proof)) return { ok: false, reason: "bad-password" };
  let member = null;
  try {
    member = await lookupMember(home, { email, memberUid, memberKey, peerId });
  } catch {
    member = null;
  }
  if (!member?.ok) return { ok: false, reason: member?.reason || "not-invited" };
  const peerKey = publicKey || member.publicKey || "";
  if (!peerKey) return { ok: false, reason: "no-device-key" };
  if (!verifyUserJoinSignature(peerKey, parts, signature)) return { ok: false, reason: "bad-device-key" };
  return {
    ok: true,
    role: "user",
    memberKey: member.memberKey,
    email: member.email,
    publicKey: peerKey,
    grants: member.grants,
    remoteAccess: member.remoteAccess === true,
  };
}
