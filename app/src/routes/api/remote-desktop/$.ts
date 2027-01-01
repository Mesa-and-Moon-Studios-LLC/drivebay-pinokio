import { createFileRoute } from "@tanstack/react-router";
import { isAndroidUserAgent } from "@/lib/files/client-surface.mjs";
import { handleRemoteDesktopHttp } from "@/lib/remote-desktop/http.mjs";
import {
  bearerFromHeaders,
  remoteDesktopDataDir,
  sessionUserIdFromHeaders,
} from "@/lib/remote-desktop/request-auth.server";

async function handle(request: Request): Promise<Response> {
  const host = await import("@/lib/files/host-request.server");
  const url = new URL(request.url);
  let body: unknown = null;
  if (request.method !== "GET" && request.method !== "HEAD") {
    try {
      body = await request.json();
    } catch {
      body = null;
    }
  }
  const sessionUserId = await sessionUserIdFromHeaders(request.headers);
  const result = await handleRemoteDesktopHttp({
    method: request.method,
    path: url.pathname,
    dataDir: remoteDesktopDataDir(),
    sessionUserId,
    bearer: bearerFromHeaders(request.headers),
    pcAdmin: host.isPcAdminRequest(),
    loopback: host.isLoopbackRequest(),
    androidApp: isAndroidUserAgent(request.headers.get("user-agent")),
    body,
  });
  return new Response(result.body, { status: result.status, headers: result.headers });
}

export const Route = createFileRoute("/api/remote-desktop/$")({
  server: {
    handlers: {
      GET: async ({ request }) => handle(request),
      POST: async ({ request }) => handle(request),
    },
  },
});
