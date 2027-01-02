import { createServerFn } from "@tanstack/react-start";
import { z } from "zod";
import { authMiddleware } from "@/lib/auth/middleware";

async function homeDir() {
  const store = await import("./linked-store.mjs");
  const fromEnv = store.machineHome();
  if (fromEnv) return fromEnv;
  const settings = await import("./settings.server");
  return settings.resolveDataDir();
}

async function adminHome() {
  const host = await import("./host-request.server");
  host.assertPcAdmin();
  return homeDir();
}

/** What the edition allows, for the My machines and sharing sections. */
async function editionSummary() {
  const entitlements = await (await import("@/lib/license/license.server")).currentEntitlements();
  return {
    edition: entitlements.edition,
    remoteAccess: entitlements.can("remote_access"),
    remote24h: entitlements.can("remote_24h"),
    sharedFolderLimit: entitlements.sharedFolderLimit(),
    remoteAccessMessage: entitlements.upgradeMessage("remote_access"),
    remote24hMessage: entitlements.upgradeMessage("remote_24h"),
  };
}

export const getLinkedStatus = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const machines = await import("./linked-machines.mjs");
    const identity = store.loadIdentity(home);
    const vault = await import("./linked-vault.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const listed = store.loadAccount(home)?.uid
      ? await cloud.fetchVault(home).catch((err: Error) => ({ ok: false as const, wraps: [], locked: false, error: err?.message || "Could not reach the lock records." }))
      : null;
    const localPairs = machines.publicPairState(store.loadPairState(home));
    const peopleMod = await import("./linked-members.mjs");
    const cloudPeople = store.loadAccount(home)?.uid
      ? await peopleMod.fetchPeople(home).catch(() => null)
      : null;
    const localPeople = peopleMod.publicPeople(home);
    const people = {
      userJoinSet: Boolean(cloudPeople?.userJoinSet || localPeople.userJoinSet),
      members: Array.isArray(cloudPeople?.members) && cloudPeople.members.length ? cloudPeople.members : localPeople.members,
      memberships: Array.isArray(cloudPeople?.memberships) ? cloudPeople.memberships : [],
      deviceCount: cloudPeople?.deviceCount,
      deviceLimit: cloudPeople?.deviceLimit,
      unlockedOwnerUids: peopleMod.unlockedInviteeOwnerUids(home),
      role: "owner" as const,
    };
    await renewPendingJoins(home).catch(() => {});
    void import("./linked-mesh.mjs").then((mesh) => mesh.meshTrustedPeers(home, { mount: mountSaved }).catch(() => {}));
    const sponsor = await import("./linked-sponsor.mjs");
    const remotePending = await sponsor.listRemotePending(home).catch(() => []);
    const hostId = identity?.machineId || "";
    const pending = [
      ...localPairs.pending.map((row: { id: string; fromId?: string; name?: string; at?: number; join?: boolean }) => ({
        ...row,
        hostId,
        hostName: "this machine",
      })),
      ...remotePending,
    ];
    const explorer = await import("./linked-explorer.mjs");
    const explorerStatus = await explorer.publicExplorerStatus(home).catch(() => ({
      supported: false,
      placeName: explorer.explorerPlaceName(),
      needsAdmin: false,
      links: {},
    }));
    const links = store.publicLinks(store.loadLinkedTokens(home)).map((row: { machineId: string }) => ({
      ...row,
      ...(explorerStatus.links?.[row.machineId] || {}),
    }));
    return {
      account: store.publicAccount(store.loadAccount(home)),
      config: store.publicFirebaseConfig(store.loadFirebaseConfig(home)),
      shares: store.loadShares(home),
      pairs: { ...localPairs, pending },
      links,
      self: identity?.machineId
        ? { machineId: identity.machineId, displayName: identity.displayName || "", publicKey: identity.publicKey || "" }
        : null,
      warning: machines.DIRECT_INTERNET_WARNING,
      vault: vault.accountVaultStatus(home, listed),
      remoteAccess: (await import("./settings.server")).readRemoteAccess(),
      explorer: {
        supported: explorerStatus.supported,
        placeName: explorerStatus.placeName,
        needsAdmin: explorerStatus.needsAdmin === true,
      },
      people: { ...people, mainDevice: cloudPeople?.mainDevice || null },
      edition: await editionSummary(),
    };
  });

export const saveMesaSession = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      idToken: z.string().min(20).max(8192),
      refreshToken: z.string().min(10).max(4096),
      expiresIn: z.number().int().positive().max(86400),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const config = store.loadFirebaseConfig(home);
    if (!config?.ready) return { ok: false as const, message: "Add mesa-firebase.json on this machine first." };
    const verified = await cloud.verifyFirebaseIdToken(data.idToken, config);
    if (!verified) return { ok: false as const, message: "Mesa and Moon did not accept that sign-in." };
    store.saveAccount(home, {
      ...verified,
      idToken: data.idToken,
      refreshToken: data.refreshToken,
      expiresAt: Date.now() + data.expiresIn * 1000,
    });
    const settings = await import("./settings.server");
    const pushed = await cloud.pushThisMachine(home, settings.readPortSettings().port);
    // The account's license follows the person. Best effort: a missing license or no network changes nothing.
    try {
      const license = await import("@/lib/license/license.server");
      const lic = await import("@/lib/license/license-store.mjs");
      const { home: licenseHome, ctx } = await license.licenseContext({ withAccount: true });
      if (ctx.token) await lic.restoreAccountLicense(licenseHome, ctx);
    } catch {
      /* ignore */
    }
    return { ok: true as const, message: pushed.ok ? "Signed in." : pushed.error || "Signed in." };
  });

export const signOutMesa = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    store.clearAccount(home);
    return { ok: true as const };
  });

const folderRow = z.object({
  path: z.string().min(1).max(4096),
  access: z.enum(["ro", "rw"]),
  name: z.string().max(80).optional(),
});

