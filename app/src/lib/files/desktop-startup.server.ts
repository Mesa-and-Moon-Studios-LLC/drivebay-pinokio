import { publicStartupStatus } from "./windows-startup.mjs";
import * as win from "./windows-startup.server";
import * as unix from "./unix-startup.server";

export function readStartupStatus() {
  if (process.platform === "win32") return win.readStartupStatus();
  if (process.platform === "darwin" || process.platform === "linux") return unix.readStartupStatus();
  return publicStartupStatus({ available: false, platform: process.platform });
}

export async function applyStartupMode(mode: "off" | "login" | "service") {
  if (process.platform === "win32") return win.applyStartupMode(mode);
  if (process.platform === "darwin" || process.platform === "linux") return unix.applyStartupMode(mode);
  throw new Error("Startup options are only on the Drivebay desktop app.");
}
