/**
 * Machine-to-machine HTTP. The cloud is not on this path.
 * Pairing and WebDAV talk to the machine that holds the files.
 */

import path from "node:path";
import { isMountableHost } from "./phone-drive.mjs";
import { isLoopbackAddress } from "./loopback.mjs";
import { isTailnetAddress } from "./tailnet.mjs";
import {
  approveRequest,
  denyRequest,
  grantForToken,
  issueCode,
  pollRequest,
  randomRequestId,
  randomSalt,
  randomToken,
  redeemCode,
  startRequest,
  revokeGrant,
  verifyPairToken,
} from "./linked-machines.mjs";
import { verifyJoinRequest, verifyUserJoinRequest } from "./linked-join.mjs";
import { handleDav } from "./linked-dav.mjs";
import { loadIdentity, loadLinkedTokens, loadPairState, loadShares, saveLinkedTokens, savePairState } from "./linked-store.mjs";
import { acceptReciprocalOffer, applyForget } from "./linked-reciprocal.mjs";
import { honorAttestation, publicPendingList, makeAttestation, spreadHonoredApproval, verifyAttestation, alreadyTrustedGrant, alreadyTrustedUserGrant, sponsoredJoinAllowed } from "./linked-sponsor.mjs";
import { checkAssignedJoin, sweepAssignedGrants } from "./linked-assign.mjs";
import { noteMachineApproved, noteMachineForgotten } from "./linked-members.mjs";
import { networkManifest, networkChunk, retireNetworkFolders } from "./linked-move.mjs";
import { foldersForUserGrant, publicPeople, invitePerson, savePeopleGrants, removePerson, setUserJoinPassword, publishUserJoinWraps, ensureNetworkFolders, applyRemovedMember, setLocalMember, markDeviceApproved, loadUjk } from "./linked-members.mjs";
import { loadDek } from "./linked-vault.mjs";
import {
  formatCountdown,
  nextRemoteAccess,
  publicWriteAllowed,
  readRemoteAccessFile,
  remoteAccessBanner,
  requestReach,
  writeRemoteAccessFile,
} from "./public-access.mjs";

function json(status, value) {
  const body = Buffer.from(JSON.stringify(value), "utf8");
  return {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
      "content-length": String(body.length),
    },
    body,
  };
}

function readObject(body) {
  try {
    const parsed = JSON.parse(Buffer.from(body || "").toString("utf8") || "{}");
    return parsed && typeof parsed === "object" && !Array.isArray(parsed) ? parsed : {};
  } catch {
    return null;
  }
}

function privatePeer(address) {
  return isMountableHost(address);
}

function accessPath(home, accessFile) {
  return accessFile || (home ? path.join(home, "public-access.json") : "");
}

function pairTokenFrom(headers, payload) {
  const headerMap = {};
  for (const [key, value] of Object.entries(headers || {})) headerMap[key.toLowerCase()] = value;
  const auth = String(headerMap.authorization || "");
  const bearer = /^Bearer\s+(\S+)$/i.exec(auth);
  if (bearer) return bearer[1];
  if (payload && payload.token) return String(payload.token);
  const basic = auth;
  return "";
}

