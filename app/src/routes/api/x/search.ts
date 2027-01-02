import { createFileRoute } from "@tanstack/react-router";
import { explorerGuard, getDriver, jsonResponse, searchFolder } from "@/lib/files/explorer.server";

export const Route = createFileRoute("/api/x/search")({
  server: {
    handlers: {
      GET: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const url = new URL(request.url);
        const q = (url.searchParams.get("q") || "").trim();
        if (q.length < 1) return jsonResponse({ ok: true, hits: [], truncated: false });
        const driver = await getDriver(url.searchParams.get("src") || "self", guard.peers);
        if (!driver) return jsonResponse({ ok: false, code: "unknown", message: "That machine is not linked on this computer." }, 404);
        try {
          const result = await searchFolder(driver, url.searchParams.get("path") || "/", q);
          return jsonResponse({ ok: true, ...result });
        } catch {
          return jsonResponse({ ok: false, code: "error", message: "Search failed." });
        }
      },
    },
  },
});
