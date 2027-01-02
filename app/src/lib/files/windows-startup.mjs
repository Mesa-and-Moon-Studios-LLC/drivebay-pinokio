/**
 * Windows startup modes for the standalone Drivebay desktop app.
 * Pure helpers so tests can run without Windows. The PowerShell helper
 * installer/windows/set-startup.ps1 performs the install and removal.
 */

export const SERVICE_ID = "Drivebay";
export const SERVICE_DISPLAY_NAME = "Drivebay";
export const RUN_VALUE_NAME = "Drivebay";
export const STARTUP_FILE = "startup.json";
export const RESTART_FLAG = "restart.flag";

export const WINSW_VERSION = "2.12.0";
export const WINSW_FILENAME = "WinSW.NET461.exe";
export const WINSW_URL = `https://github.com/winsw/winsw/releases/download/v${WINSW_VERSION}/${WINSW_FILENAME}`;
export const WINSW_SHA256 = "b5066b7bbdfba1293e5d15cda3caaea88fbeab35bd5b38c41c913d492aadfc4f";

export const MODES = ["off", "login", "service"];

export function normalizeMode(value) {
  const mode = String(value || "").trim().toLowerCase();
  return MODES.includes(mode) ? mode : "off";
}

/**
 * Turning one slider on turns the other off. Turning the active one off
 * leaves both off. A no-op toggle keeps the current mode.
 */
export function modeAfterToggle(current, which, on) {
  if (which !== "login" && which !== "service") return normalizeMode(current);
  if (on) return which;
  return normalizeMode(current) === which ? "off" : normalizeMode(current);
}

export function needsAdmin(current, next) {
  const from = normalizeMode(current);
  const to = normalizeMode(next);
  if (from === to) return false;
  return from === "service" || to === "service";
}

export function loginCommand(trayExe) {
  return `"${String(trayExe || "").replace(/"/g, "")}" --background`;
}

export function inferMode(serviceInstalled, loginEnabled) {
  if (serviceInstalled) return "service";
  if (loginEnabled) return "login";
  return "off";
}

/**
 * Decide whether the per-user launcher should start a server, attach to one
 * that is already running, or refuse so two copies never share the port.
 *
 * serviceState: absent | stopped | starting | running | stopping
 */
export function decideLauncherAction(input = {}) {
  const serviceRole = Boolean(input.serviceRole);
  const serviceState = String(input.serviceState || "absent");
  const portInUse = Boolean(input.portInUse);
  const looksLikeDrivebay = Boolean(input.looksLikeDrivebay);
  const pidAlive = Boolean(input.pidAlive);
  if (serviceRole) return "start";
  if (serviceState === "running" || serviceState === "starting") return "attach";
  if ((pidAlive || portInUse) && looksLikeDrivebay) return "attach";
  // unmanaged: unit may exist, but systemd/launchd is not available to manage it.
  // Do not refuse to start, so a fallback launcher or restart loop can keep the server up.
  if (serviceState === "stopped" || serviceState === "stopping") return "service-stopped";
  if (portInUse) return "port-busy";
  return "start";
}

export function decideTrayAction(input = {}) {
  const serviceState = String(input.serviceState || "absent");
  const serviceManaged = serviceState !== "absent";
  const alreadyUp = Boolean(input.alreadyUp);
  const starting = Boolean(input.starting);
  return {
    serviceManaged,
    attachOnly: serviceState === "running" || serviceState === "starting" || alreadyUp,
    allowUserStart: !serviceManaged && !alreadyUp && !starting,
    allowUserStop: !serviceManaged && (alreadyUp || starting),
    allowServiceStart: serviceState === "stopped",
    allowServiceStop: serviceState === "running" || serviceState === "starting",
    quitStopsServer: !serviceManaged,
  };
}

export function parseScQuery(text) {
  const raw = String(text || "");
  if (/The specified service does not exist/i.test(raw) || /\b1060\b/.test(raw)) {
    return { installed: false, state: "absent" };
  }
  const stateMatch = raw.match(/STATE\s*:\s*\d+\s+([A-Z_]+)/i);
  if (!stateMatch) return { installed: false, state: "absent" };
  const word = stateMatch[1].toUpperCase();
  if (word === "RUNNING") return { installed: true, state: "running" };
  if (word === "START_PENDING" || word === "CONTINUE_PENDING") return { installed: true, state: "starting" };
  if (word === "STOP_PENDING") return { installed: true, state: "stopping" };
  if (word === "STOPPED") return { installed: true, state: "stopped" };
  return { installed: true, state: "stopped" };
}

