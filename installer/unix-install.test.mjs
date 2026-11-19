import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "..");
const script = path.join(root, "installer/unix/install.sh");
const uninstall = path.join(root, "installer/unix/uninstall.sh");

function bash() {
  const found = spawnSync("bash", ["--version"], { encoding: "utf8" });
  return found.status === 0;
}

test("unix install writes the account, updates in place, and uninstalls", { skip: !bash() }, () => {
  const source = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-src-"));
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-home-"));
  const bin = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-bin-"));
  fs.writeFileSync(path.join(source, "VERSION.txt"), "Drivebay for Pinokio - 3.36.2\n");
  fs.writeFileSync(path.join(source, "node-version.txt"), "22.23.3\n");
  fs.writeFileSync(path.join(source, "launcher.mjs"), "console.log('drivebay')\n");
  fs.mkdirSync(path.join(source, "app"));
  fs.writeFileSync(path.join(source, "app/marker.txt"), "program\n");
  const password = "p@ss word";
  const env = {
    ...process.env,
    DRIVEBAY_SOURCE: source,
    DRIVEBAY_HOME: home,
    DRIVEBAY_BIN_DIR: bin,
    DRIVEBAY_SETUP_MODE: "tailscale",
    DRIVEBAY_PORT: "28765",
    DRIVEBAY_USER: "alice",
    DRIVEBAY_PASSWORD: password,
    DRIVEBAY_SKIP_NODE: "1",
    DRIVEBAY_SKIP_SERVICE: "1",
    DRIVEBAY_SKIP_START: "1",
  };
  try {
    const first = spawnSync("bash", [script], { encoding: "utf8", env, timeout: 20000 });
    assert.equal(first.status, 0, `${first.stdout}\n${first.stderr}`);
    assert.match(first.stdout, /Drivebay is installed/);
    assert.equal(first.stdout.includes(password), false);
    const config = JSON.parse(fs.readFileSync(path.join(home, "config.json"), "utf8"));
    assert.equal(config.mode, "tailscale");
    assert.equal(config.port, 28765);
    assert.equal(config.version, "3.36.2");
    const pending = JSON.parse(fs.readFileSync(path.join(home, "pending-account.json"), "utf8"));
    assert.equal(pending.username, "alice");
    assert.equal(pending.password, password);
    assert.equal(fs.readFileSync(path.join(home, "program/app/marker.txt"), "utf8").trim(), "program");
    const wrapper = fs.readFileSync(path.join(bin, "drivebay"), "utf8");
    assert.equal(wrapper.includes(password), false);
    assert.match(wrapper, /launcher\.mjs/);

    fs.writeFileSync(path.join(source, "app/marker.txt"), "replaced\n");
    const second = spawnSync("bash", [script], { encoding: "utf8", env, timeout: 20000 });
    assert.equal(second.status, 0, `${second.stdout}\n${second.stderr}`);
    assert.match(second.stdout, /Drivebay updated to 3\.36\.2\n/);
    fs.writeFileSync(path.join(source, "VERSION.txt"), "Drivebay for Pinokio - 3.36.3\n");
    const third = spawnSync("bash", [script], { encoding: "utf8", env, timeout: 20000 });
    assert.equal(third.status, 0, `${third.stdout}\n${third.stderr}`);
    assert.match(third.stdout, /Drivebay updated to 3\.36\.3\n/);
    assert.equal(JSON.parse(fs.readFileSync(path.join(home, "config.json"), "utf8")).version, "3.36.3");
    assert.match(second.stdout, /Drivebay updated to 3\.36/);
    const kept = JSON.parse(fs.readFileSync(path.join(home, "pending-account.json"), "utf8"));
    assert.equal(kept.password, password);
    assert.equal(fs.readFileSync(path.join(home, "program/app/marker.txt"), "utf8").trim(), "replaced");

    const removed = spawnSync("bash", [uninstall], {
      encoding: "utf8",
      env: { ...env, DRIVEBAY_UNINSTALL_FORCE: "1" },
      timeout: 20000,
    });
    assert.equal(removed.status, 0, `${removed.stdout}\n${removed.stderr}`);
    assert.match(removed.stdout, /Drivebay is uninstalled/);
    assert.equal(fs.existsSync(path.join(home, "program")), false);
    assert.equal(fs.existsSync(path.join(bin, "drivebay")), false);
    assert.equal(fs.existsSync(home), false);
  } finally {
    fs.rmSync(source, { recursive: true, force: true });
    fs.rmSync(home, { recursive: true, force: true });
    fs.rmSync(bin, { recursive: true, force: true });
  }
});

