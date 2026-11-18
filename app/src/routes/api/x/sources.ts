import { createFileRoute } from "@tanstack/react-router";
import { explorerGuard, jsonResponse, listSources, selfPolicy } from "@/lib/files/explorer.server";

export const Route = createFileRoute("/api/x/sources")({
  server: {
    handlers: {
      GET: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        try {
          const sources = await listSources(guard.peers);
          return jsonResponse({ ok: true, sources, policy: await selfPolicy(), peersAllowed: guard.peers });
        } catch (err) {
          return jsonResponse({ ok: false, message: err instanceof Error ? err.message : "Could not list machines." }, 500);
        }
      },
    },
  },
});
