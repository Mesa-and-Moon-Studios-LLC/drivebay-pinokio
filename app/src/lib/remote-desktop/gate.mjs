/**
 * Auth gating for the optional remote desktop add-on.
 * File-browser API tokens (db_…) never open a desktop session.
 */

export const TOKEN_TTL_MS = 60_000;
export const SESSION_IDLE_MS = 15 * 60_000;
export const SESSION_MAX_MS = 4 * 60 * 60_000;

export function isFileApiToken(value) {
  return typeof value === "string" && value.startsWith("db_");
}

/**
 * @param {{
 *   enabled: boolean,
 *   sessionUserId: string | null | undefined,
 *   bearer?: string | null,
 *   pcAdmin?: boolean,
 *   purpose: "status" | "open" | "tunnel" | "admin" | "kill-local",
 *   loopback?: boolean,
 *   androidApp?: boolean,
 * }} input
 */
export function gateRemoteDesktop(input) {
  const purpose = input.purpose;
  if (isFileApiToken(input.bearer)) {
    return { ok: false, status: 403, error: "API tokens cannot open remote desktop." };
  }

  if (purpose === "kill-local") {
    if (input.loopback === true && input.androidApp !== true) return { ok: true };
    return { ok: false, status: 403, error: "The kill switch stays on this PC." };
  }

  if (purpose === "admin") {
    if (!input.sessionUserId) return { ok: false, status: 401, error: "Unauthorized" };
    if (input.pcAdmin !== true) {
      return { ok: false, status: 403, error: "Remote desktop settings stay on this PC." };
    }
    return { ok: true };
  }

  if (!input.sessionUserId) return { ok: false, status: 401, error: "Unauthorized" };

  if (purpose === "status") return { ok: true };

  if (input.enabled !== true) {
    return { ok: false, status: 403, error: "Remote desktop is off." };
  }

  if (purpose === "open" || purpose === "tunnel") return { ok: true };

  return { ok: false, status: 400, error: "Unknown remote desktop request." };
}

/**
 * @param {{ userId: string, expiresAt: number, used?: boolean } | null | undefined} record
 * @param {string} userId
 * @param {number} now
 */
export function gateTunnelToken(record, userId, now) {
  if (!record) return { ok: false, status: 401, error: "Remote desktop token is missing or expired." };
  if (record.used) return { ok: false, status: 401, error: "Remote desktop token was already used." };
  if (record.userId !== userId) return { ok: false, status: 403, error: "Remote desktop token does not match this session." };
  if (!(record.expiresAt > now)) return { ok: false, status: 401, error: "Remote desktop token is missing or expired." };
  return { ok: true };
}

export function sessionExpired(session, now) {
  if (!session) return true;
  if (now - session.startedAt >= SESSION_MAX_MS) return true;
  if (now - session.lastActiveAt >= SESSION_IDLE_MS) return true;
  return false;
}
