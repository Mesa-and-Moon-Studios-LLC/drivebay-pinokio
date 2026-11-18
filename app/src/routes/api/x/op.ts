import { createFileRoute } from "@tanstack/react-router";
import { z } from "zod";
import { baseName, describeFailure, joinDavPath, parentDavPath } from "@/lib/files/explorer-dav.mjs";
import { explorerGuard, getDriver, jsonResponse, tryRequest } from "@/lib/files/explorer.server";

const body = z.object({
  src: z.string().min(1).max(64),
  op: z.enum(["mkdir", "rename", "delete"]),
  path: z.string().min(1).max(4000),
  name: z.string().min(1).max(255).optional(),
});

export const Route = createFileRoute("/api/x/op")({
  server: {
    handlers: {
      POST: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const parsed = body.safeParse(await request.json().catch(() => null));
        if (!parsed.success) return jsonResponse({ ok: false, code: "bad", message: "That request was not understood." }, 400);
        const { src, op, path, name } = parsed.data;
        const driver = await getDriver(src, guard.peers);
        if (!driver) return jsonResponse({ ok: false, code: "unknown", message: "That machine is not linked on this computer." }, 404);
        if ((op === "mkdir" || op === "rename") && (!name || /[\\/:*?"<>|\u0000]/.test(name) || name === "." || name === "..")) {
          return jsonResponse({ ok: false, code: "badname", message: "A name cannot be empty or contain  \\ / : * ? \" < > |" });
        }
        let res: Response;
        let landed = path;
        if (op === "mkdir") {
          landed = joinDavPath(path, name!);
          res = await tryRequest(driver, "MKCOL", landed, { timeoutMs: 20_000 });
        } else if (op === "rename") {
          const parent = parentDavPath(path);
          if (!parent && path === "/") return jsonResponse({ ok: false, code: "denied", message: "That cannot be renamed." });
          landed = joinDavPath(parent || "/", name!);
          if (landed === path) return jsonResponse({ ok: true, path: landed });
          res = await tryRequest(driver, "MOVE", path, { destination: landed, headers: { overwrite: "F" }, timeoutMs: 120_000 });
        } else {
          res = await tryRequest(driver, "DELETE", path, { timeoutMs: 600_000 });
        }
        if (res.status === 201 || res.status === 204 || res.status === 200) return jsonResponse({ ok: true, path: landed, name: baseName(landed) });
        const text = await res.text().catch(() => "");
        if (op === "mkdir" && (res.status === 409 || res.status === 405)) {
          const probe = await tryRequest(driver, "PROPFIND", landed, { headers: { depth: "0" }, timeoutMs: 10_000 });
          if (probe.status === 207) return jsonResponse({ ok: false, code: "exists", message: "A folder with that name is already there." });
        }
        const info = res.status === 405 && op === "mkdir" ? { code: "exists", message: "A folder with that name is already there." } : res.status === 412 ? { code: "exists", message: "Something with that name is already there." } : describeFailure(res.status, text);
        return jsonResponse({ ok: false, ...info });
      },
    },
  },
});
