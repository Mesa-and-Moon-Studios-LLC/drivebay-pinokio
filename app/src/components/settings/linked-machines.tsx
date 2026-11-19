import { createContext, useContext, useEffect, useState, type ReactNode } from "react";
import { Link } from "@tanstack/react-router";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import {
  approveLinkedRequest,
  denyLinkedRequest,
  connectLinkedMachine,
  createLinkedCode,
  disconnectLinkedMachine,
  finishLinkedMachine,
  getLinkedStatus,
  inviteLinkedPerson,
  joinInvitedNetwork,
  listLinkedMachines,
  removeLinkedPerson,
  revokeLinkedGrant,
  saveLinkedPersonGrants,
  saveLinkedPersonMachines,
  saveLinkedMainDevice,
  startLinkedMainMove,
  getLinkedMoveStatus,
  saveLinkedShares,
  saveMesaSession,
  setLinkedExplorerVisible,
  setLinkedUserJoinPassword,
  setMachineRemoteAccess,
  signOutMesa,
} from "@/lib/files/linked-machines.functions";
import { VaultLock } from "@/components/settings/vault-lock";
import { RemoteAccessBanner } from "@/components/remote-access-banner";
import {
  bridgeStartUrl,
  cleanEmail,
  emailAuthBody,
  emailAuthError,
  emailAuthUrl,
  emailSession,
  passwordOk,
  providerConflictMessage,
  readSessionFragment,
  signinBridgeUrl,
} from "@/lib/files/mesa-signin.mjs";

const NONCE_KEY = "mesa-nonce";
const SIGNED_IN_KEY = "mesa-signed-in-at";
export const SIGN_IN_SETUP_HINT = "Sign-in is not set up on this machine yet. Open Settings, Advanced, Sign-in setup.";

type ShareRow = { path: string; access: "ro" | "rw"; name?: string };
type PersonGrant = { machineId?: string; path: string; kind?: "shared" | "private" | "custom" | "drive"; access: "ro" | "rw" | "none"; remoteAccess?: boolean; name?: string };
type MachineRow = {
  machineId: string;
  displayName: string;
  type: string;
  online: boolean;
  self: boolean;
  hidden?: boolean;
  connect?: { via?: string; risk?: boolean; url?: string };
  networkRole?: "owner" | "user";
  ownerUid?: string;
  memberKey?: string;
  grantLabels?: string[];
  grants?: PersonGrant[];
  deviceStatus?: string;
};

type Status = {
  account: { signedIn: boolean; email: string; displayName: string };
  config: {
    ready: boolean;
    google: boolean;
    apple: boolean;
    email?: boolean;
    apiKey?: string;
    googleClientId?: string;
    appleClientId?: string;
    authEmulator?: string;
    authDomain?: string;
    signinBridge?: string;
  };
  shares: { hidden: boolean; directInternet: boolean; publicHost: string; folders: ShareRow[] };
  pairs: {
    pending: { id: string; name: string; join?: boolean; fromId?: string; hostId?: string; hostName?: string; role?: string; email?: string; memberKey?: string }[];
    grants: { id: string; name: string; createdAt: number; scope: "full" | "shares" | "user"; role?: string; email?: string; memberKey?: string; assigned?: boolean }[];
  };
  people?: {
    userJoinSet?: boolean;
    members?: {
      memberKey: string;
      email: string;
      provider?: string;
      status: string;
      keepFolder?: boolean;
      grants?: PersonGrant[];
      devices?: { machineId: string; displayName: string; status: string }[];
      machines?: { machineId: string; source: "approved" | "assigned" | "main" }[];
    }[];
    memberships?: {
      ownerUid: string;
      wraps?: unknown[];
      directory?: unknown[];
      member?: {
        memberKey?: string;
        email?: string;
        status?: string;
        grants?: PersonGrant[];
        devices?: { machineId: string; displayName?: string; status?: string }[];
      };
    }[];
    unlockedOwnerUids?: string[];
    mainDevice?: { machineId: string; explicit?: boolean } | null;
    deviceCount?: number;
    deviceLimit?: number;
  };
  links: {
    machineId: string;
    label: string;
    paired: boolean;
    pending?: boolean;
    via: string;
    scope?: string;
    letter?: string;
    showInExplorer?: boolean;
    mounted?: boolean;
    localUrl?: string;
  }[];
  self: { displayName: string; machineId?: string } | null;
  warning: string;
  explorer?: { supported?: boolean; placeName?: string; needsAdmin?: boolean };
  vault?: { ready?: boolean; unlocked?: boolean; hasPassphrase?: boolean; hasPasskey?: boolean; hasRecovery?: boolean; cannotRecover?: string };
  remoteAccess?: { enabled?: boolean; offAt?: number | null; mode?: string; source?: string; byName?: string };
  edition?: {
    edition: string;
    remoteAccess: boolean;
    remote24h: boolean;
    sharedFolderLimit: number;
    remoteAccessMessage: string;
    remote24hMessage: string;
  };
};

type LinkedCtx = ReturnType<typeof useLinkedState>;
const LinkedContext = createContext<LinkedCtx | null>(null);