export async function handleLinkedHttp({
  method,
  path,
  headers = {},
  body = Buffer.alloc(0),
  remoteAddress = "",
  home,
  now = Date.now(),
  accessFile,
  reachMode = "both",
  fullAccess = null,
  joinDeps = {},
  assignDeps = {},
  serverMode = false,
  entitlements = null,
}) {
  // Edition gates. null means "no gate" and exists for unit tests only: the real middleware always passes one.
  const ent = typeof entitlements === "function" ? entitlements() : entitlements;
  const remoteAllowed = !ent || ent.can("remote_access");
  const verb = String(method || "GET").toUpperCase();
  const pathname = String(path || "").split("?")[0];
  const knownPeer = String(remoteAddress || "").trim();
  if (pathname === "/dav" || pathname.startsWith("/dav/")) {
    const shares = loadShares(home);
    const identity = loadIdentity(home);
    const stored = accessPath(home, accessFile) ? readRemoteAccessFile(accessPath(home, accessFile), now) : { enabled: false, mode: "" };
    // A lapsed license closes remote access even if the timer has not run out. Tailscale and LAN are unaffected.
    const access = remoteAllowed ? stored : { enabled: false, offAt: null, mode: "" };
    if (requestReach(reachMode, knownPeer, access, now) === "deny") {
      const body = Buffer.from("Public access is off", "utf8");
      return {
        status: 403,
        headers: {
          "content-type": "text/plain; charset=utf-8",
          "cache-control": "no-store",
          "content-length": String(body.length),
        },
        body,
      };
    }
    const writeOk = publicWriteAllowed(reachMode, knownPeer, access, now);
    // A person the owner stopped assigning to this machine loses access on this request, not at the next restart.
    if (home) await sweepAssignedGrants(home, { now, ...assignDeps }).catch(() => {});
    return handleDav({
      method: verb,
      urlPath: pathname,
      headers,
      body: Buffer.isBuffer(body) ? body : Buffer.from(body || ""),
      shares,
      pairState: loadPairState(home),
      // A missing socket address still needs a pair token. A known public address does not.
      remoteIsPrivate: !knownPeer || privatePeer(knownPeer),
      directInternet: shares.directInternet === true,
      displayName: identity?.displayName || "Drivebay",
      publicWrite: writeOk,
      fullAccess: typeof fullAccess === "function" ? await fullAccess() : fullAccess,
      serverMode,
      foldersForGrant: (grant) => foldersForUserGrant(home, grant, identity?.machineId || ""),
    });
  }
  if (!pathname.startsWith("/api/link/")) return null;
  if (!home) return json(503, { error: "This machine has no data folder." });
  const linkStored = accessPath(home, accessFile) ? readRemoteAccessFile(accessPath(home, accessFile), now) : { enabled: false, mode: "" };
  const linkAccess = remoteAllowed ? linkStored : { enabled: false, offAt: null, mode: "" };
  if (requestReach(reachMode, knownPeer, linkAccess, now) === "deny") {
    return json(403, { error: "Public access is off" });
  }
  const shares = loadShares(home);
  const pairAllowed = knownPeer && (privatePeer(knownPeer) || shares.directInternet === true);
  if (!pairAllowed) {
    return json(403, { error: "Pairing is only accepted from Tailscale, LAN, or this machine." });
  }

  if (pathname === "/api/link/whoami" && verb === "GET") {
    const identity = loadIdentity(home);
    if (!identity?.machineId || !identity.publicKey) return json(404, { error: "This machine has not registered yet." });
    return json(200, {
      machineId: identity.machineId,
      displayName: identity.displayName || "",
      publicKey: identity.publicKey,
    });
  }

  const payload = readObject(body);
  if (!payload) return json(400, { error: "Expected JSON." });
  if (!(pathname === "/api/link/request" && verb === "POST")) await sweepAssignedGrants(home, { now, ...assignDeps }).catch(() => {});
  let state = loadPairState(home);

  if (pathname === "/api/link/redeem" && verb === "POST") {
    const token = randomToken();
    const result = redeemCode(state, {
      code: String(payload.code || ""),
      peerId: String(payload.machineId || ""),
      name: String(payload.displayName || ""),
      now,
      token,
      tokenSalt: randomSalt(),
    });
    savePairState(home, result.state);
    if (!result.ok) return json(403, { error: result.error });
    return json(200, { token: result.token });
  }

  if (pathname === "/api/link/request" && verb === "POST") {
    const id = randomRequestId();
    const secret = String(payload.secret || "");
    if (secret.length < 16) return json(400, { error: "The request secret is missing." });
    const fromId = String(payload.machineId || "");
    // A join request carries a password proof and a device-key signature. A bad one is
    // refused outright so the user is not asked to approve something that can never be trusted.
    // The user-join path can only ever produce a user-role device, never an admin.
    let verified = false;
    let publicKey = "";
    let userJoin = payload.role === "user" || payload.userJoin === true;
    let memberKey = "";
    let email = "";
    let folders = null;
    let remoteAccess = false;
    let assigned = false;
    if (userJoin) {
      const checked = await verifyUserJoinRequest({
        home,
        peerId: fromId,
        secret,
        proof: String(payload.proof || ""),
        signature: String(payload.signature || ""),
        email: String(payload.email || ""),
        memberKey: String(payload.memberKey || ""),
        memberUid: String(payload.memberUid || ""),
        publicKey: String(payload.publicKey || ""),
        ujk: joinDeps.ujk,
        dek: joinDeps.dek,
        lookupMember: joinDeps.lookupMember,
        hostId: joinDeps.hostId,
      });
      if (!checked.ok) {
        const message = {
          "bad-password": "The user join password did not match.",
          "host-locked": "Unlock the machine list on this computer first.",
          "host-unregistered": "This computer has not registered yet.",
          "not-invited": "That account has not been invited, or the invite is not active.",
          "revoked": "That person's access was removed.",
          "no-device-key": "That machine has not registered a device key.",
          "bad-device-key": "That machine's device key did not match the invited account.",
        }[checked.reason] || "The user join request was refused.";
        return json(403, { error: message, reason: checked.reason, role: "user" });
      }
      verified = true;
      publicKey = checked.publicKey || "";
      memberKey = checked.memberKey || "";
      email = checked.email || "";
      folders = checked.grants || null;
      remoteAccess = checked.remoteAccess === true;
      // The owner may have assigned this person to this machine. Ask the cloud afresh; the joining device's word is not used.
      const hereId = joinDeps.hostId || loadIdentity(home)?.machineId || "";
      const existingUser = alreadyTrustedUserGrant(state, fromId, publicKey);
      const mine = await checkAssignedJoin({
        home,
        memberKey,
        peerId: fromId,
        publicKey,
        selfId: hereId,
        lookup: assignDeps.lookup,
      }).catch(() => ({ ok: false }));
      // A device the owner approved here by hand is not turned into an assignment grant, so unassigning later cannot remove it.
      if (mine.ok && !(existingUser && existingUser.assigned !== true)) {
        assigned = true;
        folders = mine.grants;
        remoteAccess = mine.remoteAccess === true;
      }
    } else if (payload.proof || payload.signature) {
      const checked = await verifyJoinRequest({
        home,
        peerId: fromId,
        secret,
        proof: String(payload.proof || ""),
        signature: String(payload.signature || ""),
        ...joinDeps,
      });
      if (!checked.ok) {
        const message = {
          "bad-password": "The join password did not match.",
          "host-locked": "Unlock the machine list on this computer first.",
          "host-unregistered": "This computer has not registered yet.",
          "not-on-login": "That machine is not on this Mesa and Moon login.",
          "bad-device-key": "That machine's device key did not match the account.",
        }[checked.reason] || "The join request was refused.";
        return json(403, { error: message, reason: checked.reason });
      }
      verified = true;
      publicKey = checked.publicKey || "";
    }
    state = startRequest(state, {
      id,
      fromId,
      name: String(payload.displayName || "Machine"),
      secret,
      salt: randomSalt(),
      now,
      verified,
      publicKey,
      role: userJoin ? "user" : "",
      memberKey,
      email,
      folders,
      remoteAccess,
      assigned,
    });
    const stored = (state.pending || [])[state.pending.length - 1];
    const identity = loadIdentity(home);
    let granted = false;
    if (verified && stored?.id && userJoin) {
      const alreadyUser = alreadyTrustedUserGrant(state, fromId, publicKey);
      if (alreadyUser || assigned) {
        const approved = approveRequest(state, stored.id, { token: randomToken(), tokenSalt: randomSalt(), now });
        if (approved.ok) {
          state = approved.state;
          granted = true;
        }
      }
    } else if (verified && stored?.id) {
      const already = alreadyTrustedGrant(state, fromId, publicKey);
      const sponsored = already
        ? { ok: false }
        : sponsoredJoinAllowed(state, {
            attestation: payload.attestation,
            dek: loadDek(home),
            selfId: identity?.machineId || "",
            joinerId: fromId,
            joinerPublicKey: publicKey,
          });
      if (already || sponsored.ok) {
        const approved = approveRequest(state, stored.id, { token: randomToken(), tokenSalt: randomSalt(), now });
        if (approved.ok) {
          state = approved.state;
          granted = true;
        }
      }
    }
    savePairState(home, state);
    if (userJoin && memberKey) ensureNetworkFolders(home, memberKey);
    return json(200, { id: stored?.id || id, join: verified, granted, role: userJoin ? "user" : "admin" });
  }

  if (pathname === "/api/link/poll" && verb === "POST") {
    const result = pollRequest(state, { id: String(payload.id || ""), secret: String(payload.secret || "") });
    if (result.ok) savePairState(home, result.state);
    if (!result.ok) return json(409, { error: result.error, missing: result.missing === true });
    return json(200, { token: result.token, scope: result.scope || "shares" });
  }

  if (pathname === "/api/link/remote-access" && (verb === "GET" || verb === "POST")) {
    const file = accessPath(home, accessFile);
    const loopback = isLoopbackAddress(knownPeer);
    const tailscale = isTailnetAddress(knownPeer);
    const token = pairTokenFrom(headers, payload);
    const paired = token && verifyPairToken(state, token);
    if (!loopback && !paired) return json(401, { error: "Pair this device with that computer first." });
    const remoteGrant = token ? grantForToken(state, token) : null;
    if (remoteGrant && (remoteGrant.scope === "user" || remoteGrant.role === "user") && remoteGrant.remoteAccess !== true) {
      if (verb === "POST") return json(403, { error: "Remote access is not allowed for this account." });
    }
    if (verb === "GET") {
      const current = file ? readRemoteAccessFile(file, now) : { enabled: false, offAt: null };
      const banner = remoteAccessBanner(current, now);
      return json(200, {
        ok: true,
        enabled: current.enabled === true,
        offAt: current.offAt,
        mode: current.mode || "",
        source: current.source || "",
        byName: current.byName || "",
        countdown: banner && banner.remainingMs != null ? formatCountdown(banner.remainingMs) : "",
        title: banner ? banner.title : "",
        banner: banner ? banner.message : "",
      });
    }
    if (!loopback && !tailscale) {
      return json(403, { error: "Turn remote access on from a device that is already on the Tailscale network." });
    }
    if (reachMode === "tailscale") {
      return json(409, { error: "This computer is in Tailscale-only mode. Set it to Both on that computer first." });
    }
    const enabled = payload.enabled === true;
    if (enabled && ent) {
      if (!ent.can("remote_access")) {
        return json(402, { error: ent.upgradeMessage("remote_access"), upgrade: true, feature: "remote_access", requiredEdition: "pro" });
      }
      if (!ent.remoteMinutesAllowed(Number(payload.minutes))) {
        return json(402, { error: ent.upgradeMessage("remote_24h"), upgrade: true, feature: "remote_24h", requiredEdition: "elite" });
      }
    }
    let next;
    try {
      next = enabled
        ? nextRemoteAccess({
            enabled: true,
            minutes: Number(payload.minutes),
            mode: payload.mode === "ro" ? "ro" : "rw",
            now,
            source: loopback ? "local" : "remote",
            byMachineId: String(payload.machineId || ""),
            byName: String(payload.displayName || ""),
          })
        : nextRemoteAccess({ enabled: false, minutes: 15, mode: "rw", now });
    } catch (err) {
      return json(400, { error: err.message || "Choose a time limit." });
    }
    writeRemoteAccessFile(file, next);
    const banner = remoteAccessBanner(next, now);
    return json(200, {
      ok: true,
      enabled: next.enabled === true,
      offAt: next.offAt,
      mode: next.mode || "",
      source: next.source || "",
      byName: next.byName || "",
      countdown: banner && banner.remainingMs != null ? formatCountdown(banner.remainingMs) : "",
      title: banner ? banner.title : "",
      banner: banner ? banner.message : "",
    });
  }

  if (pathname === "/api/link/reciprocal" && verb === "POST") {
    const inbound = pairTokenFrom(headers, payload);
    const offer = payload.offer && typeof payload.offer === "object" ? payload.offer : payload;
    const identity = loadIdentity(home);
    const accepted = acceptReciprocalOffer({
      state,
      selfId: identity?.machineId || "",
      inboundToken: inbound,
      offer: {
        hostId: String(offer.hostId || ""),
        peerId: String(offer.peerId || ""),
        accessToken: String(offer.accessToken || ""),
        issuedAt: String(offer.issuedAt || ""),
      },
      signature: String(payload.signature || ""),
    });
    if (!accepted.ok) return json(403, { error: accepted.error });
    const records = loadLinkedTokens(home);
    const existing = records[accepted.peerId] || {};
    records[accepted.peerId] = {
      ...existing,
      token: accepted.accessToken,
      scope: "full",
      label: existing.label || accepted.name || "",
      reciprocal: true,
    };
    saveLinkedTokens(home, records);
    return json(200, { ok: true, machineId: accepted.peerId, scope: "full" });
  }

  if (pathname === "/api/link/forget" && verb === "POST") {
    const inbound = pairTokenFrom(headers, payload);
    const identity = loadIdentity(home);
    const forgotten = applyForget({
      state,
      selfId: identity?.machineId || "",
      inboundToken: inbound,
      fromId: String(payload.fromId || ""),
      peerId: String(payload.peerId || identity?.machineId || ""),
      signature: String(payload.signature || ""),
      issuedAt: String(payload.issuedAt || ""),
    });
    if (!forgotten.ok) return json(403, { error: forgotten.error });
    savePairState(home, forgotten.state);
    if (forgotten.dropId) {
      const records = loadLinkedTokens(home);
      if (records[forgotten.dropId]) {
        delete records[forgotten.dropId];
        saveLinkedTokens(home, records);
      }
    }
    return json(200, { ok: true });
  }

  // Local tray notifications (3.39.3). Only this computer itself (loopback) may read or answer its join requests here,
  // the same thing the signed-in Settings page does. Approve does what the Settings Approve button does.
  if (pathname === "/api/link/tray/pending" && verb === "GET") {
    if (!isLoopbackAddress(knownPeer)) return json(403, { error: "Only this computer can read its join requests here." });
    const identity = loadIdentity(home);
    return json(200, publicPendingList(state, { hostId: identity?.machineId || "", displayName: identity?.displayName || "" }));
  }

  if ((pathname === "/api/link/tray/approve" || pathname === "/api/link/tray/deny") && verb === "POST") {
    if (!isLoopbackAddress(knownPeer)) return json(403, { error: "Only this computer can answer its join requests here." });
    const id = String(payload.id || "");
    if (pathname.endsWith("/deny")) {
      const denied = denyLocalRequest(home, id);
      if (!denied.ok) return json(409, { error: denied.error || "Could not deny." });
      return json(200, { ok: true });
    }
    const row = (state.pending || []).find((item) => item.id === id && !item.token);
    const result = approveLocalRequest(home, id, now);
    if (!result.ok) return json(409, { error: result.error || "Could not approve." });
    const isUser = row?.role === "user" || result.role === "user";
    const dek = loadDek(home);
    const identity = loadIdentity(home);
    if (!isUser && dek && identity?.privateKey && identity.machineId) {
      const attestation = makeAttestation({
        dek,
        privateKey: identity.privateKey,
        approverId: identity.machineId,
        joinerId: String(row?.fromId || ""),
        joinerName: String(row?.name || ""),
        joinerPublicKey: String(row?.publicKey || ""),
        requestId: id,
        hostId: identity.machineId,
      });
      await spreadHonoredApproval(home, attestation).catch(() => {});
    }
    void import("./linked-mesh.mjs").then((mesh) => mesh.meshTrustedPeers(home).catch(() => {})).catch(() => {});
    return json(200, { ok: true });
  }

  if (pathname === "/api/link/pending" && verb === "GET") {
    const trusted = grantForToken(state, pairTokenFrom(headers, payload));
    if (!trusted || trusted.scope !== "full") return json(403, { error: "Only a trusted device can read join requests." });
    const identity = loadIdentity(home);
    return json(200, publicPendingList(state, { hostId: identity?.machineId || "", displayName: identity?.displayName || "" }));
  }

  if (pathname === "/api/link/approve" && verb === "POST") {
    const trusted = grantForToken(state, pairTokenFrom(headers, payload));
    if (!trusted || trusted.scope !== "full") return json(403, { error: "Only a trusted device can approve a join request." });
    const id = String(payload.id || "");
    const attestation = payload.attestation && typeof payload.attestation === "object" ? payload.attestation : null;
    if (!attestation) return json(400, { error: "This approval must be signed by a trusted device." });
    const dek = loadDek(home);
    const checked = verifyAttestation(attestation, { dek, approverPublicKey: trusted.publicKey });
    if (!checked.ok) return json(403, { error: checked.error || "The approval signature did not check out." });
    if (checked.approverId !== trusted.peerId) return json(403, { error: "That approval is not from this trusted device." });
    if (checked.requestId !== id) return json(403, { error: "That approval is not for this join request." });
    const result = approveLocalRequest(home, id, now);
    if (!result.ok) return json(409, { error: result.error || "Could not approve." });
    const identity = loadIdentity(home);
    if (identity?.privateKey && dek) {
      const hostAttestation = makeAttestation({
        dek,
        privateKey: identity.privateKey,
        approverId: identity.machineId,
        joinerId: checked.joinerId,
        joinerName: String(attestation.joinerName || ""),
        joinerPublicKey: String(attestation.joinerPublicKey || ""),
        requestId: id,
        hostId: identity.machineId,
      });
      void spreadHonoredApproval(home, hostAttestation).catch(() => {});
    }
    return json(200, { ok: true });
  }

  if (pathname === "/api/link/deny" && verb === "POST") {
    const trusted = grantForToken(state, pairTokenFrom(headers, payload));
    if (!trusted || trusted.scope !== "full") return json(403, { error: "Only a trusted device can deny a join request." });
    const denied = denyLocalRequest(home, String(payload.id || ""));
    if (!denied.ok) return json(409, { error: denied.error || "Could not deny." });
    return json(200, { ok: true });
  }

  if (pathname === "/api/link/sponsor-attestation" && verb === "POST") {
    const trusted = grantForToken(state, pairTokenFrom(headers, payload));
    if (!trusted || trusted.scope !== "full") return json(403, { error: "Only a trusted device can ask this machine to sponsor a join." });
    const dek = loadDek(home);
    const identity = loadIdentity(home);
    if (!dek || !identity?.privateKey || !identity.machineId) {
      return json(403, { error: "Unlock the machine list on this computer first." });
    }
    const attestation = makeAttestation({
      dek,
      privateKey: identity.privateKey,
      approverId: identity.machineId,
      joinerId: trusted.peerId,
      joinerName: trusted.name || "",
      joinerPublicKey: trusted.publicKey || "",
      requestId: `sponsor:${trusted.peerId}`,
      hostId: identity.machineId,
    });
    return json(200, { attestation });
  }

  if (pathname === "/api/link/honor-approval" && verb === "POST") {
    const vault = await import("./linked-vault.mjs");
    const dek = vault.loadDek(home);
    const identity = loadIdentity(home);
    const attestation = payload.attestation && typeof payload.attestation === "object" ? payload.attestation : payload;
    const approverId = String(attestation.approverId || "");
    const trusted = state?.grants?.[approverId];
    const approverPublicKey = trusted?.publicKey || "";
    const honored = honorAttestation(state, {
      attestation,
      dek,
      selfId: identity?.machineId || "",
      approverPublicKey,
      joinerPublicKey: String(attestation.joinerPublicKey || ""),
      now,
    });
    if (!honored.ok) return json(403, { error: honored.error || "Could not honor that approval." });
    if (!honored.already) savePairState(home, honored.state);
    return json(200, { ok: true, already: honored.already === true, joinerId: honored.joinerId || "" });
  }

  const peopleAdmin = () => {
    const loopback = isLoopbackAddress(knownPeer);
    const trusted = grantForToken(state, pairTokenFrom(headers, payload));
    return loopback || (trusted && trusted.scope === "full" && trusted.role !== "user");
  };

  // Owner-only: the new main device copies the network folders from here (see linked-move.mjs).
  if (pathname.startsWith("/api/link/network-folders/") && verb === "POST") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can move the network folders." });
    if (pathname.endsWith("/manifest")) return json(200, networkManifest(home));
    if (pathname.endsWith("/chunk")) {
      const piece = networkChunk(home, payload.rel, payload.offset, payload.length);
      if (!piece.ok) return json(piece.status || 400, { error: piece.error });
      return { status: 200, headers: { "content-type": "application/octet-stream", "content-length": String(piece.data.length), "cache-control": "no-store" }, body: piece.data };
    }
    if (pathname.endsWith("/retire")) {
      const done = retireNetworkFolders(home, String(payload.manifestHash || ""));
      return json(done.ok ? 200 : done.status || 409, done.ok ? done : { ok: false, error: done.error });
    }
    return json(404, { error: "Unknown request." });
  }

  if (pathname === "/api/link/people" && verb === "GET") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can manage people." });
    return json(200, publicPeople(home));
  }

  if (pathname === "/api/link/people/invite" && verb === "POST") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can invite people." });
    const result = await invitePerson(home, { email: String(payload.email || ""), provider: String(payload.provider || "") });
    if (!result.ok) return json(400, { error: result.error || "Could not invite that person." });
    if (result.member?.memberKey) ensureNetworkFolders(home, result.member.memberKey);
    return json(200, result);
  }

  if (pathname === "/api/link/people/user-password" && verb === "POST") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can set the user join password." });
    const dek = loadDek(home);
    const set = setUserJoinPassword(home, String(payload.password || ""), dek);
    if (!set.ok) return json(400, { error: set.error });
    const published = await publishUserJoinWraps(home, set.wraps).catch((err) => ({ ok: false, error: err?.message || "Could not save the user join password to the cloud." }));
    if (!published.ok) return json(200, { ok: true, cloud: false, error: published.error, wraps: set.wraps });
    return json(200, { ok: true, cloud: true });
  }

  if (pathname === "/api/link/people/grants" && verb === "POST") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can change access." });
    const memberKey = String(payload.memberKey || "");
    const grants = Array.isArray(payload.grants) ? payload.grants : [];
    const result = await savePeopleGrants(home, memberKey, grants);
    if (!result.ok) return json(400, { error: result.error || "Could not save those grants." });
    return json(200, result);
  }

  if (pathname === "/api/link/people/remove" && verb === "POST") {
    if (!peopleAdmin()) return json(403, { error: "Only a trusted admin device can remove a person." });
    const memberKey = String(payload.memberKey || "");
    const keepFolder = payload.keepFolder !== false;
    const result = await removePerson(home, memberKey, keepFolder);
    if (!result.ok) return json(400, { error: result.error || "Could not remove that person." });
    // Also drop any local pair grants for that person's devices.
    const next = loadPairState(home);
    let changed = next;
    for (const [peerId, grant] of Object.entries(next?.grants || {})) {
      if (grant?.memberKey === memberKey || grant?.role === "user" && grant?.memberKey === memberKey) {
        const dropped = revokeGrant(changed, peerId);
        if (dropped.ok) changed = dropped.state;
      }
    }
    if (changed !== next) savePairState(home, changed);
    return json(200, result);
  }

  return json(404, { error: "Unknown link method." });
}

