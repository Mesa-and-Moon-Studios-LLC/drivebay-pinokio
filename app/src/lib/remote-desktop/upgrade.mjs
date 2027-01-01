/**
 * Authenticated WebSocket tunnel to the localhost RFB server.
 * Raw VNC never leaves 127.0.0.1.
 */
import {
  readRemoteDesktopFlagFile,
  remoteDesktopFlagPath,
} from "./flag.mjs";
import { gateRemoteDesktop, gateTunnelToken } from "./gate.mjs";
import {
  connectLocalRfb,
  ensureRfbServer,
  noteViewerClose,
  noteViewerOpen,
  touchRemoteDesktopSession,
} from "./runtime.mjs";
import { consumeRemoteDesktopToken, peekRemoteDesktopToken } from "./tokens.mjs";
import {
  decodeWebSocketFrames,
  encodeWebSocketFrame,
  rejectUpgrade,
  webSocketAccept,
} from "./websocket.mjs";

export function isRemoteDesktopUpgrade(url) {
  const path = String(url || "").split("?")[0];
  return path === "/api/remote-desktop/ws";
}

function queryToken(url) {
  try {
    return new URL(String(url), "http://drivebay.local").searchParams.get("token") || "";
  } catch {
    return "";
  }
}

/**
 * @param {import("node:http").IncomingMessage} req
 * @param {import("node:net").Socket} socket
 * @param {Buffer} head
 * @param {{
 *   dataDir: string,
 *   sessionUserId: string | null,
 *   bearer?: string | null,
 * }} auth
 */
export async function handleRemoteDesktopUpgrade(req, socket, head, auth) {
  if (auth.reach === "deny") {
    rejectUpgrade(socket, 403, "Public access is off");
    return;
  }
  const origin = String(req.headers.origin || "");
  const host = String(req.headers.host || "");
  if (origin && host) {
    try {
      if (new URL(origin).host !== host) {
        rejectUpgrade(socket, 403, "Forbidden");
        return;
      }
    } catch {
      rejectUpgrade(socket, 403, "Forbidden");
      return;
    }
  }
  const flag = readRemoteDesktopFlagFile(remoteDesktopFlagPath(auth.dataDir));
  const gate = gateRemoteDesktop({
    enabled: flag.enabled,
    sessionUserId: auth.sessionUserId,
    bearer: auth.bearer,
    purpose: "tunnel",
  });
  if (!gate.ok) {
    rejectUpgrade(socket, gate.status, gate.error);
    return;
  }
  const token = queryToken(req.url);
  const peeked = peekRemoteDesktopToken(token);
  const tokenGate = gateTunnelToken(peeked, auth.sessionUserId, Date.now());
  if (!tokenGate.ok) {
    rejectUpgrade(socket, tokenGate.status, tokenGate.error);
    return;
  }
  const consumed = consumeRemoteDesktopToken(token, auth.sessionUserId);
  if (!consumed) {
    rejectUpgrade(socket, 401, "Remote desktop token is missing or expired.");
    return;
  }
  const key = req.headers["sec-websocket-key"];
  if (!key || String(req.headers.upgrade || "").toLowerCase() !== "websocket") {
    rejectUpgrade(socket, 403, "Remote desktop needs a WebSocket.");
    return;
  }

  let rfb;
  try {
    rfb = await ensureRfbServer(auth.dataDir);
  } catch (err) {
    rejectUpgrade(socket, 403, err instanceof Error ? err.message : "Remote desktop is off.");
    return;
  }

  socket.write(
    "HTTP/1.1 101 Switching Protocols\r\n" +
      "Upgrade: websocket\r\n" +
      "Connection: Upgrade\r\n" +
      `Sec-WebSocket-Accept: ${webSocketAccept(key)}\r\n` +
      "\r\n",
  );

  const local = connectLocalRfb(rfb.port);
  noteViewerOpen();
  let closed = false;
  const closeBoth = () => {
    if (closed) return;
    closed = true;
    noteViewerClose();
    try {
      local.destroy();
    } catch {
      /* ignore */
    }
    try {
      socket.destroy();
    } catch {
      /* ignore */
    }
  };

  local.on("error", closeBoth);
  socket.on("error", closeBoth);
  local.on("close", closeBoth);
  socket.on("close", closeBoth);

  local.on("data", (chunk) => {
    touchRemoteDesktopSession();
    if (!socket.destroyed) socket.write(encodeWebSocketFrame(2, chunk));
  });

  let pending = Buffer.from(head || []);
  socket.on("data", (chunk) => {
    touchRemoteDesktopSession();
    pending = Buffer.concat([pending, chunk]);
    let decoded;
    try {
      decoded = decodeWebSocketFrames(pending);
    } catch {
      closeBoth();
      return;
    }
    pending = decoded.rest;
    for (const frame of decoded.frames) {
      if (!frame.masked) {
        closeBoth();
        return;
      }
      if (frame.opcode === 8) {
        closeBoth();
        return;
      }
      if (frame.opcode === 9) {
        socket.write(encodeWebSocketFrame(10, frame.payload));
        continue;
      }
      if (frame.opcode === 1 || frame.opcode === 2) {
        if (!local.destroyed) local.write(frame.payload);
      }
    }
  });
}
