import { HardDrive } from "lucide-react";
import { cn } from "@/lib/utils";
import { formatBytes } from "@/lib/files/format";

export type Volume = { name: string; path: string; total: number | null; free: number | null; used: number | null; access: string };

function pct(a: number, b: number) {
  return b > 0 ? Math.min(100, Math.round((a / b) * 100)) : 0;
}

export function DriveMeters({ volumes, onOpen, current }: { volumes: Volume[]; onOpen: (path: string) => void; current: string }) {
  return (
    <section className="border-b border-border px-3 py-3 md:px-4" aria-label="Drives" data-testid="drive-meters">
      <h2 className="mb-2 text-xs font-medium uppercase tracking-wide text-fg-subtle">Drives</h2>
      <div className="grid gap-2 sm:grid-cols-2 lg:grid-cols-3">
        {volumes.map((v) => {
          const used = v.total != null && v.used != null ? v.used : null;
          const percent = v.total ? pct(used ?? 0, v.total) : 0;
          return (
            <button
              key={v.path}
              type="button"
              onClick={() => onOpen(v.path)}
              className={cn("rounded-md border border-border bg-bg-subtle p-3 text-left hover:bg-bg-hover", current === v.path && "border-accent/60")}
            >
              <span className="flex items-center gap-2 text-sm font-medium">
                <HardDrive className="size-4 text-fg-muted" />
                <span className="truncate">{v.name}</span>
                {v.access === "ro" ? <span className="ml-auto rounded-sm bg-bg px-1.5 py-0.5 text-[11px] font-normal text-fg-muted">read-only</span> : null}
              </span>
              <span
                className="mt-2 block h-2 overflow-hidden rounded-full bg-bg-elevated"
                role="progressbar"
                aria-valuenow={percent}
                aria-valuemin={0}
                aria-valuemax={100}
                aria-label={`${v.name} used`}
              >
                <span className={cn("block h-full rounded-full", percent >= 90 ? "bg-danger" : "bg-accent")} style={{ width: `${v.total ? Math.max(percent, used ? 1 : 0) : 0}%` }} />
              </span>
              <span className="mt-1.5 block text-xs text-fg-muted">
                {v.total != null ? `${formatBytes(v.free)} free of ${formatBytes(v.total)} · ${percent}% used` : "Size not available"}
              </span>
            </button>
          );
        })}
      </div>
    </section>
  );
}
