import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { Link } from "@tanstack/react-router";
import {
  ArrowDown,
  ArrowLeft,
  ArrowUp,
  CheckSquare,
  ChevronRight,
  ClipboardPaste,
  Copy,
  Download,
  Eye,
  FolderPlus,
  HardDrive,
  Home,
  Loader2,
  Monitor,
  Pencil,
  RefreshCw,
  Scissors,
  Search,
  Smartphone,
  Square,
  Trash2,
  Upload,
  WifiOff,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { FileGlyph } from "@/components/file-icon";
import { DriveMeters, type Volume } from "@/components/explorer/drive-meters";
import { cn } from "@/lib/utils";
import { formatBytes, formatWhen } from "@/lib/files/format";
import { extOf, joinDavPath, normalizeDavPath, sortEntries, uniqueName } from "@/lib/files/explorer-dav.mjs";
import type { FileCategory } from "@/lib/files/types";

type Source = { id: string; name: string; kind: "self" | "desktop" | "phone"; platform: string };
type Entry = { path: string; name: string; directory: boolean; size: number; modified: number | null };
type Policy = { allowUpload: boolean; allowDelete: boolean; allowRename: boolean; allowCreateFolder: boolean } | null;
type Failure = { code: string; message: string };
type Listing = {
  src: string;
  path: string;
  parent: string | null;
  entries: Entry[];
  access: string;
  policy: Policy;
  phone: boolean;
  isRoot: boolean;
};
type ClipItem = { src: string; srcName: string; path: string; name: string; directory: boolean };
type Clip = { mode: "copy" | "cut"; items: ClipItem[] };
type Job = {
  id: string;
  state: "running" | "done" | "error" | "cancelled";
  label: string;
  mode: "copy" | "move";
  bytesDone: number;
  bytesTotal: number;
  filesDone: number;
  filesTotal: number;
  current: string;
  error: string;
  errorCode: string;
};
type Bar =
  | { kind: "rename"; entry: Entry }
  | { kind: "mkdir" }
  | { kind: "delete"; entries: Entry[] }
  | { kind: "upload"; done: number; total: number; sent: number; size: number; current: string; cancel: () => void }
  | { kind: "job"; job: Job; cancel: () => void }
  | null;

const CLIP_KEY = "drivebay.explorer.clip";
const PREVIEW_IMAGE = new Set(["png", "jpg", "jpeg", "gif", "webp", "bmp", "avif", "ico"]);
const PREVIEW_VIDEO = new Set(["mp4", "m4v", "mov", "webm", "mkv", "ogv"]);
const PREVIEW_AUDIO = new Set(["mp3", "m4a", "wav", "ogg", "oga", "flac", "aac", "opus"]);
const PREVIEW_TEXT = new Set(["txt", "md", "json", "log", "csv", "xml", "html", "htm", "js", "ts", "tsx", "jsx", "css", "yml", "yaml", "ini", "conf", "py", "sh", "bat", "ps1", "kt", "java", "c", "h", "cpp", "go", "rs", "toml", "svg"]);

function categoryOf(entry: Entry): FileCategory {
  if (entry.directory) return "folder";
  const ext = extOf(entry.name);
  if (PREVIEW_IMAGE.has(ext)) return "image";
  if (PREVIEW_VIDEO.has(ext)) return "video";
  if (PREVIEW_AUDIO.has(ext)) return "audio";
  if (["zip", "7z", "rar", "tar", "gz", "tgz"].includes(ext)) return "archive";
  if (["js", "ts", "tsx", "jsx", "py", "kt", "java", "c", "cpp", "go", "rs", "sh", "css", "html"].includes(ext)) return "code";
  if (["pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx"].includes(ext)) return "document";
  if (PREVIEW_TEXT.has(ext)) return "text";
  return "other";
}

function previewKind(entry: Entry): "image" | "video" | "audio" | "pdf" | "text" | null {
  const ext = extOf(entry.name);
  if (PREVIEW_IMAGE.has(ext)) return "image";
  if (PREVIEW_VIDEO.has(ext)) return "video";
  if (PREVIEW_AUDIO.has(ext)) return "audio";
  if (ext === "pdf") return "pdf";
  if (PREVIEW_TEXT.has(ext)) return "text";
  return null;
}

function fileUrl(src: string, path: string, download = false) {
  const q = new URLSearchParams({ src, path });
  if (download) q.set("dl", "1");
  return `/api/x/file?${q.toString()}`;
}

async function api<T>(url: string, init?: RequestInit): Promise<T> {
  let res: Response;
  try {
    res = await fetch(url, { credentials: "same-origin", ...init });
  } catch {
    throw new Error("Drivebay on this computer is not answering.");
  }
  if (res.status === 401) throw new Error("Sign in again to keep using the explorer.");
  const text = await res.text();
  try {
    return JSON.parse(text) as T;
  } catch {
    throw new Error(text.slice(0, 200) || `Unexpected answer (HTTP ${res.status}).`);
  }
}

function loadClip(): Clip | null {
  try {
    const raw = sessionStorage.getItem(CLIP_KEY);
    return raw ? (JSON.parse(raw) as Clip) : null;
  } catch {
    return null;
  }
}

function pct(a: number, b: number) {
  return b > 0 ? Math.min(100, Math.round((a / b) * 100)) : 0;
}

export function MachineExplorer({ initialSrc }: { initialSrc?: string }) {
  const [sources, setSources] = useState<Source[]>([]);
  const [peersAllowed, setPeersAllowed] = useState(false);
  const [selfPolicy, setSelfPolicy] = useState<Policy>(null);
  const [src, setSrc] = useState<string>(initialSrc || "self");
  const [listing, setListing] = useState<Listing | null>(null);
  const [volumes, setVolumes] = useState<Record<string, Volume[]>>({});
  const [homeOf, setHomeOf] = useState<Record<string, string>>({});
  const [failure, setFailure] = useState<Failure | null>(null);
  const [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [sort, setSort] = useState<{ key: string; dir: "asc" | "desc" }>({ key: "name", dir: "asc" });
  const [filter, setFilter] = useState("");
  const [showHidden, setShowHidden] = useState(false);
  const [deep, setDeep] = useState<{ q: string; hits: Entry[]; truncated: boolean; busy: boolean } | null>(null);
  const [clip, setClipState] = useState<Clip | null>(null);
  const [bar, setBar] = useState<Bar>(null);
  const [barText, setBarText] = useState("");
  const [barError, setBarError] = useState("");
  const [busy, setBusy] = useState(false);
  const [preview, setPreview] = useState<Entry | null>(null);
  const [previewText, setPreviewText] = useState<string | null>(null);
  const [dragging, setDragging] = useState(false);
  const fileInput = useRef<HTMLInputElement>(null);
  const scroller = useRef<HTMLDivElement>(null);
  const loadToken = useRef(0);
  const [pull, setPull] = useState(0);

  const setClip = useCallback((next: Clip | null) => {
    setClipState(next);
    try {
      if (next) sessionStorage.setItem(CLIP_KEY, JSON.stringify(next));
      else sessionStorage.removeItem(CLIP_KEY);
    } catch {
      /* private mode */
    }
  }, []);

  const load = useCallback(
    async (source: string, path: string | null, opts?: { keepSelection?: boolean; fresh?: boolean }) => {
      const token = ++loadToken.current;
      setLoading(true);
      setFailure(null);
      try {
        const q = new URLSearchParams({ src: source });
        if (path) q.set("path", path);
        else q.set("landing", "1");
        if (opts?.fresh) q.set("fresh", "1");
        const res = await api<
          | ({ ok: true; volumes: Volume[]; name: string } & Listing)
          | ({ ok: false; src?: string; path?: string } & Failure)
        >(`/api/x/list?${q.toString()}`);
        if (token !== loadToken.current) return;
        if (!res.ok) {
          setFailure({ code: res.code, message: res.message });
          setListing((prev) => (prev && prev.src === source ? prev : null));
          return;
        }
        setListing(res);
        if (res.policy && source === "self") setSelfPolicy(res.policy);
        if (res.volumes?.length) setVolumes((prev) => ({ ...prev, [source]: res.volumes }));
        if (!path) setHomeOf((prev) => ({ ...prev, [source]: res.path }));
        if (!opts?.keepSelection) setSelected(new Set());
        setDeep(null);
      } catch (err) {
        if (token !== loadToken.current) return;
        setFailure({ code: "error", message: err instanceof Error ? err.message : "Could not open that folder." });
      } finally {
        if (token === loadToken.current) setLoading(false);
      }
    },
    [],
  );

  // First open: the machine list, then this computer's home folder with its drive meters.
  useEffect(() => {
    setClipState(loadClip());
    let alive = true;
    void (async () => {
      try {
        const res = await api<{ ok: boolean; sources: Source[]; policy: Policy; peersAllowed: boolean }>("/api/x/sources");
        if (!alive) return;
        if (res.ok) {
          setSources(res.sources);
          setSelfPolicy(res.policy);
          setPeersAllowed(res.peersAllowed);
        }
      } catch {
        /* the list call below shows the real error */
      }
      if (alive) void load(initialSrc || "self", null);
    })();
    return () => {
      alive = false;
    };
  }, [load, initialSrc]);

  const current = listing && listing.src === src ? listing : null;
  const path = current?.path ?? "/";
  const source = sources.find((s) => s.id === src);
  const policy: Policy = src === "self" ? selfPolicy : null;
  const readOnly = current ? current.access === "ro" : false;
  const can = {
    upload: !readOnly && (policy ? policy.allowUpload : true),
    mkdir: !readOnly && (policy ? policy.allowCreateFolder : true),
    rename: !readOnly && (policy ? policy.allowRename : true),
    del: !readOnly && (policy ? policy.allowDelete : true),
  };
  const atRoot = path === "/";
  const home = homeOf[src];
  const showMeters = Boolean(current && (atRoot || path === home) && (volumes[src]?.length ?? 0) > 0);

  function switchSource(id: string) {
    if (id === src) return;
    setSrc(id);
    setFilter("");
    setPreview(null);
    setListing(null);
    setBar(null);
    void load(id, null);
  }

  function open(newPath: string) {
    setFilter("");
    setPreview(null);
    void load(src, newPath);
  }

  const visible = useMemo(() => {
    if (!current) return [] as Entry[];
    const q = filter.trim().toLowerCase();
    const base = deep && deep.q === q ? deep.hits : current.entries.filter((e) => (showHidden || !e.name.startsWith(".")) && (!q || e.name.toLowerCase().includes(q)));
    return sortEntries(base, sort.key, sort.dir) as Entry[];
  }, [current, filter, sort, deep, showHidden]);

  const selectedEntries = useMemo(() => visible.filter((e) => selected.has(e.path)), [visible, selected]);

  function toggle(entry: Entry, only = false) {
    setSelected((prev) => {
      if (only) return new Set([entry.path]);
      const next = new Set(prev);
      if (next.has(entry.path)) next.delete(entry.path);
      else next.add(entry.path);
      return next;
    });
  }

  function activate(entry: Entry) {
    if (entry.directory) return open(entry.path);
    if (previewKind(entry)) return void openPreview(entry);
    window.open(fileUrl(src, entry.path, true), "_blank", "noopener");
  }

  async function openPreview(entry: Entry) {
    setPreview(entry);
    setPreviewText(null);
    if (previewKind(entry) === "text") {
      try {
        const res = await fetch(fileUrl(src, entry.path), { headers: { range: "bytes=0-262143" } });
        if (!res.ok && res.status !== 206) throw new Error();
        const text = await res.text();
        setPreviewText(entry.size > 262144 ? `${text}\n\n… showing the first 256 KB` : text);
      } catch {
        setPreviewText("Could not read that file.");
      }
    }
  }

  const refresh = useCallback(() => {
    if (!listing) return void load(src, null);
    return void load(src, listing.path, { keepSelection: true, fresh: true });
  }, [listing, load, src]);

  // ------------------------------------------------------------ actions

  function copySelected(mode: "copy" | "cut", entries = selectedEntries) {
    if (!entries.length) return;
    if (mode === "cut" && !can.rename) return toast.error("Moving is turned off for this folder.");
    setClip({
      mode,
      items: entries.map((e) => ({ src, srcName: source?.name || "This computer", path: e.path, name: e.name, directory: e.directory })),
    });
    setBar(null);
    toast.message(mode === "copy" ? `${entries.length} copied. Open the destination and press Paste here.` : `${entries.length} cut. Open the destination and press Paste here.`);
  }

  async function paste() {
    if (!clip || !current) return;
    if (!can.upload) return toast.error("This folder is read-only.");
    const items = clip.items;
    const mode = clip.mode === "cut" ? "move" : "copy";
    if (mode === "move" && items.some((i) => i.src === src && (path === i.path || path.startsWith(`${i.path}/`)))) {
      return toast.error("A folder cannot be moved into itself.");
    }
    setBusy(true);
    try {
      const res = await api<{ ok: boolean; id?: string; message?: string }>("/api/x/transfer", {
        method: "POST",
        headers: { "content-type": "application/json" },
        body: JSON.stringify({ items: items.map((i) => ({ src: i.src, path: i.path })), dest: { src, path }, mode }),
      });
      if (!res.ok || !res.id) throw new Error(res.message || "Could not start that.");
      setClip(null);
      void followJob(res.id);
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Could not start that.");
    } finally {
      setBusy(false);
    }
  }

  async function followJob(id: string) {
    let cancelled = false;
    const cancel = () => {
      cancelled = true;
      void fetch(`/api/x/transfer?id=${id}`, { method: "DELETE" });
    };
    for (;;) {
      let job: Job | null = null;
      try {
        const res = await api<{ ok: boolean; job?: Job }>(`/api/x/transfer?id=${id}`);
        job = res.ok && res.job ? res.job : null;
      } catch {
        /* keep polling */
      }
      if (job) {
        if (job.state === "running") setBar({ kind: "job", job, cancel });
        else {
          setBar(null);
          if (job.state === "done") toast.success(`${job.mode === "move" ? "Moved" : "Copied"} ${job.filesTotal || job.filesDone} item${(job.filesTotal || job.filesDone) === 1 ? "" : "s"}.`);
          else if (job.state === "cancelled") toast.message("Cancelled.");
          else toast.error(job.error || "The transfer stopped.");
          refresh();
          return;
        }
      } else if (cancelled) {
        setBar(null);
        return;
      }
      await new Promise((r) => setTimeout(r, 500));
    }
  }

  async function runOp(body: { op: "mkdir" | "rename" | "delete"; path: string; name?: string }) {
    const res = await api<{ ok: boolean; path?: string } & Partial<Failure>>("/api/x/op", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ src, ...body }),
    });
    return res;
  }

  async function submitBar() {
    if (!bar || !current) return;
    setBarError("");
    setBusy(true);
    try {
      if (bar.kind === "mkdir") {
        const name = barText.trim();
        if (!name) return setBarError("Type a name.");
        const res = await runOp({ op: "mkdir", path, name });
        if (!res.ok) return setBarError(res.message || "Could not make that folder.");
        setBar(null);
        toast.success(`Created ${name}.`);
        await load(src, path, { keepSelection: true });
      } else if (bar.kind === "rename") {
        const name = barText.trim();
        if (!name) return setBarError("Type a name.");
        const res = await runOp({ op: "rename", path: bar.entry.path, name });
        if (!res.ok) return setBarError(res.message || "Could not rename that.");
        setBar(null);
        await load(src, path);
        if (res.path) setSelected(new Set([res.path]));
      } else if (bar.kind === "delete") {
        let failed = "";
        for (const entry of bar.entries) {
          const res = await runOp({ op: "delete", path: entry.path });
          if (!res.ok) {
            failed = res.message || "Could not delete that.";
            break;
          }
        }
        if (failed) return setBarError(failed);
        setBar(null);
        toast.success(`Deleted ${bar.entries.length} item${bar.entries.length === 1 ? "" : "s"}.`);
        await load(src, path);
      }
    } catch (err) {
      setBarError(err instanceof Error ? err.message : "That did not work.");
    } finally {
      setBusy(false);
    }
  }

  function startRename(entry = selectedEntries[0]) {
    if (!entry || !can.rename) return;
    setBarText(entry.name);
    setBarError("");
    setBar({ kind: "rename", entry });
  }
  function startMkdir() {
    if (!can.mkdir) return;
    setBarText("");
    setBarError("");
    setBar({ kind: "mkdir" });
  }
  function startDelete(entries = selectedEntries) {
    if (!entries.length || !can.del) return;
    setBarError("");
    setBar({ kind: "delete", entries });
  }

  async function upload(files: File[]) {
    if (!current || !files.length) return;
    if (!can.upload) return toast.error("Uploading is turned off for this folder.");
    const taken = new Set(current.entries.map((e) => e.name));
    let cancelled = false;
    let xhr: XMLHttpRequest | null = null;
    const total = files.reduce((n, f) => n + f.size, 0);
    let before = 0;
    let done = 0;
    let failed = 0;
    let lastError = "";
    const cancel = () => {
      cancelled = true;
      xhr?.abort();
    };
    for (const file of files) {
      if (cancelled) break;
      const name = uniqueName(file.name, taken);
      taken.add(name);
      setBar({ kind: "upload", done, total: files.length, sent: before, size: total, current: name, cancel });
      const target = joinDavPath(path, name);
      const outcome = await new Promise<{ ok: boolean; message?: string }>((resolve) => {
        xhr = new XMLHttpRequest();
        xhr.open("PUT", `${fileUrl(src, target)}`);
        xhr.upload.onprogress = (ev) => setBar({ kind: "upload", done, total: files.length, sent: before + ev.loaded, size: total, current: name, cancel });
        xhr.onload = () => {
          let message = "";
          try {
            message = (JSON.parse(xhr!.responseText) as Failure).message;
          } catch {
            /* none */
          }
          resolve({ ok: xhr!.status >= 200 && xhr!.status < 300, message });
        };
        xhr.onerror = () => resolve({ ok: false, message: "The connection dropped." });
        xhr.onabort = () => resolve({ ok: false, message: "Cancelled." });
        xhr.send(file);
      });
      before += file.size;
      if (outcome.ok) done += 1;
      else {
        failed += 1;
        lastError = outcome.message || "Upload failed.";
        if (cancelled) break;
      }
    }
    setBar(null);
    if (done) toast.success(`Uploaded ${done} file${done === 1 ? "" : "s"}.`);
    if (failed && !cancelled) toast.error(lastError);
    await load(src, path, { keepSelection: true });
  }

  async function deepSearch() {
    const q = filter.trim().toLowerCase();
    if (!q || !current) return;
    setDeep({ q, hits: [], truncated: false, busy: true });
    try {
      const res = await api<{ ok: boolean; hits: Entry[]; truncated: boolean; message?: string }>(`/api/x/search?${new URLSearchParams({ src, path, q }).toString()}`);
      if (!res.ok) throw new Error(res.message || "Search failed.");
      setDeep({ q, hits: res.hits, truncated: res.truncated, busy: false });
    } catch (err) {
      setDeep(null);
      toast.error(err instanceof Error ? err.message : "Search failed.");
    }
  }

  function onKeyDown(e: React.KeyboardEvent) {
    const target = e.target as HTMLElement;
    if (target.tagName === "INPUT" || target.tagName === "TEXTAREA") return;
    const mod = e.ctrlKey || e.metaKey;
    if (e.key === "Escape") {
      if (preview) setPreview(null);
      else if (bar && bar.kind !== "job" && bar.kind !== "upload") setBar(null);
      else if (selected.size) setSelected(new Set());
      else if (clip) setClip(null);
    } else if (mod && e.key.toLowerCase() === "a") {
      e.preventDefault();
      setSelected(new Set(visible.map((v) => v.path)));
    } else if (mod && e.key.toLowerCase() === "c") copySelected("copy");
    else if (mod && e.key.toLowerCase() === "x") copySelected("cut");
    else if (mod && e.key.toLowerCase() === "v") void paste();
    else if (e.key === "F2") startRename();
    else if (e.key === "Delete") startDelete();
    else if (e.key === "Backspace" && current?.parent) open(current.parent);
    else if (e.key === "F5") {
      e.preventDefault();
      refresh();
    }
  }

  // pull to refresh (touch)
  const touchStart = useRef<number | null>(null);
  function onTouchStart(e: React.TouchEvent) {
    touchStart.current = scroller.current && scroller.current.scrollTop <= 0 ? e.touches[0].clientY : null;
  }
  function onTouchMove(e: React.TouchEvent) {
    if (touchStart.current == null) return;
    const dy = e.touches[0].clientY - touchStart.current;
    setPull(dy > 0 ? Math.min(dy, 90) : 0);
  }
  function onTouchEnd() {
    if (pull >= 70) refresh();
    touchStart.current = null;
    setPull(0);
  }

  const crumbs = useMemo(() => {
    const parts = path.split("/").filter(Boolean);
    const out = [{ label: source?.name || "This computer", path: "/" }];
    let acc = "";
    for (const part of parts) {
      acc = `${acc}/${part}`;
      out.push({ label: part, path: acc });
    }
    return out;
  }, [path, source]);

  const meters = volumes[src] || [];
  const currentVolume = meters.find((v) => path === v.path || path.startsWith(`${v.path}/`));
  const pasteHere = clip && current ? (clip.items.every((i) => i.src === src && i.path.split("/").slice(0, -1).join("/") === (path === "/" ? "" : path)) && clip.mode === "cut" ? "Already here" : "") : "";
  const sortLabel = (key: string, label: string) => (
    <button
      type="button"
      className={cn("inline-flex items-center gap-1 hover:text-fg", sort.key === key && "text-fg")}
      onClick={() => setSort((s) => (s.key === key ? { key, dir: s.dir === "asc" ? "desc" : "asc" } : { key, dir: "asc" }))}
    >
      {label}
      {sort.key === key ? sort.dir === "asc" ? <ArrowUp className="size-3" /> : <ArrowDown className="size-3" /> : null}
    </button>
  );

  return (
    <div className="flex h-dvh min-h-0 flex-col overflow-hidden bg-bg text-fg outline-none" tabIndex={0} onKeyDown={onKeyDown} data-testid="machine-explorer">
      {/* Pinned action bar: it stays here while you browse, switch folders or switch machines. */}
      <ActionBar
        bar={bar}
        clip={clip}
        busy={busy}
        text={barText}
        error={barError}
        setText={(v) => {
          setBarText(v);
          setBarError("");
        }}
        onSubmit={() => void submitBar()}
        onCancel={() => {
          setBar(null);
          setBarError("");
        }}
        onPaste={() => void paste()}
        onClearClip={() => setClip(null)}
        pasteDisabled={!current || !can.upload || Boolean(pasteHere)}
        pasteNote={!current ? "" : !can.upload ? "This folder is read-only" : pasteHere}
        destination={current ? `${source?.name || ""} ${path === "/" ? "" : "· " + path}` : ""}
      />

      <header className="flex shrink-0 flex-wrap items-center gap-2 border-b border-border px-3 py-2 md:px-4">
        <Button asChild variant="ghost" size="icon-sm" aria-label="Back to files">
          <Link to="/">
            <ArrowLeft />
          </Link>
        </Button>
        <MachineSwitcher sources={sources} value={src} onChange={switchSource} peersAllowed={peersAllowed} />
        <nav className="flex min-w-0 flex-1 items-center gap-0.5 overflow-x-auto text-sm" aria-label="Path">
          {crumbs.map((c, i) => (
            <span key={c.path} className="flex shrink-0 items-center">
              {i > 0 ? <ChevronRight className="size-3.5 text-fg-subtle" /> : null}
              <button
                type="button"
                className={cn("rounded-sm px-1.5 py-1 hover:bg-bg-subtle", i === crumbs.length - 1 ? "font-medium text-fg" : "text-fg-muted")}
                onClick={() => open(c.path)}
              >
                {c.label}
              </button>
            </span>
          ))}
        </nav>
        <div className="flex items-center gap-1">
          <Button variant="ghost" size="icon-sm" aria-label="Go up" title="Up one folder" disabled={!current?.parent} onClick={() => current?.parent && open(current.parent)}>
            <ArrowUp />
          </Button>
          <Button variant="ghost" size="icon-sm" aria-label="Home" title="Home folder" onClick={() => void load(src, null)}>
            <Home />
          </Button>
          <Button variant="ghost" size="icon-sm" aria-label="Refresh" title="Refresh" onClick={refresh}>
            <RefreshCw className={cn(loading && "animate-spin")} />
          </Button>
        </div>
      </header>

      <div className="flex shrink-0 flex-wrap items-center gap-1.5 border-b border-border px-3 py-1.5 md:px-4">
        <Button size="sm" variant="secondary" disabled={!can.mkdir || !current} onClick={startMkdir}>
          <FolderPlus /> New folder
        </Button>
        <Button size="sm" variant="secondary" disabled={!can.upload || !current} onClick={() => fileInput.current?.click()}>
          <Upload /> Upload
        </Button>
        <input
          ref={fileInput}
          type="file"
          multiple
          className="hidden"
          onChange={(e) => {
            const files = Array.from(e.currentTarget.files || []);
            e.currentTarget.value = "";
            void upload(files);
          }}
        />
        <span className="mx-1 hidden h-5 w-px bg-border sm:block" />
        <Button size="sm" variant="ghost" disabled={!selectedEntries.length} onClick={() => copySelected("copy")}>
          <Copy /> Copy
        </Button>
        <Button size="sm" variant="ghost" disabled={!selectedEntries.length || !can.rename} onClick={() => copySelected("cut")}>
          <Scissors /> Cut
        </Button>
        <Button size="sm" variant="ghost" disabled={selectedEntries.length !== 1 || !can.rename} onClick={() => startRename()}>
          <Pencil /> Rename
        </Button>
        <Button size="sm" variant="ghost" disabled={selectedEntries.length !== 1 || selectedEntries[0]?.directory} asChild={selectedEntries.length === 1 && !selectedEntries[0]?.directory}>
          {selectedEntries.length === 1 && !selectedEntries[0]?.directory ? (
            <a href={fileUrl(src, selectedEntries[0].path, true)} download>
              <Download /> Download
            </a>
          ) : (
            <span>
              <Download /> Download
            </span>
          )}
        </Button>
        <Button size="sm" variant="ghost" className="text-danger" disabled={!selectedEntries.length || !can.del} onClick={() => startDelete()}>
          <Trash2 /> Delete
        </Button>
        <div className="ml-auto flex items-center gap-1.5">
          <Button size="sm" variant="ghost" aria-pressed={showHidden} onClick={() => setShowHidden((v) => !v)} title="Show or hide files that start with a dot">
            <Eye /> {showHidden ? "Hide hidden" : "Show hidden"}
          </Button>
          <div className="relative">
            <Search className="pointer-events-none absolute left-2 top-1/2 size-3.5 -translate-y-1/2 text-fg-subtle" />
            <Input
              value={filter}
              onChange={(e) => {
                setFilter(e.target.value);
                setDeep(null);
              }}
              onKeyDown={(e) => {
                if (e.key === "Enter") void deepSearch();
                if (e.key === "Escape") setFilter("");
              }}
              placeholder="Filter this folder"
              className="h-8 w-40 pl-7 text-[13px] sm:w-56"
              aria-label="Filter this folder"
            />
          </div>
          {filter.trim() ? (
            <Button size="sm" variant="ghost" onClick={() => void deepSearch()} disabled={deep?.busy}>
              {deep?.busy ? <Loader2 className="animate-spin" /> : <Search />} Search subfolders
            </Button>
          ) : null}
        </div>
      </div>

      <div
        ref={scroller}
        className="relative min-h-0 flex-1 overflow-y-auto"
        onTouchStart={onTouchStart}
        onTouchMove={onTouchMove}
        onTouchEnd={onTouchEnd}
        onDragOver={(e) => {
          e.preventDefault();
          if (can.upload) setDragging(true);
        }}
        onDragLeave={() => setDragging(false)}
        onDrop={(e) => {
          e.preventDefault();
          setDragging(false);
          if (e.dataTransfer.files.length) void upload(Array.from(e.dataTransfer.files));
        }}
      >
        {pull > 0 ? (
          <div className="flex items-center justify-center gap-2 text-xs text-fg-muted" style={{ height: pull }}>
            <RefreshCw className={cn("size-3.5", pull >= 70 && "text-fg")} /> {pull >= 70 ? "Release to refresh" : "Pull to refresh"}
          </div>
        ) : null}
        {dragging ? (
          <div className="pointer-events-none absolute inset-2 z-10 flex items-center justify-center rounded-md border-2 border-dashed border-accent/60 bg-bg/80 text-sm">
            Drop to upload to {path}
          </div>
        ) : null}

        {showMeters ? <DriveMeters volumes={meters} onOpen={open} current={path} /> : null}

        {failure ? (
          <div className="mx-auto mt-10 flex max-w-md flex-col items-center gap-3 px-4 text-center" role="alert">
            {failure.code === "offline" ? <WifiOff className="size-8 text-fg-subtle" /> : <HardDrive className="size-8 text-fg-subtle" />}
            <p className="text-sm font-medium">{failure.code === "offline" ? "That machine is offline" : failure.code === "denied" ? "Not allowed" : "Could not open this"}</p>
            <p className="text-sm text-fg-muted">{failure.message}</p>
            <div className="flex gap-2">
              <Button size="sm" onClick={() => void load(src, current?.path ?? null)}>
                <RefreshCw /> Try again
              </Button>
              {src !== "self" ? (
                <Button size="sm" variant="secondary" onClick={() => switchSource("self")}>
                  Back to this computer
                </Button>
              ) : null}
            </div>
          </div>
        ) : loading && !current ? (
          <div className="flex justify-center py-16">
            <Loader2 className="size-6 animate-spin text-fg-subtle" />
          </div>
        ) : current ? (
          <>
            <div className="sticky top-0 z-[5] grid grid-cols-[2rem_minmax(0,1fr)_5.5rem] items-center gap-2 border-b border-border bg-bg px-3 py-1.5 text-xs text-fg-subtle md:grid-cols-[2rem_minmax(0,1fr)_6rem_11rem] md:px-4">
              <button type="button" aria-label="Select all" className="flex items-center" onClick={() => setSelected(selected.size === visible.length ? new Set() : new Set(visible.map((v) => v.path)))}>
                {selected.size && selected.size === visible.length ? <CheckSquare className="size-4" /> : <Square className="size-4" />}
              </button>
              <span>{sortLabel("name", "Name")}</span>
              <span className="text-right">{sortLabel("size", "Size")}</span>
              <span className="hidden md:block">{sortLabel("modified", "Modified")}</span>
            </div>
            {deep ? (
              <div className="px-4 py-1.5 text-xs text-fg-muted">
                {deep.busy ? "Searching subfolders…" : `${deep.hits.length} match${deep.hits.length === 1 ? "" : "es"} in this folder and below${deep.truncated ? " (stopped early, narrow the search)" : ""}`}
              </div>
            ) : null}
            {visible.length === 0 && !loading ? (
              <p className="px-4 py-10 text-center text-sm text-fg-muted">{filter.trim() ? "Nothing matches that." : "This folder is empty."}</p>
            ) : null}
            <ul>
              {visible.map((entry) => {
                const isSel = selected.has(entry.path);
                const cut = clip?.mode === "cut" && clip.items.some((i) => i.src === src && i.path === entry.path);
                return (
                  <li
                    key={entry.path}
                    className={cn(
                      "grid cursor-default grid-cols-[2rem_minmax(0,1fr)_5.5rem] items-center gap-2 border-b border-border/40 px-3 py-1.5 text-sm md:grid-cols-[2rem_minmax(0,1fr)_6rem_11rem] md:px-4",
                      isSel ? "bg-accent/15" : "hover:bg-bg-subtle",
                      cut && "opacity-50",
                    )}
                    onClick={(e) => {
                      if (e.ctrlKey || e.metaKey || selected.size > 0) toggle(entry);
                      else activate(entry);
                    }}
                    onDoubleClick={() => activate(entry)}
                    onContextMenu={(e) => {
                      e.preventDefault();
                      toggle(entry, true);
                    }}
                  >
                    <button
                      type="button"
                      aria-label={isSel ? `Deselect ${entry.name}` : `Select ${entry.name}`}
                      className="flex items-center text-fg-muted"
                      onClick={(e) => {
                        e.stopPropagation();
                        toggle(entry);
                      }}
                    >
                      {isSel ? <CheckSquare className="size-4 text-accent" /> : <FileGlyph category={categoryOf(entry)} className="text-fg-muted" />}
                    </button>
                    <span className="min-w-0">
                      <span className="block truncate">{entry.name}</span>
                      {deep ? <span className="block truncate text-xs text-fg-subtle">{entry.path}</span> : null}
                    </span>
                    <span className="text-right text-xs text-fg-muted">{entry.directory ? "" : formatBytes(entry.size)}</span>
                    <span className="hidden text-xs text-fg-muted md:block">{formatWhen(entry.modified)}</span>
                  </li>
                );
              })}
            </ul>
            {currentVolume && !showMeters ? (
              <p className="px-4 py-3 text-xs text-fg-subtle">
                {currentVolume.name}: {formatBytes(currentVolume.free)} free of {formatBytes(currentVolume.total)}
                {readOnly ? " · read-only" : ""}
              </p>
            ) : readOnly ? (
              <p className="px-4 py-3 text-xs text-fg-subtle">Read-only folder</p>
            ) : null}
          </>
        ) : null}
      </div>

      {preview ? <PreviewPane src={src} entry={preview} text={previewText} onClose={() => setPreview(null)} /> : null}
    </div>
  );
}

