/**
 * Talks to the tray helper that runs in the signed-in Windows session.
 * The Drivebay service can be LocalSystem in session 0, where CopyFromScreen
 * does not see the user's desktop. The helper listens on 127.0.0.1 only and
 * requires the secret written to data/remote-desktop-helper.json.
 */
import { readFileSync } from "node:fs";
import { connect } from "node:net";
import { resolve } from "node:path";

function dataDir() {
  const fromEnv = process.env.DRIVEBAY_DATA_DIR?.trim();
  if (fromEnv) return resolve(fromEnv);
  return resolve(process.cwd(), "data");
}

export function helperInfoPath() {
  return resolve(dataDir(), "remote-desktop-helper.json");
}

export function readHelperInfo() {
  try {
    const raw = JSON.parse(readFileSync(helperInfoPath(), "utf8"));
    const port = Number(raw?.port);
    const token = typeof raw?.token === "string" ? raw.token : "";
    if (!Number.isInteger(port) || port < 1 || port > 65535 || token.length < 16) return null;
    return { port, token, session: Number(raw?.session) };
  } catch {
    return null;
  }
}

function readExact(socket, count) {
  return new Promise((resolvePromise, reject) => {
    const chunks = [];
    let got = 0;
    const onData = (chunk) => {
      chunks.push(chunk);
      got += chunk.length;
      if (got >= count) {
        socket.off("data", onData);
        socket.off("error", onError);
        socket.off("close", onClose);
        const all = Buffer.concat(chunks);
        if (all.length > count) socket.unshift(all.subarray(count));
        resolvePromise(all.subarray(0, count));
      }
    };
    const onError = (err) => reject(err);
    const onClose = () => reject(new Error("Remote desktop helper closed the connection."));
    socket.on("data", onData);
    socket.on("error", onError);
    socket.on("close", onClose);
  });
}

export function callSessionHelper(op, fields = {}, timeoutMs = 12000) {
  const info = readHelperInfo();
  if (!info) return Promise.reject(new Error("Remote desktop session helper is not running."));
  return new Promise((resolvePromise, reject) => {
    const socket = connect({ host: "127.0.0.1", port: info.port });
    let settled = false;
    const finish = (err, value) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      socket.destroy();
      if (err) reject(err);
      else resolvePromise(value);
    };
    const timer = setTimeout(() => finish(new Error("Remote desktop session helper timed out.")), timeoutMs);
    socket.on("error", (err) => finish(err));
    socket.on("connect", () => {
      const body = Buffer.from(JSON.stringify({ token: info.token, op, ...fields }), "utf8");
      const header = Buffer.alloc(4);
      header.writeInt32LE(body.length, 0);
      socket.write(Buffer.concat([header, body]));
      void (async () => {
        try {
          const lenBuf = await readExact(socket, 4);
          const len = lenBuf.readInt32LE(0);
          if (len < 2 || len > 65536) throw new Error("Remote desktop helper sent a bad reply.");
          const json = JSON.parse((await readExact(socket, len)).toString("utf8"));
          if (!json || json.ok !== true) throw new Error(json?.error || "Remote desktop helper refused the request.");
          let payload = Buffer.alloc(0);
          const bytes = Number(json.bytes) || 0;
          if (bytes > 0) {
            if (bytes > 80 * 1024 * 1024) throw new Error("Remote desktop helper frame is too large.");
            payload = await readExact(socket, bytes);
          }
          finish(null, { json, payload, session: Number(json.session) });
        } catch (err) {
          finish(err);
        }
      })();
    });
  });
}
