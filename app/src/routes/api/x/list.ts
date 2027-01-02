import { createFileRoute } from "@tanstack/react-router";
import { normalizeDavPath, parentDavPath } from "@/lib/files/explorer-dav.mjs";
import {
  cachedVolumes,
  explorerGuard,
  getDriver,
  homePath,
  jsonResponse,
  listFolder,
  selfPolicy,
  type Volume,
} from "@/lib/files/explorer.server";

export const Route = createFileRoute("/api/x/list")({
  server: {
    handlers: {
      GET: async ({ request }) => {
        const guard = await explorerGuard(request);
        if (guard instanceof Response) return guard;
        const url = new URL(request.url);
        const src = url.searchParams.get("src") || "self";
        const driver = await getDriver(src, guard.peers);
        if (!driver) return jsonResponse({ ok: false, code: "unknown", message: "That machine is not linked on this computer." }, 404);
        const landing = url.searchParams.get("landing") === "1";
        try {
          const fresh = url.searchParams.get("fresh") === "1";
          let path = url.searchParams.get("path");
          const volumes: Volume[] = landing || !path ? await cachedVolumes(driver, fresh) : [];
          if (!path) path = await homePath(driver, driver.phone === true);
          const norm = normalizeDavPath(path);
          const listed = await listFolder(driver, norm);
          if (!listed.ok) return jsonResponse({ ok: false, ...listed.failure, src, path: norm });
          let access = listed.self?.access || "";
          if (!access && norm !== "/") {
            const top = "/" + norm.split("/").filter(Boolean)[0];
            const vols = volumes.length ? volumes : await cachedVolumes(driver);
            access = vols.find((v) => v.path === top)?.access || (driver.phone ? vols[0]?.access || "" : "");
          }
          const policy = driver.id === "self" ? await selfPolicy() : null;
          return jsonResponse({
            ok: true,
            src,
            name: driver.name,
            phone: driver.phone === true,
            path: norm,
            parent: parentDavPath(norm),
            entries: listed.entries.map((e) => ({ path: e.path, name: e.name, directory: e.directory, size: e.size, modified: e.modified })),
            access: access || (driver.id === "self" ? "rw" : ""),
            policy,
            volumes,
            isRoot: norm === "/",
          });
        } catch (err) {
          return jsonResponse({ ok: false, code: "error", message: err instanceof Error ? err.message : "Could not list that folder." });
        }
      },
    },
  },
});
