import { useEffect, useState } from "react";
import { Loader2 } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import {
  activateEdition,
  deactivateEdition,
  getEditionStatus,
  linkCurrentEdition,
  linkEdition,
  refreshEdition,
  restoreEdition,
  unlinkEdition,
} from "@/lib/license/license.functions";

type EditionView = Awaited<ReturnType<typeof getEditionStatus>>;
type AccountView = EditionView["account"];
type LinkedRow = { id: string; edition: string; seats: number; seatsUsed: number; state: string; devicesUnlimited: boolean };
type BasicStatus = Omit<EditionView, "account"> & { account?: AccountView };

function day(ts: number | null | undefined) {
  return ts ? new Date(ts * 1000).toLocaleDateString(undefined, { year: "numeric", month: "short", day: "numeric" }) : "";
}

const FREE_LINES = [
  "Link all your own machines, over Tailscale or your local network",
  "Mount them as drives and use the phone as a drive",
  "Share up to 3 folders with other people",
];
const PRO_LINES = [
  "Remote access from a trusted device, read-only or read-and-write, with a timer",
  "Public access over a port you forwarded yourself",
  "More shared folders, and more devices on one license",
];

/** Settings → Edition: current edition, enter a purchase code, deactivate this machine. */
export function EditionCard() {
  const [view, setView] = useState<EditionView | null>(null);
  const [code, setCode] = useState("");
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [linkToAccount, setLinkToAccount] = useState(true);

  /** Apply a status from a call. Calls that do not look at the account keep what the page already knew. */
  function applyStatus(status: BasicStatus) {
    setView((prev: EditionView | null) => ({ ...status, account: status.account !== undefined ? status.account : prev?.account ?? null }));
  }

  async function load() {
    try {
      setView(await getEditionStatus());
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not read the edition.");
    }
  }
  useEffect(() => {
    void load();
  }, []);

  async function onActivate() {
    setBusy(true);
    setError("");
    try {
      const { result, status } = linkToAccount && view?.account?.signedIn ? await linkEdition({ data: { code } }) : await activateEdition({ data: { code } });
      applyStatus(status);
      if (result.ok) {
        setCode("");
        toast.success(result.offline ? "License file accepted." : (result as { linked?: boolean }).linked ? "Activated and linked to your account." : "Activated.");
      } else {
        const devices = (result as { devices?: { name?: string }[] }).devices;
        setError(
          devices?.length
            ? `${result.error} In use on: ${devices.map((d) => d.name || "a device").join(", ")}.`
            : result.error,
        );
      }
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not activate.");
    } finally {
      setBusy(false);
    }
  }

  async function onRefresh() {
    setBusy(true);
    setError("");
    try {
      const { result, status } = await refreshEdition();
      applyStatus(status);
      if (result.ok) toast.success("License refreshed.");
      else setError(result.error || "Could not refresh.");
    } finally {
      setBusy(false);
    }
  }

  async function onDeactivate(force: boolean) {
    setBusy(true);
    setError("");
    try {
      const { result, status } = await deactivateEdition({ data: { force } });
      applyStatus(status);
      if (result.ok) {
        toast.success(result.released ? "This machine was deactivated and the seat is free." : "License removed from this machine.");
      } else {
        setError(`${result.error} You can remove it from this machine anyway; the seat then frees up on its own later.`);
      }
    } finally {
      setBusy(false);
    }
  }

  async function onLinkCurrent() {
    setBusy(true);
    setError("");
    try {
      const { result, status } = await linkCurrentEdition();
      applyStatus(status);
      if (result.ok) toast.success("This license is now linked to your account.");
      else setError(result.error || "Could not link it.");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not link it.");
    } finally {
      setBusy(false);
    }
  }

  async function onRestore() {
    setBusy(true);
    setError("");
    try {
      const { result, status } = await restoreEdition();
      applyStatus(status);
      if (!result.ok) {
        const devices = (result as { devices?: { name?: string }[] }).devices;
        setError(devices?.length ? `${result.error} In use on: ${devices.map((d) => d.name || "a device").join(", ")}.` : result.error || "Could not get your license.");
      } else if (result.linked) toast.success("Your account's license is active on this machine.");
      else if ((result as { skipped?: string }).skipped) toast.message("A license is already working on this machine.");
      else toast.message("No license is linked to this account yet.");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not get your license.");
    } finally {
      setBusy(false);
    }
  }

  async function onUnlink(licenseId: string) {
    setBusy(true);
    setError("");
    try {
      const { result, status } = await unlinkEdition({ data: { licenseId } });
      applyStatus(status);
      if (result.ok) toast.success("Removed from your account. Devices already activated keep working.");
      else setError(result.error || "Could not unlink it.");
    } catch (err) {
      setError(err instanceof Error ? err.message : "Could not unlink it.");
    } finally {
      setBusy(false);
    }
  }

  async function onFile(file: File | undefined) {
    if (!file) return;
    if (file.size > 20_000) {
      setError("That file is too large to be a Drivebay license.");
      return;
    }
    setCode(await file.text());
  }

  if (!view) return <p className="text-sm text-fg-muted">{error || "Checking your edition…"}</p>;
  const paid = view.edition !== "free";
  return (
    <div className="space-y-4" data-testid="edition-card">
      <div className="space-y-2 rounded-md border border-border bg-bg-elevated p-4 text-sm">
        <p className="text-fg">
          Edition: <span className="font-medium">{view.name}</span>
          {view.label ? <span className="text-fg-muted"> · {view.label}</span> : null}
        </p>
        {paid ? (
          <ul className="space-y-1 text-xs text-fg-muted">
            <li>{view.devicesUnlimited ? "Unlimited devices on this license" : `${view.seats} ${view.seats === 1 ? "device" : "devices"} on this license`}</li>
            <li>{view.expires ? `Renews or ends ${day(view.expires)}` : "Does not expire"}</li>
            <li>{view.updatesUntil ? `Updates included until ${day(view.updatesUntil)}` : "Updates included for life"}</li>
            {view.offline ? <li>Offline license file (no check-in needed)</li> : null}
            {view.keyHint ? <li className="font-mono">{view.keyHint}</li> : null}
          </ul>
        ) : (
          <ul className="list-disc space-y-1 pl-5 text-xs text-fg-muted">
            {FREE_LINES.map((line) => (
              <li key={line}>{line}</li>
            ))}
          </ul>
        )}
        {view.detail ? <p className="text-xs text-amber-500" role="status">{view.detail}</p> : null}
      </div>

      <AccountSection
        account={view.account}
        paid={paid && view.status === "active"}
        offline={view.offline}
        busy={busy}
        onLinkCurrent={() => void onLinkCurrent()}
        onRestore={() => void onRestore()}
        onUnlink={(id) => void onUnlink(id)}
      />

      {!paid || view.status !== "active" ? (
        <div className="space-y-2 rounded-md border border-border p-4">
          <p className="text-xs text-fg-muted">Pro and Elite add:</p>
          <ul className="list-disc space-y-1 pl-5 text-xs text-fg-muted">
            {PRO_LINES.map((line) => (
              <li key={line}>{line}</li>
            ))}
          </ul>
          <a className="inline-block text-xs underline underline-offset-4" href={view.upgradeUrl} target="_blank" rel="noreferrer noopener">
            See the editions
          </a>
        </div>
      ) : null}

      <div className="space-y-2">
        <Label htmlFor="edition-code">{paid ? "Use a different code or license file" : "Purchase code or license"}</Label>
        <Input
          id="edition-code"
          value={code}
          placeholder="DBAY-XXXX-XXXX-XXXX-XXXX"
          autoComplete="off"
          spellCheck={false}
          onChange={(event) => setCode(event.target.value)}
        />
        <div className="flex flex-wrap items-center gap-2">
          <Button type="button" size="sm" disabled={busy || code.trim().length < 8} onClick={() => void onActivate()}>
            {busy ? <Loader2 className="size-4 animate-spin" /> : null}
            Activate
          </Button>
          {view.account?.signedIn ? (
            <label className="flex items-center gap-1.5 text-xs text-fg-muted">
              <input type="checkbox" checked={linkToAccount} onChange={(event) => setLinkToAccount(event.target.checked)} />
              Link to my account
            </label>
          ) : null}
          <label className="cursor-pointer text-xs underline underline-offset-4">
            Choose a license file
            <input type="file" accept=".dbaylicense,.txt" className="sr-only" onChange={(event) => void onFile(event.target.files?.[0])} />
          </label>
        </div>
        {error ? <p className="text-xs text-red-500" role="alert">{error}</p> : null}
      </div>

      {view.keyHint ? (
        <div className="flex flex-wrap gap-2">
          {!view.offline ? (
            <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void onRefresh()}>
              Refresh
            </Button>
          ) : null}
          <Button type="button" size="sm" variant="outline" disabled={busy} onClick={() => void onDeactivate(false)}>
            Deactivate this machine
          </Button>
          {error && !busy ? (
            <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => void onDeactivate(true)}>
              Remove anyway
            </Button>
          ) : null}
        </div>
      ) : null}
      <p className="text-xs text-fg-muted">
        Linking a license to your account sends your account id (not your password) and the code to Mesa and Moon. Sign in on another device and the license follows you.
      </p>
      <p className="text-xs text-fg-muted">
        Activation sends the code, a random machine id and this machine's name to Mesa and Moon so devices can be counted. It never sends file names or contents.
      </p>
    </div>
  );
}