function MachineSwitcher({ sources, value, onChange, peersAllowed }: { sources: Source[]; value: string; onChange: (id: string) => void; peersAllowed: boolean }) {
  const list = sources.length ? sources : [{ id: "self", name: "This computer", kind: "self" as const, platform: "" }];
  return (
    <div className="flex items-center gap-1" role="tablist" aria-label="Machines">
      {list.map((s) => (
        <button
          key={s.id}
          type="button"
          role="tab"
          aria-selected={s.id === value}
          onClick={() => onChange(s.id)}
          className={cn("inline-flex h-8 items-center gap-1.5 rounded-sm border px-2.5 text-[13px]", s.id === value ? "border-accent/60 bg-accent/15 text-fg" : "border-border text-fg-muted hover:bg-bg-subtle hover:text-fg")}
        >
          {s.kind === "phone" ? <Smartphone className="size-3.5" /> : <Monitor className="size-3.5" />}
          <span className="max-w-32 truncate">{s.name}</span>
        </button>
      ))}
      {!peersAllowed && list.length === 1 ? <span className="hidden text-xs text-fg-subtle lg:inline">Other machines appear when you open this on the PC itself.</span> : null}
    </div>
  );
}

function ActionBar(props: {
  bar: Bar;
  clip: Clip | null;
  busy: boolean;
  text: string;
  error: string;
  setText: (v: string) => void;
  onSubmit: () => void;
  onCancel: () => void;
  onPaste: () => void;
  onClearClip: () => void;
  pasteDisabled: boolean;
  pasteNote: string;
  destination: string;
}) {
  const { bar, clip } = props;
  const inputRef = useRef<HTMLInputElement>(null);
  useEffect(() => {
    if (bar && (bar.kind === "rename" || bar.kind === "mkdir")) {
      const el = inputRef.current;
      if (!el) return;
      el.focus();
      if (bar.kind === "rename") {
        const dot = bar.entry.directory ? -1 : bar.entry.name.lastIndexOf(".");
        el.setSelectionRange(0, dot > 0 ? dot : bar.entry.name.length);
      }
    }
  }, [bar]);
  if (!bar && !clip) return null;
  const shell = "sticky top-0 z-40 flex min-h-12 shrink-0 flex-wrap items-center gap-2 border-b border-border bg-bg-elevated px-3 py-1.5 text-sm shadow-sm md:px-4";

  if (bar?.kind === "rename" || bar?.kind === "mkdir") {
    return (
      <div className={shell} role="dialog" aria-label={bar.kind === "rename" ? "Rename" : "New folder"} data-testid="action-bar">
        <span className="font-medium">{bar.kind === "rename" ? "Rename" : "New folder"}</span>
        <Input
          ref={inputRef}
          value={props.text}
          onChange={(e) => props.setText(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === "Enter") props.onSubmit();
            if (e.key === "Escape") props.onCancel();
          }}
          placeholder={bar.kind === "rename" ? "New name" : "Folder name"}
          className="h-8 min-w-40 flex-1 text-[13px]"
          aria-label="Name"
          aria-invalid={Boolean(props.error)}
        />
        {props.error ? <span className="basis-full text-xs text-danger md:basis-auto" role="alert">{props.error}</span> : null}
        <Button size="sm" disabled={props.busy} onClick={props.onSubmit}>
          {props.busy ? <Loader2 className="animate-spin" /> : null}
          {bar.kind === "rename" ? "Rename" : "Create"}
        </Button>
        <Button size="sm" variant="ghost" onClick={props.onCancel}>
          Cancel
        </Button>
      </div>
    );
  }
  if (bar?.kind === "delete") {
    const first = bar.entries[0]?.name;
    return (
      <div className={shell} role="alertdialog" aria-label="Delete" data-testid="action-bar">
        <Trash2 className="size-4 text-danger" />
        <span className="min-w-0 flex-1 truncate">
          Delete <span className="font-medium">{bar.entries.length === 1 ? first : `${bar.entries.length} items`}</span>? This cannot be undone.
        </span>
        {props.error ? <span className="basis-full text-xs text-danger md:basis-auto" role="alert">{props.error}</span> : null}
        <Button size="sm" variant="danger" disabled={props.busy} onClick={props.onSubmit}>
          {props.busy ? <Loader2 className="animate-spin" /> : null} Delete
        </Button>
        <Button size="sm" variant="ghost" onClick={props.onCancel}>
          Cancel
        </Button>
      </div>
    );
  }
  if (bar?.kind === "upload") {
    const percent = pct(bar.sent, bar.size);
    return (
      <div className={shell} role="status" data-testid="action-bar">
        <Upload className="size-4" />
        <span className="min-w-0 flex-1 truncate">
          Uploading {bar.done + 1} of {bar.total} · {bar.current}
        </span>
        <Progress percent={percent} label={`${formatBytes(bar.sent)} of ${formatBytes(bar.size)}`} />
        <Button size="sm" variant="ghost" onClick={bar.cancel}>
          Cancel
        </Button>
      </div>
    );
  }
  if (bar?.kind === "job") {
    const j = bar.job;
    const percent = j.bytesTotal > 0 ? pct(j.bytesDone, j.bytesTotal) : pct(j.filesDone, j.filesTotal);
    return (
      <div className={shell} role="status" data-testid="action-bar">
        <Loader2 className="size-4 animate-spin" />
        <span className="min-w-0 flex-1 truncate">
          {j.label} {j.current ? <span className="font-medium">{j.current}</span> : "…"}
        </span>
        <Progress percent={percent} label={j.bytesTotal ? `${formatBytes(j.bytesDone)} of ${formatBytes(j.bytesTotal)}` : `${j.filesDone} of ${j.filesTotal}`} />
        <Button size="sm" variant="ghost" onClick={bar.cancel}>
          Cancel
        </Button>
      </div>
    );
  }
  if (clip) {
    const names = clip.items.length === 1 ? clip.items[0].name : `${clip.items[0].name} and ${clip.items.length - 1} more`;
    const from = clip.items[0].srcName;
    return (
      <div className={shell} role="status" data-testid="action-bar paste-bar">
        {clip.mode === "copy" ? <Copy className="size-4 shrink-0 text-fg-muted" /> : <Scissors className="size-4 shrink-0 text-fg-muted" />}
        <span className="min-w-0 flex-1 truncate">
          <span className="font-medium">
            {clip.items.length} item{clip.items.length === 1 ? "" : "s"} to {clip.mode === "copy" ? "paste" : "move"}
          </span>
          <span className="text-fg-muted">
            {" · "}
            {names} from {from}
          </span>
          {props.destination ? <span className="hidden text-fg-subtle md:inline"> → {props.destination}</span> : null}
        </span>
        {props.pasteNote ? <span className="text-xs text-fg-muted">{props.pasteNote}</span> : null}
        <Button size="sm" disabled={props.busy || props.pasteDisabled} onClick={props.onPaste}>
          {props.busy ? <Loader2 className="animate-spin" /> : <ClipboardPaste />} Paste here
        </Button>
        <Button size="sm" variant="ghost" onClick={props.onClearClip}>
          Cancel
        </Button>
      </div>
    );
  }
  return null;
}

