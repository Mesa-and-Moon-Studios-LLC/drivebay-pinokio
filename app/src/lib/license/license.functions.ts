import { createServerFn } from "@tanstack/react-start";
import { z } from "zod";
import { authMiddleware } from "@/lib/auth/middleware";
import { UPGRADE_URL } from "./public-keys.mjs";

async function view(home: string, ctx: { machineId: string; buildTs: number }) {
  const store = await import("./license-store.mjs");
  const record = store.loadLicenseRecord(home) || store.loadDropInLicense(home);
  const state = store.evaluateLicense(record, { machineId: ctx.machineId, buildTs: ctx.buildTs });
  return { ...store.publicLicenseView(state, record), upgradeUrl: UPGRADE_URL, fromFile: Boolean(record && "fromFile" in record && record.fromFile) };
}

/** What the page shows about the signed-in account and the licenses linked to it. */
async function accountView(home: string, ctx: { machineId: string; buildTs: number; token?: string }, account: { uid: string; email: string } | null) {
  if (!account?.uid || !ctx.token) return { signedIn: false as const, email: "", linkedHere: false, linked: [] as { id: string; edition: string; seats: number; seatsUsed: number; state: string; devicesUnlimited: boolean; expires: number | null }[], error: "" };
  const store = await import("./license-store.mjs");
  const listed = await store.listAccountLicenses(ctx);
  const here = store.storedLicenseId(store.loadLicenseRecord(home));
  const linked = (listed.licenses || []) as { id: string; edition: string; seats: number; seatsUsed: number; state: string; devicesUnlimited: boolean; expires: number | null }[];
  return {
    signedIn: true as const,
    email: account.email,
    linkedHere: Boolean(here) && linked.some((row) => row.id === here),
    linked: linked.map((row) => ({ id: row.id, edition: row.edition, seats: row.seats, seatsUsed: row.seatsUsed, state: row.state, devicesUnlimited: row.devicesUnlimited === true, expires: row.expires ?? null })),
    error: listed.ok ? "" : listed.error || "",
  };
}

export const getEditionStatus = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx, account } = await (await import("./license.server")).licenseContext({ withAccount: true });
    const store = await import("./license-store.mjs");
    let first = await view(home, ctx);
    if (first.needsRefresh) {
      // Renew quietly when due. A network failure keeps what the page already shows.
      await store.refreshLicense(home, ctx).catch(() => null);
      first = await view(home, ctx);
    }
    if (account && first.status !== "active") {
      // Signed in with no working license here: take the account's own license, if it has one.
      await store.restoreAccountLicense(home, ctx).catch(() => null);
      first = await view(home, ctx);
    }
    return { ...first, account: await accountView(home, ctx, account).catch(() => null) };
  });

export const linkEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ code: z.string().min(8).max(4096) }))
  .handler(async ({ data }) => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx, account } = await (await import("./license.server")).licenseContext({ withAccount: true });
    const store = await import("./license-store.mjs");
    const result = await store.linkLicenseToAccount(home, data.code, ctx);
    return { result, status: { ...(await view(home, ctx)), account: await accountView(home, ctx, account).catch(() => null) } };
  });

/** Link the license already running on this machine to the signed-in account, without typing the code again. */
export const linkCurrentEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx, account } = await (await import("./license.server")).licenseContext({ withAccount: true });
    const store = await import("./license-store.mjs");
    const record = store.loadLicenseRecord(home);
    const result = record ? await store.linkLicenseToAccount(home, record.key, ctx) : { ok: false, error: "No license is active on this machine.", code: "none" };
    return { result, status: { ...(await view(home, ctx)), account: await accountView(home, ctx, account).catch(() => null) } };
  });

export const restoreEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx, account } = await (await import("./license.server")).licenseContext({ withAccount: true });
    const store = await import("./license-store.mjs");
    const result = await store.restoreAccountLicense(home, ctx);
    return { result, status: { ...(await view(home, ctx)), account: await accountView(home, ctx, account).catch(() => null) } };
  });

export const unlinkEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ licenseId: z.string().regex(/^[0-9a-f]{16}$/) }))
  .handler(async ({ data }) => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx, account } = await (await import("./license.server")).licenseContext({ withAccount: true });
    const store = await import("./license-store.mjs");
    const result = await store.unlinkAccountLicense(ctx, data.licenseId);
    return { result, status: { ...(await view(home, ctx)), account: await accountView(home, ctx, account).catch(() => null) } };
  });

export const activateEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ code: z.string().min(8).max(4096) }))
  .handler(async ({ data }) => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx } = await (await import("./license.server")).licenseContext();
    const store = await import("./license-store.mjs");
    const result = await store.activateLicense(home, data.code, ctx);
    return { result, status: await view(home, ctx) };
  });

export const refreshEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx } = await (await import("./license.server")).licenseContext();
    const store = await import("./license-store.mjs");
    const result = await store.refreshLicense(home, ctx);
    return { result, status: await view(home, ctx) };
  });

export const deactivateEdition = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ force: z.boolean().optional() }))
  .handler(async ({ data }) => {
    const host = await import("@/lib/files/host-request.server");
    host.assertPcAdmin();
    const { home, ctx } = await (await import("./license.server")).licenseContext();
    const store = await import("./license-store.mjs");
    const result = await store.deactivateLicense(home, { ...ctx, force: data.force === true });
    return { result, status: await view(home, ctx) };
  });
