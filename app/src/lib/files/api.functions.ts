import { createServerFn } from "@tanstack/react-start";
import { z } from "zod";
import { authMiddleware } from "@/lib/auth/middleware";
import type { DirListing, Drive, PreviewPayload, SearchResult } from "./types";

export const hasOwner = createServerFn({ method: "GET" }).handler(async () => {
  const { accountFirstRun } = await import("@/lib/auth/pending-account.server");
  const first = await accountFirstRun();
  return { owned: first.mode === "unlock", username: first.username };
});

export const listDrives = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async (): Promise<Drive[]> => {
    const access = await import("./drive-access.server");
    const lock = await import("./server-lock.server");
    // Live scan every call; apply Settings drive toggles, then optional host lock roots.
    let drives = await access.listEnabledDrives();
    const policy = lock.readServerLock();
    if (policy.allowedRoots.length) {
      drives = drives.filter((d) => lock.isPathAllowedByRoots(d.path, policy.allowedRoots));
    }
    return drives;
  });

export const listEntries = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ path: z.string().min(1), showHidden: z.boolean() }))
  .handler(async ({ data }): Promise<DirListing> => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const resolved = fs.resolveSafePath(data.path);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    return fs.listEntries(data.path, data.showHidden);
  });

export const getPreview = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ path: z.string().min(1) }))
  .handler(async ({ data }): Promise<PreviewPayload> => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const resolved = fs.resolveSafePath(data.path);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    const ext = fs.extOf(resolved);
    if (fs.isImageExt(ext)) {
      return { kind: "image", mime: fs.mimeOf(ext) };
    }
    if (fs.isTextExt(ext)) {
      const preview = await fs.readTextPreview(resolved);
      return { kind: "text", ...preview };
    }
    try {
      const preview = await fs.readTextPreview(resolved, 24_000);
      return { kind: "text", ...preview };
    } catch {
      return { kind: "binary" };
    }
  });

export const createFolder = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ parent: z.string().min(1), name: z.string().min(1).max(255) }))
  .handler(async ({ data }) => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    lock.assertPolicy("allowCreateFolder");
    const parentResolved = fs.resolveSafePath(data.parent);
    lock.assertPathAllowed(parentResolved);
    await access.assertPathAllowedByDriveAccess(parentResolved);
    const path = await fs.createFolder(data.parent, data.name);
    return { path };
  });

export const renameEntry = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ path: z.string().min(1), name: z.string().min(1).max(255) }))
  .handler(async ({ data }) => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const remote = await import("./remote-actions.server");
    lock.assertPolicy("allowRename");
    remote.assertRemoteAction("rename");
    const resolved = fs.resolveSafePath(data.path);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    const path = await fs.renameEntry(data.path, data.name);
    return { path };
  });

export const deleteEntry = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ path: z.string().min(1) }))
  .handler(async ({ data }) => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const remote = await import("./remote-actions.server");
    lock.assertPolicy("allowDelete");
    remote.assertRemoteAction("delete");
    const resolved = fs.resolveSafePath(data.path);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    await fs.removeEntry(data.path);
    return { ok: true as const };
  });

export const uploadFile = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      parent: z.string().min(1),
      name: z.string().min(1).max(255),
      contentBase64: z.string().min(1),
    }),
  )
  .handler(async ({ data }) => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const remote = await import("./remote-actions.server");
    lock.assertPolicy("allowUpload");
    remote.assertRemoteAction("upload");
    const parentResolved = fs.resolveSafePath(data.parent);
    lock.assertPathAllowed(parentResolved);
    await access.assertPathAllowedByDriveAccess(parentResolved);
    const buf = Buffer.from(data.contentBase64, "base64");
    lock.assertUploadSize(buf.length);
    const path = await fs.writeUpload(data.parent, data.name, buf);
    return { path, size: buf.length };
  });

export const readFileBase64 = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ path: z.string().min(1) }))
  .handler(async ({ data }) => {
    const { promises: fsp } = await import("node:fs");
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const resolved = fs.resolveSafePath(data.path);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    const st = await fsp.stat(resolved);
    if (!st.isFile()) throw new Error("Not a file");
    // Inline base64 is only for small previews (images). Large downloads use /api/download.
    if (st.size > 32 * 1024 * 1024) {
      throw new Error("File is too large to preview — use Download");
    }
    const bytes = await fsp.readFile(resolved);
    return {
      name: resolved.split(/[\\/]/).pop() ?? "file",
      mime: fs.mimeOf(fs.extOf(resolved)),
      contentBase64: bytes.toString("base64"),
      size: st.size,
    };
  });