export const saveLinkedShares = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      displayName: z.string().max(80).optional(),
      hidden: z.boolean(),
      directInternet: z.boolean(),
      publicHost: z.string().max(253).optional(),
      folders: z.array(folderRow).max(100),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const machines = await import("./linked-machines.mjs");
    if (data.directInternet && !String(data.publicHost || "").trim()) {
      return { ok: false as const, message: machines.DIRECT_INTERNET_WARNING };
    }
    const entitlements = await (await import("@/lib/license/license.server")).currentEntitlements();
    const limit = entitlements.sharedFolderLimit();
    const already = store.loadShares(home).folders?.length || 0;
    // Folders you already share keep working. Only adding past the limit is refused.
    if (limit >= 0 && data.folders.length > Math.max(limit, already)) {
      return { ok: false as const, message: entitlements.upgradeMessage("shared_folders"), upgrade: true, feature: "shared_folders" };
    }
    const fs = await import("node:fs");
    const folders = [];
    for (const row of data.folders) {
      let real = "";
      try {
        real = fs.realpathSync(row.path);
      } catch {
        return { ok: false as const, message: `That folder is not on this machine: ${row.path}` };
      }
      if (!fs.statSync(real).isDirectory()) return { ok: false as const, message: "Share a folder, not a file." };
      folders.push({ path: real, access: row.access, name: row.name || "" });
    }
    store.saveShares(home, {
      hidden: data.hidden,
      directInternet: data.directInternet,
      publicHost: data.publicHost || "",
      folders,
    });
    if (data.displayName && data.displayName.trim()) {
      const cloud = await import("./linked-cloud.mjs");
      cloud.ensureIdentity(home, data.displayName.trim());
    }
    const settings = await import("./settings.server");
    const cloud = await import("./linked-cloud.mjs");
    if (store.loadAccount(home)?.uid) await cloud.pushThisMachine(home, settings.readPortSettings().port);
    return { ok: true as const, shares: store.loadShares(home) };
  });

export const listLinkedMachines = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const home = await adminHome();
    const cloud = await import("./linked-cloud.mjs");
    const machines = await import("./linked-machines.mjs");
    const listed = await cloud.fetchMachines(home);
    const people = await import("./linked-members.mjs");
    const memberList = await people.fetchMemberMachines(home).catch(() => ({ ok: false, machines: [] as const, memberships: [] as const }));
    const memberMachines = Array.isArray(memberList.machines) ? memberList.machines : [];
    if (!listed.ok && !memberMachines.length) {
      return { ok: false as const, message: listed.error || "No machine list.", machines: [] as const };
    }
    if (listed.needsUnlock && !memberMachines.length) {
      return {
        ok: false as const,
        message: "Unlock the machine list on this device with your passphrase, passkey, or recovery key.",
        machines: [] as const,
        needsUnlock: true as const,
      };
    }
    const now = Date.now();
    const selfId = listed.selfId || "";
    const ownerRows = listed.ok && !listed.needsUnlock ? listed.machines || [] : [];
    const seen = new Set<string>();
    const rows = [];
    for (const row of ownerRows as { lastSeen?: string; machineId?: string }[]) {
      if (!row?.machineId || seen.has(row.machineId)) continue;
      seen.add(row.machineId);
      rows.push({
        ...row,
        online: machines.isOnline(row.lastSeen, now),
        self: row.machineId === selfId,
        connect: machines.connectionUrl(row),
        networkRole: "owner" as const,
      });
    }
    for (const row of memberMachines as { lastSeen?: string; machineId?: string; grants?: unknown; grantLabels?: string[]; ownerUid?: string; memberKey?: string; deviceStatus?: string }[]) {
      if (!row?.machineId || seen.has(row.machineId)) continue;
      seen.add(row.machineId);
      rows.push({
        ...row,
        online: machines.isOnline(row.lastSeen, now),
        self: row.machineId === selfId,
        connect: machines.connectionUrl(row),
        networkRole: "user" as const,
      });
    }
    const message = listed.needsUnlock
      ? "Unlock your own machine list to see machines on this login. Invited networks are listed below."
      : "";
    return { ok: true as const, machines: rows, message };
  });

export const createLinkedCode = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .handler(async () => {
    const home = await adminHome();
    const machines = await import("./linked-machines.mjs");
    const http = await import("./linked-http.mjs");
    const code = machines.randomCode();
    return http.issueLocalCode(home, code);
  });

export const approveLinkedRequest = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      id: z.string().min(8).max(200),
      hostId: z.string().min(8).max(64).optional(),
      fromId: z.string().max(64).optional(),
      name: z.string().max(80).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const http = await import("./linked-http.mjs");
    const sponsor = await import("./linked-sponsor.mjs");
    const store = await import("./linked-store.mjs");
    const vault = await import("./linked-vault.mjs");
    const self = store.loadIdentity(home);
    const dek = vault.loadDek(home);
    if (data.hostId && self?.machineId && data.hostId !== self.machineId) {
      const remote = await approveOnTrustedHost(home, data);
      return remote.ok ? { ok: true as const } : { ok: false as const, message: remote.error || "Could not approve on that machine." };
    }
    const state = store.loadPairState(home);
    const row = (state.pending || []).find((item: { id?: string }) => item.id === data.id);
    const result = http.approveLocalRequest(home, data.id);
    if (!result.ok) return { ok: false as const, message: result.error || "Could not approve." };
    const isUser = (row as { role?: string } | undefined)?.role === "user" || (result as { role?: string }).role === "user";
    if (!isUser && dek && self?.privateKey && self.machineId) {
      const attestation = sponsor.makeAttestation({
        dek,
        privateKey: self.privateKey,
        approverId: self.machineId,
        joinerId: String(row?.fromId || data.fromId || ""),
        joinerName: String(row?.name || data.name || ""),
        joinerPublicKey: String(row?.publicKey || ""),
        requestId: data.id,
        hostId: self.machineId,
      });
      await sponsor.spreadHonoredApproval(home, attestation).catch(() => {});
    }
    void import("./linked-mesh.mjs").then((mesh) => mesh.meshTrustedPeers(home, { mount: mountSaved }).catch(() => {}));
    return { ok: true as const };
  });

