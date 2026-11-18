import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";
import { decideLauncherAction, isStandaloneDesktop, startupCopy } from "../app/src/lib/files/windows-startup.mjs";
import {
  MAC_AGENT_LABEL,
  MAC_DAEMON_LABEL,
  buildLinuxSystemUnit,
  buildLinuxUserUnit,
  buildMacDaemonPlist,
  buildMacLoginPlist,
  buildXdgDesktop,
  execStartCommand,
  parseLaunchctlOutput,
  parseSystemctlOutput,
  publicUnixStartupStatus,
} from "../app/src/lib/files/unix-startup.mjs";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const helper = path.join(root, "installer/unix/set-startup.sh");

test("macOS and Linux unit files pin the installing user and data directory", () => {
  const agent = buildMacLoginPlist({
    binPath: "/Users/aaron/.local/bin/drivebay",
    home: "/Users/aaron/.local/share/drivebay",
    installDir: "/Users/aaron/.local/share/drivebay/program",
  });
  assert.match(agent, /<string>com\.mesaandmoon\.drivebay<\/string>/);
  assert.match(agent, /<key>KeepAlive<\/key><false\/>/);
  assert.match(agent, /DRIVEBAY_HOME<\/key><string>\/Users\/aaron\/.local\/share\/drivebay<\/string>/);
  assert.doesNotMatch(agent, /UserName/);
  assert.doesNotMatch(agent, /DRIVEBAY_SERVICE/);

  const daemon = buildMacDaemonPlist({
    nodePath: "/Users/aaron/.local/share/drivebay/program/runtime/bin/node",
    launcherPath: "/Users/aaron/.local/share/drivebay/program/launcher.mjs",
    home: "/Users/aaron/.local/share/drivebay",
    installDir: "/Users/aaron/.local/share/drivebay/program",
    userName: "aaron",
  });
  assert.match(daemon, /<string>com\.mesaandmoon\.drivebay\.daemon<\/string>/);
  assert.match(daemon, /<key>UserName<\/key><string>aaron<\/string>/);
  assert.match(daemon, /<key>KeepAlive<\/key><true\/>/);
  assert.match(daemon, /DRIVEBAY_SERVICE<\/key><string>1<\/string>/);
  const escaped = buildMacDaemonPlist({
    binPath: "/tmp/Drive & Bay/drivebay",
    home: "/tmp/x",
    userName: "a&b",
  });
  assert.match(escaped, /Drive &amp; Bay/);
  assert.match(escaped, /<string>a&amp;b<\/string>/);

  const userUnit = buildLinuxUserUnit({
    execStart: "/home/aaron/.local/bin/drivebay",
    home: "/home/aaron/.local/share/drivebay",
    installDir: "/home/aaron/.local/share/drivebay/program",
  });
  assert.match(userUnit, /WantedBy=default\.target/);
  assert.doesNotMatch(userUnit, /^User=/m);
  assert.doesNotMatch(userUnit, /DRIVEBAY_SERVICE/);
  assert.match(userUnit, /Restart=on-failure/);

  const systemUnit = buildLinuxSystemUnit({
    execStart: execStartCommand({
      nodePath: "/home/aaron/.local/share/drivebay/program/runtime/bin/node",
      launcherPath: "/home/aaron/.local/share/drivebay/program/launcher.mjs",
    }),
    home: "/home/aaron/.local/share/drivebay",
    installDir: "/home/aaron/.local/share/drivebay/program",
    user: "aaron",
    userHome: "/home/aaron",
  });
  assert.match(systemUnit, /^User=aaron$/m);
  assert.match(systemUnit, /WantedBy=multi-user\.target/);
  assert.match(systemUnit, /Restart=on-failure/);
  assert.match(systemUnit, /DRIVEBAY_SERVICE=1/);
  assert.match(systemUnit, /User=aaron/);
  assert.match(systemUnit, /HOME=\/home\/aaron/);

  const desktop = buildXdgDesktop({ exec: "/home/aaron/.local/bin/drivebay" });
  assert.match(desktop, /\[Desktop Entry\]/);
  assert.match(desktop, /Exec=\/home\/aaron\/.local\/bin\/drivebay/);
  assert.match(desktop, /X-GNOME-Autostart-enabled=true/);
});

