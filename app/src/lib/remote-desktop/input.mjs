/**
 * Pointer and keyboard injection for the optional remote desktop add-on.
 */
import { spawn } from "node:child_process";
import { callSessionHelper, readHelperInfo } from "./session-helper.mjs";

const KEYSYMS = {
  0xff08: "BackSpace",
  0xff09: "Tab",
  0xff0d: "Return",
  0xff1b: "Escape",
  0xff50: "Home",
  0xff51: "Left",
  0xff52: "Up",
  0xff53: "Right",
  0xff54: "Down",
  0xff55: "Prior",
  0xff56: "Next",
  0xff57: "End",
  0xff63: "Insert",
  0xffff: "Delete",
  0xffe1: "Shift_L",
  0xffe2: "Shift_R",
  0xffe3: "Control_L",
  0xffe4: "Control_R",
  0xffe9: "Alt_L",
  0xffea: "Alt_R",
  0xffeb: "Super_L",
  0xffec: "Super_R",
  0xffbe: "F1",
  0xffbf: "F2",
  0xffc0: "F3",
  0xffc1: "F4",
  0xffc2: "F5",
  0xffc3: "F6",
  0xffc4: "F7",
  0xffc5: "F8",
  0xffc6: "F9",
  0xffc7: "F10",
  0xffc8: "F11",
  0xffc9: "F12",
};

function run(cmd, args) {
  return new Promise((resolve) => {
    const child = spawn(cmd, args, { stdio: "ignore" });
    child.on("error", () => resolve());
    child.on("close", () => resolve());
  });
}

function linuxKey(keysym) {
  if (KEYSYMS[keysym]) return KEYSYMS[keysym];
  if (keysym >= 0x20 && keysym <= 0x7e) return String.fromCharCode(keysym);
  return null;
}

let lastButtons = 0;

export async function injectPointer(x, y, buttons) {
  if (process.env.DRIVEBAY_REMOTE_CAPTURE === "stub") return;
  const px = Math.max(0, Math.round(x));
  const py = Math.max(0, Math.round(y));
  if (process.platform === "linux") {
    await run("xdotool", ["mousemove", "--sync", String(px), String(py)]);
    const changed = lastButtons ^ buttons;
    if (changed & 1) await run("xdotool", [buttons & 1 ? "mousedown" : "mouseup", "1"]);
    if (changed & 2) await run("xdotool", [buttons & 2 ? "mousedown" : "mouseup", "2"]);
    if (changed & 4) await run("xdotool", [buttons & 4 ? "mousedown" : "mouseup", "3"]);
    if (buttons & 8) await run("xdotool", ["click", "4"]);
    if (buttons & 16) await run("xdotool", ["click", "5"]);
    lastButtons = buttons & 7;
    return;
  }
  if (process.platform === "win32" && readHelperInfo()) {
    await callSessionHelper("pointer", { x: px, y: py, buttons, last: lastButtons });
    lastButtons = buttons & 7;
    return;
  }
  if (process.platform === "win32") {
    const flags = [];
    const changed = lastButtons ^ buttons;
    if (changed & 1) flags.push(buttons & 1 ? 0x0002 : 0x0004);
    if (changed & 2) flags.push(buttons & 2 ? 0x0020 : 0x0040);
    if (changed & 4) flags.push(buttons & 4 ? 0x0008 : 0x0010);
    if (buttons & 8) flags.push(0x0800);
    const script = `
Add-Type @"
using System;
using System.Runtime.InteropServices;
public class DrivebayInput {
  [DllImport("user32.dll")] public static extern bool SetCursorPos(int X, int Y);
  [DllImport("user32.dll")] public static extern void mouse_event(int dwFlags, int dx, int dy, int dwData, int dwExtraInfo);
}
"@
[DrivebayInput]::SetCursorPos(${px}, ${py}) | Out-Null
${flags.map((flag) => `[DrivebayInput]::mouse_event(${flag}, 0, 0, ${flag === 0x0800 ? 120 : 0}, 0)`).join("\n")}
`;
    await run("powershell.exe", ["-NoProfile", "-Command", script]);
    lastButtons = buttons & 7;
  }
}

export async function injectKey(keysym, down) {
  if (process.env.DRIVEBAY_REMOTE_CAPTURE === "stub") return;
  if (process.platform === "linux") {
    const name = linuxKey(keysym);
    if (!name) return;
    if (name.length === 1) {
      if (down) await run("xdotool", ["type", "--clearmodifiers", "--", name]);
      return;
    }
    await run("xdotool", [down ? "keydown" : "keyup", name]);
    return;
  }
  if (process.platform === "win32" && readHelperInfo()) {
    await callSessionHelper("key", { keysym, down: down ? 1 : 0 });
    return;
  }
  if (process.platform === "win32" && down) {
    const name = linuxKey(keysym);
    if (!name) return;
    const send = name.length === 1 ? name.replace(/[+^%~()]/g, "{$&}") : `{${name.toUpperCase()}}`;
    await run("powershell.exe", [
      "-NoProfile",
      "-Command",
      `Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait('${send.replace(/'/g, "''")}')`,
    ]);
  }
}