function useLinkedState() {
  const [status, setStatus] = useState<Status | null>(null);
  const [machines, setMachines] = useState<MachineRow[]>([]);
  const [listNote, setListNote] = useState("");
  const [name, setName] = useState("");
  const [hidden, setHidden] = useState(false);
  const [direct, setDirect] = useState(false);
  const [publicHost, setPublicHost] = useState("");
  const [folders, setFolders] = useState<ShareRow[]>([]);
  const [folderPath, setFolderPath] = useState("");
  const [folderAccess, setFolderAccess] = useState<"ro" | "rw">("ro");
  const [code, setCode] = useState("");
  const [pairCode, setPairCode] = useState("");
  const [email, setEmail] = useState("");
  const [password, setPassword] = useState("");
  const [busy, setBusy] = useState(false);
  const [browsing, setBrowsing] = useState<{ machineId: string; title: string } | null>(null);
  const [remoteMinutes, setRemoteMinutes] = useState(15);
  const [remoteMode, setRemoteMode] = useState<"ro" | "rw">("ro");

  async function refresh() {
    const next = await getLinkedStatus();
    setStatus(next as Status);
    setName(next.self?.displayName || "");
    setHidden(next.shares.hidden === true);
    setDirect(next.shares.directInternet === true);
    setPublicHost(next.shares.publicHost || "");
    setFolders(next.shares.folders || []);
    if (next.account.signedIn) {
      const listed = await listLinkedMachines();
      if (listed.ok) {
        setMachines(listed.machines as MachineRow[]);
        setListNote("");
      } else {
        setMachines([]);
        setListNote(listed.message);
      }
    } else {
      setMachines([]);
    }
  }

  useEffect(() => {
    // Google and Apple come back through the sign-in page on the Firebase domain,
    // which lands here with the session in the fragment.
    const parsed = readSessionFragment(window.location.hash);
    if (parsed) {
      window.history.replaceState(null, "", window.location.pathname + window.location.search);
      const expected = window.localStorage.getItem(NONCE_KEY);
      window.localStorage.removeItem(NONCE_KEY);
      if (!expected || parsed.state !== expected) {
        toast.error("That Mesa and Moon sign-in did not start on this machine.");
      } else {
        void finishProviderSignIn(parsed);
      }
    }
    void refresh().catch(() => {});
    function onMessage(event: MessageEvent) {
      if (event.origin !== window.location.origin) return;
      if ((event.data as { type?: string })?.type !== "mesa-signed-in") return;
      void refresh().catch(() => {});
    }
    function onStorage(event: StorageEvent) {
      if (event.key === SIGNED_IN_KEY) void refresh().catch(() => {});
    }
    window.addEventListener("message", onMessage);
    window.addEventListener("storage", onStorage);
    return () => {
      window.removeEventListener("message", onMessage);
      window.removeEventListener("storage", onStorage);
    };
    // The sign-in window lands on this page once.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  async function finishProviderSignIn(session: { idToken: string; refreshToken: string; expiresIn: number }) {
    setBusy(true);
    try {
      const saved = await saveMesaSession({
        data: { idToken: session.idToken, refreshToken: session.refreshToken, expiresIn: session.expiresIn },
      });
      if (!saved.ok) {
        toast.error(saved.message);
        return;
      }
      toast.success("Signed in to Mesa and Moon");
      window.localStorage.setItem(SIGNED_IN_KEY, String(Date.now()));
      if (window.opener && !window.opener.closed) {
        try {
          window.opener.postMessage({ type: "mesa-signed-in" }, window.location.origin);
          window.close();
          return;
        } catch {
          // The sign-in window lost its opener. Stay here, signed in.
        }
      }
      await refresh();
    } catch {
      toast.error("Mesa and Moon did not accept that sign-in.");
    } finally {
      setBusy(false);
    }
  }

  async function submitEmail(action: "signIn" | "signUp" | "reset") {
    if (!status?.config.ready || !status.config.apiKey) {
      toast.error(SIGN_IN_SETUP_HINT);
      return;
    }
    const address = cleanEmail(email);
    if (!address.includes("@")) {
      toast.error("Enter the email for this Mesa and Moon account.");
      return;
    }
    if (action !== "reset" && !passwordOk(password)) {
      toast.error("Use a password of at least 8 characters.");
      setPassword("");
      return;
    }
    setBusy(true);
    const typed = password;
    setPassword("");
    try {
      const res = await fetch(emailAuthUrl(status.config, action), {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify(emailAuthBody(action, { email: address, password: typed, continueUri: window.location.origin })),
      });
      const body = await res.json().catch(() => ({}));
      if (action === "reset") {
        toast.success(emailAuthError("reset", body).message);
        return;
      }
      if (!res.ok) {
        if (action === "signUp" && String(body?.error?.message || "").includes("EMAIL_EXISTS")) {
          const lookup = await fetch(emailAuthUrl(status.config, "lookup"), {
            method: "POST",
            headers: { "content-type": "application/json" },
            body: JSON.stringify(emailAuthBody("lookup", { email: address, continueUri: window.location.origin })),
          });
          const info = await lookup.json().catch(() => ({}));
          const methods = info.signinMethods || info.allProviders || [];
          toast.error(providerConflictMessage(methods));
          return;
        }
        toast.error(emailAuthError(action, body).message);
        return;
      }
      const session = emailSession(body);
      if (!session) {
        toast.error("Mesa and Moon did not accept that sign-in.");
        return;
      }
      const saved = await saveMesaSession({
        data: { idToken: session.idToken, refreshToken: session.refreshToken, expiresIn: session.expiresIn },
      });
      if (!saved.ok) toast.error(saved.message);
      else toast.success("Signed in to Mesa and Moon");
      await refresh();
    } catch {
      toast.error("Mesa and Moon did not accept that sign-in.");
    } finally {
      setBusy(false);
    }
  }

  function startProvider(provider: "google" | "apple") {
    if (!status?.config.ready) {
      toast.error(SIGN_IN_SETUP_HINT);
      return;
    }
    const enabled = provider === "google" ? status.config.google : status.config.apple;
    const bridge = signinBridgeUrl(status.config);
    if (!enabled || !bridge) {
      toast.error(provider === "google" ? "Google sign-in is not configured." : "Apple sign-in is not configured.");
      return;
    }
    const nonce = crypto.randomUUID();
    // localStorage, so the sign-in window and this tab both see it.
    window.localStorage.setItem(NONCE_KEY, nonce);
    const url = bridgeStartUrl({ bridge, provider, state: nonce, returnTo: `${window.location.origin}/settings` });
    const popup = window.open(url, "mesa-sign-in", "width=480,height=720");
    if (!popup) window.location.assign(url);
  }

  async function saveShareForm() {
    setBusy(true);
    try {
      const saved = await saveLinkedShares({
        data: { displayName: name.trim(), hidden, directInternet: direct, publicHost: publicHost.trim(), folders },
      });
      if (!saved.ok) toast.error(saved.message);
      else {
        toast.success("Saved");
        await refresh();
      }
    } finally {
      setBusy(false);
    }
  }

  async function showCode() {
    setBusy(true);
    try {
      const issued = await createLinkedCode();
      setPairCode(issued.code);
      toast.success("Code ready");
    } finally {
      setBusy(false);
    }
  }

  async function connect(machine: MachineRow, acceptRisk = false) {
    setBusy(true);
    try {
      const result = await connectLinkedMachine({
        data: { machineId: machine.machineId, code: code.trim(), acceptRisk },
      });
      if ("needsRisk" in result && result.needsRisk) {
        toast.error(result.message);
        return;
      }
      if ("pending" in result && result.pending) {
        toast.success(result.message);
        return;
      }
      if (result.ok) toast.success(`Mounted ${machine.displayName}`);
      else toast.error(result.message);
      setCode("");
      await refresh();
    } finally {
      setBusy(false);
    }
  }

  async function join(machine: MachineRow, acceptRisk = false) {
    setBusy(true);
    try {
      const result = await connectLinkedMachine({
        data: { machineId: machine.machineId, askApproval: true, join: true, acceptRisk },
      });
      if ("needsRisk" in result && result.needsRisk) {
        const ok = window.confirm(`${result.message}\n\nJoin this machine over the public internet?`);
        if (ok) {
          setBusy(false);
          await join(machine, true);
          return;
        }
        return;
      }
      if ("needsPassword" in result && result.needsPassword) {
        toast.error(result.message);
        await refresh();
        return;
      }
      if (result.ok) toast.success(result.message);
      else toast.error(result.message);
      await refresh();
    } finally {
      setBusy(false);
    }
  }

  async function finish(machineId: string) {
    const result = await finishLinkedMachine({ data: { machineId } });
    if (result.ok && !("pending" in result && result.pending)) toast.success("Mounted");
    else if (!result.ok) toast.message(result.message);
    await refresh();
  }

  useEffect(() => {
    const timer = window.setInterval(() => {
      void refresh().catch(() => {});
    }, 5000);
    return () => window.clearInterval(timer);
  }, []);

  const signedIn = status?.account.signedIn === true;
  return {
    status,
    machines,
    listNote,
    name,
    setName,
    hidden,
    setHidden,
    direct,
    setDirect,
    publicHost,
    setPublicHost,
    folders,
    setFolders,
    folderPath,
    setFolderPath,
    folderAccess,
    setFolderAccess,
    code,
    setCode,
    pairCode,
    email,
    setEmail,
    password,
    setPassword,
    busy,
    setBusy,
    remoteMinutes,
    setRemoteMinutes,
    remoteMode,
    setRemoteMode,
    browsing,
    setBrowsing,
    refresh,
    submitEmail,
    startProvider,
    saveShareForm,
    showCode,
    connect,
    join,
    finish,
    signedIn,
  };
}

export function LinkedProvider({ children }: { children: ReactNode }) {
  const value = useLinkedState();
  return <LinkedContext.Provider value={value}>{children}</LinkedContext.Provider>;
}

function useLinked() {
  const value = useContext(LinkedContext);
  if (!value) throw new Error("LinkedProvider is missing.");
  return value;
}

function Card({ children }: { children: ReactNode }) {
  return <div className="space-y-4 rounded-md border border-border bg-bg-elevated p-4 text-sm">{children}</div>;
}

function Sub({ title, children }: { title: string; children: ReactNode }) {
  return (
    <div className="space-y-2">
      <p className="text-sm font-medium text-fg">{title}</p>
      {children}
    </div>
  );
}

/** Account group: the Mesa and Moon sign-in. */
export function MesaAccountSection() {
  const { status, signedIn, busy, email, setEmail, password, setPassword, startProvider, submitEmail, refresh } = useLinked();
  return (
    <Card>
      <div>
        <p className="text-base font-medium text-fg">Mesa and Moon account</p>
        <p className="mt-1 text-xs text-fg-muted">
          Optional. Drivebay works without it. Your files never touch our servers. The account only stores how to
          reach each of your machines, and your machine list is encrypted with your join password.
        </p>
      </div>
      {signedIn ? (
        <div className="flex flex-wrap items-center gap-3">
          <p className="text-sm text-fg">Signed in as {status?.account.email || status?.account.displayName}</p>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={busy}
            onClick={() => {
              void signOutMesa().then(() => refresh());
            }}
          >
            Sign out
          </Button>
        </div>
      ) : (
        <div className="mx-auto flex max-w-sm flex-col gap-2">
          <button
            type="button"
            disabled={busy}
            onClick={() => startProvider("google")}
            className="rounded-md bg-white px-4 py-2.5 text-sm font-medium text-neutral-900"
          >
            Continue with Google
          </button>
          <button
            type="button"
            disabled={busy}
            onClick={() => startProvider("apple")}
            className="rounded-md bg-black px-4 py-2.5 text-sm font-medium text-white"
          >
            Continue with Apple
          </button>
          <form
            className="space-y-2 rounded-md border border-border p-3"
            onSubmit={(event) => {
              event.preventDefault();
              void submitEmail("signIn");
            }}
          >
            <p className="text-sm font-medium text-fg">Email</p>
            <Input
              type="email"
              autoComplete="username"
              value={email}
              placeholder="you@example.com"
              onChange={(event) => setEmail(event.target.value)}
            />
            <Input
              type="password"
              autoComplete="current-password"
              value={password}
              placeholder="Password"
              onChange={(event) => setPassword(event.target.value)}
            />
            <div className="flex flex-wrap gap-2">
              <Button type="submit" size="sm" disabled={busy}>
                Sign in
              </Button>
              <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void submitEmail("signUp")}>
                Create account
              </Button>
              <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void submitEmail("reset")}>
                Send reset link
              </Button>
            </div>
            <p className="text-xs text-fg-muted">
              This password is sent to Mesa and Moon sign-in and is not saved here. If the email already belongs to
              Google or Apple, use that button. It stays one account.
            </p>
          </form>
        </div>
      )}
    </Card>
  );
}

