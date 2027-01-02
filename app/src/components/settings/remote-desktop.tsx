import { useEffect, useState } from "react";
import { Loader2 } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";

type Status = {
  enabled: boolean;
  active: boolean;
  viewers: number;
  canEdit: boolean;
};

export function RemoteDesktopSettings() {
  const [status, setStatus] = useState<Status | null>(null);
  const [busy, setBusy] = useState(false);

  async function refresh() {
    const res = await fetch("/api/remote-desktop/status", { credentials: "include" });
    if (!res.ok) return;
    setStatus((await res.json()) as Status);
  }

  useEffect(() => {
    void refresh();
    const timer = window.setInterval(() => void refresh(), 2000);
    return () => window.clearInterval(timer);
  }, []);

  async function setEnabled(enabled: boolean) {
    setBusy(true);
    try {
      const res = await fetch("/api/remote-desktop/enable", {
        method: "POST",
        credentials: "include",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ enabled }),
      });
      const body = (await res.json()) as { error?: string };
      if (!res.ok) throw new Error(body.error || "Could not save remote desktop.");
      toast.success(enabled ? "Remote desktop: On" : "Remote desktop: Off");
      await refresh();
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Could not save remote desktop.");
    } finally {
      setBusy(false);
    }
  }

  async function kill() {
    setBusy(true);
    try {
      const res = await fetch("/api/remote-desktop/kill", {
        method: "POST",
        credentials: "include",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      if (!res.ok) throw new Error("Could not end the remote session.");
      toast.success("Remote session ended");
      await refresh();
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Could not end the remote session.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="space-y-3">
      <p className="font-mono text-[10px] tracking-[0.16em] text-fg-subtle uppercase">Remote desktop</p>
      <div className="space-y-3 rounded-md border border-border bg-bg-elevated p-4 text-xs text-fg-muted">
        <p className="text-sm text-fg">Remote desktop: {status?.enabled ? "On" : "Off"}</p>
        <p>
          Optional. Off until you turn it on. Viewers use the same Drivebay sign-in as the file browser. The desktop
          stream stays on this PC and travels only through that signed-in session, over Tailscale or your own network.
        </p>
        {status?.active ? (
          <div className="rounded-sm border border-danger/40 bg-bg px-3 py-3">
            <p className="text-sm text-fg">Remote session active</p>
            <p className="mt-1">A signed-in device is viewing or controlling this desktop.</p>
            <Button type="button" variant="danger" size="sm" className="mt-3" disabled={busy} onClick={() => void kill()}>
              {busy ? <Loader2 className="size-4 animate-spin" /> : null}
              End remote session
            </Button>
          </div>
        ) : null}
        {status?.canEdit ? (
          <Button type="button" disabled={busy || !status} onClick={() => void setEnabled(!status?.enabled)}>
            {busy ? <Loader2 className="size-4 animate-spin" /> : null}
            {status?.enabled ? "Turn remote desktop off" : "Turn remote desktop on"}
          </Button>
        ) : (
          <p>Remote desktop can only be turned on or off on this PC.</p>
        )}
      </div>
    </section>
  );
}