function fakeTool(dir, name, body) {
  const file = path.join(dir, name);
  fs.writeFileSync(file, `#!/bin/sh\n${body}\n`);
  fs.chmodSync(file, 0o755);
}

function updateWithFakes({ fakes }) {
  const source = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-src-"));
  const home = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-home-"));
  const bin = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-bin-"));
  const tools = fs.mkdtempSync(path.join(os.tmpdir(), "drivebay-tools-"));
  const log = path.join(tools, "calls.log");
  fs.writeFileSync(path.join(source, "VERSION.txt"), "Drivebay for Pinokio - 3.39.2\n");
  fs.writeFileSync(path.join(source, "node-version.txt"), "22.23.3\n");
  fs.writeFileSync(path.join(source, "launcher.mjs"), "console.log('drivebay')\n");
  fs.mkdirSync(path.join(source, "app"));
  fs.writeFileSync(path.join(home, "config.json"), '{"port":28766,"mode":"tailscale","version":"3.38.1"}\n');
  for (const [name, body] of Object.entries(fakes)) fakeTool(tools, name, body.replaceAll("$LOG", log));
  const env = {
    ...process.env,
    PATH: `${tools}:${process.env.PATH}`,
    DRIVEBAY_SOURCE: source,
    DRIVEBAY_HOME: home,
    DRIVEBAY_BIN_DIR: bin,
    DRIVEBAY_SKIP_NODE: "1",
    DRIVEBAY_SKIP_START: "1",
    DRIVEBAY_NO_BROWSER: "1",
  };
  delete env.DRIVEBAY_SKIP_SERVICE;
  try {
    const run = spawnSync("bash", [script], { encoding: "utf8", env, timeout: 20000 });
    const calls = fs.existsSync(log) ? fs.readFileSync(log, "utf8") : "";
    return { run, calls, config: JSON.parse(fs.readFileSync(path.join(home, "config.json"), "utf8")) };
  } finally {
    for (const dir of [source, home, bin, tools]) fs.rmSync(dir, { recursive: true, force: true });
  }
}

test("a Mac update restarts a login item that is loaded but stopped", { skip: !bash() }, () => {
  const fakes = {
    uname: 'if [ "$1" = "-s" ]; then echo Darwin; else /usr/bin/uname "$@"; fi',
    launchctl: 'echo "$@" >> $LOG\nif [ "$1" = print ]; then echo "state = not running"; fi\nexit 0',
  };
  const { run, calls, config } = updateWithFakes({ fakes });
  assert.equal(run.status, 0, `${run.stdout}\n${run.stderr}`);
  assert.match(calls, /kickstart gui\/\d+\/com\.mesaandmoon\.drivebay/);
  assert.equal(config.version, "3.39.2");
  assert.equal(config.port, 28766);
});

test("a Mac update leaves a running login item alone", { skip: !bash() }, () => {
  const fakes = {
    uname: 'if [ "$1" = "-s" ]; then echo Darwin; else /usr/bin/uname "$@"; fi',
    launchctl: 'echo "$@" >> $LOG\nif [ "$1" = print ]; then printf "\\tstate = running\\n"; fi\nexit 0',
  };
  const { run, calls } = updateWithFakes({ fakes });
  assert.equal(run.status, 0, `${run.stdout}\n${run.stderr}`);
  assert.doesNotMatch(calls, /kickstart/);
});

test("a Linux update starts a systemd user unit that was stopped", { skip: !bash() || process.platform === "darwin" }, () => {
  const fakes = {
    systemctl: 'echo "$@" >> $LOG\ncase "$2" in is-active) exit 3;; esac\nexit 0',
  };
  const { run, calls } = updateWithFakes({ fakes });
  assert.equal(run.status, 0, `${run.stdout}\n${run.stderr}`);
  assert.match(calls, /--user start drivebay\.service/);
});