/** Advanced group: developer-only sign-in setup. */
export function SignInSetupNote() {
  const { status } = useLinked();
  return (
    <div className="space-y-1 text-xs text-fg-muted">
      <p className="text-sm text-fg">Sign-in setup</p>
      <p>
        {status?.config.ready
          ? "Sign-in is set up on this machine."
          : "Sign-in is not set up on this machine. Put the mesa-firebase.json file in this machine's data folder, then restart Drivebay. Drivebay stays fully usable without it."}
      </p>
    </div>
  );
}

/** This machine group: how this machine appears on the login. */
export function ThisMachineSection() {
  const { name, setName, hidden, setHidden, busy, saveShareForm, signedIn } = useLinked();
  return (
    <Card>
      <div className="space-y-1">
        <Label htmlFor="machine-name">Name on your login</Label>
        <Input id="machine-name" value={name} onChange={(event) => setName(event.target.value)} />
        <p className="text-xs text-fg-muted">
          {signedIn ? "This is how your other machines see this one." : "Used once you sign in to Mesa and Moon."}
        </p>
      </div>
      <label className="flex items-start gap-2 text-sm">
        <input type="checkbox" className="mt-1" checked={hidden} onChange={(event) => setHidden(event.target.checked)} />
        <span>Hide this machine from your other machines.</span>
      </label>
      <Button type="button" size="sm" disabled={busy} onClick={() => void saveShareForm()}>
        Save
      </Button>
    </Card>
  );
}



type MembershipRow = NonNullable<NonNullable<Status["people"]>["memberships"]>[number];

function InvitedNetworksSection({ people, signedIn, links, busy, setBusy, onDone }: {
  people?: Status["people"];
  signedIn: boolean;
  links: Status["links"];
  busy: boolean;
  setBusy: (value: boolean) => void;
  onDone: () => void;
}) {
  const [passwords, setPasswords] = useState<Record<string, string>>({});
  const memberships = people?.memberships || [];
  const unlocked = new Set(people?.unlockedOwnerUids || []);
  if (!signedIn || !memberships.length) return null;

  function run(work: Promise<{ ok: boolean; message?: string; pending?: boolean }>, fallback: string) {
    setBusy(true);
    void work
      .then((result) => {
        if (!result.ok) toast.error(result.message || "That did not work.");
        else toast.success(result.message || fallback);
      })
      .catch(() => toast.error("That did not work."))
      .finally(() => {
        setBusy(false);
        onDone();
      });
  }

  return (
    <Sub title="Invitations">
      <p className="text-xs text-fg-muted">
        These invitations are for the Google or Apple account you signed in with. Enter the user join password the
        owner gave you, then request to join. A trusted admin device still has to approve you. After that you only see
        the Shared folder, your private folder, and any other folders they granted.
      </p>
      {memberships.map((row: MembershipRow) => {
        const ownerUid = row.ownerUid;
        const member = row.member || {};
        const status = member.status || "invited";
        const hasKey = unlocked.has(ownerUid);
        const labels = (member.grants || []).map((grant) => {
          const kind = grant.kind || (grant.path === "shared" ? "shared" : grant.path === "private" ? "private" : "custom");
          const name = kind === "shared" ? "Shared" : kind === "private" ? "My folder" : grant.name || grant.path;
          return `${name} (${grant.access === "rw" ? "read and write" : "read only"})`;
        });
        const devicePending = (member.devices || []).some((device) => device.status === "pending") ||
          (links || []).some((link) => link.pending && !link.paired && link.scope === "user");
        const waiting = hasKey && (status === "active" || status === "invited") && devicePending;
        return (
          <div key={ownerUid} className="space-y-2 border-t border-border pt-2" data-testid="invited-network">
            <p className="text-sm text-fg">{member.email || "Invited account"}</p>
            <p className="text-xs text-fg-muted">
              {status === "invited" && !hasKey
                ? "Pending invitation. Enter the user join password to request to join."
                : waiting
                  ? "Waiting for owner approval."
                  : hasKey
                    ? "You can see the owner's machines limited to the folders below."
                    : "Enter the user join password to request to join."}
            </p>
            {labels.length ? <p className="text-xs text-fg-muted">Folders: {labels.join(", ")}</p> : null}
            {hasKey && waiting ? (
              <p className="text-xs text-fg-muted" data-testid="waiting-for-owner">
                Waiting for the owner to approve this device.
              </p>
            ) : null}
            {!hasKey ? (
              <div className="flex flex-wrap items-end gap-2">
                <div className="min-w-[12rem] flex-1">
                  <Label htmlFor={`user-join-${ownerUid}`}>User join password</Label>
                  <Input
                    id={`user-join-${ownerUid}`}
                    type="password"
                    autoComplete="off"
                    value={passwords[ownerUid] || ""}
                    onChange={(event) => setPasswords((current) => ({ ...current, [ownerUid]: event.target.value }))}
                  />
                </div>
                <Button
                  type="button"
                  size="sm"
                  disabled={busy || !(passwords[ownerUid] || "").trim()}
                  onClick={() =>
                    run(
                      joinInvitedNetwork({ data: { ownerUid, password: passwords[ownerUid] || "" } }),
                      "Waiting for owner approval.",
                    )
                  }
                >
                  Request to join
                </Button>
              </div>
            ) : null}
          </div>
        );
      })}
    </Sub>
  );
}