test("systemctl and launchctl output, and a missing systemd PID 1, parse cleanly", () => {
  assert.deepEqual(
    parseSystemctlOutput("System has not been booted with systemd as init system (PID 1). Can't operate."),
    { available: false, installed: false, state: "unmanaged" },
  );
  assert.equal(
    parseSystemctlOutput("Failed to connect to system scope bus via local transport: Host is down").state,
    "unmanaged",
  );
  assert.deepEqual(parseSystemctlOutput("LoadState=not-found\nActiveState=inactive"), {
    available: true,
    installed: false,
    state: "absent",
  });
  assert.equal(parseSystemctlOutput("LoadState=loaded\nActiveState=active\nSubState=running").state, "running");
  assert.equal(parseSystemctlOutput("LoadState=loaded\nActiveState=activating").state, "starting");
  assert.equal(parseSystemctlOutput("LoadState=loaded\nActiveState=inactive\nSubState=dead").state, "stopped");
  assert.equal(parseSystemctlOutput("active").state, "running");

  assert.deepEqual(parseLaunchctlOutput("Could not find service \"com.mesaandmoon.drivebay.daemon\" in domain for system"), {
    installed: false,
    state: "absent",
  });
  assert.equal(parseLaunchctlOutput("state = running\npid = 4321").state, "running");
  assert.equal(parseLaunchctlOutput("-\t0\tcom.mesaandmoon.drivebay.daemon").state, "stopped");
  assert.equal(parseLaunchctlOutput("1234\t0\tcom.mesaandmoon.drivebay.daemon").state, "running");

  assert.equal(decideLauncherAction({ serviceState: "unmanaged" }), "start");
  assert.equal(MAC_AGENT_LABEL, "com.mesaandmoon.drivebay");
  assert.equal(MAC_DAEMON_LABEL, "com.mesaandmoon.drivebay.daemon");
});

test("public status copy differs by platform and notes mounts after sign-in", () => {
  const mac = publicUnixStartupStatus({
    available: true,
    platform: "darwin",
    serviceInstalled: true,
    serviceRunning: true,
    serviceState: "running",
  });
  assert.equal(mac.mode, "service");
  assert.equal(mac.serviceLabel, "Start with the computer (service)");
  assert.match(mac.note, /Finder/);
  assert.equal(mac.loginEnabled, false);

  const linux = publicUnixStartupStatus({
    available: true,
    platform: "linux",
    loginEnabled: true,
    serviceInstalled: false,
    systemdAvailable: true,
    userSystemdAvailable: false,
  });
  assert.equal(linux.mode, "login");
  assert.equal(linux.loginMethod, "xdg-autostart");
  assert.match(linux.note, /Desktop mounts/);

  const unmanaged = publicUnixStartupStatus({
    available: true,
    platform: "linux",
    serviceInstalled: true,
    serviceState: "unmanaged",
    systemdAvailable: false,
  });
  assert.equal(unmanaged.mode, "service");
  assert.match(unmanaged.note, /not running systemd as PID 1/);

  assert.equal(isStandaloneDesktop({ DRIVEBAY_STANDALONE: "true" }, "linux"), true);
  assert.equal(isStandaloneDesktop({ DRIVEBAY_PINOKIO: "true", DRIVEBAY_STANDALONE: "true" }, "darwin"), false);
  assert.equal(startupCopy("win32").serviceLabel, "Start with Windows (service)");
});