function Progress({ percent, label }: { percent: number; label: string }) {
  return (
    <span className="flex min-w-32 items-center gap-2 text-xs text-fg-muted">
      <span className="h-1.5 w-24 overflow-hidden rounded-full bg-bg" role="progressbar" aria-valuenow={percent} aria-valuemin={0} aria-valuemax={100}>
        <span className="block h-full bg-accent transition-[width]" style={{ width: `${percent}%` }} />
      </span>
      <span className="whitespace-nowrap">{percent}% · {label}</span>
    </span>
  );
}

function PreviewPane({ src, entry, text, onClose }: { src: string; entry: Entry; text: string | null; onClose: () => void }) {
  const kind = previewKind(entry);
  const url = fileUrl(src, entry.path);
  return (
    <div className="fixed inset-0 z-50 flex flex-col bg-bg/95 backdrop-blur-sm" role="dialog" aria-label={`Preview ${entry.name}`} data-testid="preview">
      <div className="flex h-12 shrink-0 items-center gap-2 border-b border-border px-3">
        <Eye className="size-4 text-fg-muted" />
        <span className="min-w-0 flex-1 truncate text-sm font-medium">{entry.name}</span>
        <span className="text-xs text-fg-muted">{formatBytes(entry.size)}</span>
        <Button asChild size="sm" variant="secondary">
          <a href={fileUrl(src, entry.path, true)} download>
            <Download /> Download
          </a>
        </Button>
        <Button size="icon-sm" variant="ghost" onClick={onClose} aria-label="Close preview">
          <X />
        </Button>
      </div>
      <div className="flex min-h-0 flex-1 items-center justify-center overflow-auto p-3">
        {kind === "image" ? <img src={url} alt={entry.name} className="max-h-full max-w-full object-contain" /> : null}
        {kind === "video" ? <video src={url} controls autoPlay className="max-h-full max-w-full" /> : null}
        {kind === "audio" ? <audio src={url} controls autoPlay className="w-full max-w-xl" /> : null}
        {kind === "pdf" ? <iframe src={url} title={entry.name} className="h-full w-full rounded-sm border border-border bg-white" /> : null}
        {kind === "text" ? (
          text == null ? <Loader2 className="size-6 animate-spin text-fg-subtle" /> : <pre className="h-full w-full overflow-auto whitespace-pre-wrap break-words rounded-sm border border-border bg-bg-subtle p-3 text-xs">{text}</pre>
        ) : null}
      </div>
    </div>
  );
}

export { normalizeDavPath };