type PeopleProps = {
  people?: Status["people"];
  machines: MachineRow[];
  userGrants: { id: string; role?: string; memberKey?: string; assigned?: boolean }[];
  selfId: string;
  signedIn: boolean;
  vaultReady: boolean;
  busy: boolean;
  setBusy: (value: boolean) => void;
  onDone: () => void;
};

const PHONE_LIKE = /phone|android|ios|ipad|tablet|mobile/i;

/** Shared / the private folder on one machine: a row for that machine beats the all-machines row. */
function folderOnFor(grants: PersonGrant[], machineId: string, kind: "shared" | "private"): boolean {
  const rows = grants.filter((row) => row.kind === kind || row.path === kind);
  const row = rows.find((item) => (item.machineId || "*") === machineId) || rows.find((item) => (item.machineId || "*") === "*");
  return !!row && row.access !== "none";
}

/** Switch Shared or the private folder on or off for one machine. Off keeps the data; it only hides the folder there. */
function withMachineFolder(grants: PersonGrant[], machineId: string, kind: "shared" | "private", on: boolean): PersonGrant[] {
  const rest = grants.filter((row) => !((row.kind === kind || row.path === kind) && (row.machineId || "*") === machineId));
  const all = rest.find((row) => (row.kind === kind || row.path === kind) && (row.machineId || "*") === "*");
  const remote = grants.some((row) => row.remoteAccess);
  const allOn = !!all && all.access !== "none";
  if (on && allOn) return rest;
  if (on) return [...rest, { path: kind, kind, access: kind === "shared" ? "ro" : "rw", machineId, remoteAccess: remote }];
  return [...rest, { path: kind, kind, access: "none", machineId, remoteAccess: remote }];
}

type MoveStatus = { id: string; mode: string; phase: string; sourceName: string; total: number; done: number; bytes: number; totalBytes: number; error: string; note: string; oldRemoved: boolean } | null;

const PHASES: Record<string, string> = {
  starting: "Starting",
  listing: "Reading the old main device",
  copying: "Copying",
  verifying: "Checking every file",
  merging: "Putting the folders in place",
  switching: "Switching the main device",
  "removing-old": "Deleting the old copy",
  done: "Done",
  failed: "Stopped",
};

/** The main device holds the Shared folder and each person's private folder. A computer only, never a phone. */
function MainDevicePanel({ mainId, explicit, hosts, selfId, busy, setBusy, onDone }: { mainId: string; explicit: boolean; hosts: MachineRow[]; selfId: string; busy: boolean; setBusy: (value: boolean) => void; onDone: () => void }) {
  const [pick, setPick] = useState("");
  const [move, setMove] = useState<MoveStatus>(null);
  const chosen = pick || mainId;
  const nameOf = (id: string) => hosts.find((row) => row.machineId === id)?.displayName || "that computer";
  const running = !!move && !["done", "failed"].includes(move.phase);

  useEffect(() => {
    let alive = true;
    const tick = () =>
      void getLinkedMoveStatus().then((res) => {
        if (!alive) return;
        setMove((prev) => {
          if (prev && !["done", "failed"].includes(prev.phase) && res.status && ["done", "failed"].includes(res.status.phase)) onDone();
          return res.status as MoveStatus;
        });
      }).catch(() => {});
    tick();
    const timer = setInterval(tick, running ? 1500 : 8000);
    return () => {
      alive = false;
      clearInterval(timer);
    };
  }, [running]); // eslint-disable-line react-hooks/exhaustive-deps

  if (!hosts.length) return null;
  const changing = chosen !== mainId;
  const here = chosen === selfId;
  const start = (mode: "move" | "empty") => {
    const old = nameOf(mainId);
    const ok = window.confirm(
      mode === "move"
        ? `Move the Shared folder and every person's private folder from ${old} to this computer?\n\nThey are copied here and every file is checked. Only after everything checks out does ${old} stop being the main device and its copy get DELETED. If anything fails, nothing is deleted and ${old} stays the main device.`
        : `Make this computer the main device with EMPTY folders?\n\nA new empty Shared folder and an empty private folder for each person are created here. The folders on ${old} are not deleted, but they are no longer shared.`,
    );
    if (!ok) return;
    setBusy(true);
    void startLinkedMainMove({ data: { mode } })
      .then((res) => {
        if (!res.ok) toast.error(res.message || "Could not start.");
        else toast.success(mode === "move" ? "Moving the folders. Keep this window open." : "Switching to empty folders.");
      })
      .catch((err: Error) => toast.error(err.message))
      .finally(() => setBusy(false));
  };
  return (
    <div className="space-y-2 rounded-md border border-border p-2 text-xs" data-testid="main-device-panel">
      <p className="text-sm text-fg">
        Main device: <span className="font-medium">{nameOf(mainId)}</span>{" "}
        <span className="rounded bg-bg-muted px-1.5 py-0.5 text-[10px] uppercase tracking-wide text-fg-muted">Main device</span>
      </p>
      <p className="text-fg-muted">
        It holds the one Shared folder everyone you invite sees, plus a private folder for each person. People you invite are trusted here by default.
        Other machines are opt-in below. Only a computer can be the main device, never a phone.
        {explicit ? "" : " This one was picked for you. Choose a different one any time."}
      </p>
      <div className="flex flex-wrap items-center gap-2">
        <select className="rounded-md border border-border bg-bg px-2 py-1 text-xs" value={chosen} disabled={busy || running} onChange={(event) => setPick(event.target.value)} aria-label="Main device">
          {hosts.map((row) => (
            <option key={row.machineId} value={row.machineId}>
              {row.displayName || "Computer"}
              {row.self ? " (this computer)" : ""}
              {row.machineId === mainId ? " - main" : ""}
            </option>
          ))}
        </select>
        {changing && here ? (
          <>
            <Button type="button" size="sm" disabled={busy || running} onClick={() => start("move")}>Move folders here</Button>
            <Button type="button" size="sm" variant="outline" disabled={busy || running} onClick={() => start("empty")}>Start with empty folders</Button>
          </>
        ) : null}
        {changing && !here ? (
          <Button
            type="button"
            size="sm"
            variant="outline"
            disabled={busy || running}
            onClick={() => {
              if (!window.confirm(`Make ${nameOf(chosen)} the main device?\n\nNo folders move automatically. To move the folders there, or start with empty ones, open DriveBay on ${nameOf(chosen)} and choose it here instead. Until then people see no Shared folder or private folder on ${nameOf(chosen)}.`)) return;
              setBusy(true);
              void saveLinkedMainDevice({ data: { machineId: chosen } })
                .then((res) => {
                  if (!res.ok) toast.error(res.message || "Could not change the main device.");
                  else {
                    toast.success(`${nameOf(chosen)} is now the main device.`);
                    setPick("");
                    onDone();
                  }
                })
                .catch((err: Error) => toast.error(err.message))
                .finally(() => setBusy(false));
            }}
          >
            Set as main device only
          </Button>
        ) : null}
      </div>
      {changing && !here ? <p className="text-fg-muted">To move the folders or start empty, do it on {nameOf(chosen)}: open DriveBay there, Settings, My devices, People.</p> : null}
      {move && move.phase ? (
        <div className="space-y-1" data-testid="main-device-move-status">
          <p className={move.phase === "failed" ? "text-red-500" : "text-fg"}>
            {PHASES[move.phase] || move.phase}
            {move.phase === "copying" && move.total ? `: ${move.done} of ${move.total} files` : ""}
          </p>
          {running && move.total ? (
            <div className="h-1.5 w-full overflow-hidden rounded bg-bg-muted"><div className="h-full bg-current" style={{ width: `${Math.min(100, Math.round((move.done / move.total) * 100))}%` }} /></div>
          ) : null}
          {move.error ? <p className="text-red-500">{move.error}</p> : null}
          {move.note ? <p className="text-fg-muted">{move.note}</p> : null}
        </div>
      ) : null}
    </div>
  );
}

