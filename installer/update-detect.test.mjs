/**
 * An update (silent or not) must be recognised as an update, so it never asks for or writes a
 * username and password again. A fresh install must still require them.
 *
 * Root cause this guards: NSIS cuts a command string at 1024 characters. The old inline
 * "detect update" PowerShell was longer, got cut mid-expression, failed to parse, and every update
 * was treated as a fresh install. That ran the account step with no username and showed
 * "Username is required".
 */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const nsi = fs.readFileSync(path.join(here, "drivebay.nsi"), "utf8");
const fn = (name) => {
  const start = nsi.indexOf(`Function ${name}`);
  return nsi.slice(start, nsi.indexOf("\nFunctionEnd", start));
};

test("DetectUpdate runs a script file, with no inline command that NSIS would cut at 1024 characters", () => {
  const detect = fn("DetectUpdate");
  assert.match(detect, /File "\/oname=\$PLUGINSDIR\\detect-update\.ps1" "windows\\detect-update\.ps1"/);
  assert.match(detect, /-File "\$PLUGINSDIR\\detect-update\.ps1"/);
  for (const line of detect.split("\n")) {
    if (line.includes("nsExec::")) assert.ok(line.length < 400, `inline command too long (${line.length})`);
  }
  assert.ok(fs.existsSync(path.join(here, "windows", "detect-update.ps1")));
});

test("an update skips the account step and starts the server; a fresh install still asks for the account", () => {
  const section = nsi.slice(nsi.indexOf('Section "Install"'));
  const skip = section.indexOf("Goto update_files_done");
  const write = section.indexOf('!insertmacro WriteUtf16 "$TEMP\\drivebay-pending-user.txt"');
  assert.ok(skip > 0 && write > skip, "the update branch jumps past the account write");
  assert.ok(section.indexOf("migrate_port_keep:") < write);
  // The update branch starts the tray and checks health.
  assert.match(section, /\$\{If\} \$Update == "1"\s+DetailPrint "Starting Drivebay\."\s+ExecShell "" "\$INSTDIR\\DrivebayTray\.exe"/);
  // A fresh install still requires a valid username and password.
  assert.match(nsi, /Function AccountPageLeave[\s\S]*?UsernameOk/);
  const setup = fs.readFileSync(path.join(here, "windows", "write-setup.ps1"), "utf8");
  assert.match(setup, /throw "Username is required\."/);
  assert.match(setup, /throw "Password must be at least 8 characters\."/);
});

test("installer message boxes that can appear on an update are skipped when silent", () => {
  assert.match(nsi, /could not be saved[^\n]*\/SD IDOK/);
  assert.match(nsi, /did not answer on port[^\n]*\/SD IDOK/);
});

const pwsh = spawnSync("pwsh", ["-NoProfile", "-Command", "exit 0"], { encoding: "utf8" });
const havePwsh = !pwsh.error && pwsh.status === 0;

function detect(files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "dbay-detect-"));
  const temp = fs.mkdtempSync(path.join(os.tmpdir(), "dbay-detect-tmp-"));
  for (const [name, content] of Object.entries(files)) {
    const target = path.join(root, name);
    fs.mkdirSync(path.dirname(target), { recursive: true });
    fs.writeFileSync(target, content);
  }
  const result = spawnSync("pwsh", ["-NoProfile", "-NonInteractive", "-File", path.join(here, "windows", "detect-update.ps1"), "-Root", root], {
    encoding: "utf8",
    env: { ...process.env, TMPDIR: temp, TEMP: temp, TMP: temp },
  });
  const portFile = path.join(temp, "drivebay-update-port.txt");
  return { code: result.status, port: fs.existsSync(portFile) ? fs.readFileSync(portFile, "utf8") : null, stderr: result.stderr };
}

test("detect-update.ps1 reads the mode and port from config.json", { skip: !havePwsh && "pwsh is not installed" }, () => {
  assert.deepEqual(pick(detect({ "config.json": '{"port":8766,"version":"3.38.1","mode":"tailscale"}' })), { code: 2, port: "8766" });
  assert.deepEqual(pick(detect({ "config.json": '{"port":9000,"mode":"both"}' })), { code: 4, port: "9000" });
  assert.deepEqual(pick(detect({ "config.json": '{"port":"8765","mode":"regular"}' })), { code: 3, port: "8765" });
});

test("detect-update.ps1 treats an empty folder as a fresh install", { skip: !havePwsh && "pwsh is not installed" }, () => {
  assert.deepEqual(pick(detect({})), { code: 0, port: null });
  assert.deepEqual(pick(detect({ "config.json": '{"port":80,"mode":"tailscale"}' })), { code: 0, port: null }, "port below 1024 is not usable");
  assert.deepEqual(pick(detect({ "drivebay.port": "8765" })), { code: 0, port: null }, "a port file alone is not an account");
});

test("detect-update.ps1 still sees an existing account when config.json is missing", { skip: !havePwsh && "pwsh is not installed" }, () => {
  assert.deepEqual(pick(detect({ "drivebay.port": "8770", "auth.secret": "x" })), { code: 3, port: "8770" });
  assert.deepEqual(pick(detect({ "drivebay.port": "8771", "data/PG_VERSION": "16" })), { code: 3, port: "8771" });
});

function pick({ code, port }) {
  return { code, port };
}

