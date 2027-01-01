/**
 * Short-lived, one-time remote desktop tunnel tokens.
 * Only a hash is kept. The secret is shown once to the signed-in client.
 */
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { TOKEN_TTL_MS } from "./gate.mjs";

const globalStore = globalThis;
if (!globalStore.__drivebayRemoteDesktopTokens) {
  globalStore.__drivebayRemoteDesktopTokens = new Map();
}
const tokens = globalStore.__drivebayRemoteDesktopTokens;

function hashToken(secret) {
  return createHash("sha256").update(String(secret), "utf8").digest("hex");
}

function safeEqualHex(a, b) {
  const left = Buffer.from(String(a), "hex");
  const right = Buffer.from(String(b), "hex");
  if (left.length !== right.length) return false;
  return timingSafeEqual(left, right);
}

export function resetRemoteDesktopTokens() {
  tokens.clear();
}

export function mintRemoteDesktopToken(userId, now = Date.now(), ttlMs = TOKEN_TTL_MS) {
  pruneRemoteDesktopTokens(now);
  const secret = randomBytes(32).toString("base64url");
  const id = hashToken(secret);
  tokens.set(id, {
    userId: String(userId),
    expiresAt: now + ttlMs,
    used: false,
  });
  return { token: secret, expiresAt: now + ttlMs };
}

export function peekRemoteDesktopToken(secret, now = Date.now()) {
  pruneRemoteDesktopTokens(now);
  if (!secret) return null;
  const id = hashToken(secret);
  for (const [key, record] of tokens) {
    if (safeEqualHex(key, id)) return { ...record };
  }
  return null;
}

export function consumeRemoteDesktopToken(secret, userId, now = Date.now()) {
  pruneRemoteDesktopTokens(now);
  const record = peekRemoteDesktopToken(secret, now);
  if (!record) return null;
  const id = hashToken(secret);
  const stored = tokens.get(id);
  if (!stored || stored.used || stored.userId !== String(userId) || !(stored.expiresAt > now)) {
    return null;
  }
  stored.used = true;
  tokens.set(id, stored);
  return { userId: stored.userId, expiresAt: stored.expiresAt };
}

export function pruneRemoteDesktopTokens(now = Date.now()) {
  for (const [id, record] of tokens) {
    if (record.used || !(record.expiresAt > now)) tokens.delete(id);
  }
}
