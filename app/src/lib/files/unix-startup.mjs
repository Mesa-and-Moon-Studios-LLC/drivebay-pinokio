/**
 * macOS and Linux startup modes for the standalone Drivebay desktop app.
 * Pure helpers so tests can run without launchd or systemd. The helper
 * installer/unix/set-startup.sh performs the install and removal.
 */
import { inferMode, isStandaloneDesktop, startupCopy } from "./windows-startup.mjs";

export const MAC_AGENT_LABEL = "com.mesaandmoon.drivebay";
export const MAC_DAEMON_LABEL = "com.mesaandmoon.drivebay.daemon";
export const LINUX_USER_UNIT = "drivebay.service";
export const LINUX_SYSTEM_UNIT = "drivebay.service";
export const XDG_DESKTOP_NAME = "drivebay.desktop";

export { isStandaloneDesktop, startupCopy } from "./windows-startup.mjs";

export function plistEscape(value) {
  return String(value ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function plistString(value) {
  return `<string>${plistEscape(value)}</string>`;
}

/**
 * LaunchAgent (login) or LaunchDaemon (boot) plist. The daemon sets UserName
 * to the installing user so it uses the same data directory, and KeepAlive.
 */
export function buildLaunchPlist(opts = {}) {
  const label = opts.label || MAC_AGENT_LABEL;
  const args = Array.isArray(opts.programArguments) ? opts.programArguments : [];
  const env = opts.environment && typeof opts.environment === "object" ? opts.environment : {};
  const keepAlive = Boolean(opts.keepAlive);
  const runAtLoad = opts.runAtLoad !== false;
  const lines = [
    '<?xml version="1.0" encoding="UTF-8"?>',
    '<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">',
    '<plist version="1.0"><dict>',
    `  <key>Label</key>${plistString(label)}`,
    "  <key>ProgramArguments</key>",
    "  <array>",
    ...args.map((arg) => `    ${plistString(arg)}`),
    "  </array>",
  ];
  const envKeys = Object.keys(env);
  if (envKeys.length) {
    lines.push("  <key>EnvironmentVariables</key>", "  <dict>");
    for (const key of envKeys) {
      lines.push(`    <key>${plistEscape(key)}</key>${plistString(env[key])}`);
    }
    lines.push("  </dict>");
  }
  if (opts.userName) {
    lines.push(`  <key>UserName</key>${plistString(opts.userName)}`);
  }
  if (opts.workingDirectory) {
    lines.push(`  <key>WorkingDirectory</key>${plistString(opts.workingDirectory)}`);
  }
  if (opts.standardOutPath) {
    lines.push(`  <key>StandardOutPath</key>${plistString(opts.standardOutPath)}`);
  }
  if (opts.standardErrorPath) {
    lines.push(`  <key>StandardErrorPath</key>${plistString(opts.standardErrorPath)}`);
  }
  lines.push(`  <key>RunAtLoad</key><${runAtLoad ? "true" : "false"}/>`);
  lines.push(`  <key>KeepAlive</key><${keepAlive ? "true" : "false"}/>`);
  lines.push("</dict></plist>", "");
  return lines.join("\n");
}

export function buildMacLoginPlist(opts = {}) {
  const bin = opts.binPath || "drivebay";
  const home = opts.home || "";
  return buildLaunchPlist({
    label: MAC_AGENT_LABEL,
    programArguments: [bin],
    environment: {
      DRIVEBAY_HOME: home,
      DRIVEBAY_NO_BROWSER: "1",
    },
    keepAlive: false,
    runAtLoad: true,
    workingDirectory: opts.workingDirectory || opts.installDir || "",
    standardOutPath: opts.logPath || (home ? `${home}/drivebay.log` : ""),
    standardErrorPath: opts.logPath || (home ? `${home}/drivebay.log` : ""),
  });
}

export function buildMacDaemonPlist(opts = {}) {
  const node = opts.nodePath;
  const launcher = opts.launcherPath;
  const programArguments = node && launcher ? [node, launcher] : [opts.binPath || "drivebay"];
  const home = opts.home || "";
  const env = {
    DRIVEBAY_HOME: home,
    DRIVEBAY_NO_BROWSER: "1",
    DRIVEBAY_SERVICE: "1",
  };
  if (opts.installDir) env.DRIVEBAY_PROGRAM = opts.installDir;
  return buildLaunchPlist({
    label: MAC_DAEMON_LABEL,
    programArguments,
    environment: env,
    userName: opts.userName || "",
    keepAlive: true,
    runAtLoad: true,
    workingDirectory: opts.workingDirectory || opts.installDir || "",
    standardOutPath: opts.logPath || (home ? `${home}/drivebay.log` : ""),
    standardErrorPath: opts.logPath || (home ? `${home}/drivebay.log` : ""),
  });
}

function systemdEscape(value) {
  const raw = String(value ?? "");
  if (raw === "") return '""';
  if (/[\s"\\]/.test(raw)) return `"${raw.replace(/\\/g, "\\\\").replace(/"/g, '\\"')}"`;
  return raw;
}

/**
 * systemd unit. Login uses a --user unit (WantedBy=default.target, no User=).
 * The boot service is a system unit with User= set to the installing user
 * and Restart=on-failure.
 */
export function buildSystemdUnit(opts = {}) {
  const exec = opts.execStart || "";
  const home = opts.home || "";
  const workdir = opts.workingDirectory || opts.installDir || "";
  const serviceRole = Boolean(opts.serviceRole);
  const wantedBy = opts.wantedBy || (serviceRole ? "multi-user.target" : "default.target");
  const env = {
    DRIVEBAY_HOME: home,
    DRIVEBAY_NO_BROWSER: "1",
    ...(serviceRole ? { DRIVEBAY_SERVICE: "1" } : {}),
    ...(opts.installDir ? { DRIVEBAY_PROGRAM: opts.installDir } : {}),
    ...(opts.userHome ? { HOME: opts.userHome } : {}),
    ...(opts.environment || {}),
  };
  const lines = [
    "[Unit]",
    "Description=Drivebay file server",
    "After=network-online.target",
    "",
    "[Service]",
    "Type=simple",
  ];
  if (serviceRole && opts.user) {
    lines.push(`User=${opts.user}`);
    if (opts.group) lines.push(`Group=${opts.group}`);
  }
  if (workdir) lines.push(`WorkingDirectory=${workdir}`);
  for (const [key, value] of Object.entries(env)) {
    if (value === undefined || value === "") continue;
    lines.push(`Environment=${systemdEscape(key)}=${systemdEscape(value)}`);
  }
  lines.push(`ExecStart=${formatExecStart(exec)}`);
  lines.push("Restart=on-failure");
  lines.push(`RestartSec=${opts.restartSec || (serviceRole ? "5" : "3")}`);
  lines.push("", "[Install]", `WantedBy=${wantedBy}`, "");
  return lines.join("\n");
}

function formatExecStart(exec) {
  const raw = String(exec || "").trim();
  if (!raw) return "";
  if (raw.startsWith("/") && !raw.includes(" ")) return raw;
  return raw;
}

export function buildLinuxUserUnit(opts = {}) {
  return buildSystemdUnit({
    ...opts,
    serviceRole: false,
    wantedBy: "default.target",
  });
}

export function buildLinuxSystemUnit(opts = {}) {
  return buildSystemdUnit({
    ...opts,
    serviceRole: true,
    wantedBy: "multi-user.target",
  });
}

export function buildXdgDesktop(opts = {}) {
  const exec = opts.exec || "drivebay";
  const name = opts.name || "Drivebay";
  return [
    "[Desktop Entry]",
    "Type=Application",
    `Name=${name}`,
    "Comment=Start Drivebay when I sign in",
    `Exec=${exec}`,
    "Terminal=false",
    "Hidden=false",
    "X-GNOME-Autostart-enabled=true",
    "",
  ].join("\n");
}

export function parseSystemctlOutput(text) {
  const raw = String(text || "");
  if (
    /not been booted with systemd/i.test(raw) ||
    /Failed to connect to (system|user) scope bus/i.test(raw) ||
    /System has not been booted/i.test(raw) ||
    /Host is down/i.test(raw)
  ) {
    return { available: false, installed: false, state: "unmanaged" };
  }
  if (/Unit .*could not be found/i.test(raw) || /not-found/i.test(raw) && /LoadState=not-found/i.test(raw)) {
    return { available: true, installed: false, state: "absent" };
  }
  const load = (raw.match(/LoadState=([A-Za-z0-9_-]+)/i) || [])[1] || "";
  const active = (raw.match(/ActiveState=([A-Za-z0-9_-]+)/i) || raw.match(/Active:\s+([a-z]+)/i) || [])[1] || "";
  if (load === "not-found" || (!load && !active && /could not be found/i.test(raw))) {
    return { available: true, installed: false, state: "absent" };
  }
  if (!load && !active) {
    const trimmed = raw.trim();
    if (trimmed === "active") return { available: true, installed: true, state: "running" };
    if (trimmed === "activating") return { available: true, installed: true, state: "starting" };
    if (trimmed === "deactivating") return { available: true, installed: true, state: "stopping" };
    if (trimmed === "inactive" || trimmed === "failed") return { available: true, installed: true, state: "stopped" };
    if (trimmed === "unknown" || trimmed === "not-found" || !trimmed) {
      return { available: true, installed: false, state: "absent" };
    }
  }
  if (load === "not-found") return { available: true, installed: false, state: "absent" };
  if (active === "active") return { available: true, installed: true, state: "running" };
  if (active === "activating") return { available: true, installed: true, state: "starting" };
  if (active === "deactivating") return { available: true, installed: true, state: "stopping" };
  if (active === "inactive" || active === "failed") return { available: true, installed: true, state: "stopped" };
  if (load === "loaded" || load === "masked") return { available: true, installed: true, state: "stopped" };
  return { available: true, installed: false, state: "absent" };
}

export function parseLaunchctlOutput(text) {
  const raw = String(text || "");
  if (/Could not find service/i.test(raw) || /service is not loaded/i.test(raw) || /Could not find domain/i.test(raw)) {
    return { installed: false, state: "absent" };
  }
  if (!raw.trim()) return { installed: false, state: "absent" };
  const stateMatch = raw.match(/state\s*=\s*([A-Za-z]+)/i);
  const pidMatch = raw.match(/\bpid\s*=\s*(\d+)/i) || raw.match(/^\s*(-|\d+)\s+\d+\s+\S+/m);
  const word = stateMatch ? stateMatch[1].toLowerCase() : "";
  if (word === "running" || word === "active") return { installed: true, state: "running" };
  if (word === "spawned" || word === "starting") return { installed: true, state: "starting" };
  if (word === "pending" || word === "waiting") return { installed: true, state: "starting" };
  if (word === "not running" || word === "stopped" || word === "idle" || word === "initialized") {
    return { installed: true, state: "stopped" };
  }
  if (pidMatch && pidMatch[1] && pidMatch[1] !== "-") {
    const pid = Number(pidMatch[1]);
    if (Number.isInteger(pid) && pid > 0) return { installed: true, state: "running" };
  }
  // `launchctl list` columns: PID Status Label. A "-" PID means loaded but not running.
  const list = raw.match(/^\s*(-|\d+)\s+(-?\d+)\s+(\S+)\s*$/m);
  if (list) {
    if (list[1] === "-") return { installed: true, state: "stopped" };
    return { installed: true, state: "running" };
  }
  if (/[\"']?Label[\"']?\s*=/.test(raw) || /program arguments/i.test(raw) || /path\s*=/.test(raw)) {
    return { installed: true, state: "stopped" };
  }
  return { installed: false, state: "absent" };
}

export function loginPaths(opts = {}) {
  const home = String(opts.userHome || opts.home || "").replace(/[\\/]+$/, "");
  const configHome = opts.configHome || (home ? `${home}/.config` : "");
  return {
    macAgent: opts.agentDir
      ? `${String(opts.agentDir).replace(/[\\/]+$/, "")}/${MAC_AGENT_LABEL}.plist`
      : `${home}/Library/LaunchAgents/${MAC_AGENT_LABEL}.plist`,
    macDaemon: opts.daemonDir
      ? `${String(opts.daemonDir).replace(/[\\/]+$/, "")}/${MAC_DAEMON_LABEL}.plist`
      : `/Library/LaunchDaemons/${MAC_DAEMON_LABEL}.plist`,
    linuxUserUnit: opts.userUnitDir
      ? `${String(opts.userUnitDir).replace(/[\\/]+$/, "")}/${LINUX_USER_UNIT}`
      : `${configHome}/systemd/user/${LINUX_USER_UNIT}`,
    linuxSystemUnit: opts.systemUnitDir
      ? `${String(opts.systemUnitDir).replace(/[\\/]+$/, "")}/${LINUX_SYSTEM_UNIT}`
      : `/etc/systemd/system/${LINUX_SYSTEM_UNIT}`,
    xdgDesktop: opts.autostartDir
      ? `${String(opts.autostartDir).replace(/[\\/]+$/, "")}/${XDG_DESKTOP_NAME}`
      : `${configHome}/autostart/${XDG_DESKTOP_NAME}`,
  };
}

export function execStartCommand(opts = {}) {
  if (opts.binPath) return String(opts.binPath);
  const node = opts.nodePath || "node";
  const launcher = opts.launcherPath || "launcher.mjs";
  const quote = (value) => {
    const raw = String(value);
    if (!/[\s"]/.test(raw)) return raw;
    return `"${raw.replace(/"/g, '\\"')}"`;
  };
  return `${quote(node)} ${quote(launcher)}`;
}

export function publicUnixStartupStatus(input = {}) {
  const platform = input.platform === "darwin" ? "darwin" : "linux";
  const available = Boolean(input.available);
  const copy = startupCopy(platform);
  const loginMethod = input.loginMethod || (platform === "darwin" ? "launchagent" : input.userSystemdAvailable ? "systemd-user" : "xdg-autostart");
  const serviceMethod = platform === "darwin" ? "launchdaemon" : "systemd-system";
  const systemdAvailable = input.systemdAvailable !== false;
  const serviceState = String(input.serviceState || (input.serviceInstalled ? "stopped" : "absent"));
  const serviceInstalled = Boolean(input.serviceInstalled) && serviceState !== "unmanaged" ? true : Boolean(input.serviceInstalled);
  const mode = available ? inferMode(Boolean(input.serviceInstalled) && serviceState !== "unmanaged", input.loginEnabled) : "off";
  // If the unit file was written but systemd is not PID 1, still show the
  // service slider as on when the user asked for it, without blocking the
  // ordinary launcher (serviceState stays unmanaged).
  const shownMode =
    available && input.serviceInstalled && (serviceState === "unmanaged" || !systemdAvailable) && !input.loginEnabled
      ? "service"
      : mode;
  let note = available ? copy.note : copy.unavailable;
  if (available && (serviceState === "unmanaged" || input.systemdAvailable === false) && platform === "linux") {
    note = `${copy.note} This computer is not running systemd as PID 1, so a boot service unit can be written but cannot be enabled or started here.`;
  }
  return {
    available,
    platform,
    mode: shownMode,
    loginEnabled: available && shownMode === "login",
    serviceEnabled: available && shownMode === "service",
    serviceInstalled: Boolean(input.serviceInstalled),
    serviceRunning: Boolean(input.serviceRunning),
    serviceState,
    needsAdminForService: true,
    loginMethod,
    serviceMethod,
    systemdAvailable: platform === "linux" ? systemdAvailable : true,
    home: String(input.home || ""),
    installDir: String(input.installDir || ""),
    loginLabel: copy.loginLabel,
    serviceLabel: copy.serviceLabel,
    loginDescription: copy.loginDescription,
    serviceDescription: copy.serviceDescription,
    serviceSuccess: copy.serviceSuccess,
    note,
  };
}