export const denyLinkedRequest = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      id: z.string().min(8).max(200),
      hostId: z.string().min(8).max(64).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const http = await import("./linked-http.mjs");
    const store = await import("./linked-store.mjs");
    const self = store.loadIdentity(home);
    if (data.hostId && self?.machineId && data.hostId !== self.machineId) {
      const remote = await denyOnTrustedHost(home, data);
      return remote.ok ? { ok: true as const } : { ok: false as const, message: remote.error || "Could not deny on that machine." };
    }
    const result = http.denyLocalRequest(home, data.id);
    return result.ok ? { ok: true as const } : { ok: false as const, message: result.error || "Could not deny." };
  });

export const inviteLinkedPerson = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ email: z.string().min(3).max(254), provider: z.string().max(32).optional() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.invitePerson(home, { email: data.email, provider: data.provider || "" });
    if (result.ok && result.member?.memberKey) people.ensureNetworkFolders(home, result.member.memberKey);
    return result.ok
      ? { ok: true as const, member: result.member, already: result.already === true }
      : { ok: false as const, message: result.error || "Could not invite that person." };
  });

export const saveLinkedPersonMachines = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      memberKey: z.string().min(4).max(64),
      machineIds: z.array(z.string().regex(/^[A-Za-z0-9_-]{8,64}$/)).max(200),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.saveMemberMachines(home, data.memberKey, data.machineIds);
    return result.ok
      ? { ok: true as const, machines: result.machines || [] }
      : { ok: false as const, message: result.error || "Could not save which machines this person can use." };
  });

export const saveLinkedMainDevice = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.setMainDevice(home, data.machineId);
    return result.ok
      ? { ok: true as const, mainDevice: result.mainDevice }
      : { ok: false as const, message: result.error || "Could not change the main device." };
  });

/** Starts moving (or starting fresh) the network folders onto THIS computer, then makes it the main device. Progress: getLinkedMoveStatus. */
export const startLinkedMainMove = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ mode: z.enum(["move", "empty"]) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const people = await import("./linked-members.mjs");
    const move = await import("./linked-move.mjs");
    const selfId = store.loadIdentity(home)?.machineId || "";
    if (!selfId) return { ok: false as const, message: "This computer has not registered yet." };
    const cloud = await people.fetchPeople(home).catch(() => null);
    const current = String(cloud?.mainDevice?.machineId || "");
    if (!cloud?.ok) return { ok: false as const, message: "Sign in to Mesa and Moon first." };
    if (current === selfId) return { ok: false as const, message: "This computer is already the main device." };
    const names = await (await import("./linked-cloud.mjs")).fetchMachines(home).catch(() => null);
    const sourceName = (names?.machines || []).find((row: { machineId: string }) => row.machineId === current)?.displayName || "the old main device";
    // Runs in the background; the page polls the status.
    void move.runMainDeviceMove(home, {
      mode: data.mode,
      sourceId: current,
      sourceName,
      setMain: (id: string) => people.setMainDevice(home, id),
      resolveSource: async (id: string) => move.sourceFromLinks(home, id),
    }).catch(() => {});
    return { ok: true as const };
  });

export const getLinkedMoveStatus = createServerFn({ method: "GET" })
  .middleware([authMiddleware])
  .handler(async () => {
    const home = await adminHome();
    const move = await import("./linked-move.mjs");
    return { status: move.publicMoveStatus(home) };
  });

export const setLinkedUserJoinPassword = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ password: z.string().min(8).max(200) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const vault = await import("./linked-vault.mjs");
    const set = people.setUserJoinPassword(home, data.password, vault.loadDek(home));
    if (!set.ok) return { ok: false as const, message: set.error || "Could not set the user join password." };
    const published = await people.publishUserJoinWraps(home, set.wraps).catch((err: Error) => ({ ok: false, error: err?.message }));
    return { ok: true as const, cloud: published.ok === true, message: published.ok ? "" : (published as { error?: string }).error || "Saved on this computer. The cloud could not be reached." };
  });

export const saveLinkedPersonGrants = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      memberKey: z.string().min(4).max(64),
      grants: z.array(
        z.object({
          machineId: z.string().min(1).max(64).optional(),
          path: z.string().min(1).max(4000),
          kind: z.enum(["shared", "private", "custom", "drive"]).optional(),
          access: z.enum(["ro", "rw", "none"]),
          remoteAccess: z.boolean().optional(),
          name: z.string().max(80).optional(),
        }),
      ),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.savePeopleGrants(home, data.memberKey, data.grants);
    return result.ok
      ? { ok: true as const, grants: result.grants || data.grants }
      : { ok: false as const, message: result.error || "Could not save those grants." };
  });

export const removeLinkedPerson = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ memberKey: z.string().min(4).max(64), keepFolder: z.boolean() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.removePerson(home, data.memberKey, data.keepFolder);
    return result.ok
      ? { ok: true as const, keepFolder: data.keepFolder }
      : { ok: false as const, message: result.error || "Could not remove that person." };
  });

export const joinInvitedNetwork = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ ownerUid: z.string().max(128).optional(), password: z.string().min(1).max(200) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const people = await import("./linked-members.mjs");
    const result = await people.joinInvitedNetwork(home, { ownerUid: data.ownerUid || "", passphrase: data.password });
    return result.ok
      ? { ok: true as const, pending: true as const, message: result.message || "Waiting for owner approval.", asked: result.asked, names: result.names }
      : { ok: false as const, message: result.error || "Could not join that network." };
  });

