import { useEffect, useState } from "react";
import { Loader2 } from "lucide-react";
import { toast } from "sonner";
import { getStartupSettings, setStartupMode } from "@/lib/files/api.functions";
import { settingsOnThisPc } from "@/lib/files/client-surface.mjs";

type StartupMode = "off" | "login" | "service";

type Status = {
  available: boolean;
  platform?: string;
  mode: StartupMode;
  loginEnabled: boolean;
  serviceEnabled: boolean;
  serviceInstalled?: boolean;
  serviceRunning?: boolean;
  needsAdminForService?: boolean;
  loginLabel?: string;
  serviceLabel?: string;
  loginDescription?: string;
  serviceDescription?: string;
  serviceSuccess?: string;
  note?: string;
};

function SliderSwitch({
  id,
  label,
  description,
  checked,
  disabled,
  onCheckedChange,
}: {
  id: string;
  label: string;
  description: string;
  checked: boolean;
  disabled?: boolean;
  onCheckedChange: (next: boolean) => void;
}) {
  return (
    <div className="flex flex-1 items-start justify-between gap-3 rounded-md border border-border bg-bg px-3 py-3">
      <label htmlFor={id} className="min-w-0 cursor-pointer">
        <span className="block text-sm text-fg">{label}</span>
        <span className="mt-1 block text-xs text-fg-muted">{description}</span>
      </label>
      <button
        id={id}
        type="button"
        role="switch"
        aria-checked={checked}
        aria-label={label}
        disabled={disabled}
        onClick={() => onCheckedChange(!checked)}
        className={`relative mt-0.5 h-6 w-11 shrink-0 rounded-full transition-colors disabled:opacity-50 ${
          checked ? "bg-fg" : "bg-border"
        }`}
      >
        <span
          className={`absolute top-0.5 left-0.5 block size-5 rounded-full bg-bg shadow transition-transform ${
            checked ? "translate-x-5" : "translate-x-0"
          }`}
        />
      </button>
    </div>
  );
}

export function WindowsStartupCard() {
  const [status, setStatus] = useState<Status | null>(null);
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    if (typeof window === "undefined" || !settingsOnThisPc(window.location.hostname)) return;
    let alive = true;
    getStartupSettings()
      .then((next) => {
        if (alive) setStatus(next);
      })
      .catch(() => {
        if (alive) setStatus(null);
      });
    return () => {
      alive = false;
    };
  }, []);

  if (!status?.available) return null;

  async function apply(next: StartupMode) {
    if (busy) return;
    const previous = status;
    setBusy(true);
    setStatus({
      ...status,
      mode: next,
      loginEnabled: next === "login",
      serviceEnabled: next === "service",
    });
    try {
      const saved = await setStartupMode({ mode: next });
      setStatus({
        ...status,
        ...saved,
        loginEnabled: saved.mode === "login",
        serviceEnabled: saved.mode === "service",
      });
      if (saved.cancelled) {
        toast.error(saved.error || "The administrator prompt was cancelled. The startup setting was not changed.");
        return;
      }
      if (saved.ok === false && saved.error) {
        toast.error(saved.error);
        return;
      }
      if (next === "service") toast.success(saved.serviceSuccess || "Drivebay will start with the computer, even when no one is signed in.");
      else if (next === "login") toast.success("Drivebay will start when you sign in.");
      else toast.success("Drivebay will not start automatically.");
    } catch (err) {
      setStatus(previous);
      toast.error(err instanceof Error ? err.message : "Could not update the startup setting.");
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="space-y-3">
      <p className="font-mono text-[10px] tracking-[0.16em] text-fg-subtle uppercase">Startup</p>
      <div className="space-y-3 rounded-md border border-border bg-bg-elevated p-4">
        <p className="text-xs text-fg-muted">
          Pick one way for Drivebay to start, or leave both off and start it yourself. Turning one on turns the other
          off.
        </p>
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <SliderSwitch
            id="startup-login"
            label={status.loginLabel || "Start when I sign in"}
            description={
              status.loginDescription ||
              "Starts the Drivebay server when you sign in. No administrator permission needed."
            }
            checked={status.mode === "login"}
            disabled={busy}
            onCheckedChange={(on) => void apply(on ? "login" : "off")}
          />
          <SliderSwitch
            id="startup-service"
            label={status.serviceLabel || "Start with the computer (service)"}
            description={
              status.serviceDescription ||
              "Starts at boot, even when no one is signed in. You will be asked for administrator permission once."
            }
            checked={status.mode === "service"}
            disabled={busy}
            onCheckedChange={(on) => void apply(on ? "service" : "off")}
          />
        </div>
        {status.note ? <p className="text-xs text-fg-muted">{status.note}</p> : null}
        {busy ? (
          <p className="flex items-center gap-2 text-xs text-fg-subtle">
            <Loader2 className="size-3.5 animate-spin" />
            Updating startup…
          </p>
        ) : null}
      </div>
    </section>
  );
}

export { WindowsStartupCard as StartupCard };