function PeopleSection({ people, machines, userGrants, selfId, signedIn, vaultReady, busy, setBusy, onDone }: PeopleProps) {
  const [email, setEmail] = useState("");
  const [provider, setProvider] = useState("");
  const [userPassword, setUserPassword] = useState("");
  const [folderPath, setFolderPath] = useState<Record<string, string>>({});
  const [folderMachine, setFolderMachine] = useState<Record<string, string>>({});
  const members = people?.members || [];
  // Only your own host computers: never phones, and never an invited person's devices.
  const memberDeviceIds = new Set(members.flatMap((member) => (member.devices || []).map((device) => device.machineId)));
  const ownMachines = machines.filter((row) => row.networkRole !== "user" && !PHONE_LIKE.test(row.type || "") && !memberDeviceIds.has(row.machineId));
  const machineName = (id?: string) => (!id || id === "*" ? "All machines they can use" : ownMachines.find((row) => row.machineId === id)?.displayName || "One machine");

  function run<T extends { ok: boolean; message?: string }>(work: Promise<T>, okMessage?: string) {
    setBusy(true);
    void work
      .then((result) => {
        if (!result.ok) toast.error(result.message || "That did not work.");
        else if (okMessage) toast.success(okMessage);
        onDone();
      })
      .finally(() => setBusy(false));
  }

  function currentGrants(member: NonNullable<NonNullable<PeopleProps["people"]>["members"]>[number]): PersonGrant[] {
    if (member.grants && member.grants.length) return member.grants;
    return [
      { path: "shared", kind: "shared", access: "ro", machineId: "*" },
      { path: "private", kind: "private", access: "rw", machineId: "*" },
    ];
  }

  return (
    <Sub title="People">
      <p className="text-xs text-fg-muted">
        Invite someone by their Google or Apple email. They sign in with that exact account, enter the user join
        password, and still need your approval on a trusted device. They start with the Shared folder (read-only) and
        their own folder (read and write). They cannot approve joins or invite anyone.
      </p>
      {!signedIn ? (
        <p className="text-xs text-fg-muted">Sign in to invite people to this network.</p>
      ) : (
        <>
          <div className="flex flex-wrap items-end gap-2">
            <div className="min-w-[12rem] flex-1 space-y-1">
              <Label htmlFor="user-join-password">{people?.userJoinSet ? "Change user join password" : "Set a user join password"}</Label>
              <Input
                id="user-join-password"
                type="password"
                autoComplete="new-password"
                value={userPassword}
                placeholder="At least 8 characters"
                onChange={(event) => setUserPassword(event.target.value)}
              />
            </div>
            <Button
              type="button"
              size="sm"
              disabled={busy || userPassword.length < 8 || !vaultReady}
              onClick={() => {
                const password = userPassword;
                setUserPassword("");
                run(setLinkedUserJoinPassword({ data: { password } }), "User join password saved.");
              }}
            >
              Save
            </Button>
          </div>
          {!vaultReady ? (
            <p className="text-xs text-fg-muted">Unlock or set the admin join password first, then set the user join password.</p>
          ) : people?.userJoinSet ? (
            <p className="text-xs text-fg-muted">A user join password is set. It is separate from your admin join password.</p>
          ) : (
            <p className="text-xs text-fg-muted">Set a user join password before invited people can join.</p>
          )}

          <div className="flex flex-wrap items-end gap-2">
            <div className="min-w-[12rem] flex-1 space-y-1">
              <Label htmlFor="invite-email">Invite by email</Label>
              <Input
                id="invite-email"
                type="email"
                value={email}
                placeholder="friend@gmail.com"
                onChange={(event) => setEmail(event.target.value)}
              />
            </div>
            <select
              className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
              value={provider}
              onChange={(event) => setProvider(event.target.value)}
              aria-label="Required sign-in"
            >
              <option value="">Google or Apple</option>
              <option value="google.com">Google only</option>
              <option value="apple.com">Apple only</option>
            </select>
            <Button
              type="button"
              size="sm"
              disabled={busy || !email.trim()}
              onClick={() => {
                const next = email.trim();
                setEmail("");
                run(inviteLinkedPerson({ data: { email: next, provider } }), `Invited ${next}.`);
              }}
            >
              Invite
            </Button>
          </div>

          {people?.deviceLimit ? (
            <p className="text-xs text-fg-muted">
              {people.deviceCount ?? 0} of {people.deviceLimit} devices on this plan, including invited users.
            </p>
          ) : null}

          <MainDevicePanel
            mainId={people?.mainDevice?.machineId || ""}
            explicit={people?.mainDevice?.explicit === true}
            hosts={ownMachines}
            selfId={selfId}
            busy={busy}
            setBusy={setBusy}
            onDone={onDone}
          />

          {members.length === 0 ? (
            <p className="text-xs text-fg-muted">No one has been invited yet.</p>
          ) : (
            members.map((member) => {
              const grants = currentGrants(member);
              const shared = grants.find((row) => (row.kind === "shared" || row.path === "shared") && (row.machineId || "*") === "*");
              const remote = grants.some((row) => row.remoteAccess);
              const extras = grants.filter((row) => row.kind !== "shared" && row.kind !== "private" && row.path !== "shared" && row.path !== "private");
              return (
                <div key={member.memberKey} className="space-y-2 border-t border-border pt-2">
                  <p className="text-sm text-fg">
                    {member.email}{" "}
                    <span className="text-xs text-fg-muted">
                      {member.status}
                      {member.provider ? ` · ${member.provider === "apple.com" ? "Apple" : member.provider === "google.com" ? "Google" : member.provider}` : ""}
                      {member.devices?.length ? ` · ${member.devices.length} device${member.devices.length === 1 ? "" : "s"}` : ""}
                    </span>
                  </p>
                  <div className="flex flex-wrap items-center gap-3 text-xs text-fg-muted">
                    <label className="flex items-center gap-1">
                      <input
                        type="checkbox"
                        className="accent-current"
                        checked={shared?.access === "rw"}
                        disabled={busy || member.status === "revoked"}
                        onChange={(event) => {
                          const next = grants.map((row) =>
                            (row.kind === "shared" || row.path === "shared") && row.access !== "none"
                              ? { ...row, access: event.target.checked ? ("rw" as const) : ("ro" as const) }
                              : row,
                          );
                          run(saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: next } }));
                        }}
                      />
                      Write to Shared
                    </label>
                    <label className="flex items-center gap-1">
                      <input
                        type="checkbox"
                        className="accent-current"
                        checked={remote}
                        disabled={busy || member.status === "revoked"}
                        onChange={(event) => {
                          const next = grants.map((row) => ({ ...row, remoteAccess: event.target.checked }));
                          run(saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: next } }));
                        }}
                      />
                      Remote access
                    </label>
                  </div>
                  <div className="space-y-1 text-xs" data-testid={`member-machines-${member.memberKey}`}>
                    <p className="font-medium text-fg">Machines this person can use</p>
                    {ownMachines.length === 0 ? (
                      <p className="text-fg-muted">Unlock your machine list above to pick machines.</p>
                    ) : (
                      ownMachines.map((machine) => {
                        const entry = (member.machines || []).find((row) => row.machineId === machine.machineId);
                        const isMain = entry?.source === "main" || machine.machineId === people?.mainDevice?.machineId;
                        const approvedHere =
                          isMain ||
                          entry?.source === "approved" ||
                          (machine.machineId === selfId && userGrants.some((grant) => grant.role === "user" && grant.memberKey === member.memberKey && grant.assigned !== true));
                        const assigned = !approvedHere && (entry?.source === "assigned" || (machine.machineId === selfId && userGrants.some((grant) => grant.memberKey === member.memberKey && grant.assigned === true)));
                        return (
                          <div key={machine.machineId} className="space-y-1">
                          <label className="flex items-center gap-2 text-fg-muted">
                            <input
                              type="checkbox"
                              className="accent-current"
                              checked={approvedHere || assigned}
                              disabled={busy || approvedHere || member.status === "revoked"}
                              onChange={(event) => {
                                const current = (member.machines || []).filter((row) => row.source === "assigned").map((row) => row.machineId);
                                const next = event.target.checked ? [...current, machine.machineId] : current.filter((id) => id !== machine.machineId);
                                run(
                                  saveLinkedPersonMachines({ data: { memberKey: member.memberKey, machineIds: Array.from(new Set(next)) } }),
                                  event.target.checked ? `${member.email} can now use ${machine.displayName}.` : `${member.email} can no longer use ${machine.displayName}.`,
                                );
                              }}
                            />
                            <span>
                              {machine.displayName || "Machine"}
                              {machine.self ? " (this computer)" : ""}
                            </span>
                            {isMain ? <span className="text-fg-muted">Main device, trusted by default</span> : approvedHere ? <span className="text-fg-muted">Approved here, locked</span> : assigned ? <span className="text-fg-muted">Assigned</span> : null}
                          </label>
                          {approvedHere || assigned ? (
                            <div className="ml-6 flex flex-wrap items-center gap-3 text-fg-muted" data-testid={`member-folders-${member.memberKey}-${machine.machineId}`}>
                              {(["shared", "private"] as const).map((kind) => (
                                <label key={kind} className="flex items-center gap-1">
                                  <input
                                    type="checkbox"
                                    className="accent-current"
                                    checked={folderOnFor(grants, machine.machineId, kind)}
                                    disabled={busy || member.status === "revoked"}
                                    onChange={(event) =>
                                      run(
                                        saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: withMachineFolder(grants, machine.machineId, kind, event.target.checked) } }),
                                        `${kind === "shared" ? "Shared folder" : "Private folder"} is ${event.target.checked ? "on" : "off"} for ${member.email} on ${machine.displayName}.${event.target.checked ? "" : " Nothing was deleted."}`,
                                      )
                                    }
                                  />
                                  {kind === "shared" ? "Shared folder" : "Their private folder"}
                                </label>
                              ))}
                            </div>
                          ) : null}
                          </div>
                        );
                      })
                    )}
                    {member.devices?.length ? (
                      <p className="text-fg-muted" data-testid={`member-devices-${member.memberKey}`}>
                        Their devices: {member.devices.map((device) => `${device.displayName || "Device"} (${device.status})`).join(", ")}. These are where they sign in. They are not machines you assign.
                      </p>
                    ) : null}
                    <p className="text-fg-muted">
                      Turning off Their private folder on a machine hides it there; nothing is deleted.
                    </p>
                    <p className="text-fg-muted">
                      A person&apos;s device is trusted only on the machine that approved it. Tick another machine to trust it there too,
                      with the same folders. Untick to take it away on that machine&apos;s next request. They never get whole drives unless you grant one.
                    </p>
                  </div>
                  {extras.map((row) => (
                    <div key={`${row.machineId || "*"}:${row.path}`} className="flex flex-wrap items-center gap-2 text-xs">
                      <span className="min-w-0 flex-1 text-fg-muted">{row.name || row.path} · {machineName(row.machineId)}</span>
                      <select
                        className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
                        value={row.access}
                        disabled={busy}
                        onChange={(event) => {
                          const access: PersonGrant["access"] = event.target.value === "rw" ? "rw" : "ro";
                          const next: PersonGrant[] = grants.map((item) => (item.path === row.path && item.machineId === row.machineId ? { ...item, access } : item));
                          run(saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: next } }));
                        }}
                      >
                        <option value="ro">Read-only</option>
                        <option value="rw">Read and write</option>
                      </select>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={busy}
                        onClick={() => {
                          const next = grants.filter((item) => !(item.path === row.path && item.machineId === row.machineId));
                          run(saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: next } }));
                        }}
                      >
                        Remove
                      </Button>
                    </div>
                  ))}
                  <div className="flex flex-wrap gap-2">
                    <Input
                      value={folderPath[member.memberKey] || ""}
                      placeholder="Grant another folder or drive"
                      onChange={(event) => setFolderPath((prev) => ({ ...prev, [member.memberKey]: event.target.value }))}
                    />
                    <select
                      className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
                      value={folderMachine[member.memberKey] || "*"}
                      onChange={(event) => setFolderMachine((prev) => ({ ...prev, [member.memberKey]: event.target.value }))}
                      aria-label="Which machine this folder is on"
                    >
                      <option value="*">All machines they can use</option>
                      {ownMachines.map((machine) => (
                        <option key={machine.machineId} value={machine.machineId}>
                          Only on {machine.displayName || "that machine"}
                        </option>
                      ))}
                    </select>
                    <Button
                      type="button"
                      size="sm"
                      variant="outline"
                      disabled={busy || !(folderPath[member.memberKey] || "").trim()}
                      onClick={() => {
                        const path = (folderPath[member.memberKey] || "").trim();
                        setFolderPath((prev) => ({ ...prev, [member.memberKey]: "" }));
                        const next = [...grants, { path, kind: "custom" as const, access: "ro" as const, machineId: folderMachine[member.memberKey] || "*" }];
                        run(saveLinkedPersonGrants({ data: { memberKey: member.memberKey, grants: next } }), "Added a read-only folder. You can turn on write access.");
                      }}
                    >
                      Grant read-only
                    </Button>
                  </div>
                  {member.status !== "revoked" ? (
                    <div className="flex flex-wrap gap-2">
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={busy}
                        onClick={() => run(removeLinkedPerson({ data: { memberKey: member.memberKey, keepFolder: true } }), "Removed. Their folder was kept.")}
                      >
                        Remove, keep folder
                      </Button>
                      <Button
                        type="button"
                        size="sm"
                        variant="outline"
                        disabled={busy}
                        onClick={() => run(removeLinkedPerson({ data: { memberKey: member.memberKey, keepFolder: false } }), "Removed, and their folder was deleted.")}
                      >
                        Remove and delete folder
                      </Button>
                    </div>
                  ) : (
                    <p className="text-xs text-fg-muted">Access revoked{member.keepFolder === false ? ", folder deleted" : ", folder kept"}.</p>
                  )}
                </div>
              );
            })
          )}
        </>
      )}
    </Sub>
  );
}