export const revokeLinkedGrant = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ id: z.string().min(1).max(200) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    await notifyForgetPeer(home, data.id);
    const http = await import("./linked-http.mjs");
    const result = http.revokeLocalGrant(home, data.id);
    return result.ok ? { ok: true as const } : { ok: false as const, message: result.error || "Could not remove that device." };
  });

async function mountSaved(home: string, machineId: string, token: string, machine: Record<string, unknown>, letter: string, scope: "full" | "shares" | "user" = "shares") {
  const explorer = await import("./linked-explorer.mjs");
  const store = await import("./linked-store.mjs");
  const safeLetter = explorer.resolvedLetter(store.loadLinkedTokens(home), machineId, letter);
  return explorer.mountLinkedMachine(home, machineId, {
    token,
    machine,
    letter: safeLetter,
    scope,
  });
}

export const connectLinkedMachine = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      machineId: z.string().min(8).max(64),
      code: z.string().max(200).optional(),
      letter: z.string().max(8).optional(),
      askApproval: z.boolean().optional(),
      acceptRisk: z.boolean().optional(),
      join: z.boolean().optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const cloud = await import("./linked-cloud.mjs");
    const machines = await import("./linked-machines.mjs");
    const store = await import("./linked-store.mjs");
    const connect = await import("./linked-connect.mjs");
    const listed = await cloud.fetchMachines(home);
    const people = await import("./linked-members.mjs");
    const memberList = await people.fetchMemberMachines(home).catch(() => ({ machines: [] as { machineId?: string }[] }));
    let machine = (listed.machines || []).find((row: { machineId?: string }) => row.machineId === data.machineId);
    let asUser = false;
    if (!machine) {
      machine = (memberList.machines || []).find((row: { machineId?: string }) => row.machineId === data.machineId);
      asUser = Boolean(machine);
    } else if ((machine as { networkRole?: string }).networkRole === "user") {
      asUser = true;
    }
    if (machine && (memberList.machines || []).some((row: { machineId?: string }) => row.machineId === data.machineId)) {
      asUser = true;
      const memberRow = (memberList.machines || []).find((row: { machineId?: string }) => row.machineId === data.machineId);
      if (memberRow) machine = { ...machine, ...memberRow };
    }
    if (!machine) return { ok: false as const, message: listed.ok ? "That machine is not on this login." : listed.error || "No machine list." };
    if (machine.machineId === listed.selfId) return { ok: false as const, message: "This is the machine you are using." };
    const target = machines.connectionUrl(machine);
    if (!target.url) return { ok: false as const, message: "That machine has no Tailscale or LAN address." };
    if (target.risk && !data.acceptRisk) {
      return { ok: false as const, message: machines.DIRECT_INTERNET_WARNING, needsRisk: true as const };
    }
    const self = store.loadIdentity(home);
    if (machine.type !== "phone") {
      const confirmed = await connect.confirmDesktop(target.url, machine.publicKey);
      if (!confirmed.ok) return { ok: false as const, message: confirmed.error };
    }
    const saved = store.loadLinkedTokens(home)[data.machineId];
    const letter = machines.pickDriveLetter(store.loadLinkedTokens(home), data.machineId, data.letter || saved?.letter || "P");
    let token = saved?.token ? String(saved.token) : "";
    if (data.code && String(data.code).trim()) {
      if (machine.type === "phone") token = String(data.code).trim();
      else {
        const redeemed = await connect.redeemRemote({
          url: target.url,
          code: String(data.code).trim(),
          machineId: self?.machineId || "peer",
          displayName: self?.displayName || "Drivebay",
        });
        if (!redeemed.ok) return { ok: false as const, message: redeemed.error };
        token = redeemed.token;
      }
    }
    if (!token && (data.askApproval || data.join)) {
      const secret = machines.randomToken();
      let proof = "";
      let signature = "";
      if (data.join || asUser) {
        const crypto = await import("./linked-crypto.mjs");
        if (!self?.privateKey || !self.machineId) {
          return {
            ok: false as const,
            needsPassword: true as const,
            message: asUser
              ? "This machine has not registered a device key yet."
              : "Enter your join password first. Unlock the machine list on this device in My devices, then join.",
          };
        }
        const parts = { hostId: machine.machineId, peerId: self.machineId, secret };
        if (asUser) {
          const ownerUid = String((machine as { ownerUid?: string }).ownerUid || saved?.ownerUid || "");
          const ujk = people.loadInviteeUjk(home, ownerUid);
          if (!ujk) {
            return {
              ok: false as const,
              needsPassword: true as const,
              message: "Enter the user join password first. Open Invitations in My devices, then join.",
            };
          }
          proof = crypto.userJoinProof(ujk, parts);
          signature = crypto.signUserJoin(self.privateKey, parts);
        } else {
          const vault = await import("./linked-vault.mjs");
          const dek = vault.loadDek(home);
          if (!dek) {
            return {
              ok: false as const,
              needsPassword: true as const,
              message: "Enter your join password first. Unlock the machine list on this device in My devices, then join.",
            };
          }
          proof = crypto.joinProof(dek, parts);
          signature = crypto.signJoin(self.privateKey, parts);
        }
      }
      const account = store.loadAccount(home);
      const asked = await connect.requestRemote({
        url: target.url,
        machineId: self?.machineId || "peer",
        displayName: self?.displayName || "Drivebay",
        secret,
        proof,
        signature,
        ...(asUser
          ? {
              role: "user",
              email: account?.email || "",
              memberKey: String((machine as { memberKey?: string }).memberKey || saved?.memberKey || ""),
              memberUid: account?.uid || "",
              publicKey: self?.publicKey || "",
            }
          : {}),
      });
      if (!asked.ok) return { ok: false as const, message: asked.error };
      const records = store.loadLinkedTokens(home);
      records[data.machineId] = {
        ...(records[data.machineId] || {}),
        pendingId: asked.id,
        pendingSecret: secret,
        url: target.url,
        letter,
        pendingAt: Date.now(),
        ...(asUser
          ? {
              role: "user",
              ownerUid: String((machine as { ownerUid?: string }).ownerUid || ""),
              memberKey: String((machine as { memberKey?: string }).memberKey || ""),
              scope: "user",
            }
          : {}),
      };
      store.saveLinkedTokens(home, records);
      return {
        ok: true as const,
        pending: true as const,
        message: asUser
          ? `Waiting for the owner to approve this join on ${machine.displayName || "that machine"}.`
          : data.join
            ? `Waiting for a trusted device to approve this join on ${machine.displayName || "that machine"}.`
            : "Waiting for approval on that machine.",
      };
    }
    if (!token) return { ok: false as const, message: "Join this machine with your join password. The 6-digit code is only for someone else opening shared folders." };
    const savedScope = saved?.token && !data.code ? saved.scope : asUser ? "user" : "shares";
    const mountScope = savedScope === "full" ? "full" : savedScope === "user" || asUser ? "user" : "shares";
    return mountSaved(home, data.machineId, token, machine, letter, mountScope);
  });