test("the unix helper writes login and service files, and turning one on turns the other off", () => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-unix-startup-"));
  const home = path.join(dir, "home");
  const install = path.join(dir, "program");
  const bin = path.join(dir, "bin");
  const etc = path.join(dir, "etc");
  const autostart = path.join(dir, "autostart");
  const userUnit = path.join(dir, "user-unit");
  const agent = path.join(dir, "agents");
  const daemon = path.join(dir, "daemons");
  fs.mkdirSync(home, { recursive: true });
  fs.mkdirSync(install, { recursive: true });
  fs.mkdirSync(bin, { recursive: true });
  fs.writeFileSync(path.join(install, "launcher.mjs"), "export default 1\n");
  fs.writeFileSync(path.join(bin, "drivebay"), "#!/bin/sh\nexit 0\n", { mode: 0o755 });
  const base = [
    helper,
    "--home",
    home,
    "--install-dir",
    install,
    "--bin-dir",
    bin,
    "--user",
    "box",
    "--user-home",
    dir,
    "--etc-dir",
    etc,
    "--autostart-dir",
    autostart,
    "--user-unit-dir",
    userUnit,
    "--agent-dir",
    agent,
    "--daemon-dir",
    daemon,
    "--skip-systemd",
  ];
  const run = (mode) =>
    spawnSync("bash", [...base, "--mode", mode], { encoding: "utf8", timeout: 20000 });

  try {
    const login = run("login");
    assert.equal(login.status, 0, `${login.stdout}\n${login.stderr}`);
    assert.match(login.stdout, /DRIVEBAY_STARTUP_RESULT:/);
    const loginResult = JSON.parse(login.stdout.trim().split("DRIVEBAY_STARTUP_RESULT:").pop());
    assert.equal(loginResult.ok, true);
    assert.equal(loginResult.mode, "login");
    assert.equal(loginResult.loginEnabled, true);
    assert.equal(fs.existsSync(path.join(etc, "drivebay.service")), false);
    assert.equal(fs.existsSync(path.join(daemon, `${MAC_DAEMON_LABEL}.plist`)), false);
    if (process.platform === "linux") {
      assert.equal(fs.existsSync(path.join(autostart, "drivebay.desktop")), true);
      const desktop = fs.readFileSync(path.join(autostart, "drivebay.desktop"), "utf8");
      assert.match(desktop, /Exec=/);
      assert.doesNotMatch(desktop, /DRIVEBAY_SERVICE=1/);
    }

    const service = run("service");
    assert.equal(service.status, 0, `${service.stdout}\n${service.stderr}`);
    const serviceResult = JSON.parse(service.stdout.trim().split("DRIVEBAY_STARTUP_RESULT:").pop());
    assert.equal(serviceResult.ok, true);
    assert.equal(serviceResult.mode, "service");
    assert.equal(serviceResult.loginEnabled, false);
    if (process.platform === "linux") {
      assert.equal(fs.existsSync(path.join(autostart, "drivebay.desktop")), false);
      assert.equal(fs.existsSync(path.join(etc, "drivebay.service")), true);
      const unit = fs.readFileSync(path.join(etc, "drivebay.service"), "utf8");
      assert.match(unit, /User=box/);
      assert.match(unit, /Restart=on-failure/);
      assert.match(unit, /DRIVEBAY_SERVICE=1/);
      assert.match(unit, /DRIVEBAY_HOME=/);
    }

    const off = run("off");
    assert.equal(off.status, 0, `${off.stdout}\n${off.stderr}`);
    const offResult = JSON.parse(off.stdout.trim().split("DRIVEBAY_STARTUP_RESULT:").pop());
    assert.equal(offResult.mode, "off");
    assert.equal(fs.existsSync(path.join(autostart, "drivebay.desktop")), false);
    assert.equal(fs.existsSync(path.join(etc, "drivebay.service")), false);
    assert.equal(fs.existsSync(path.join(daemon, `${MAC_DAEMON_LABEL}.plist`)), false);
    assert.equal(fs.existsSync(path.join(agent, `${MAC_AGENT_LABEL}.plist`)), false);
  } finally {
    fs.rmSync(dir, { recursive: true, force: true });
  }
});

test("settings, docs, the helper, and uninstall cover macOS and Linux startup", () => {
  const settings = fs.readFileSync(path.join(root, "app/src/routes/settings.tsx"), "utf8");
  assert.match(settings, /WindowsStartupCard/);
  const card = fs.readFileSync(path.join(root, "app/src/components/settings/windows-startup.tsx"), "utf8");
  assert.match(card, /Start when I sign in/);
  assert.match(card, /Start with the computer \(service\)/);
  assert.match(card, /role="switch"/);
  assert.match(card, /sm:grid-cols-2/);

  const helperText = fs.readFileSync(helper, "utf8");
  assert.match(helperText, /with administrator privileges/);
  assert.match(helperText, /pkexec/);
  assert.match(helperText, /\bsudo\b/);
  assert.match(helperText, /UserName/);
  assert.match(helperText, /KeepAlive<\/key><true\/>/);
  assert.match(helperText, /Restart=on-failure/);
  assert.match(helperText, /User=\$USER_NAME/);
  assert.match(helperText, /X-GNOME-Autostart-enabled/);
  assert.match(helperText, /com\.mesaandmoon\.drivebay\.daemon/);

  const uninstall = fs.readFileSync(path.join(root, "installer/unix/uninstall.sh"), "utf8");
  assert.match(uninstall, /set-startup\.sh/);
  assert.match(uninstall, /LaunchDaemons|drivebay\.service/);
  const install = fs.readFileSync(path.join(root, "installer/unix/install.sh"), "utf8");
  assert.match(install, /set-startup\.sh/);
  assert.match(install, /windows-startup\.mjs/);
  assert.match(install, /unix-startup\.mjs/);
  const stageUnix = fs.readFileSync(path.join(root, "installer/stage-unix.mjs"), "utf8");
  assert.match(stageUnix, /unix-startup\.mjs/);
  const launcher = fs.readFileSync(path.join(root, "installer/launcher.mjs"), "utf8");
  assert.match(launcher, /parseSystemctlOutput/);
  assert.match(launcher, /MAC_DAEMON_LABEL/);
  const api = fs.readFileSync(path.join(root, "app/src/lib/files/api.functions.ts"), "utf8");
  assert.match(api, /desktop-startup\.server/);
  const docs = fs.readFileSync(path.join(root, "docs/desktop-startup.md"), "utf8");
  assert.match(docs, /LaunchAgent/);
  assert.match(docs, /LaunchDaemon/);
  assert.match(docs, /pkexec/);
  assert.match(docs, /Finder or desktop mounts/);
  assert.doesNotMatch(docs, /hidden on macOS, Linux/);
});
