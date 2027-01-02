import { createFileRoute } from "@tanstack/react-router";
import { baseName, describeFailure } from "@/lib/files/explorer-dav.mjs";
import { explorerGuard, getDriver, tryRequest } from "@/lib/files/explorer.server";
import { mimeForName as mimeForFilename } from "@/lib/files/linked-dav.mjs";

function disposition(name: string, inline: boolean): string {
  const safe = name.replace(/["\\\r\n]/g, "_");
  const encoded = encodeURIComponent(name).replace(/['()]/g, escape);
  return `${inline ? "inline" : "attachment"}; filename="${safe}"; filename*=UTF-8''${encoded}`;
}

async function handle(request: Request): Promise<Response> {
  const guard = await explorerGuard(request);
  if (guard instanceof Response) return guard;
  const url = new URL(request.url);
  const path = url.searchParams.get("path");
  if (!path) return new Response("Missing path", { status: 400 });
  const driver = await getDriver(url.searchParams.get("src") || "self", guard.peers);
  if (!driver) return new Response("That machine is not linked on this computer.", { status: 404 });
  const method = request.method === "HEAD" ? "HEAD" : request.method;
  const headers: Record<string, string> = {};
  for (const key of ["range", "if-range", "content-type"]) {
    const value = request.headers.get(key);
    if (value) headers[key] = value;
  }
  if (method === "PUT") {
    const length = request.headers.get("content-length");
    if (length) headers["content-length"] = length;
    headers.overwrite = url.searchParams.get("overwrite") === "1" ? "T" : "F";
    const res = await tryRequest(driver, "PUT", path, { headers, body: request.body, timeoutMs: 60_000 });
    if (res.status === 201 || res.status === 204 || res.status === 200) return new Response(JSON.stringify({ ok: true }), { status: 200, headers: { "content-type": "application/json" } });
    const info = describeFailure(res.status, await res.text().catch(() => ""));
    return new Response(JSON.stringify({ ok: false, ...info }), { status: res.status === 504 || res.status < 400 ? 502 : res.status, headers: { "content-type": "application/json" } });
  }
  if (method !== "GET" && method !== "HEAD") return new Response("Method not allowed", { status: 405 });
  const res = await tryRequest(driver, method, path, { headers, timeoutMs: 20_000 });
  if (res.status >= 400 && res.status !== 416) {
    const info = describeFailure(res.status, await res.text().catch(() => ""));
    return new Response(info.message, { status: res.status === 504 ? 502 : res.status });
  }
  const out = new Headers();
  for (const key of ["content-length", "content-range", "accept-ranges", "last-modified", "etag"]) {
    const value = res.headers.get(key);
    if (value) out.set(key, value);
  }
  const name = baseName(path);
  let mime = mimeForFilename(name);
  // A previewed page must never run as part of this app, so web documents show as plain text.
  if (/^(text\/html|application\/xhtml|image\/svg|text\/xml|application\/xml|text\/javascript|application\/javascript)/i.test(mime)) mime = "text/plain; charset=utf-8";
  out.set("content-type", mime);
  out.set("content-disposition", disposition(name, url.searchParams.get("dl") !== "1"));
  out.set("accept-ranges", "bytes");
  out.set("x-content-type-options", "nosniff");
  out.set("cache-control", "no-store");
  return new Response(method === "HEAD" ? null : res.body, { status: res.status, headers: out });
}

export const Route = createFileRoute("/api/x/file")({
  server: {
    handlers: {
      GET: ({ request }) => handle(request),
      HEAD: ({ request }) => handle(request),
      PUT: ({ request }) => handle(request),
    },
  },
});
