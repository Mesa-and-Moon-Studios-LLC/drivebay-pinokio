import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import {
  WINSW_SHA256,
  WINSW_URL,
  WINSW_VERSION,
  buildWinswXml,
  consumeRestartFlag,
  decideLauncherAction,
  decideTrayAction,
  inferMode,
  isStandaloneDesktop,
  isStandaloneWindows,
  loginCommand,
  modeAfterToggle,
  needsAdmin,
  normalizeMode,
  parseHelperOutput,
  parseScQuery,
  parseStartupFile,
  publicStartupStatus,
  startupFilePayload,
  writeRestartFlag,
} from "../app/src/lib/files/windows-startup.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");

test("startup sliders are mutually exclusive and both can be off", () => {
  assert.equal(normalizeMode("Service"), "service");
  assert.equal(normalizeMode("nope"), "off");
  assert.equal(modeAfterToggle("off", "login", true), "login");
  assert.equal(modeAfterToggle("off", "service", true), "service");
  assert.equal(modeAfterToggle("login", "service", true), "service");
  assert.equal(modeAfterToggle("service", "login", true), "login");
  assert.equal(modeAfterToggle("login", "login", false), "off");
  assert.equal(modeAfterToggle("service", "service", false), "off");
  assert.equal(modeAfterToggle("login", "service", false), "login");
  assert.equal(modeAfterToggle("service", "login", false), "service");
  assert.equal(needsAdmin("off", "login"), false);
  assert.equal(needsAdmin("login", "off"), false);
  assert.equal(needsAdmin("off", "service"), true);
  assert.equal(needsAdmin("login", "service"), true);
  assert.equal(needsAdmin("service", "login"), true);
  assert.equal(needsAdmin("service", "off"), true);
  assert.equal(needsAdmin("service", "service"), false);
  assert.equal(inferMode(true, true), "service");
  assert.equal(inferMode(false, true), "login");
  assert.equal(inferMode(false, false), "off");
});

test("the launcher attaches to a running service instead of starting a second server", () => {
  assert.equal(
    decideLauncherAction({ serviceRole: true, serviceState: "running", portInUse: true, looksLikeDrivebay: true }),
    "start",
  );
  assert.equal(
    decideLauncherAction({ serviceState: "running", portInUse: true, looksLikeDrivebay: true }),
    "attach",
  );
  assert.equal(decideLauncherAction({ serviceState: "starting" }), "attach");
  assert.equal(
    decideLauncherAction({ portInUse: true, looksLikeDrivebay: true, pidAlive: true }),
    "attach",
  );
  assert.equal(
    decideLauncherAction({ portInUse: true, looksLikeDrivebay: true }),
    "attach",
  );
  assert.equal(decideLauncherAction({ serviceState: "stopped" }), "service-stopped");
  assert.equal(decideLauncherAction({ portInUse: true, looksLikeDrivebay: false }), "port-busy");
  assert.equal(decideLauncherAction({ serviceState: "unmanaged" }), "start");
  assert.equal(
    decideLauncherAction({ serviceState: "unmanaged", portInUse: true, looksLikeDrivebay: true }),
    "attach",
  );
  assert.equal(decideLauncherAction({}), "start");

  const running = decideTrayAction({ serviceState: "running", alreadyUp: true });
  assert.equal(running.serviceManaged, true);
  assert.equal(running.attachOnly, true);
  assert.equal(running.allowUserStart, false);
  assert.equal(running.allowUserStop, false);
  assert.equal(running.quitStopsServer, false);
  assert.equal(running.allowServiceStop, true);

  const login = decideTrayAction({ serviceState: "absent", alreadyUp: true });
  assert.equal(login.serviceManaged, false);
  assert.equal(login.allowUserStop, true);
  assert.equal(login.quitStopsServer, true);
  assert.equal(login.allowUserStart, false);

  const stopped = decideTrayAction({ serviceState: "stopped" });
  assert.equal(stopped.allowServiceStart, true);
  assert.equal(stopped.allowUserStart, false);
});

