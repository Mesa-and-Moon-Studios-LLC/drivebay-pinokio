import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { isStandaloneDesktop, parseHelperOutput } from "./windows-startup.mjs";
import {
  parseLaunchctlOutput,
  parseSystemctlOutput,
  publicUnixStartupStatus,
  LINUX_SYSTEM_UNIT,
  MAC_DAEMON_LABEL,
} from "./unix-startup.mjs";

function homeDir(): string {
  const fromEnv = process.env.DRIVEBAY_HOME?.trim();
  if (fromEnv) return path.resolve(fromEnv);
  return path.join(os.homedir(), ".local", "share", "drivebay");
}

function installDir(): string {
  const fromEnv = process.env.DRIVEBAY_PROGRAM?.trim();
  if (fromEnv) return path.resolve(fromEnv);
  const launcher = process.env.DRIVEBAY_LAUNCHER?.trim();
  if (launcher) return path.dirname(path.resolve(launcher));
  return process.cwd();
}

function helperScript(): string {
  const dir = installDir();
  const candidates = [
    path.join(dir, "unix", "set-startup.sh"),
    path.join(dir, "set-startup.sh"),
    path.join(dir, "installer", "unix", "set-startup.sh"),
  ];
  for (const file of candidates) {
    if (fs.existsSync(file)) return file;
  }
  return candidates[0];
}

function helperOverrideArgs(): string[] {
  const args: string[] = [];
  const map: Array<[string, string]> = [
    ["DRIVEBAY_STARTUP_AGENT", "--agent-dir"],
    ["DRIVEBAY_STARTUP_DAEMON", "--daemon-dir"],
    ["DRIVEBAY_STARTUP_USER_UNIT", "--user-unit-dir"],
    ["DRIVEBAY_STARTUP_ETC", "--etc-dir"],
    ["DRIVEBAY_STARTUP_AUTOSTART", "--autostart-dir"],
    ["DRIVEBAY_BIN_DIR", "--bin-dir"],
  ];
  for (const [envName, flag] of map) {
    const value = process.env[envName]?.trim();
    if (value) args.push(flag, value);
  }
  if (process.env.DRIVEBAY_STARTUP_SKIP_SYSTEMD === "1") args.push("--skip-systemd");
  return args;
}

export function linuxSystemdAvailable(): boolean {
  if (process.platform !== "linux") return true;
  if (process.env.DRIVEBAY_STARTUP_SKIP_SYSTEMD === "1") return false;
  try {
    const out = execFileSync("systemctl", ["is-system-running"], {
      encoding: "utf8",
      timeout: 4000,
      stdio: ["ignore", "pipe", "pipe"],
    });
    const text = String(out || "").trim();
    if (/not been booted with systemd/i.test(text)) return false;
    return true;
  } catch (err) {
    const anyErr = err as { stdout?: string; stderr?: string; message?: string };
    const text = String(anyErr.stdout || anyErr.stderr || anyErr.message || "");
    if (/not been booted with systemd/i.test(text) || /Failed to connect to .* bus/i.test(text) || /Host is down/i.test(text)) {
      return false;
    }
    try {
      const comm = execFileSync("ps", ["-p", "1", "-o", "comm="], { encoding: "utf8", timeout: 2000, stdio: ["ignore", "pipe", "pipe"] }).trim();
      return comm === "systemd";
    } catch {
      return false;
    }
  }
}

export function linuxUserSystemdAvailable(): boolean {
  if (process.platform !== "linux") return false;
  try {
    execFileSync("systemctl", ["--user", "is-system-running"], { encoding: "utf8", timeout: 4000, stdio: ["ignore", "pipe", "pipe"] });
    return true;
  } catch (err) {
    const anyErr = err as { stdout?: string; stderr?: string; message?: string };
    const text = String(anyErr.stdout || anyErr.stderr || anyErr.message || "");
    if (/Failed to connect to .* bus/i.test(text) || /not been booted/i.test(text)) return false;
    try {
      execFileSync("systemctl", ["--user", "status"], { encoding: "utf8", timeout: 4000, stdio: ["ignore", "pipe", "pipe"] });
      return true;
    } catch {
      return false;
    }
  }
}

export function queryUnixServiceState(): { installed: boolean; state: string; available: boolean } {
  if (process.platform === "darwin") {
    try {
      const out = execFileSync("launchctl", ["print", `system/${MAC_DAEMON_LABEL}`], {
        encoding: "utf8",
        timeout: 5000,
        stdio: ["ignore", "pipe", "pipe"],
      });
      const parsed = parseLaunchctlOutput(out);
      return { ...parsed, available: true };
    } catch (err) {
      const anyErr = err as { stdout?: string; stderr?: string; message?: string };
      const parsed = parseLaunchctlOutput(String(anyErr.stdout || anyErr.stderr || anyErr.message || ""));
      const daemon = process.env.DRIVEBAY_STARTUP_DAEMON?.trim();
      const file = path.join(daemon || "/Library/LaunchDaemons", `${MAC_DAEMON_LABEL}.plist`);
      if (parsed.state === "absent" && fs.existsSync(file)) return { installed: true, state: "stopped", available: true };
      return { ...parsed, available: true };
    }
  }
  if (process.platform !== "linux") return { installed: false, state: "absent", available: false };
  const etc = process.env.DRIVEBAY_STARTUP_ETC?.trim() || "/etc/systemd/system";
  const unitFile = path.join(etc, LINUX_SYSTEM_UNIT);
  const filePresent = fs.existsSync(unitFile);
  if (!linuxSystemdAvailable()) {
    return { installed: filePresent, state: "unmanaged", available: false };
  }
  try {
    const out = execFileSync("systemctl", ["show", LINUX_SYSTEM_UNIT, "-p", "LoadState", "-p", "ActiveState", "-p", "SubState"], {
      encoding: "utf8",
      timeout: 5000,
      stdio: ["ignore", "pipe", "pipe"],
    });
    const parsed = parseSystemctlOutput(out);
    if (!parsed.available) return { installed: filePresent, state: "unmanaged", available: false };
    if (!parsed.installed && filePresent) return { installed: true, state: "stopped", available: true };
    return parsed;
  } catch (err) {
    const anyErr = err as { stdout?: string; stderr?: string; message?: string };
    const parsed = parseSystemctlOutput(String(anyErr.stdout || anyErr.stderr || anyErr.message || ""));
    if (!parsed.available) return { installed: filePresent, state: "unmanaged", available: false };
    if (!parsed.installed && filePresent) return { installed: true, state: "stopped", available: true };
    return parsed;
  }
}

