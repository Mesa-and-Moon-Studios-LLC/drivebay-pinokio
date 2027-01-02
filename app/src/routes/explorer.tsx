import { createFileRoute } from "@tanstack/react-router";
import { useEffect, useState, type ComponentType } from "react";

type Search = { src?: string };

export const Route = createFileRoute("/explorer")({
  ssr: false,
  validateSearch: (search: Record<string, unknown>): Search => ({
    src: typeof search.src === "string" && search.src ? search.src : undefined,
  }),
  component: ExplorerPage,
});

function ExplorerPage() {
  const { src } = Route.useSearch();
  const [View, setView] = useState<ComponentType<{ initialSrc?: string }> | null>(null);
  useEffect(() => {
    let alive = true;
    void import("@/components/explorer/machine-explorer").then((mod) => {
      if (alive) setView(() => mod.MachineExplorer);
    });
    return () => {
      alive = false;
    };
  }, []);
  if (!View) return <div className="min-h-dvh bg-bg" />;
  return <View initialSrc={src} />;
}