export function approveLocalRequest(home, id, now = Date.now()) {
  const state = loadPairState(home);
  const pending = (state.pending || []).find((row) => row.id === id && !row.token);
  const token = randomToken();
  const result = approveRequest(state, id, { token, tokenSalt: randomSalt(), now });
  if (!result.ok) return result;
  savePairState(home, result.state);
  if (pending?.role === "user" && pending.memberKey) {
    ensureNetworkFolders(home, pending.memberKey);
    if (pending.fromId) void markDeviceApproved(home, pending.fromId).catch(() => {});
    const hereId = loadIdentity(home)?.machineId || "";
    if (hereId) void noteMachineApproved(home, pending.memberKey, hereId).catch(() => {});
  }
  return { ok: true, role: pending?.role === "user" ? "user" : "admin", scope: pending?.role === "user" ? "user" : pending?.verified ? "full" : "shares" };
}

export function denyLocalRequest(home, id) {
  const result = denyRequest(loadPairState(home), String(id || ""));
  if (!result.ok) return result;
  savePairState(home, result.state);
  return { ok: true };
}

export function revokeLocalGrant(home, peerId) {
  const id = String(peerId || "");
  const before = loadPairState(home)?.grants?.[id];
  const result = revokeGrant(loadPairState(home), id);
  if (!result.ok) return result;
  savePairState(home, result.state);
  if (before && (before.scope === "user" || before.role === "user") && before.memberKey && before.assigned !== true) {
    const hereId = loadIdentity(home)?.machineId || "";
    if (hereId) void noteMachineForgotten(home, before.memberKey, hereId).catch(() => {});
  }
  const records = loadLinkedTokens(home);
  if (records[id]) {
    delete records[id];
    saveLinkedTokens(home, records);
  }
  return { ok: true, dropId: id };
}

export function issueLocalCode(home, code, now = Date.now()) {
  const state = issueCode(loadPairState(home), { code, salt: randomSalt(), now });
  savePairState(home, state);
  return { ok: true, code, expiresAt: state.code.expiresAt };
}