export const finishLinkedMachine = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64), letter: z.string().max(8).optional() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const connect = await import("./linked-connect.mjs");
    const machines = await import("./linked-machines.mjs");
    const row = store.loadLinkedTokens(home)[data.machineId];
    if (!row?.pendingId || !row.pendingSecret || !row.url) {
      return { ok: false as const, message: "This machine is not waiting for approval." };
    }
    const polled = await connect.pollRemote({ url: row.url, id: row.pendingId, secret: row.pendingSecret });
    if (!polled.ok && polled.missing) {
      const retried = await sendJoinRequest(home, data.machineId, row.url);
      if (!retried.ok) {
        return { ok: false as const, pending: true as const, message: retried.error || polled.error };
      }
      return {
        ok: true as const,
        pending: true as const,
        message: "The earlier request expired, so a new one was sent. Approve it on a trusted device.",
      };
    }
    if (!polled.ok) return { ok: false as const, pending: true as const, message: polled.error };
    const listed = await cloud.fetchMachines(home);
    const people = await import("./linked-members.mjs");
    const memberList = await people.fetchMemberMachines(home).catch(() => ({ machines: [] as { machineId?: string }[] }));
    const machine =
      (listed.machines || []).find((item: { machineId?: string }) => item.machineId === data.machineId) ||
      (memberList.machines || []).find((item: { machineId?: string }) => item.machineId === data.machineId);
    if (!machine) return { ok: false as const, message: "That machine is not on this login." };
    const letter = machines.pickDriveLetter(store.loadLinkedTokens(home), data.machineId, data.letter || row.letter || "P");
    const asUser = polled.scope === "user" || row.role === "user" || row.scope === "user";
    const mountScope = polled.scope === "full" ? "full" : asUser ? "user" : "shares";
    const mounted = await mountSaved(home, data.machineId, polled.token, machine, letter, mountScope);
    if (mounted.ok && polled.scope === "full") {
      void import("./linked-mesh.mjs").then((mesh) => mesh.meshTrustedPeers(home, { mount: mountSaved }).catch(() => {}));
    }
    return mounted;
  });

export const disconnectLinkedMachine = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64), forget: z.boolean().optional() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    const records = store.loadLinkedTokens(home);
    const row = records[data.machineId];
    if (!row?.url) return { ok: false as const, message: "That machine is not saved on this PC." };
    const explorer = await import("./linked-explorer.mjs");
    const result = await explorer.unmountLinkedMachine(home, data.machineId, { keepRecord: !data.forget, stop: true });
    if (data.forget) {
      await notifyForgetPeer(home, data.machineId);
      const http = await import("./linked-http.mjs");
      http.revokeLocalGrant(home, data.machineId);
    }
    return { ok: result.ok !== false, message: result.message || "" };
  });


export const setLinkedExplorerVisible = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64), show: z.boolean() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const explorer = await import("./linked-explorer.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const listed = await cloud.fetchMachines(home).catch(() => ({ machines: [] as { machineId?: string }[] }));
    const machine = (listed.machines || []).find((row: { machineId?: string }) => row.machineId === data.machineId) || {};
    return explorer.setShowInExplorer(home, data.machineId, data.show, { machine });
  });

export const setupLinkedVault = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      passphrase: z.string().min(8).max(256),
      prfOutput: z.string().min(16).max(256).optional(),
      credentialId: z.string().max(512).optional(),
      prfSalt: z.string().max(256).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const vault = await import("./linked-vault.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const settings = await import("./settings.server");
    const existing = await cloud.fetchVault(home);
    if (vault.accountAlreadyLocked(existing)) {
      return {
        ok: false as const,
        message: "This account already has a join password. Enter it instead of setting a new one.",
      };
    }
    if (existing.ok === false) {
      return {
        ok: false as const,
        message: existing.error || "Could not check whether this account already has a join password. Try again before setting a new one.",
      };
    }
    const setup = vault.setupVault(home, {
      passphrase: data.passphrase,
      prfOutput: data.prfOutput,
      credentialId: data.credentialId,
      prfSalt: data.prfSalt,
    });
    if (!setup.ok) return { ok: false as const, message: setup.error || "Could not lock the machine list." };
    const wraps = await cloud.pushVaultWraps(home, setup.wraps);
    if (!wraps.ok) return { ok: false as const, message: wraps.error || "The cloud did not accept the lock records." };
    const listed = await cloud.fetchMachines(home);
    if (listed.migrated) {
      /* legacy rows were rewritten as ciphertext */
    }
    await cloud.pushThisMachine(home, settings.readPortSettings().port);
    return {
      ok: true as const,
      recoveryKey: setup.recoveryKey as string,
      message: setup.message as string,
    };
  });