function PendingJoinList({ pending, onDone }: { pending: NonNullable<Status["pairs"]>["pending"]; onDone: () => void }) {
  return (
    <>
      {pending.map((row) => (
        <div key={row.id} className="flex flex-wrap items-center gap-2" data-testid="join-request">
          <span className="min-w-0 flex-1 text-xs">
            <span className="text-sm text-fg">{row.name || "A machine"}</span> wants to join
            {row.hostName && row.hostName !== "this machine" ? ` on ${row.hostName}` : ""}.{" "}
            {row.role === "user"
              ? `${row.email ? `${row.email} ` : ""}wants to join as a user.${row.join ? " The user join password and invited account checked out." : ""} They will only see the Shared folder, their private folder, and anything you grant.`
              : row.join
                ? "Its join password and device key checked out."
                : "It did not send the join password, so it would only see your shared folders."}
          </span>
          <Button
            type="button"
            size="sm"
            onClick={() => {
              void approveLinkedRequest({
                data: { id: row.id, hostId: row.hostId, fromId: row.fromId, name: row.name },
              }).then(() => onDone());
            }}
          >
            Approve
          </Button>
          <Button
            type="button"
            size="sm"
            variant="outline"
            onClick={() => {
              void denyLinkedRequest({ data: { id: row.id, hostId: row.hostId } }).then(() => onDone());
            }}
          >
            Deny
          </Button>
        </div>
      ))}
    </>
  );
}