function xmlEscape(value) {
  return String(value ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

function envTag(name, value) {
  return `  <env name="${xmlEscape(name)}" value="${xmlEscape(value)}"/>`;
}

/**
 * WinSW 2 XML for the Drivebay service. The service account defaults to
 * LocalSystem, with DRIVEBAY_HOME and profile env vars pointed at the
 * installing user's existing data directory.
 */
export function buildWinswXml(opts = {}) {
  const installDir = String(opts.installDir || "").replace(/[\\/]+$/, "");
  const home = String(opts.home || "").replace(/[\\/]+$/, "");
  const userProfile = String(opts.userProfile || "").replace(/[\\/]+$/, "");
  const node = opts.nodePath || `${installDir}\\runtime\\node.exe`;
  const launcher = opts.launcherPath || `${installDir}\\launcher.mjs`;
  const logPath = opts.logPath || home;
  const localAppData = opts.localAppData || (userProfile ? `${userProfile}\\AppData\\Local` : "");
  const homeDrive = userProfile && /^[A-Za-z]:/.test(userProfile) ? userProfile.slice(0, 2) : "";
  const homePath = userProfile && homeDrive ? userProfile.slice(2) : "";
  const args = `"${launcher}"`;
  const env = [
    envTag("DRIVEBAY_HOME", home),
    envTag("DRIVEBAY_NO_BROWSER", "1"),
    envTag("DRIVEBAY_SERVICE", "1"),
  ];
  if (userProfile) env.push(envTag("USERPROFILE", userProfile));
  if (localAppData) env.push(envTag("LOCALAPPDATA", localAppData));
  if (homeDrive) env.push(envTag("HOMEDRIVE", homeDrive));
  if (homePath) env.push(envTag("HOMEPATH", homePath));
  return [
    "<service>",
    `  <id>${xmlEscape(SERVICE_ID)}</id>`,
    `  <name>${xmlEscape(SERVICE_DISPLAY_NAME)}</name>`,
    "  <description>Drivebay file server. Starts at Windows boot, even when no one is signed in.</description>",
    `  <executable>${xmlEscape(node)}</executable>`,
    `  <arguments>${xmlEscape(args)}</arguments>`,
    `  <workingdirectory>${xmlEscape(installDir)}</workingdirectory>`,
    "  <stopparentprocessfirst>true</stopparentprocessfirst>",
    "  <stoptimeout>15sec</stoptimeout>",
    "  <startmode>Automatic</startmode>",
    "  <delayedAutoStart>true</delayedAutoStart>",
    ...env,
    `  <logpath>${xmlEscape(logPath)}</logpath>`,
    '  <log mode="roll-by-size">',
    "    <sizeThreshold>10240</sizeThreshold>",
    "    <keepFiles>8</keepFiles>",
    "  </log>",
    '  <onfailure action="restart" delay="5 sec"/>',
    '  <onfailure action="restart" delay="10 sec"/>',
    '  <onfailure action="restart" delay="30 sec"/>',
    "  <resetfailure>1 hour</resetfailure>",
    "</service>",
    "",
  ].join("\n");
}

export function parseStartupFile(raw) {
  try {
    const parsed = typeof raw === "string" ? JSON.parse(raw) : raw;
    if (!parsed || typeof parsed !== "object") return null;
    return {
      mode: normalizeMode(parsed.mode),
      userSid: typeof parsed.userSid === "string" ? parsed.userSid : "",
      userProfile: typeof parsed.userProfile === "string" ? parsed.userProfile : "",
      home: typeof parsed.home === "string" ? parsed.home : "",
      installDir: typeof parsed.installDir === "string" ? parsed.installDir : "",
      account: typeof parsed.account === "string" && parsed.account.trim() ? parsed.account.trim() : "LocalSystem",
      updatedAt: typeof parsed.updatedAt === "string" ? parsed.updatedAt : "",
    };
  } catch {
    return null;
  }
}

export function startupFilePayload(input = {}) {
  return {
    mode: normalizeMode(input.mode),
    userSid: String(input.userSid || ""),
    userProfile: String(input.userProfile || ""),
    home: String(input.home || ""),
    installDir: String(input.installDir || ""),
    account: String(input.account || "LocalSystem"),
    updatedAt: String(input.updatedAt || new Date().toISOString()),
  };
}

export function isStandaloneWindows(env = process.env, platform = process.platform) {
  if (platform !== "win32") return false;
  if (String(env.DRIVEBAY_PINOKIO || "") === "true") return false;
  return String(env.DRIVEBAY_STANDALONE || "") === "true" || Boolean(String(env.DRIVEBAY_LAUNCHER || "").trim());
}

export function isStandaloneDesktop(env = process.env, platform = process.platform) {
  if (platform !== "win32" && platform !== "darwin" && platform !== "linux") return false;
  if (String(env.DRIVEBAY_PINOKIO || "") === "true") return false;
  return String(env.DRIVEBAY_STANDALONE || "") === "true" || Boolean(String(env.DRIVEBAY_LAUNCHER || "").trim());
}

export function startupCopy(platform) {
  if (platform === "darwin") {
    return {
      loginLabel: "Start when I sign in",
      serviceLabel: "Start with the computer (service)",
      loginDescription:
        "Starts the Drivebay server when you sign in to this Mac. No administrator permission needed.",
      serviceDescription:
        "Starts at Mac boot, even when no one is signed in. macOS will ask for administrator permission once.",
      note: "Finder and desktop mounts only appear after you sign in.",
      unavailable: "Startup options are only on the Drivebay desktop app.",
      serviceSuccess: "Drivebay will start with this Mac, even when no one is signed in.",
    };
  }
  if (platform === "linux") {
    return {
      loginLabel: "Start when I sign in",
      serviceLabel: "Start with the computer (service)",
      loginDescription:
        "Starts the Drivebay server when you sign in to this computer. No administrator permission needed.",
      serviceDescription:
        "Starts at boot, even when no one is signed in. You will be asked for administrator permission once.",
      note: "Desktop mounts only appear after you sign in.",
      unavailable: "Startup options are only on the Drivebay desktop app.",
      serviceSuccess: "Drivebay will start with the computer, even when no one is signed in.",
    };
  }
  return {
    loginLabel: "Start when I sign in",
    serviceLabel: "Start with Windows (service)",
    loginDescription:
      "Starts the Drivebay tray and server when you sign in to Windows. No administrator permission needed.",
    serviceDescription:
      "Starts at Windows boot, even when no one is signed in. Windows will ask for administrator permission once.",
    note: "Mapped drive letters such as P: and Q: only appear after you sign in to Windows.",
    unavailable: "Windows startup options are only on the Drivebay desktop app for Windows.",
    serviceSuccess: "Drivebay will start with Windows, even when no one is signed in.",
  };
}

export function restartFlagPath(home) {
  return `${String(home || "").replace(/[\\/]+$/, "")}/${RESTART_FLAG}`.replace(/\\/g, "/").replace(/\//g, requirePathSep(home));
}

function requirePathSep(home) {
  return String(home || "").includes("\\") ? "\\" : "/";
}

export function writeRestartFlag(home, fsImpl) {
  const dir = String(home || "");
  const file = dir.endsWith("\\") || dir.endsWith("/") ? dir + RESTART_FLAG : dir + requirePathSep(dir) + RESTART_FLAG;
  fsImpl.mkdirSync(dir, { recursive: true });
  fsImpl.writeFileSync(file, `${Date.now()}\n`);
  return file;
}

export function consumeRestartFlag(home, fsImpl) {
  const dir = String(home || "");
  const file = dir.endsWith("\\") || dir.endsWith("/") ? dir + RESTART_FLAG : dir + requirePathSep(dir) + RESTART_FLAG;
  try {
    if (!fsImpl.existsSync(file)) return false;
    fsImpl.rmSync(file, { force: true });
    return true;
  } catch {
    return false;
  }
}

export const STARTUP_RESULT_PREFIX = "DRIVEBAY_STARTUP_RESULT:";

export function parseHelperOutput(text) {
  const raw = String(text || "");
  const lines = raw.split(/\r?\n/);
  for (let i = lines.length - 1; i >= 0; i--) {
    const line = lines[i].trim();
    if (!line.startsWith(STARTUP_RESULT_PREFIX)) continue;
    try {
      return JSON.parse(line.slice(STARTUP_RESULT_PREFIX.length));
    } catch {
      return { ok: false, error: "Could not read the startup helper result." };
    }
  }
  return null;
}

export function publicStartupStatus(input = {}) {
  const available = Boolean(input.available);
  const platform = input.platform || (available ? "win32" : "other");
  const copy = startupCopy(platform);
  const mode = available ? inferMode(input.serviceInstalled, input.loginEnabled) : "off";
  return {
    available,
    platform,
    mode,
    loginEnabled: available && mode === "login",
    serviceEnabled: available && mode === "service",
    serviceInstalled: Boolean(input.serviceInstalled),
    serviceRunning: Boolean(input.serviceRunning),
    serviceState: String(input.serviceState || (input.serviceInstalled ? "stopped" : "absent")),
    needsAdminForService: true,
    home: String(input.home || ""),
    installDir: String(input.installDir || ""),
    loginLabel: copy.loginLabel,
    serviceLabel: copy.serviceLabel,
    loginDescription: copy.loginDescription,
    serviceDescription: copy.serviceDescription,
    serviceSuccess: copy.serviceSuccess,
    note: available ? copy.note : copy.unavailable,
  };
}