const EDITION_LABEL: Record<string, string> = { pro: "Pro", elite: "Elite", enterprise: "Enterprise" };

function AccountSection({
  account,
  paid,
  offline,
  busy,
  onLinkCurrent,
  onRestore,
  onUnlink,
}: {
  account: AccountView | undefined;
  paid: boolean;
  offline: boolean;
  busy: boolean;
  onLinkCurrent: () => void;
  onRestore: () => void;
  onUnlink: (licenseId: string) => void;
}) {
  if (!account) return null;
  if (!account.signedIn) {
    return (
      <p className="rounded-md border border-border p-3 text-xs text-fg-muted" data-testid="edition-account">
        Sign in to Mesa and Moon (Google, Apple or email) above to link your license to your account. Then it follows you to every device you sign in on.
      </p>
    );
  }
  return (
    <div className="space-y-2 rounded-md border border-border p-4 text-xs" data-testid="edition-account">
      <p className="text-fg">
        Your account: <span className="font-medium">{account.email || "signed in"}</span>
      </p>
      {account.linked.length ? (
        <ul className="space-y-1.5 text-fg-muted">
          {account.linked.map((row: LinkedRow) => (
            <li key={row.id} className="flex flex-wrap items-center gap-2">
              <span>
                {EDITION_LABEL[row.edition] || row.edition} ·{" "}
                {row.devicesUnlimited ? "unlimited devices" : `${row.seatsUsed} of ${row.seats} devices`}
                {row.state !== "active" ? ` · ${row.state}` : ""}
              </span>
              <Button type="button" size="sm" variant="ghost" disabled={busy} onClick={() => onUnlink(row.id)}>
                Unlink
              </Button>
            </li>
          ))}
        </ul>
      ) : (
        <p className="text-fg-muted">No license is linked to this account yet.</p>
      )}
      {account.error ? <p className="text-amber-500">{account.error}</p> : null}
      <div className="flex flex-wrap gap-2">
        {paid && !offline && !account.linkedHere ? (
          <Button type="button" size="sm" disabled={busy} onClick={onLinkCurrent}>
            Link this license to my account
          </Button>
        ) : null}
        {!paid && account.linked.length ? (
          <Button type="button" size="sm" disabled={busy} onClick={onRestore}>
            Use my account's license on this machine
          </Button>
        ) : null}
      </div>
    </div>
  );
}