export const unlockLinkedVault = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      passphrase: z.string().max(256).optional(),
      recoveryKey: z.string().max(256).optional(),
      prfOutput: z.string().min(16).max(256).optional(),
      wrapId: z.string().min(8).max(64).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const vault = await import("./linked-vault.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const listed = await cloud.fetchVault(home);
    const wraps = listed.wraps || [];
    const wrap = data.prfOutput
      ? wraps.find((row: { kind?: string; wrapId?: string }) => row.kind === "passkey" && (!data.wrapId || row.wrapId === data.wrapId))
      : data.recoveryKey
        ? wraps.find((row: { kind?: string }) => row.kind === "recovery")
        : wraps.find((row: { kind?: string }) => row.kind === "passphrase");
    const unlocked = vault.unlockWithSecret(home, { ...data, wrap });
    if (!unlocked.ok) return { ok: false as const, message: unlocked.error || "Could not unlock the machine list." };
    const settings = await import("./settings.server");
    await cloud.pushThisMachine(home, settings.readPortSettings().port);
    const joins = await requestJoinOnTrustedPeers(home);
    void import("./linked-mesh.mjs").then((mesh) => mesh.meshTrustedPeers(home, { mount: mountSaved }).catch(() => {}));
    const message = joins.asked
      ? `The machine list is unlocked. Waiting for a trusted device on ${joins.names[0]} to approve this computer.`
      : "The machine list is unlocked on this device. Open My devices and click Join on a trusted computer, then approve it there.";
    return { ok: true as const, pending: joins.asked > 0, message };
  });

export const setMachineRemoteAccess = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      machineId: z.string().min(8).max(64),
      enabled: z.boolean(),
      minutes: z.number().int().optional(),
      mode: z.enum(["ro", "rw"]).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const store = await import("./linked-store.mjs");
    if (!store.loadAccount(home)?.uid) return { ok: false as const, message: "Sign in to Mesa and Moon first." };
    const settings = await import("./settings.server");
    const identity = store.loadIdentity(home);
    if (data.enabled) {
      const entitlements = await (await import("@/lib/license/license.server")).currentEntitlements();
      if (data.machineId === identity?.machineId || data.machineId === "self") {
        if (!entitlements.can("remote_access")) return { ok: false as const, upgrade: true, feature: "remote_access", message: entitlements.upgradeMessage("remote_access") };
        if (!entitlements.remoteMinutesAllowed(data.minutes || 15)) return { ok: false as const, upgrade: true, feature: "remote_24h", message: entitlements.upgradeMessage("remote_24h") };
      }
    }
    if (data.machineId === identity?.machineId || data.machineId === "self") {
      const next = settings.writeRemoteAccess({
        enabled: data.enabled,
        minutes: data.minutes || 15,
        mode: data.mode || "rw",
        source: "local",
        byName: identity?.displayName || "this computer",
        byMachineId: identity?.machineId || "",
      });
      return { ok: true as const, ...next, message: next.enabled ? "Remote access is on." : "Remote access is off." };
    }
    if (data.enabled) {
      // Turning remote access on for another computer is a Pro or Elite feature on the device you are holding too.
      // The other computer checks its own edition as well, so either side can show the upgrade prompt.
      const mine = await (await import("@/lib/license/license.server")).currentEntitlements();
      if (!mine.can("remote_access")) return { ok: false as const, upgrade: true, feature: "remote_access", message: mine.upgradeMessage("remote_access") };
      if (!mine.remoteMinutesAllowed(data.minutes || 15)) return { ok: false as const, upgrade: true, feature: "remote_24h", message: mine.upgradeMessage("remote_24h") };
    }
    const cloud = await import("./linked-cloud.mjs");
    const machines = await import("./linked-machines.mjs");
    const listed = await cloud.fetchMachines(home);
    if (!listed.ok) return { ok: false as const, message: listed.error || "No machine list." };
    const machine = (listed.machines || []).find((row: { machineId?: string }) => row.machineId === data.machineId);
    if (!machine) return { ok: false as const, message: "That machine is not on this login." };
    const target = machines.connectionUrl(machine);
    if (target.via !== "tailscale" || !target.url) {
      return { ok: false as const, message: "Turn remote access on from a device that is already on the Tailscale network." };
    }
    const token = store.loadLinkedTokens(home)[data.machineId]?.token;
    if (!token) return { ok: false as const, message: "Pair this device with that computer first." };
    const origin = new URL(target.url).origin;
    const res = await fetch(`${origin}/api/link/remote-access`, {
      method: "POST",
      headers: { authorization: `Bearer ${token}`, "content-type": "application/json" },
      body: JSON.stringify({
        enabled: data.enabled,
        minutes: data.minutes || 15,
        mode: data.mode || "rw",
        machineId: identity?.machineId || "",
        displayName: identity?.displayName || "Drivebay",
      }),
    });
    const body = await res.json().catch(() => ({}));
    if (!res.ok) {
      return {
        ok: false as const,
        message: body.error || "That machine did not accept the change.",
        upgrade: body.upgrade === true,
        feature: typeof body.feature === "string" ? body.feature : undefined,
      };
    }
    return { ok: true as const, ...body, message: body.enabled ? "Remote access is on." : "Remote access is off." };
  });


