/**
 * NSIS cuts every string at 1024 characters (the default NSIS_MAX_STRLEN). A longer inline command
 * is silently truncated, fails to parse in PowerShell, and the installer carries on as if nothing
 * happened. That is how updates once looked like fresh installs. Long logic belongs in a .ps1 file
 * under installer/windows that the script extracts and runs with -File.
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const here = path.dirname(fileURLToPath(import.meta.url));
const NSIS_MAX = 1024;
// Variables such as $INSTDIR and $Port expand inside a string, so inline commands keep a margin.
const EXEC_BUDGET = 900;

/** Every quoted literal (single, double or backtick) on a line, and the line's number. Comments are skipped. */
export function longStrings(source) {
  const found = [];
  source.split(/\r?\n/).forEach((raw, index) => {
    const line = raw.trim();
    if (line.startsWith(";") || line.startsWith("#")) return;
    const exec = /^(nsExec::\w+|ExecWait|Exec|ExecShell|ExecShellWait)\b/.test(line);
    const pattern = /'([^']*)'|"((?:[^"]|\$\\")*)"|`([^`]*)`/g;
    let match;
    while ((match = pattern.exec(line))) {
      const text = match[1] ?? match[2] ?? match[3] ?? "";
      found.push({ line: index + 1, length: text.length, exec, text: text.slice(0, 60) });
    }
  });
  return found;
}

test("the guard itself flags a string over 1024 characters and an oversized inline command", () => {
  const long = `nsExec::ExecToStack 'powershell.exe -Command "${"x".repeat(1100)}"'\n`;
  assert.ok(longStrings(long).some((s) => s.length > NSIS_MAX));
  const medium = `nsExec::ExecToStack 'powershell.exe -Command "${"x".repeat(950)}"'\n`;
  assert.ok(longStrings(medium).some((s) => s.exec && s.length > EXEC_BUDGET));
  assert.deepEqual(longStrings("; a comment " + "x".repeat(2000)), []);
  assert.deepEqual(longStrings('MessageBox MB_OK "short"'), [{ line: 1, length: 5, exec: false, text: "short" }]);
});

test("no string in the Windows installer script is over the NSIS 1024 character limit", () => {
  const nsi = fs.readFileSync(path.join(here, "drivebay.nsi"), "utf8");
  const bad = longStrings(nsi).filter((s) => s.length > NSIS_MAX);
  assert.deepEqual(bad, [], `strings over ${NSIS_MAX}: ${JSON.stringify(bad)}`);
});

test("no inline installer command is close to the limit; long logic must live in installer/windows/*.ps1", () => {
  const nsi = fs.readFileSync(path.join(here, "drivebay.nsi"), "utf8");
  const bad = longStrings(nsi).filter((s) => s.exec && s.length > EXEC_BUDGET);
  assert.deepEqual(bad, [], `inline commands over ${EXEC_BUDGET}: ${JSON.stringify(bad)}`);
});

test("every script the installer extracts or runs exists", () => {
  const nsi = fs.readFileSync(path.join(here, "drivebay.nsi"), "utf8");
  const names = new Set([...nsi.matchAll(/windows\\([\w-]+\.ps1)/g)].map((m) => m[1]));
  assert.ok(names.size >= 8, `found ${names.size}`);
  for (const name of names) assert.ok(fs.existsSync(path.join(here, "windows", name)), name);
});

test("the CI workflow runs the NSIS limit guard", () => {
  const workflow = fs.readFileSync(path.join(here, "..", ".github", "workflows", "windows-installer.yml"), "utf8");
  assert.match(workflow, /installer\/nsis-limits\.test\.mjs/);
});
