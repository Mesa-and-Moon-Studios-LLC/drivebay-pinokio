import { createFileRoute, Link } from "@tanstack/react-router";
import { useEffect, useRef, useState } from "react";
import { Monitor, Unplug } from "lucide-react";
import { RedirectToSignIn } from "@/lib/auth/gates";
import { useCurrentUserState } from "@/lib/auth/use-current-user";
import { Button } from "@/components/ui/button";

export const Route = createFileRoute("/remote")({ ssr: false, component: RemoteDesktopPage });

type Status = { enabled: boolean; active: boolean; error?: string };

function RemoteDesktopPage() {
  const { user, isPending } = useCurrentUserState();
  const screenRef = useRef<HTMLDivElement>(null);
  const rfbRef = useRef<{ disconnect: () => void } | null>(null);
  const [status, setStatus] = useState<Status | null>(null);
  const [phase, setPhase] = useState<"idle" | "connecting" | "live" | "error">("idle");
  const [message, setMessage] = useState("");

  useEffect(() => {
    if (!user) return;
    let alive = true;
    fetch("/api/remote-desktop/status", { credentials: "include" })
      .then(async (res) => {
        const body = (await res.json()) as Status & { error?: string };
        if (!alive) return;
        if (!res.ok) setStatus({ enabled: false, active: false, error: body.error || "Unauthorized" });
        else setStatus(body);
      })
      .catch(() => {
        if (alive) setStatus({ enabled: false, active: false, error: "Could not read remote desktop status." });
      });
    return () => {
      alive = false;
    };
  }, [user]);

  useEffect(() => {
    return () => {
      rfbRef.current?.disconnect();
      rfbRef.current = null;
    };
  }, []);

  async function connect() {
    if (!screenRef.current) return;
    setPhase("connecting");
    setMessage("");
    try {
      const minted = await fetch("/api/remote-desktop/session", {
        method: "POST",
        credentials: "include",
        headers: { "content-type": "application/json" },
        body: "{}",
      });
      const session = (await minted.json()) as { token?: string; error?: string };
      if (!minted.ok || !session.token) {
        throw new Error(session.error || "Could not start a remote desktop session.");
      }
      const proto = window.location.protocol === "https:" ? "wss:" : "ws:";
      const url = `${proto}//${window.location.host}/api/remote-desktop/ws?token=${encodeURIComponent(session.token)}`;
      const rfbModule = "/novnc/core/rfb.js";
      const mod = (await import(/* @vite-ignore */ rfbModule)) as {
        default: new (
          target: HTMLElement,
          url: string,
          options?: { shared?: boolean },
        ) => {
          disconnect: () => void;
          scaleViewport: boolean;
          background: string;
          addEventListener: (name: string, fn: (ev: Event) => void) => void;
        };
      };
      rfbRef.current?.disconnect();
      const rfb = new mod.default(screenRef.current, url, { shared: true });
      rfb.scaleViewport = true;
      rfb.background = "#0a0a0b";
      rfb.addEventListener("connect", () => {
        setPhase("live");
        setMessage("Remote session active");
      });
      rfb.addEventListener("disconnect", () => {
        setPhase("idle");
        setMessage("Disconnected");
      });
      rfb.addEventListener("securityfailure", () => {
        setPhase("error");
        setMessage("The host refused the remote desktop session.");
      });
      rfbRef.current = rfb;
    } catch (err) {
      setPhase("error");
      setMessage(err instanceof Error ? err.message : "Could not connect.");
    }
  }

  function disconnect() {
    rfbRef.current?.disconnect();
    rfbRef.current = null;
    setPhase("idle");
    setMessage("Disconnected");
  }

  if (isPending) return <div className="min-h-dvh bg-bg" />;
  if (!user) return <RedirectToSignIn />;

  return (
    <div className="flex h-dvh flex-col bg-bg text-fg">
      <header className="flex items-center gap-3 border-b border-border px-4 py-3">
        <Monitor className="size-4 text-fg-muted" />
        <div className="min-w-0 flex-1">
          <p className="font-mono text-[10px] tracking-[0.16em] text-fg-subtle uppercase">Remote desktop</p>
          <p className="truncate text-sm text-fg">
            {phase === "live" ? "Remote session active" : "View and control this PC"}
          </p>
        </div>
        {phase === "live" ? (
          <Button type="button" variant="danger" size="sm" onClick={disconnect}>
            <Unplug className="size-3.5" />
            Disconnect
          </Button>
        ) : (
          <Button type="button" size="sm" disabled={!status?.enabled || phase === "connecting"} onClick={() => void connect()}>
            {phase === "connecting" ? "Connecting…" : "Connect"}
          </Button>
        )}
        <Link to="/" className="text-sm text-fg-muted underline-offset-4 hover:text-fg hover:underline">
          Files
        </Link>
      </header>
      {status && !status.enabled ? (
        <p className="px-4 py-3 text-sm text-fg-muted">
          Remote desktop is off. Turn it on in Settings on the PC that runs Drivebay.
        </p>
      ) : null}
      {message ? <p className="px-4 py-2 text-xs text-fg-muted">{message}</p> : null}
      <div className="relative min-h-0 flex-1 overflow-hidden bg-bg">
        <div ref={screenRef} className="absolute inset-0" />
      </div>
    </div>
  );
}