export const searchFiles = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      root: z.string().min(1),
      query: z.string().min(2).max(120),
      showHidden: z.boolean(),
    }),
  )
  .handler(async ({ data }): Promise<SearchResult> => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const resolved = fs.resolveSafePath(data.root);
    lock.assertPathAllowed(resolved);
    await access.assertPathAllowedByDriveAccess(resolved);
    return fs.searchEntries(data.root, data.query, data.showHidden);
  });

export const getRouterHelp = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const settings = await import("./settings.server");
    const mode = settings.readReachMode();
    const port = settings.readPortSettings().port;
    const showRouter = mode === "regular" || mode === "both";
    const access = mode === "both" ? settings.readPublicAccess() : null;
    const remote = settings.readRemoteAccess();
    return {
      mode,
      port,
      localIp: showRouter ? settings.thisPcLanIp() : "",
      publicIp: showRouter ? await settings.lookupPublicIpv4() : "",
      publicAccess: access
        ? {
            enabled: access.enabled,
            offAt: access.offAt,
            canEdit: host.isLoopbackRequest() || host.isTailnetRequest(),
          }
        : null,
      remoteAccess: {
        enabled: remote.enabled === true,
        offAt: remote.offAt,
        mode: remote.mode || "",
        source: remote.source || "",
        byName: remote.byName || "",
        canEdit: host.isLoopbackRequest() || host.isTailnetRequest(),
      },
    };
  });

export const getRemoteAccessStatus = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    const settings = await import("./settings.server");
    const remote = settings.readRemoteAccess();
    return {
      enabled: remote.enabled === true,
      offAt: remote.offAt,
      mode: remote.mode || "",
      source: remote.source || "",
      byName: remote.byName || "",
      canEdit: host.isLoopbackRequest() || host.isTailnetRequest(),
    };
  });

export const getSettings = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const settings = await import("./settings.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const remote = await import("./remote-actions.server");
    const driveAccess = await access.listDrivesWithAccess();
    return {
      ...settings.readAppSettings(),
      serverLock: lock.toPublicServerLock(lock.readServerLock(), true),
      driveAccess,
      remoteActions: remote.readRemoteActions(),
    };
  });

export const getBrowserActions = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    const lock = await import("./server-lock.server");
    const remote = await import("./remote-actions.server");
    const { browserActionsFor } = await import("./remote-actions.mjs");
    const settings = await import("./settings.server");
    const { readRemoteDesktopFlagFile, remoteDesktopFlagPath } = await import("../remote-desktop/flag.mjs");
    return {
      ...browserActionsFor(
        lock.readServerLock(),
        remote.readRemoteActions(),
        host.isPcAdminRequest(),
      ),
      remoteDesktop: readRemoteDesktopFlagFile(remoteDesktopFlagPath(settings.resolveDataDir())).enabled,
    };
  });

export const saveRemoteActions = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      allowDeleteFromOtherDevices: z.boolean(),
      allowUploadRenameFromOtherDevices: z.boolean(),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const remote = await import("./remote-actions.server");
    return remote.writeRemoteActions(data);
  });

export const saveDriveAccess = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      /** Drive ids that should be OFF. Omitted ids stay on. */
      disabledIds: z.array(z.string().min(1).max(64)).max(64),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const access = await import("./drive-access.server");
    access.writeDriveAccess(data.disabledIds);
    return access.listDrivesWithAccess();
  });

export const savePortSettings = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      style: z.enum(["random", "static"]),
      port: z.number().int().min(1024).max(65535),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const settings = await import("./settings.server");
    const lock = await import("./server-lock.server");
    lock.assertPolicy("allowPortChangeFromUi");
    return settings.writePortSettings(data.style, data.port);
  });

const serverLockInput = z.object({
  allowPortChangeFromUi: z.boolean(),
  allowDelete: z.boolean(),
  allowRename: z.boolean(),
  allowCreateFolder: z.boolean(),
  allowUpload: z.boolean(),
  maxUploadMb: z.number().int().min(1).max(8192),
  allowedRoots: z.array(z.string().trim().min(1).max(400)).max(64),
});

export const saveServerLock = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(serverLockInput)
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const lock = await import("./server-lock.server");
    const saved = lock.writeServerLock(data);
    return {
      applied: saved.applied,
      serverLock: lock.toPublicServerLock(saved.policy, true),
    };
  });

