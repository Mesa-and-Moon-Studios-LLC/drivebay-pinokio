/**
 * Localhost-only RFB 3.8 server. Drivebay's authenticated tunnel is the only client.
 * Raw encoding, 32-bit BGRA, security type None — the network never sees this socket.
 */
import { createServer } from "node:net";
import { captureScreen } from "./capture.mjs";
import { injectKey, injectPointer } from "./input.mjs";

const NAME = "Drivebay";

function pixelFormat() {
  const buf = Buffer.alloc(16);
  buf[0] = 32;
  buf[1] = 24;
  buf[2] = 0;
  buf[3] = 1;
  buf.writeUInt16BE(255, 4);
  buf.writeUInt16BE(255, 6);
  buf.writeUInt16BE(255, 8);
  buf[10] = 16;
  buf[11] = 8;
  buf[12] = 0;
  return buf;
}

function serverInit(width, height) {
  const name = Buffer.from(NAME, "utf8");
  const buf = Buffer.alloc(24 + name.length);
  buf.writeUInt16BE(width, 0);
  buf.writeUInt16BE(height, 2);
  pixelFormat().copy(buf, 4);
  buf.writeUInt32BE(name.length, 20);
  name.copy(buf, 24);
  return buf;
}

function framebufferUpdate(frame) {
  const header = Buffer.alloc(16);
  header[0] = 0;
  header[1] = 0;
  header.writeUInt16BE(1, 2);
  header.writeUInt16BE(0, 4);
  header.writeUInt16BE(0, 6);
  header.writeUInt16BE(frame.width, 8);
  header.writeUInt16BE(frame.height, 10);
  header.writeInt32BE(0, 12);
  return Buffer.concat([header, frame.pixels]);
}

/**
 * @param {{
 *   host?: string,
 *   port?: number,
 *   capture?: () => Promise<{ width: number, height: number, pixels: Buffer }>,
 *   pointer?: (x: number, y: number, buttons: number) => Promise<void> | void,
 *   key?: (keysym: number, down: boolean) => Promise<void> | void,
 * }} [options]
 */
export function startRfbServer(options = {}) {
  const host = options.host ?? "127.0.0.1";
  if (host !== "127.0.0.1" && host !== "::1") {
    return Promise.reject(new Error("Remote desktop RFB must bind to localhost."));
  }
  const capture = options.capture ?? captureScreen;
  const pointer = options.pointer ?? injectPointer;
  const key = options.key ?? injectKey;
  const sockets = new Set();

  const server = createServer((socket) => {
    sockets.add(socket);
    socket.setNoDelay(true);
    let buf = Buffer.alloc(0);
    let stage = "version";
    let frame = null;
    let sending = false;

    const send = (chunk) => {
      if (!socket.destroyed) socket.write(chunk);
    };

    const fail = () => {
      socket.destroy();
    };

    socket.write("RFB 003.008\n");

    const pump = async () => {
      while (buf.length) {
        if (stage === "version") {
          if (buf.length < 12) return;
          const version = buf.subarray(0, 12).toString("ascii");
          buf = buf.subarray(12);
          if (!version.startsWith("RFB 003.")) return fail();
          send(Buffer.from([1, 1]));
          stage = "security";
          continue;
        }
        if (stage === "security") {
          if (buf.length < 1) return;
          const chosen = buf[0];
          buf = buf.subarray(1);
          if (chosen !== 1) {
            const reason = Buffer.from("Drivebay RFB uses the authenticated tunnel.", "utf8");
            const msg = Buffer.alloc(8 + reason.length);
            msg.writeUInt32BE(1, 0);
            msg.writeUInt32BE(reason.length, 4);
            reason.copy(msg, 8);
            send(msg);
            return fail();
          }
          const ok = Buffer.alloc(4);
          send(ok);
          stage = "init";
          continue;
        }
        if (stage === "init") {
          if (buf.length < 1) return;
          buf = buf.subarray(1);
          frame = await capture();
          send(serverInit(frame.width, frame.height));
          stage = "ready";
          continue;
        }
        if (stage === "ready") {
          if (buf.length < 1) return;
          const type = buf[0];
          if (type === 0) {
            if (buf.length < 20) return;
            buf = buf.subarray(20);
            continue;
          }
          if (type === 2) {
            if (buf.length < 4) return;
            const count = buf.readUInt16BE(2);
            if (buf.length < 4 + count * 4) return;
            buf = buf.subarray(4 + count * 4);
            continue;
          }
          if (type === 3) {
            if (buf.length < 10) return;
            buf = buf.subarray(10);
            if (sending) continue;
            sending = true;
            try {
              frame = await capture();
              send(framebufferUpdate(frame));
            } catch {
              fail();
            } finally {
              sending = false;
            }
            continue;
          }
          if (type === 4) {
            if (buf.length < 8) return;
            const down = buf[1] !== 0;
            const keysym = buf.readUInt32BE(4);
            buf = buf.subarray(8);
            void key(keysym, down);
            continue;
          }
          if (type === 5) {
            if (buf.length < 6) return;
            const buttons = buf[1];
            const x = buf.readUInt16BE(2);
            const y = buf.readUInt16BE(4);
            buf = buf.subarray(6);
            void pointer(x, y, buttons);
            continue;
          }
          if (type === 6) {
            if (buf.length < 8) return;
            const length = buf.readUInt32BE(4);
            if (buf.length < 8 + length) return;
            buf = buf.subarray(8 + length);
            continue;
          }
          return fail();
        }
      }
    };

    socket.on("data", (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      void pump();
    });
    socket.on("close", () => sockets.delete(socket));
    socket.on("error", () => sockets.delete(socket));
  });

  return new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(options.port ?? 0, host, () => {
      const address = server.address();
      resolve({
        host,
        port: typeof address === "object" && address ? address.port : 0,
        close: () =>
          new Promise((done) => {
            for (const socket of sockets) socket.destroy();
            server.close(() => done());
          }),
      });
    });
  });
}
