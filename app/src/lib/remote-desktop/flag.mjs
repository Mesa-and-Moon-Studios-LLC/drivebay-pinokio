/**
 * Optional remote desktop. Off until this PC turns it on.
 * A missing file is the same as off. Nothing here starts a listener.
 */
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { dirname, resolve } from "node:path";

export function defaultRemoteDesktopFlag() {
  return { enabled: false };
}

export function normalizeRemoteDesktopFlag(raw) {
  const src = raw && typeof raw === "object" ? raw : {};
  return { enabled: src.enabled === true };
}

export function remoteDesktopFlagPath(dataDir) {
  return resolve(dataDir, "remote-desktop.json");
}

export function remoteDesktopStatusPath(dataDir) {
  return resolve(dataDir, "remote-desktop-status.json");
}

export function remoteDesktopKillPath(dataDir) {
  return resolve(dataDir, "remote-desktop-kill");
}

export function readRemoteDesktopFlagFile(file) {
  try {
    return normalizeRemoteDesktopFlag(JSON.parse(readFileSync(file, "utf8")));
  } catch {
    return defaultRemoteDesktopFlag();
  }
}

export function writeRemoteDesktopFlagFile(file, enabled) {
  const next = { enabled: enabled === true };
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, `${JSON.stringify(next, null, 2)}\n`, "utf8");
  return next;
}

export function readRemoteDesktopStatusFile(file) {
  try {
    const raw = JSON.parse(readFileSync(file, "utf8"));
    if (!raw || typeof raw !== "object") return { active: false };
    return {
      active: raw.active === true,
      since: typeof raw.since === "number" ? raw.since : null,
      viewers: typeof raw.viewers === "number" ? raw.viewers : 0,
    };
  } catch {
    return { active: false, since: null, viewers: 0 };
  }
}

export function writeRemoteDesktopStatusFile(file, status) {
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(
    file,
    `${JSON.stringify(
      {
        active: status.active === true,
        since: status.active ? status.since ?? Date.now() : null,
        viewers: status.active ? Number(status.viewers) || 0 : 0,
      },
      null,
      2,
    )}\n`,
    "utf8",
  );
}
