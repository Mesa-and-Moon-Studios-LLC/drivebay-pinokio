/**
 * Starts the localhost RFB server only while a remote desktop session is active.
 * Disabled installs never call this.
 */
import { existsSync, unlinkSync, watch } from "node:fs";
import { connect } from "node:net";
import {
  readRemoteDesktopFlagFile,
  remoteDesktopFlagPath,
  remoteDesktopKillPath,
  remoteDesktopStatusPath,
  writeRemoteDesktopStatusFile,
} from "./flag.mjs";
import { sessionExpired } from "./gate.mjs";
import { startRfbServer } from "./rfb-server.mjs";

const globalStore = globalThis;
if (!globalStore.__drivebayRemoteDesktopRuntime) {
  globalStore.__drivebayRemoteDesktopRuntime = {
    dataDir: "",
    rfb: null,
    viewers: 0,
    startedAt: 0,
    lastActiveAt: 0,
    watchers: [],
    idleTimer: null,
  };
}
const state = globalStore.__drivebayRemoteDesktopRuntime;

export function remoteDesktopRuntimeState() {
  return {
    active: Boolean(state.rfb) && state.viewers > 0,
    viewers: state.viewers,
    since: state.startedAt || null,
    port: state.rfb?.port ?? null,
    host: state.rfb?.host ?? null,
  };
}

function writeStatus() {
  if (!state.dataDir) return;
  writeRemoteDesktopStatusFile(remoteDesktopStatusPath(state.dataDir), {
    active: state.viewers > 0,
    since: state.startedAt,
    viewers: state.viewers,
  });
}

async function stopRfb() {
  if (state.idleTimer) {
    clearInterval(state.idleTimer);
    state.idleTimer = null;
  }
  for (const watcher of state.watchers) {
    try {
      watcher.close();
    } catch {
      /* ignore */
    }
  }
  state.watchers = [];
  const current = state.rfb;
  state.rfb = null;
  state.viewers = 0;
  state.startedAt = 0;
  state.lastActiveAt = 0;
  writeStatus();
  if (current) await current.close();
}

export async function killRemoteDesktopSessions() {
  await stopRfb();
}

function armWatchers() {
  if (!state.dataDir) return;
  const killPath = remoteDesktopKillPath(state.dataDir);
  const flagPath = remoteDesktopFlagPath(state.dataDir);
  const check = () => {
    const flag = readRemoteDesktopFlagFile(flagPath);
    if (!flag.enabled || existsSync(killPath)) {
      try {
        if (existsSync(killPath)) unlinkSync(killPath);
      } catch {
        /* ignore */
      }
      void stopRfb();
    }
  };
  try {
    state.watchers.push(watch(state.dataDir, check));
  } catch {
    /* directory watch is best-effort; the idle timer still ends a stuck session */
  }
  state.idleTimer = setInterval(() => {
    check();
    if (sessionExpired({ startedAt: state.startedAt, lastActiveAt: state.lastActiveAt }, Date.now())) {
      void stopRfb();
    }
  }, 2000);
}

export async function ensureRfbServer(dataDir) {
  state.dataDir = dataDir;
  const flag = readRemoteDesktopFlagFile(remoteDesktopFlagPath(dataDir));
  if (!flag.enabled) {
    await stopRfb();
    throw new Error("Remote desktop is off.");
  }
  if (!state.rfb) {
    state.rfb = await startRfbServer({ host: "127.0.0.1" });
    state.startedAt = Date.now();
    state.lastActiveAt = Date.now();
    armWatchers();
    writeStatus();
  }
  return state.rfb;
}

export function connectLocalRfb(port) {
  return connect({ host: "127.0.0.1", port });
}

export function noteViewerOpen() {
  state.viewers += 1;
  state.lastActiveAt = Date.now();
  if (!state.startedAt) state.startedAt = Date.now();
  writeStatus();
}

export function noteViewerClose() {
  state.viewers = Math.max(0, state.viewers - 1);
  state.lastActiveAt = Date.now();
  writeStatus();
  if (state.viewers === 0) void stopRfb();
}

export function touchRemoteDesktopSession() {
  state.lastActiveAt = Date.now();
}

export async function applyRemoteDesktopFlag(dataDir, enabled) {
  state.dataDir = dataDir;
  if (!enabled) await stopRfb();
  else writeStatus();
}