export const savePublicAccess = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      enabled: z.boolean(),
      hours: z.union([z.literal(0), z.literal(1), z.literal(4), z.literal(24)]),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const settings = await import("./settings.server");
    if (settings.readReachMode() !== "both") {
      throw new Error("Public access is only used in Tailscale + Local mode.");
    }
    if (data.enabled) {
      const entitlements = await (await import("@/lib/license/license.server")).currentEntitlements();
      if (!entitlements.can("public_access")) throw new Error(entitlements.upgradeMessage("public_access"));
    }
    const saved = settings.writePublicAccess(data.enabled, data.hours);
    return { enabled: saved.enabled, offAt: saved.offAt, canEdit: true };
  });

export const restartDrivebay = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const restart = await import("./host-restart.server");
    return restart.scheduleStandaloneRestart();
  });

export const getStartupSettings = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const startup = await import("./desktop-startup.server");
    return startup.readStartupStatus();
  });

export const setStartupMode = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ mode: z.enum(["off", "login", "service"]) }))
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const startup = await import("./desktop-startup.server");
    return startup.applyStartupMode(data.mode);
  });

export const getApiAccess = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const store = await import("./token-store.mjs");
    const access = await import("./api-v1.server");
    return store.panelFor(
      access.resolveApiAccessFile(),
      { loopback: host.isLoopbackRequest(), tailnet: host.isTailnetRequest() },
      Date.now(),
    );
  });

export const createApiToken = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      name: z.string().trim().min(1).max(80),
      roots: z.array(z.string().trim().min(1).max(400)).max(32),
      days: z.union([z.literal(0), z.literal(7), z.literal(30), z.literal(90)]),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const store = await import("./token-store.mjs");
    const access = await import("./api-v1.server");
    const now = Date.now();
    const expiresAt = data.days === 0 ? null : now + data.days * 24 * 60 * 60 * 1000;
    return store.createToken(access.resolveApiAccessFile(), { name: data.name, roots: data.roots, expiresAt }, now);
  });

export const revokeApiToken = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ id: z.string().trim().min(8).max(64) }))
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const store = await import("./token-store.mjs");
    const access = await import("./api-v1.server");
    return store.revokeToken(access.resolveApiAccessFile(), data.id);
  });

export const allowApiWrite = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      id: z.string().trim().min(8).max(64),
      minutes: z.union([z.literal(15), z.literal(60), z.literal(240)]),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const store = await import("./token-store.mjs");
    const access = await import("./api-v1.server");
    return store.allowWrite(access.resolveApiAccessFile(), data.id, data.minutes, Date.now());
  });

export const decideApiApproval = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      id: z.string().trim().min(8).max(64),
      allow: z.boolean(),
      minutes: z.union([z.literal(0), z.literal(15), z.literal(60), z.literal(240)]),
    }),
  )
  .handler(async ({ data }) => {
    const host = await import("./host-request.server");
    host.assertPcAdmin();
    const store = await import("./token-store.mjs");
    const access = await import("./api-v1.server");
    return store.decideApproval(
      access.resolveApiAccessFile(),
      data.id,
      data.allow,
      data.allow ? data.minutes : 0,
      Date.now(),
    );
  });

export const pasteEntries = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      sources: z.array(z.string().min(1)).min(1).max(500),
      dest: z.string().min(1),
      mode: z.enum(["cut", "copy"]),
    }),
  )
  .handler(async ({ data }) => {
    const fs = await import("./fs.server");
    const lock = await import("./server-lock.server");
    const access = await import("./drive-access.server");
    const remote = await import("./remote-actions.server");
    if (data.mode === "cut") {
      // Moving is a rename across folders, so it follows the rename and move switches.
      lock.assertPolicy("allowRename");
      remote.assertRemoteAction("move");
    } else {
      // A copy writes new files, so it follows the upload switches.
      lock.assertPolicy("allowUpload");
      remote.assertRemoteAction("upload");
    }
    const dest = fs.resolveSafePath(data.dest);
    lock.assertPathAllowed(dest);
    await access.assertPathAllowedByDriveAccess(dest);
    for (const source of data.sources) {
      const resolved = fs.resolveSafePath(source);
      lock.assertPathAllowed(resolved);
      await access.assertPathAllowedByDriveAccess(resolved);
    }
    return fs.pasteEntries(data.sources, data.dest, data.mode);
  });