test("sc query output and the WinSW xml pin the user data directory", () => {
  assert.deepEqual(parseScQuery("The specified service does not exist as an installed service.\r\n[SC] EnumQueryServicesStatus:OpenService FAILED 1060"), {
    installed: false,
    state: "absent",
  });
  assert.equal(
    parseScQuery("SERVICE_NAME: Drivebay\n        TYPE               : 10  WIN32_OWN_PROCESS\n        STATE              : 4  RUNNING\n                (STOPPABLE, NOT_PAUSABLE, ACCEPTS_SHUTDOWN)").state,
    "running",
  );
  assert.equal(parseScQuery("STATE              : 2  START_PENDING").state, "starting");
  assert.equal(parseScQuery("STATE              : 1  STOPPED").state, "stopped");
  assert.equal(parseScQuery("").state, "absent");

  const xml = buildWinswXml({
    installDir: String.raw`C:\Users\Aaron\AppData\Local\Programs\Drivebay`,
    home: String.raw`C:\Users\Aaron\AppData\Local\Drivebay`,
    userProfile: String.raw`C:\Users\Aaron`,
  });
  assert.match(xml, /<id>Drivebay<\/id>/);
  assert.match(xml, /<delayedAutoStart>true<\/delayedAutoStart>/);
  assert.match(xml, /<onfailure action="restart" delay="5 sec"\/>/);
  assert.match(xml, /DRIVEBAY_HOME" value="C:\\Users\\Aaron\\AppData\\Local\\Drivebay"/);
  assert.match(xml, /DRIVEBAY_SERVICE" value="1"/);
  assert.match(xml, /USERPROFILE" value="C:\\Users\\Aaron"/);
  assert.match(xml, /LOCALAPPDATA" value="C:\\Users\\Aaron\\AppData\\Local"/);
  assert.match(xml, /HOMEDRIVE" value="C:"/);
  assert.match(xml, /HOMEPATH" value="\\Users\\Aaron"/);
  assert.match(xml, /runtime\\node\.exe/);
  assert.match(xml, /launcher\.mjs/);
  assert.equal(xml.includes("<"), true);
  const escaped = buildWinswXml({ installDir: String.raw`C:\Program Files\Drive & Bay`, home: "x", userProfile: "" });
  assert.match(escaped, /Drive &amp; Bay/);

  assert.equal(loginCommand(String.raw`C:\Apps\DrivebayTray.exe`), String.raw`"C:\Apps\DrivebayTray.exe" --background`);
  assert.equal(WINSW_VERSION, "2.12.0");
  assert.match(WINSW_URL, /WinSW\.NET461\.exe/);
  assert.equal(WINSW_SHA256.length, 64);
});

test("startup.json, helper output, and the restart flag round-trip", () => {
  const parsed = parseStartupFile('{"mode":"service","userSid":"S-1-5-21-1","userProfile":"C:\\\\Users\\\\A","home":"C:\\\\Users\\\\A\\\\AppData\\\\Local\\\\Drivebay"}');
  assert.equal(parsed.mode, "service");
  assert.equal(parsed.userSid, "S-1-5-21-1");
  assert.equal(parseStartupFile("not-json"), null);
  const payload = startupFilePayload({ mode: "login", home: "/tmp/drivebay" });
  assert.equal(payload.mode, "login");
  assert.equal(payload.account, "LocalSystem");

  const result = parseHelperOutput("noise\nDRIVEBAY_STARTUP_RESULT:{\"ok\":true,\"mode\":\"service\"}\n");
  assert.equal(result.ok, true);
  assert.equal(result.mode, "service");
  assert.equal(parseHelperOutput("no marker"), null);

  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-startup-"));
  try {
    assert.equal(consumeRestartFlag(dir, fs), false);
    writeRestartFlag(dir, fs);
    assert.equal(consumeRestartFlag(dir, fs), true);
    assert.equal(consumeRestartFlag(dir, fs), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }

  assert.equal(isStandaloneWindows({ DRIVEBAY_STANDALONE: "true" }, "win32"), true);
  assert.equal(isStandaloneWindows({ DRIVEBAY_STANDALONE: "true" }, "linux"), false);
  assert.equal(isStandaloneWindows({ DRIVEBAY_PINOKIO: "true", DRIVEBAY_STANDALONE: "true" }, "win32"), false);
  assert.equal(isStandaloneDesktop({ DRIVEBAY_STANDALONE: "true" }, "linux"), true);
  assert.equal(isStandaloneDesktop({ DRIVEBAY_STANDALONE: "true" }, "darwin"), true);
  assert.equal(isStandaloneDesktop({ DRIVEBAY_PINOKIO: "true", DRIVEBAY_STANDALONE: "true" }, "linux"), false);
  assert.equal(isStandaloneDesktop({ DRIVEBAY_LAUNCHER: "/opt/drivebay/launcher.mjs" }, "linux"), true);
  const hidden = publicStartupStatus({ available: false });
  assert.equal(hidden.available, false);
  const shown = publicStartupStatus({ available: true, serviceInstalled: true, serviceRunning: true, serviceState: "running" });
  assert.equal(shown.mode, "service");
  assert.equal(shown.serviceEnabled, true);
  assert.equal(shown.loginEnabled, false);
  assert.match(shown.note, /P: and Q:/);
});

test("settings shows two sliders, the helper elevates, and uninstall removes the service", () => {
  const settings = fs.readFileSync(path.join(root, "app/src/routes/settings.tsx"), "utf8");
  assert.match(settings, /WindowsStartupCard/);
  const card = fs.readFileSync(path.join(root, "app/src/components/settings/windows-startup.tsx"), "utf8");
  assert.match(card, /Start when I sign in/);
  assert.match(card, /status.serviceLabel \|\| "Start with the computer \(service\)"/);
  assert.match(card, /startup-login/);
  assert.match(card, /startup-service/);
  assert.match(card, /role="switch"/);
  assert.match(card, /sm:grid-cols-2/);
  assert.match(card, /setStartupMode/);

  const helper = fs.readFileSync(path.join(root, "installer/windows/set-startup.ps1"), "utf8");
  for (const ch of helper) {
    assert.ok(ch.charCodeAt(0) <= 127, `non-ASCII ${JSON.stringify(ch)}`);
  }
  assert.match(helper, /Verb RunAs/);
  assert.match(helper, /WinSW\.NET461\.exe/);
  assert.match(helper, /b5066b7bbdfba1293e5d15cda3caaea88fbeab35bd5b38c41c913d492aadfc4f/);
  assert.match(helper, /DRIVEBAY_HOME/);
  assert.match(helper, /DRIVEBAY_SERVICE/);
  assert.match(helper, /delayedAutoStart/);
  assert.match(helper, /actions= restart\/5000/);
  assert.match(helper, /sdset/);
  assert.match(helper, /ValidateSet\("off", "login", "service"/);

  const uninstall = fs.readFileSync(path.join(root, "uninstall.ps1"), "utf8");
  assert.match(uninstall, /Remove-DrivebayService/);
  assert.match(uninstall, /sc\.exe/);
  const nsi = fs.readFileSync(path.join(root, "installer/drivebay.nsi"), "utf8");
  assert.match(nsi, /set-startup\.ps1/);
  const stop = fs.readFileSync(path.join(root, "installer/windows/stop-drivebay-all.ps1"), "utf8");
  assert.match(stop, /sc\.exe/);
  const launcher = fs.readFileSync(path.join(root, "installer/launcher.mjs"), "utf8");
  assert.match(launcher, /decideLauncherAction/);
  assert.match(launcher, /DRIVEBAY_SERVICE/);
  const tray = fs.readFileSync(path.join(root, "installer/tray/DrivebayTray.cs"), "utf8");
  assert.match(tray, /Start when I sign in/);
  assert.match(tray, /Start with Windows \(service\)/);
  assert.match(tray, /ServiceState\(/);
  assert.match(tray, /quitStopsServer|Quit leaves the service running|ServiceManaged/);
  const restart = fs.readFileSync(path.join(root, "app/src/lib/files/host-restart.server.ts"), "utf8");
  assert.match(restart, /writeRestartFlag|restart\.flag|DRIVEBAY_SERVICE/);
  const stage = fs.readFileSync(path.join(root, "installer/stage.mjs"), "utf8");
  assert.match(stage, /windows-startup\.mjs/);
  const install = fs.readFileSync(path.join(root, "install.ps1"), "utf8");
  assert.match(install, /windows-startup\.mjs/);
});