function loginEnabled(): boolean {
  const home = process.env.DRIVEBAY_STARTUP_USER_HOME?.trim() || os.homedir();
  if (process.platform === "darwin") {
    const dir = process.env.DRIVEBAY_STARTUP_AGENT?.trim() || path.join(home, "Library", "LaunchAgents");
    return fs.existsSync(path.join(dir, "com.mesaandmoon.drivebay.plist"));
  }
  const config = process.env.XDG_CONFIG_HOME?.trim() || path.join(home, ".config");
  const userUnitDir = process.env.DRIVEBAY_STARTUP_USER_UNIT?.trim() || path.join(config, "systemd", "user");
  const autostartDir = process.env.DRIVEBAY_STARTUP_AUTOSTART?.trim() || path.join(config, "autostart");
  return (
    fs.existsSync(path.join(userUnitDir, LINUX_SYSTEM_UNIT)) ||
    fs.existsSync(path.join(autostartDir, "drivebay.desktop"))
  );
}

export function readStartupStatus() {
  const platform = process.platform === "darwin" ? "darwin" : process.platform === "linux" ? "linux" : process.platform;
  const available = isStandaloneDesktop();
  if (!available || (platform !== "darwin" && platform !== "linux")) {
    return publicUnixStartupStatus({ available: false, platform: platform === "darwin" || platform === "linux" ? platform : "linux" });
  }
  const service = queryUnixServiceState();
  const login = loginEnabled();
  const userSystemd = platform === "linux" ? linuxUserSystemdAvailable() : false;
  return publicUnixStartupStatus({
    available: true,
    platform,
    serviceInstalled: service.installed,
    serviceRunning: service.state === "running",
    serviceState: service.state,
    systemdAvailable: service.available,
    userSystemdAvailable: userSystemd,
    loginEnabled: login,
    loginMethod: platform === "darwin" ? "launchagent" : userSystemd ? "systemd-user" : "xdg-autostart",
    home: homeDir(),
    installDir: installDir(),
  });
}

function runHelper(args: string[]): Promise<{ code: number; out: string }> {
  const script = helperScript();
  if (!fs.existsSync(script)) {
    return Promise.reject(new Error("The Drivebay startup helper is missing from this install."));
  }
  return new Promise((resolve, reject) => {
    const child = spawn("bash", [script, ...args], { stdio: ["ignore", "pipe", "pipe"] });
    let out = "";
    child.stdout?.on("data", (chunk) => {
      out += String(chunk);
    });
    child.stderr?.on("data", (chunk) => {
      out += String(chunk);
    });
    const timer = setTimeout(() => {
      try {
        child.kill();
      } catch {
        /* already exited */
      }
      reject(new Error("The startup helper took too long. If a permission prompt is still open, finish it and try again."));
    }, 180_000);
    child.on("error", (err) => {
      clearTimeout(timer);
      reject(err);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      resolve({ code: code ?? 1, out });
    });
  });
}

export async function applyStartupMode(mode: "off" | "login" | "service") {
  if (!isStandaloneDesktop() || (process.platform !== "darwin" && process.platform !== "linux")) {
    throw new Error("Startup options are only on the Drivebay desktop app.");
  }
  const result = await runHelper([
    "--mode",
    mode,
    "--home",
    homeDir(),
    "--install-dir",
    installDir(),
    ...helperOverrideArgs(),
  ]);
  const parsed = parseHelperOutput(result.out);
  const status = readStartupStatus();
  if (parsed) {
    return {
      ...status,
      ...parsed,
      mode: parsed.mode || status.mode,
      ok: parsed.ok !== false && !parsed.cancelled,
      cancelled: Boolean(parsed.cancelled),
      error: parsed.error || "",
    };
  }
  if (result.code === 126 || result.code === 127 || result.code === 1223) {
    return {
      ...status,
      ok: false,
      cancelled: true,
      error: "The administrator prompt was cancelled. The startup setting was not changed.",
    };
  }
  if (result.code !== 0) {
    return {
      ...status,
      ok: false,
      cancelled: false,
      error: result.out.trim() || `The startup helper exited with code ${result.code}.`,
    };
  }
  return { ...status, ok: true, cancelled: false, error: "" };
}
