import { isAndroidUserAgent } from "@/lib/files/client-surface.mjs";
import { isLoopbackAddress } from "@/lib/files/loopback.mjs";
import { resolveDataDir } from "@/lib/files/settings.server";

export function remoteDesktopDataDir(): string {
  return resolveDataDir();
}

export function bearerFromHeaders(headers: Headers): string | null {
  const raw = headers.get("authorization") || "";
  const match = raw.match(/^Bearer\s+(\S+)/i);
  return match ? match[1] : null;
}

export async function sessionUserIdFromHeaders(headers: Headers): Promise<string | null> {
  const verify = await import("@/lib/auth/verify.server");
  if (!verify.authConfigured) return verify.DEV_USER_ID;
  const { auth } = await import("@/lib/auth/server");
  const session = await auth.api.getSession({ headers });
  return session?.user?.id ?? null;
}

export function headersFromNode(req: { headers: Record<string, string | string[] | undefined> }): Headers {
  const headers = new Headers();
  for (const [key, value] of Object.entries(req.headers)) {
    if (value === undefined) continue;
    if (Array.isArray(value)) {
      for (const item of value) headers.append(key, item);
    } else {
      headers.set(key, value);
    }
  }
  return headers;
}

export function nodeRemoteAddress(req: { socket?: { remoteAddress?: string | null } }): string {
  return String(req.socket?.remoteAddress || "");
}

export function isPcAdminAddress(address: string, userAgent: string | null): boolean {
  return isLoopbackAddress(address) && !isAndroidUserAgent(userAgent);
}
