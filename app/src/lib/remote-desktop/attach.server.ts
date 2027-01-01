import http from "node:http";
import type { IncomingMessage } from "node:http";
import type { Socket } from "node:net";
import { requestReach } from "@/lib/files/public-access.mjs";
import { readPublicAccess, readReachMode } from "@/lib/files/settings.server";
import { handleRemoteDesktopUpgrade, isRemoteDesktopUpgrade } from "./upgrade.mjs";
import {
  bearerFromHeaders,
  headersFromNode,
  nodeRemoteAddress,
  remoteDesktopDataDir,
  sessionUserIdFromHeaders,
} from "./request-auth.server";

export async function attachRemoteDesktopUpgrade(
  req: IncomingMessage,
  socket: Socket,
  head: Buffer,
): Promise<void> {
  const headers = headersFromNode(req);
  const sessionUserId = await sessionUserIdFromHeaders(headers);
  const reach = requestReach(readReachMode(), nodeRemoteAddress(req), readPublicAccess(), Date.now());
  await handleRemoteDesktopUpgrade(req, socket, head, {
    dataDir: remoteDesktopDataDir(),
    sessionUserId,
    bearer: bearerFromHeaders(headers),
    reach,
  });
}

function onUpgrade(req: IncomingMessage, socket: Socket, head: Buffer) {
  if (!isRemoteDesktopUpgrade(req.url)) return;
  void attachRemoteDesktopUpgrade(req, socket, head || Buffer.alloc(0));
}

export function attachRemoteDesktopServer(server: http.Server | null | undefined): void {
  if (!server) return;
  const tagged = server as http.Server & { __drivebayRemoteDesktopListen?: boolean };
  if (tagged.__drivebayRemoteDesktopListen) return;
  tagged.__drivebayRemoteDesktopListen = true;
  server.on("upgrade", onUpgrade);
}

export function installRemoteDesktopUpgradeHook(): void {
  const proto = http.Server.prototype as typeof http.Server.prototype & {
    __drivebayRemoteDesktop?: boolean;
    listen: (...args: unknown[]) => unknown;
  };
  if (proto.__drivebayRemoteDesktop) return;
  proto.__drivebayRemoteDesktop = true;

  // Node 22+ delivers Upgrade requests to the request handler unless an
  // 'upgrade' listener is present. Register one as each HTTP server starts.
  const originalListen = proto.listen;
  proto.listen = function patchedListen(this: http.Server, ...args: unknown[]) {
    attachRemoteDesktopServer(this);
    return originalListen.apply(this, args as never);
  };
}
