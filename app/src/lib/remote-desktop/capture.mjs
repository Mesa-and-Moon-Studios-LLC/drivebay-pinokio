/**
 * Screen capture for the optional remote desktop add-on.
 * Windows is first. Linux is used for this prototype host. macOS is a later path.
 */
import { spawn } from "node:child_process";
import { existsSync } from "node:fs";
import { callSessionHelper, readHelperInfo } from "./session-helper.mjs";

const MAX_WIDTH = 1600;

function even(n) {
  const v = Math.max(2, Math.floor(n));
  return v % 2 === 0 ? v : v - 1;
}

export function stubFrame(width = 640, height = 360, now = Date.now()) {
  const w = even(width);
  const h = even(height);
  const pixels = Buffer.alloc(w * h * 4);
  const t = Math.floor(now / 200);
  for (let y = 0; y < h; y += 1) {
    for (let x = 0; x < w; x += 1) {
      const i = (y * w + x) * 4;
      pixels[i] = (x + t) & 255;
      pixels[i + 1] = (y + t) & 255;
      pixels[i + 2] = 40;
      pixels[i + 3] = 255;
    }
  }
  return { width: w, height: h, pixels, stub: true };
}

function scaleToMax(width, height) {
  if (width <= MAX_WIDTH) return { width: even(width), height: even(height) };
  const nextW = even(MAX_WIDTH);
  const nextH = even(Math.round((height * nextW) / width));
  return { width: nextW, height: nextH };
}

function linuxDisplay() {
  return process.env.DISPLAY || ":0";
}

async function linuxSize() {
  const display = linuxDisplay();
  const text = await runCapture("xdpyinfo", ["-display", display], 4000);
  const match = String(text).match(/dimensions:\s+(\d+)x(\d+)/);
  if (!match) throw new Error("Could not read the Linux display size.");
  return scaleToMax(Number(match[1]), Number(match[2]));
}

function runCapture(cmd, args, timeoutMs) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, { stdio: ["ignore", "pipe", "pipe"] });
    const chunks = [];
    const err = [];
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(`${cmd} timed out`));
    }, timeoutMs);
    child.stdout.on("data", (chunk) => chunks.push(chunk));
    child.stderr.on("data", (chunk) => err.push(chunk));
    child.on("error", (error) => {
      clearTimeout(timer);
      reject(error);
    });
    child.on("close", (code) => {
      clearTimeout(timer);
      if (code !== 0) reject(new Error(Buffer.concat(err).toString("utf8") || `${cmd} failed`));
      else resolve(Buffer.concat(chunks));
    });
  });
}

async function captureLinux() {
  const size = await linuxSize();
  const display = linuxDisplay();
  const raw = await runCapture(
    "ffmpeg",
    [
      "-hide_banner",
      "-loglevel",
      "error",
      "-f",
      "x11grab",
      "-video_size",
      `${size.width}x${size.height}`,
      "-i",
      display,
      "-frames:v",
      "1",
      "-f",
      "rawvideo",
      "-pix_fmt",
      "bgra",
      "pipe:1",
    ],
    8000,
  );
  if (raw.length < size.width * size.height * 4) {
    throw new Error("Linux screen capture returned a short frame.");
  }
  return { width: size.width, height: size.height, pixels: raw.subarray(0, size.width * size.height * 4), stub: false };
}

async function captureWindowsHelper() {
  const reply = await callSessionHelper("capture");
  const width = Number(reply.json.width);
  const height = Number(reply.json.height);
  const pixels = reply.payload;
  if (width < 2 || height < 2 || pixels.length < width * height * 4) {
    throw new Error("Windows session helper returned a short frame.");
  }
  return {
    width,
    height,
    pixels: pixels.subarray(0, width * height * 4),
    stub: false,
    session: Number(reply.json.session),
    source: "session-helper",
  };
}