/** After a new machine unlocks with the account join password, ask a trusted computer to approve it. */
async function approveOnTrustedHost(home: string, data: { id: string; hostId?: string; fromId?: string; name?: string }) {
  const store = await import("./linked-store.mjs");
  const vault = await import("./linked-vault.mjs");
  const sponsor = await import("./linked-sponsor.mjs");
  const records = store.loadLinkedTokens(home);
  const row = data.hostId ? records[data.hostId] : null;
  if (!row?.token || row.scope !== "full" || !row.url) {
    return { ok: false, error: "This device does not have a trusted connection to that machine." };
  }
  const dek = vault.loadDek(home);
  const self = store.loadIdentity(home);
  if (!dek || !self?.privateKey || !self.machineId) {
    return { ok: false, error: "Unlock the machine list on this device first." };
  }
  let origin = "";
  try { origin = new URL(row.url).origin; } catch { return { ok: false, error: "That machine address is not valid." }; }
  const attestation = sponsor.makeAttestation({
    dek,
    privateKey: self.privateKey,
    approverId: self.machineId,
    joinerId: String(data.fromId || ""),
    joinerName: String(data.name || ""),
    requestId: data.id,
    hostId: data.hostId || "",
  });
  const res = await fetch(`${origin}/api/link/approve`, {
    method: "POST",
    headers: { authorization: `Bearer ${row.token}`, "content-type": "application/json", accept: "application/json" },
    body: JSON.stringify({ id: data.id, attestation }),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) return { ok: false, error: body.error || "That machine did not accept the approval." };
  if (data.fromId) sponsor.issueLocalSponsoredGrant(home, { joinerId: data.fromId, joinerName: data.name || "" });
  await sponsor.spreadHonoredApproval(home, attestation).catch(() => {});
  return { ok: true };
}

async function denyOnTrustedHost(home: string, data: { id: string; hostId?: string }) {
  const store = await import("./linked-store.mjs");
  const records = store.loadLinkedTokens(home);
  const row = data.hostId ? records[data.hostId] : null;
  if (!row?.token || row.scope !== "full" || !row.url) {
    return { ok: false, error: "This device does not have a trusted connection to that machine." };
  }
  let origin = "";
  try { origin = new URL(row.url).origin; } catch { return { ok: false, error: "That machine address is not valid." }; }
  const res = await fetch(`${origin}/api/link/deny`, {
    method: "POST",
    headers: { authorization: `Bearer ${row.token}`, "content-type": "application/json", accept: "application/json" },
    body: JSON.stringify({ id: data.id }),
  });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) return { ok: false, error: body.error || "That machine did not accept the denial." };
  return { ok: true };
}

const PENDING_RENEW_MS = 8 * 60 * 1000;

async function sendJoinRequest(home: string, machineId: string, url: string) {
  const store = await import("./linked-store.mjs");
  const machines = await import("./linked-machines.mjs");
  const connect = await import("./linked-connect.mjs");
  const crypto = await import("./linked-crypto.mjs");
  const self = store.loadIdentity(home);
  if (!self?.privateKey || !self.machineId) {
    return { ok: false as const, error: "Enter your join password first. Unlock the machine list on this device in My devices, then join." };
  }
  const saved = store.loadLinkedTokens(home)[machineId] || {};
  const asUser = saved.role === "user" || saved.scope === "user";
  const secret = machines.randomToken();
  const parts = { hostId: machineId, peerId: self.machineId, secret };
  let proof = "";
  let signature = "";
  if (asUser) {
    const people = await import("./linked-members.mjs");
    const ujk = people.loadInviteeUjk(home, String(saved.ownerUid || ""));
    if (!ujk) {
      return { ok: false as const, error: "Enter the user join password first. Open Invitations in My devices, then join." };
    }
    proof = crypto.userJoinProof(ujk, parts);
    signature = crypto.signUserJoin(self.privateKey, parts);
  } else {
    const vault = await import("./linked-vault.mjs");
    const dek = vault.loadDek(home);
    if (!dek) {
      return { ok: false as const, error: "Enter your join password first. Unlock the machine list on this device in My devices, then join." };
    }
    proof = crypto.joinProof(dek, parts);
    signature = crypto.signJoin(self.privateKey, parts);
  }
  const account = store.loadAccount(home);
  const asked = await connect.requestRemote({
    url,
    machineId: self.machineId,
    displayName: self.displayName || "Drivebay",
    secret,
    proof,
    signature,
    ...(asUser
      ? {
          role: "user",
          email: account?.email || "",
          memberKey: String(saved.memberKey || ""),
          memberUid: account?.uid || "",
          publicKey: self.publicKey || "",
        }
      : {}),
  });
  if (!asked.ok) return { ok: false as const, error: asked.error };
  const records = store.loadLinkedTokens(home);
  records[machineId] = {
    ...(records[machineId] || {}),
    pendingId: asked.id,
    pendingSecret: secret,
    url,
    pendingAt: Date.now(),
  };
  store.saveLinkedTokens(home, records);
  return { ok: true as const };
}

/** If a join is still waiting and the request is getting old, send a fresh one so Approve stays available. Does not poll for a grant token (polling would spend it). */
async function renewPendingJoins(home: string) {
  const store = await import("./linked-store.mjs");
  const records = store.loadLinkedTokens(home);
  const now = Date.now();
  let stamped = false;
  for (const [machineId, row] of Object.entries(records as Record<string, { pendingId?: string; pendingSecret?: string; url?: string; token?: string; pendingAt?: number }>)) {
    if (!row?.pendingId || !row.pendingSecret || !row.url || row.token) continue;
    if (!row.pendingAt) {
      records[machineId] = { ...row, pendingAt: now };
      stamped = true;
      continue;
    }
    if (now - Number(row.pendingAt) < PENDING_RENEW_MS) continue;
    await sendJoinRequest(home, machineId, row.url);
  }
  if (stamped) store.saveLinkedTokens(home, records);
}

