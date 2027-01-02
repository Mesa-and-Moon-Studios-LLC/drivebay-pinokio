import { createFileRoute } from "@tanstack/react-router";
import { z } from "zod";
import { cancelJob, explorerGuard, getJob, jsonResponse, startTransfer } from "@/lib/files/explorer.server";

const body = z.object({
  items: z.array(z.object({ src: z.string().min(1).max(64), path: z.string().min(1).max(4000) })).min(1).max(500),
  dest: z.object({ src: z.string().min(1).max(64), path: z.string().min(1).max(4000) }),
  mode: z.enum(["copy", "move"]),
});

function publicJob(job: NonNullable<ReturnType<typeof getJob>>) {
  const { cancel: _cancel, ...rest } = job;
  return rest;
}

export const Route = createFileRoute("/api/x/transfer")({
  server: {
    handlers: {
      POST: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const parsed = body.safeParse(await request.json().catch(() => null));
        if (!parsed.success) return jsonResponse({ ok: false, code: "bad", message: "That request was not understood." }, 400);
        const started = await startTransfer(parsed.data, guard.peers);
        return jsonResponse(started, started.ok ? 200 : 400);
      },
      GET: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const id = new URL(request.url).searchParams.get("id") || "";
        const job = getJob(id);
        if (!job) return jsonResponse({ ok: false, code: "gone", message: "That transfer is no longer tracked." }, 404);
        return jsonResponse({ ok: true, job: publicJob(job) });
      },
      DELETE: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const id = new URL(request.url).searchParams.get("id") || "";
        return jsonResponse({ ok: cancelJob(id) });
      },
    },
  },
});
