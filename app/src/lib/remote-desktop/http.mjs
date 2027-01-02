/**
 * HTTP handlers for the optional remote desktop add-on.
 * Session identity is resolved by the caller. This module never starts RFB
 * unless the feature is on and a signed-in client asks to open a session.
 */
import { existsSync, unlinkSync, writeFileSync } from "node:fs";
import {
  readRemoteDesktopFlagFile,
  remoteDesktopFlagPath,
  remoteDesktopKillPath,
  writeRemoteDesktopFlagFile,
} from "./flag.mjs";
import { gateRemoteDesktop } from "./gate.mjs";
import { applyRemoteDesktopFlag, killRemoteDesktopSessions, remoteDesktopRuntimeState } from "./runtime.mjs";
import { mintRemoteDesktopToken } from "./tokens.mjs";

function json(status, body) {
  return {
    status,
    headers: {
      "content-type": "application/json; charset=utf-8",
      "cache-control": "no-store",
    },
    body: JSON.stringify(body),
  };
}

/**
 * @param {{
 *   method: string,
 *   path: string,
 *   dataDir: string,
 *   sessionUserId: string | null,
 *   bearer?: string | null,
 *   pcAdmin: boolean,
 *   loopback: boolean,
 *   androidApp: boolean,
 *   body?: unknown,
 * }} req
 */
export async function handleRemoteDesktopHttp(req) {
  const path = String(req.path || "").replace(/\/+$/, "") || "/";
  const method = String(req.method || "GET").toUpperCase();
  const flag = readRemoteDesktopFlagFile(remoteDesktopFlagPath(req.dataDir));
  const runtime = remoteDesktopRuntimeState();

  if (path === "/api/remote-desktop/status" && method === "GET") {
    const gate = gateRemoteDesktop({
      enabled: flag.enabled,
      sessionUserId: req.sessionUserId,
      bearer: req.bearer,
      purpose: "status",
    });
    if (!gate.ok) return json(gate.status, { error: gate.error });
    return json(200, {
      enabled: flag.enabled,
      active: runtime.active,
      viewers: req.pcAdmin ? runtime.viewers : runtime.active ? 1 : 0,
      canEdit: req.pcAdmin === true,
    });
  }

  if (path === "/api/remote-desktop/enable" && method === "POST") {
    const gate = gateRemoteDesktop({
      enabled: flag.enabled,
      sessionUserId: req.sessionUserId,
      bearer: req.bearer,
      pcAdmin: req.pcAdmin,
      purpose: "admin",
    });
    if (!gate.ok) return json(gate.status, { error: gate.error });
    const enabled = Boolean(req.body && typeof req.body === "object" && req.body.enabled === true);
    const saved = writeRemoteDesktopFlagFile(remoteDesktopFlagPath(req.dataDir), enabled);
    await applyRemoteDesktopFlag(req.dataDir, saved.enabled);
    return json(200, { enabled: saved.enabled, active: false });
  }

  if (path === "/api/remote-desktop/session" && method === "POST") {
    const gate = gateRemoteDesktop({
      enabled: flag.enabled,
      sessionUserId: req.sessionUserId,
      bearer: req.bearer,
      purpose: "open",
    });
    if (!gate.ok) return json(gate.status, { error: gate.error });
    const minted = mintRemoteDesktopToken(req.sessionUserId);
    return json(200, {
      token: minted.token,
      expiresAt: minted.expiresAt,
      path: "/api/remote-desktop/ws",
    });
  }

  if (path === "/api/remote-desktop/kill" && method === "POST") {
    const local = gateRemoteDesktop({
      enabled: flag.enabled,
      sessionUserId: req.sessionUserId,
      bearer: req.bearer,
      purpose: "kill-local",
      loopback: req.loopback,
      androidApp: req.androidApp,
    });
    const admin = gateRemoteDesktop({
      enabled: flag.enabled,
      sessionUserId: req.sessionUserId,
      bearer: req.bearer,
      pcAdmin: req.pcAdmin,
      purpose: "admin",
    });
    if (!local.ok && !admin.ok) return json(admin.status, { error: admin.error });
    try {
      writeFileSync(remoteDesktopKillPath(req.dataDir), `${Date.now()}\n`, "utf8");
    } catch {
      /* runtime kill still runs in-process */
    }
    await killRemoteDesktopSessions();
    try {
      if (existsSync(remoteDesktopKillPath(req.dataDir))) unlinkSync(remoteDesktopKillPath(req.dataDir));
    } catch {
      /* ignore */
    }
    return json(200, { active: false });
  }

  return json(404, { error: "Not found" });
}