/** Shown at the top of Settings so a pending join is not buried under Account or Drives. */
export function JoinRequestsBanner() {
  const { status, refresh } = useLinked();
  const pending = status?.pairs.pending || [];
  if (!pending.length) return null;
  return (
    <div className="rounded-md border-2 border-fg bg-bg-elevated p-4" data-testid="join-request-banner">
      <p className="text-sm font-medium text-fg">Join requests</p>
      <p className="mb-3 text-xs text-fg-muted">A machine is waiting to join. Approve it here, or deny it. Invited users only get the folders you grant them.</p>
      <div className="space-y-2">
        <PendingJoinList pending={pending} onDone={() => void refresh()} />
      </div>
    </div>
  );
}

/** My devices group: join password, join requests, trusted devices, and your other machines. */
export function MyMachinesSection() {
  const {
    status, signedIn, machines, listNote, busy, setBusy, remoteMinutes, setRemoteMinutes,
    remoteMode, setRemoteMode, browsing, setBrowsing, join, finish, refresh,
  } = useLinked();
  const vaultReady = status?.vault?.ready === true;
  const pending = status?.pairs.pending || [];
  const grants = status?.pairs.grants || [];
  return (
    <Card>
      <p className="text-xs text-fg-muted">
        Your machines on the same login see each other&apos;s whole drives. A new machine must know your admin join password,
        and a machine you already trust must approve it. Invited people use a separate user join password and start with
        read-only access to the Shared folder plus their own private folder.
      </p>

      <VaultLock vault={status?.vault} config={status?.config} signedIn={signedIn} onDone={() => void refresh()} />

      <InvitedNetworksSection people={status?.people} signedIn={signedIn} links={status?.links || []} busy={busy} setBusy={setBusy} onDone={() => void refresh()} />

      <PeopleSection people={status?.people} machines={machines} userGrants={status?.pairs?.grants || []} selfId={status?.self?.machineId || ""} signedIn={signedIn} vaultReady={vaultReady} busy={busy} setBusy={setBusy} onDone={() => void refresh()} />

      {pending.length ? (
        <Sub title="Join requests">
          <PendingJoinList pending={pending} onDone={() => void refresh()} />
        </Sub>
      ) : null}

      <Sub title="Trusted devices">
        {grants.length === 0 ? <p className="text-xs text-fg-muted">No device has been approved on this machine yet.</p> : null}
        {grants.map((grant) => (
          <div key={grant.id} className="flex flex-wrap items-center gap-2" data-testid="trusted-device">
            <div className="min-w-0 flex-1">
              <p className="text-sm text-fg">{grant.name || grant.id}</p>
              <p className="text-xs text-fg-muted">
                {grant.scope === "full" ? "Trusted. Can browse all drives on this machine." : grant.scope === "user" ? "Invited user. Only the folders you granted." : "Paired with a code. Shared folders only."}
              </p>
            </div>
            <Button
              type="button"
              size="sm"
              variant="outline"
              onClick={() => {
                void revokeLinkedGrant({ data: { id: grant.id } }).then(() => refresh());
              }}
            >
              Forget
            </Button>
          </div>
        ))}
      </Sub>

      <Sub title="Your other machines">
        {listNote ? <p className="text-xs text-fg-muted">{listNote}</p> : null}
        {!signedIn ? <p className="text-xs text-fg-muted">Sign in to see the other machines on this login.</p> : null}
        {signedIn && machines.length === 0 && !listNote ? (
          <p className="text-xs text-fg-muted">No other machines yet. Sign in on each one, or wait for an invitation to appear above.</p>
        ) : null}
        {signedIn && !vaultReady && machines.some((row) => row.networkRole !== "user") ? (
          <p className="text-xs text-fg-muted">
            Enter your join password above first, or set one if this account does not have one yet. Own machines join
            with that password and an approval, not a 6-digit code.
          </p>
        ) : null}
        {machines.map((machine) => {
          const link = status?.links?.find((row) => row.machineId === machine.machineId);
          const granted = Boolean(link?.paired);
          const asUser = machine.networkRole === "user";
          const waiting = Boolean(link?.pending && !granted);
          return (
          <div key={machine.machineId} className="flex flex-wrap items-center gap-2 border-t border-border pt-2" data-testid={asUser ? "invited-machine" : "owner-machine"}>
            <div className="min-w-0 flex-1">
              <p className="text-sm text-fg">
                {machine.displayName}{" "}
                <span className="text-xs text-fg-muted">
                  {machine.type}
                  {machine.self ? " · this machine" : ""}
                  {machine.hidden ? " · hidden" : ""}
                  {machine.online ? " · online" : " · offline"}
                  {machine.connect?.via ? ` · ${machine.connect.via}` : ""}
                  {asUser ? " · invited network" : ""}
                </span>
              </p>
              {asUser && machine.grantLabels?.length ? (
                <p className="text-xs text-fg-muted">Folders: {machine.grantLabels.join(", ")}</p>
              ) : null}
              {asUser && waiting ? (
                <p className="text-xs text-fg-muted" data-testid="waiting-for-owner">Waiting for owner approval.</p>
              ) : null}
            </div>
            {machine.self ? null : (
              <>
                {granted ? (
                  <Button asChild type="button" size="sm" disabled={busy}>
                    <Link to="/explorer" search={{ src: machine.machineId }}>
                      {asUser ? "Open folders" : "Open drives"}
                    </Link>
                  </Button>
                ) : waiting ? null : (
                  <Button type="button" size="sm" disabled={busy} onClick={() => void join(machine)} data-testid={asUser ? "invited-machine-join" : "own-machine-join"}>
                    {asUser ? "Request to join" : "Join"}
                  </Button>
                )}
                {granted && status?.explorer?.supported ? (
                  <label className="flex items-center gap-1 text-xs text-fg-muted">
                    <input
                      type="checkbox"
                      className="accent-current"
                      checked={link?.showInExplorer !== false}
                      disabled={busy}
                      onChange={(event) => {
                        const show = event.target.checked;
                        setBusy(true);
                        void setLinkedExplorerVisible({ data: { machineId: machine.machineId, show } })
                          .then((result) => {
                            if (result && "ok" in result && !result.ok) toast.error(result.message || "Could not update the mount");
                            else if (show) toast.success(`Showing ${machine.displayName} in ${status.explorer?.placeName || "Explorer"}`);
                          })
                          .finally(() => {
                            setBusy(false);
                            void refresh();
                          });
                      }}
                    />
                    Show in {status.explorer?.placeName || "Explorer"}
                    {link?.mounted && link.label ? ` · ${link.label}` : ""}
                  </label>
                ) : null}
                {link?.pending && !granted ? (
                  <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void finish(machine.machineId)}>
                    Check approval
                  </Button>
                ) : null}
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  onClick={() =>
                    void disconnectLinkedMachine({ data: { machineId: machine.machineId, forget: true } }).then(() => refresh())
                  }
                >
                  Forget
                </Button>
              </>
            )}
          </div>
          );
        })}
        <p className="text-xs text-fg-muted">
          <span className="text-fg">Join</span> uses your join password and waits for a trusted device on that machine
          to approve. Linked machines also mount in {status?.explorer?.placeName || "Explorer"} under the device name
          and stay mounted. <span className="text-fg">Open drives</span> still browses a machine in the app. The
          6-digit code in Sharing with others is only for someone else&apos;s device to open shared folders.
          {status?.explorer?.needsAdmin ? (
            <span>
              {" "}
              A one-time administrator approval can raise the Windows WebDAV file-size limit so large copies are not
              cut off at 50 MB.
            </span>
          ) : null}
        </p>
      </Sub>
    </Card>
  );
}

