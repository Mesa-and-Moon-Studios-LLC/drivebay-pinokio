/**
 * Minimal WebSocket framing for the authenticated RFB tunnel.
 * Client frames must be masked. Server frames are unmasked.
 */
import { createHash } from "node:crypto";

const MAGIC = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

export function webSocketAccept(key) {
  return createHash("sha1").update(String(key) + MAGIC).digest("base64");
}

export function encodeWebSocketFrame(opcode, payload) {
  const data = Buffer.isBuffer(payload) ? payload : Buffer.from(payload ?? []);
  const len = data.length;
  let header;
  if (len < 126) {
    header = Buffer.alloc(2);
    header[1] = len;
  } else if (len < 65536) {
    header = Buffer.alloc(4);
    header[1] = 126;
    header.writeUInt16BE(len, 2);
  } else {
    header = Buffer.alloc(10);
    header[1] = 127;
    header.writeUInt32BE(0, 2);
    header.writeUInt32BE(len, 6);
  }
  header[0] = 0x80 | (opcode & 0x0f);
  return Buffer.concat([header, data]);
}

export function decodeWebSocketFrames(buffer) {
  const frames = [];
  let offset = 0;
  while (offset + 2 <= buffer.length) {
    const b0 = buffer[offset];
    const b1 = buffer[offset + 1];
    const opcode = b0 & 0x0f;
    const masked = (b1 & 0x80) !== 0;
    let len = b1 & 0x7f;
    let header = 2;
    if (len === 126) {
      if (offset + 4 > buffer.length) break;
      len = buffer.readUInt16BE(offset + 2);
      header = 4;
    } else if (len === 127) {
      if (offset + 10 > buffer.length) break;
      const high = buffer.readUInt32BE(offset + 2);
      const low = buffer.readUInt32BE(offset + 6);
      if (high !== 0) throw new Error("WebSocket frame is too large.");
      len = low;
      header = 10;
    }
    const maskLen = masked ? 4 : 0;
    if (offset + header + maskLen + len > buffer.length) break;
    let payload = buffer.subarray(offset + header + maskLen, offset + header + maskLen + len);
    if (masked) {
      const mask = buffer.subarray(offset + header, offset + header + 4);
      const copy = Buffer.alloc(len);
      for (let i = 0; i < len; i += 1) copy[i] = payload[i] ^ mask[i % 4];
      payload = copy;
    }
    frames.push({ opcode, payload, masked });
    offset += header + maskLen + len;
  }
  return { frames, rest: buffer.subarray(offset) };
}

export function rejectUpgrade(socket, status, message) {
  const body = String(message || "Forbidden");
  socket.write(
    `HTTP/1.1 ${status} ${status === 401 ? "Unauthorized" : "Forbidden"}\r\n` +
      "Connection: close\r\n" +
      "Content-Type: text/plain; charset=utf-8\r\n" +
      `Content-Length: ${Buffer.byteLength(body)}\r\n` +
      "Cache-Control: no-store\r\n" +
      "\r\n" +
      body,
  );
  socket.destroy();
}
