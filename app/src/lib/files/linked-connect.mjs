/**
 * Talk to another Drivebay machine directly.
 * The account cloud is not asked for a token or a folder.
 */

export async function confirmDesktop(url, publicKey, fetchImpl = fetch) {
  const origin = new URL(url).origin;
  let res;
  try {
    res = await fetchImpl(`${origin}/api/link/whoami`);
  } catch {
    return { ok: false, error: "That machine did not answer." };
  }
  if (!res.ok) return { ok: false, error: "That machine did not answer." };
  const body = await res.json();
  if (String(body.publicKey || "") !== String(publicKey || "")) {
    return { ok: false, error: "That machine's key does not match the Mesa and Moon account." };
  }
  return { ok: true };
}

export async function redeemRemote({ url, code, machineId, displayName, fetchImpl = fetch }) {
  const origin = new URL(url).origin;
  const res = await fetchImpl(`${origin}/api/link/redeem`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ code, machineId, displayName }),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || !body.token) return { ok: false, error: body.error || "That machine refused the code." };
  const scope = body.scope === "full" ? "full" : body.scope === "user" ? "user" : "shares";
  return { ok: true, token: String(body.token), scope };
}

export async function requestRemote({ url, machineId, displayName, secret, proof, signature, attestation, role, email, memberKey, memberUid, publicKey, fetchImpl = fetch }) {
  const origin = new URL(url).origin;
  // proof and signature are the join password proof and the device-key signature. They are
  // derived values, never the password or the account key.
  const payload = { machineId, displayName, secret };
  if (proof && signature) {
    payload.proof = proof;
    payload.signature = signature;
  }
  if (attestation) payload.attestation = attestation;
  if (role === "user") {
    payload.role = "user";
    payload.userJoin = true;
    if (email) payload.email = email;
    if (memberKey) payload.memberKey = memberKey;
    if (memberUid) payload.memberUid = memberUid;
    if (publicKey) payload.publicKey = publicKey;
  }
  const res = await fetchImpl(`${origin}/api/link/request`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(payload),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || !body.id) return { ok: false, error: body.error || "That machine did not take the request." };
  return { ok: true, id: String(body.id), join: body.join === true, granted: body.granted === true };
}

export async function fetchSponsorAttestation({ url, token, fetchImpl = fetch }) {
  if (!url || !token) return { ok: false, error: "No trusted machine is available to sponsor this join." };
  const origin = new URL(url).origin;
  const res = await fetchImpl(`${origin}/api/link/sponsor-attestation`, {
    method: "POST",
    headers: { authorization: `Bearer ${token}`, "content-type": "application/json", accept: "application/json" },
    body: "{}",
    signal: AbortSignal.timeout(4000),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || !body.attestation) return { ok: false, error: body.error || "That machine could not sponsor this join." };
  return { ok: true, attestation: body.attestation };
}

export async function offerReciprocalRemote({ url, inboundToken, offer, signature, fetchImpl = fetch }) {
  const origin = new URL(url).origin;
  const res = await fetchImpl(`${origin}/api/link/reciprocal`, {
    method: "POST",
    headers: {
      authorization: `Bearer ${inboundToken}`,
      "content-type": "application/json",
      accept: "application/json",
    },
    body: JSON.stringify({ offer, signature }),
    signal: AbortSignal.timeout(4000),
  });
  if (!res.ok) {
    const body = await res.json().catch(() => ({}));
    return { ok: false, error: body.error || "That machine did not take the reciprocal grant." };
  }
  return { ok: true };
}

export async function pollRemote({ url, id, secret, fetchImpl = fetch }) {
  const origin = new URL(url).origin;
  const res = await fetchImpl(`${origin}/api/link/poll`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify({ id, secret }),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok || !body.token) return { ok: false, error: body.error || "Still waiting for approval on that machine.", missing: body.missing === true };
  const scope = body.scope === "full" ? "full" : body.scope === "user" ? "user" : "shares";
  return { ok: true, token: String(body.token), scope };
}