/** Sharing with others group: shared folders, 6-digit code, and remote access. */
export function SharingSection() {
  const {
    status, signedIn, machines, busy, setBusy, folders, setFolders, folderPath, setFolderPath, folderAccess, setFolderAccess,
    direct, setDirect, publicHost, setPublicHost, saveShareForm, showCode, pairCode, remoteMinutes, setRemoteMinutes,
    remoteMode, setRemoteMode, refresh,
  } = useLinked();
  const tailnetMachines = machines.filter((machine) => !machine.self && machine.connect?.via === "tailscale");
  return (
    <Card>
      <p className="text-xs text-fg-muted">
        Everyone who is not one of your own machines only sees what you share here. Your own trusted machines do not
        need a shared folder.
      </p>
      <Sub title="Shared folders">
        {folders.length === 0 ? <p className="text-xs text-fg-muted">No folders shared.</p> : null}
        {folders.map((folder) => (
          <div key={folder.path} className="flex flex-wrap items-center gap-2">
            <span className="min-w-0 flex-1 truncate font-mono text-xs">{folder.path}</span>
            <select
              className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
              value={folder.access}
              onChange={(event) =>
                setFolders((prev) =>
                  prev.map((row) =>
                    row.path === folder.path ? { ...row, access: event.target.value === "rw" ? "rw" : "ro" } : row,
                  ),
                )
              }
            >
              <option value="ro">Read-only</option>
              <option value="rw">Read-write</option>
            </select>
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => setFolders((prev) => prev.filter((row) => row.path !== folder.path))}
            >
              Remove
            </Button>
          </div>
        ))}
        <div className="flex flex-wrap gap-2">
          <Input
            value={folderPath}
            placeholder="C:\Users\me\Shared or /home/me/Shared"
            onChange={(event) => setFolderPath(event.target.value)}
          />
          <select
            className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
            value={folderAccess}
            onChange={(event) => setFolderAccess(event.target.value === "rw" ? "rw" : "ro")}
          >
            <option value="ro">Read-only</option>
            <option value="rw">Read-write</option>
          </select>
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={() => {
              const next = folderPath.trim();
              if (!next) return;
              setFolders((prev) => [...prev.filter((row) => row.path !== next), { path: next, access: folderAccess }]);
              setFolderPath("");
            }}
          >
            Add folder
          </Button>
        </div>
      </Sub>

      <Sub title="6-digit code">
        <p className="text-xs text-fg-muted">
          Lets someone else's device open the shared folders above. Give it to them in person. It expires in 10 minutes.
        </p>
        <Button type="button" variant="outline" size="sm" disabled={busy} onClick={() => void showCode()}>
          Show a 6-digit code
        </Button>
        {pairCode ? <p className="font-mono text-lg tracking-widest text-fg">{pairCode}</p> : null}
      </Sub>

      <Sub title="Remote access (outside Tailscale)">
        <label className="flex items-start gap-2 text-sm">
          <input type="checkbox" className="mt-1" checked={direct} onChange={(event) => setDirect(event.target.checked)} />
          <span>I opened this port on the public internet myself. {status?.warning}</span>
        </label>
        {direct ? (
          <div className="space-y-1">
            <Label htmlFor="public-host">Public address</Label>
            <Input
              id="public-host"
              value={publicHost}
              placeholder="203.0.113.10 or home.example.com"
              onChange={(event) => setPublicHost(event.target.value)}
            />
          </div>
        ) : null}
        {signedIn && tailnetMachines.length ? (
          <div className="space-y-2">
            <p className="text-xs text-fg-muted">
              Turn the port forward on for another machine on your Tailscale network. It switches itself off after the
              time you pick.
            </p>
            {status?.edition && !status.edition.remoteAccess ? (
              <p className="rounded-md border border-amber-500/40 bg-amber-500/10 p-2 text-xs text-fg" role="status" data-testid="remote-upgrade-note">
                {status.edition.remoteAccessMessage}{" "}
                <a className="underline underline-offset-4" href="#edition">
                  Open Edition settings
                </a>
              </p>
            ) : null}
            <div className="flex flex-wrap items-center gap-2">
              <select
                className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
                value={remoteMinutes}
                onChange={(event) => setRemoteMinutes(Number(event.target.value))}
                aria-label="Remote access time limit"
              >
                <option value={15}>15 minutes</option>
                <option value={60}>1 hour</option>
                <option value={240}>4 hours</option>
                <option value={1440} disabled={status?.edition ? !status.edition.remote24h : false}>
                  {status?.edition && !status.edition.remote24h ? "24 hours (Elite)" : "24 hours"}
                </option>
              </select>
              <select
                className="rounded-md border border-border bg-bg px-2 py-1 text-xs"
                value={remoteMode}
                onChange={(event) => setRemoteMode(event.target.value === "rw" ? "rw" : "ro")}
                aria-label="Remote access mode"
              >
                <option value="ro">Read-only</option>
                <option value="rw">Read-and-write</option>
              </select>
            </div>
            {tailnetMachines.map((machine) => (
              <div key={machine.machineId} className="flex flex-wrap items-center gap-2">
                <span className="min-w-0 flex-1 text-sm text-fg">{machine.displayName}</span>
                <Button
                  type="button"
                  size="sm"
                  variant="outline"
                  disabled={busy || (status?.edition ? !status.edition.remoteAccess : false)}
                  onClick={() => {
                    setBusy(true);
                    void setMachineRemoteAccess({
                      data: { machineId: machine.machineId, enabled: true, minutes: remoteMinutes, mode: remoteMode },
                    })
                      .then((result) => {
                        if (result.ok) toast.success(result.message);
                        else toast.error(result.message);
                      })
                      .finally(() => setBusy(false));
                  }}
                >
                  Turn on
                </Button>
              </div>
            ))}
          </div>
        ) : null}
        <RemoteAccessBanner access={status?.remoteAccess} machineId="self" onChange={() => void refresh()} />
      </Sub>

      <Button type="button" size="sm" disabled={busy} onClick={() => void saveShareForm()}>
        Save
      </Button>
    </Card>
  );
}