async function captureWindows() {
  const script = `
Add-Type -AssemblyName System.Windows.Forms,System.Drawing
$b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds
$bmp = New-Object System.Drawing.Bitmap $b.Width, $b.Height
$g = [System.Drawing.Graphics]::FromImage($bmp)
$g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size)
$rect = New-Object System.Drawing.Rectangle 0, 0, $bmp.Width, $bmp.Height
$data = $bmp.LockBits($rect, [System.Drawing.Imaging.ImageLockMode]::ReadOnly, [System.Drawing.Imaging.PixelFormat]::Format32bppArgb)
$bytes = New-Object byte[] ($data.Stride * $bmp.Height)
[System.Runtime.InteropServices.Marshal]::Copy($data.Scan0, $bytes, 0, $bytes.Length)
$bmp.UnlockBits($data)
$g.Dispose(); $bmp.Dispose()
$ms = New-Object System.IO.MemoryStream
$bw = New-Object System.IO.BinaryWriter $ms
$bw.Write([int]$b.Width); $bw.Write([int]$b.Height); $bw.Write($bytes)
$bw.Flush()
[Console]::OpenStandardOutput().Write($ms.ToArray(), 0, [int]$ms.Length)
`;
  const raw = await runCapture("powershell.exe", ["-NoProfile", "-STA", "-Command", script], 12000);
  if (raw.length < 8) throw new Error("Windows screen capture failed.");
  const width = raw.readInt32LE(0);
  const height = raw.readInt32LE(4);
  const pixels = raw.subarray(8);
  if (width < 2 || height < 2 || pixels.length < width * height * 4) {
    throw new Error("Windows screen capture returned a short frame.");
  }
  return { width, height, pixels: pixels.subarray(0, width * height * 4), stub: false };
}

async function captureMac() {
  const tmp = `/tmp/drivebay-remote-${process.pid}.bmp`;
  await runCapture("screencapture", ["-x", "-t", "bmp", tmp], 8000);
  const { readFileSync, unlinkSync } = await import("node:fs");
  const bmp = readFileSync(tmp);
  try {
    unlinkSync(tmp);
  } catch {
    /* ignore */
  }
  if (bmp.length < 54 || bmp.toString("ascii", 0, 2) !== "BM") {
    throw new Error("macOS screen capture failed.");
  }
  const width = bmp.readInt32LE(18);
  const height = Math.abs(bmp.readInt32LE(22));
  const offset = bmp.readUInt32LE(10);
  const bpp = bmp.readUInt16LE(28);
  if (bpp !== 24 && bpp !== 32) throw new Error("macOS capture needs a 24-bit or 32-bit bitmap.");
  const rowSize = Math.floor((bpp * width + 31) / 32) * 4;
  const pixels = Buffer.alloc(width * height * 4);
  const bottomUp = bmp.readInt32LE(22) > 0;
  for (let y = 0; y < height; y += 1) {
    const srcY = bottomUp ? height - 1 - y : y;
    for (let x = 0; x < width; x += 1) {
      const si = offset + srcY * rowSize + x * (bpp / 8);
      const di = (y * width + x) * 4;
      pixels[di] = bmp[si];
      pixels[di + 1] = bmp[si + 1];
      pixels[di + 2] = bmp[si + 2];
      pixels[di + 3] = 255;
    }
  }
  return { width, height, pixels, stub: false };
}

export async function captureScreen() {
  if (process.env.DRIVEBAY_REMOTE_CAPTURE === "stub") return stubFrame();
  try {
    if (process.platform === "win32") {
      if (readHelperInfo()) return await captureWindowsHelper();
      return await captureWindows();
    }
    if (process.platform === "darwin") return await captureMac();
    if (existsSync("/usr/bin/ffmpeg") || existsSync("/usr/local/bin/ffmpeg")) return await captureLinux();
  } catch (err) {
    if (process.platform === "win32" || process.env.DRIVEBAY_REMOTE_CAPTURE === "strict") throw err;
  }
  return stubFrame();
}