async function requestJoinOnTrustedPeers(home: string): Promise<{ asked: number; names: string[] }> {

  try {
    const cloud = await import("./linked-cloud.mjs");
    const machines = await import("./linked-machines.mjs");
    const store = await import("./linked-store.mjs");
    const connect = await import("./linked-connect.mjs");
    const vault = await import("./linked-vault.mjs");
    const crypto = await import("./linked-crypto.mjs");
    const listed = await cloud.fetchMachines(home);
    if (!listed.ok || listed.needsUnlock) return { asked: 0, names: [] };
    const self = store.loadIdentity(home);
    const dek = vault.loadDek(home);
    if (!dek || !self?.privateKey || !self.machineId) return { asked: 0, names: [] };
    const now = Date.now();
    const names: string[] = [];
    for (const machine of listed.machines || []) {
      if (!machine?.machineId || machine.machineId === listed.selfId) continue;
      const records = store.loadLinkedTokens(home);
      if (records[machine.machineId]?.token && records[machine.machineId]?.scope === "full") continue;
      const candidates = (machines.connectionCandidates || machines.connectionUrl) && machines.connectionCandidates
        ? machines.connectionCandidates(machine)
        : [machines.connectionUrl(machine)].filter((row: { url?: string }) => row?.url);
      for (const target of candidates) {
        if (!target.url || target.risk) continue;
        const secret = machines.randomToken();
        const parts = { hostId: machine.machineId, peerId: self.machineId, secret };
        const asked = await connect.requestRemote({
          url: target.url,
          machineId: self.machineId,
          displayName: self.displayName || "Drivebay",
          secret,
          proof: crypto.joinProof(dek, parts),
          signature: crypto.signJoin(self.privateKey, parts),
        });
        if (!asked.ok) continue;
        const next = store.loadLinkedTokens(home);
        next[machine.machineId] = {
          ...(next[machine.machineId] || {}),
          pendingId: asked.id,
          pendingSecret: secret,
          url: target.url,
          pendingAt: Date.now(),
        };
        store.saveLinkedTokens(home, next);
        names.push(machine.displayName || "that machine");
        break;
      }
    }
    return { asked: names.length, names };
  } catch {
    return { asked: 0, names: [] };
  }
}

async function notifyForgetPeer(home: string, peerId: string) {
  try {
    const store = await import("./linked-store.mjs");
    const cloud = await import("./linked-cloud.mjs");
    const machines = await import("./linked-machines.mjs");
    const browse = await import("./linked-browse.mjs");
    const reciprocal = await import("./linked-reciprocal.mjs");
    const identity = store.loadIdentity(home);
    const saved = store.loadLinkedTokens(home)[peerId];
    const listed = await cloud.fetchMachines(home).catch(() => null);
    const machine = (listed?.machines || []).find((row: { machineId?: string }) => row.machineId === peerId);
    const target = machine ? machines.connectionUrl(machine) : { url: saved?.url || "" };
    const issuedAt = new Date().toISOString();
    let signature = "";
    if (identity?.privateKey && identity.machineId) {
      signature = reciprocal.signForget(identity.privateKey, {
        fromId: identity.machineId,
        peerId,
        issuedAt,
      });
    }
    await browse.notifyPeerForget({
      url: target.url || saved?.url || "",
      token: saved?.token || "",
      fromId: identity?.machineId || "",
      peerId,
      signature,
      issuedAt,
    });
  } catch {
    // A local forget must still succeed if the other machine is offline.
  }
}

async function resolveLinkedTarget(home: string, machineId: string) {
  const store = await import("./linked-store.mjs");
  const cloud = await import("./linked-cloud.mjs");
  const machines = await import("./linked-machines.mjs");
  const saved = store.loadLinkedTokens(home)[machineId];
  if (!saved?.token) return { ok: false as const, message: "This computer does not have access to that machine yet." };
  const listed = await cloud.fetchMachines(home);
  if (!listed.ok) return { ok: false as const, message: listed.error || "No machine list." };
  const machine = (listed.machines || []).find((row: { machineId?: string }) => row.machineId === machineId);
  if (!machine) return { ok: false as const, message: "That machine is not on this login." };
  return { ok: true as const, machine, token: String(saved.token) };
}

export const listLinkedBrowse = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64), path: z.string().max(4000).optional() }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const target = await resolveLinkedTarget(home, data.machineId);
    if (!target.ok) return { ok: false as const, message: target.message, entries: [] as const, path: data.path || "/" };
    const browse = await import("./linked-browse.mjs");
    const listed = await browse.listRemote({ machine: target.machine, token: target.token, path: data.path || "/" });
    return listed.ok
      ? { ok: true as const, entries: listed.entries, path: listed.path, message: "" }
      : { ok: false as const, message: listed.error || "Could not browse.", entries: [] as const, path: data.path || "/" };
  });

export const mutateLinkedBrowse = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(
    z.object({
      machineId: z.string().min(8).max(64),
      method: z.enum(["DELETE", "MKCOL", "MOVE", "PUT"]),
      path: z.string().min(1).max(4000),
      destination: z.string().max(4000).optional(),
      content: z.string().max(20_000_000).optional(),
    }),
  )
  .handler(async ({ data }) => {
    const home = await adminHome();
    const target = await resolveLinkedTarget(home, data.machineId);
    if (!target.ok) return { ok: false as const, message: target.message };
    const browse = await import("./linked-browse.mjs");
    const body = data.method === "PUT" && data.content ? Buffer.from(data.content, "base64") : undefined;
    const result = await browse.mutateRemote({
      machine: target.machine,
      token: target.token,
      method: data.method,
      path: data.path,
      destination: data.destination,
      body,
    });
    return result.ok ? { ok: true as const, message: "" } : { ok: false as const, message: result.error || "Could not change that file." };
  });

export const readLinkedBrowse = createServerFn({ method: "POST" })
  .middleware([authMiddleware])
  .validator(z.object({ machineId: z.string().min(8).max(64), path: z.string().min(1).max(4000) }))
  .handler(async ({ data }) => {
    const home = await adminHome();
    const target = await resolveLinkedTarget(home, data.machineId);
    if (!target.ok) return { ok: false as const, message: target.message };
    const browse = await import("./linked-browse.mjs");
    const result = await browse.readRemote({ machine: target.machine, token: target.token, path: data.path });
    if (!result.ok) return { ok: false as const, message: result.error || "Could not read that file." };
    if (result.bytes.length > 15_000_000) return { ok: false as const, message: "That file is too large to open here." };
    return { ok: true as const, content: result.bytes.toString("base64"), name: result.name, type: result.type };
  });