test("the update records its version through a script, not an unquoted number on a command line", () => {
  assert.doesNotMatch(nsi, /\[string\]\$\{VERSION\}/);
  assert.match(nsi, /set-config-version\.ps1" -Version "\$\{VERSION\}"/);
  assert.ok(fs.existsSync(path.join(here, "windows", "set-config-version.ps1")));
});

test("set-config-version.ps1 changes only the version", { skip: !havePwsh && "pwsh is not installed" }, () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "dbay-ver-"));
  fs.writeFileSync(path.join(root, "config.json"), '{"port":8766,"version":"","mode":"both","note":"keep-me"}');
  const run = spawnSync("pwsh", ["-NoProfile", "-NonInteractive", "-File", path.join(here, "windows", "set-config-version.ps1"), "-Version", "3.39.0", "-Root", root], { encoding: "utf8" });
  assert.equal(run.status, 0, run.stderr);
  assert.deepEqual(JSON.parse(fs.readFileSync(path.join(root, "config.json"), "utf8")), { port: 8766, version: "3.39.0", mode: "both", note: "keep-me" });
  fs.writeFileSync(path.join(root, "config.json"), '{"port":8766,"mode":"tailscale"}');
  spawnSync("pwsh", ["-NoProfile", "-NonInteractive", "-File", path.join(here, "windows", "set-config-version.ps1"), "-Version", "3.39.0", "-Root", root]);
  assert.equal(JSON.parse(fs.readFileSync(path.join(root, "config.json"), "utf8")).version, "3.39.0");
  const empty = fs.mkdtempSync(path.join(os.tmpdir(), "dbay-ver-"));
  assert.equal(spawnSync("pwsh", ["-NoProfile", "-NonInteractive", "-File", path.join(here, "windows", "set-config-version.ps1"), "-Version", "3.39.0", "-Root", empty]).status, 0, "no config is not an error");
});

test("the installer's free-port search and router lookup are script files", () => {
  const suggest = fn("SuggestFreePort");
  assert.match(suggest, /File "\/oname=\$PLUGINSDIR\\suggest-port\.ps1" "windows\\suggest-port\.ps1"/);
  assert.match(suggest, /-File "\$PLUGINSDIR\\suggest-port\.ps1"/);
  const router = fn("CollectRouterAddresses");
  assert.match(router, /File "\/oname=\$PLUGINSDIR\\router-addresses\.ps1" "windows\\router-addresses\.ps1"/);
  assert.match(router, /-File "\$PLUGINSDIR\\router-addresses\.ps1"/);
  // The saved port is still kept before any scan runs.
  assert.ok(suggest.indexOf("drivebay.port") < suggest.indexOf("suggest-port.ps1"));
});

import net from "node:net";

function listen(port) {
  return new Promise((resolve, reject) => {
    const server = net.createServer();
    server.once("error", reject);
    server.listen(port, "0.0.0.0", () => resolve(server));
  });
}

function runScript(name, args) {
  const out = path.join(fs.mkdtempSync(path.join(os.tmpdir(), "dbay-script-")), "out.txt");
  const result = spawnSync("pwsh", ["-NoProfile", "-NonInteractive", "-File", path.join(here, "windows", name), ...args, "-OutFile", out], { encoding: "utf8" });
  return { status: result.status, stderr: result.stderr, text: fs.existsSync(out) ? fs.readFileSync(out, "utf8") : null };
}

test("suggest-port.ps1 returns the first free port and skips busy ones", { skip: !havePwsh && "pwsh is not installed" }, async () => {
  const probe = await listen(0);
  const base = probe.address().port;
  probe.close();
  const free = runScript("suggest-port.ps1", ["-First", String(base), "-Second", "18080"]);
  assert.equal(free.status, 0, free.stderr);
  assert.equal(free.text, String(base));
  const busy = await listen(base);
  try {
    const next = runScript("suggest-port.ps1", ["-First", String(base), "-Second", "18080"]);
    assert.equal(next.status, 0, next.stderr);
    assert.ok(Number(next.text) > base && Number(next.text) <= base + 128, next.text);
  } finally {
    busy.close();
  }
});

test("suggest-port.ps1 never answers inside Pinokio's 42000-42999 range and falls back", { skip: !havePwsh && "pwsh is not installed" }, () => {
  const inRange = runScript("suggest-port.ps1", ["-First", "42000", "-Second", "42010"]);
  assert.equal(inRange.status, 0);
  const port = Number(inRange.text);
  assert.ok(port >= 1024 && !(port >= 42000 && port <= 42999), inRange.text);
  assert.equal(port, 8765, "both ranges skipped, so the default is used");
});

test("router-addresses.ps1 writes a local IPv4 line and a public IP line", { skip: !havePwsh && "pwsh is not installed" }, () => {
  const out = runScript("router-addresses.ps1", ["-SkipPublic"]);
  assert.equal(out.status, 0, out.stderr);
  const lines = out.text.split("\n");
  assert.equal(lines.length, 2, JSON.stringify(out.text));
  assert.ok(lines[0] === "" || /^\d{1,3}(\.\d{1,3}){3}$/.test(lines[0]), lines[0]);
  assert.notEqual(lines[0], "127.0.0.1");
  assert.ok(!lines[0].startsWith("169.254."));
  assert.equal(lines[1], "", "no public lookup when skipped");
});
