import { execFileSync, spawn } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import {
  isStandaloneWindows,
  parseHelperOutput,
  parseScQuery,
  publicStartupStatus,
} from "./windows-startup.mjs";

function homeDir(): string {
  const fromEnv = process.env.DRIVEBAY_HOME?.trim();
  if (fromEnv) return path.resolve(fromEnv);
  if (process.platform === "win32") {
    const base = process.env.LOCALAPPDATA || path.join(os.homedir(), "AppData", "Local");
    return path.join(base, "Drivebay");
  }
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
  return path.join(installDir(), "windows", "set-startup.ps1");
}

export function queryServiceState(): { installed: boolean; state: string } {
  if (process.platform !== "win32") return { installed: false, state: "absent" };
  try {
    const out = execFileSync("sc.exe", ["query", "Drivebay"], {
      encoding: "utf8",
      windowsHide: true,
      timeout: 5000,
    });
    return parseScQuery(out);
  } catch (err) {
    const anyErr = err as { stdout?: string; stderr?: string; message?: string };
    return parseScQuery(String(anyErr.stdout || anyErr.stderr || anyErr.message || ""));
  }
}

function loginEnabled(): boolean {
  if (process.platform !== "win32") return false;
  try {
    const out = execFileSync(
      "reg.exe",
      ["query", "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run", "/v", "Drivebay"],
      { encoding: "utf8", windowsHide: true, timeout: 5000 },
    );
    return /Drivebay/i.test(out) && !/ERROR:/i.test(out);
  } catch {
    return false;
  }
}

export function readStartupStatus() {
  const available = isStandaloneWindows();
  if (!available) {
    return publicStartupStatus({ available: false, platform: process.platform });
  }
  const service = queryServiceState();
  const login = loginEnabled();
  return publicStartupStatus({
    available: true,
    platform: "win32",
    serviceInstalled: service.installed,
    serviceRunning: service.state === "running",
    serviceState: service.state,
    loginEnabled: login,
    home: homeDir(),
    installDir: installDir(),
  });
}

function runHelper(args: string[]): Promise<{ code: number; out: string }> {
  const script = helperScript();
  if (!fs.existsSync(script)) {
    return Promise.reject(new Error("The Drivebay startup helper is missing from this install."));
  }
  const powershell = process.env.SystemRoot
    ? path.join(process.env.SystemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe")
    : "powershell.exe";
  return new Promise((resolve, reject) => {
    const child = spawn(
      powershell,
      ["-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script, ...args],
      { windowsHide: true, stdio: ["ignore", "pipe", "pipe"] },
    );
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
  if (!isStandaloneWindows()) {
    throw new Error("Windows startup options are only on the Drivebay desktop app for Windows.");
  }
  const result = await runHelper([
    "-Mode",
    mode,
    "-HomeDir",
    homeDir(),
    "-InstallDir",
    installDir(),
  ]);
  const parsed = parseHelperOutput(result.out);
  if (parsed) {
    return {
      ...readStartupStatus(),
      ...parsed,
      mode: parsed.mode || readStartupStatus().mode,
      ok: parsed.ok !== false && !parsed.cancelled,
      cancelled: Boolean(parsed.cancelled),
      error: parsed.error || "",
    };
  }
  if (result.code === 1223) {
    const status = readStartupStatus();
    return {
      ...status,
      ok: false,
      cancelled: true,
      error: "The administrator prompt was cancelled. The startup setting was not changed.",
    };
  }
  if (result.code !== 0) {
    const status = readStartupStatus();
    return {
      ...status,
      ok: false,
      cancelled: false,
      error: result.out.trim() || `The startup helper exited with code ${result.code}.`,
    };
  }
  return { ...readStartupStatus(), ok: true, cancelled: false, error: "" };
}
