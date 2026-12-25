import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { Link } from "react-router-dom";
import {
  Check,
  ChevronRight,
  Clock,
  Copy,
  Download,
  Eye,
  FolderInput,
  FolderOpen,
  FolderPlus,
  FolderUp,
  HardDrive,
  Info,
  LayoutGrid,
  List,
  LogIn,
  Menu,
  MoreHorizontal,
  Pencil,
  Pin,
  RotateCcw,
  Scissors,
  Search,
  Star,
  Trash2,
  Upload,
  UserPlus,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { ThemeToggle } from "@/components/ThemeToggle";
import { SearchCommandPalette } from "@/features/search/SearchCommandPalette";
import { runGuestSearch } from "@/features/search/guestSearchEngine";
import { clearSearchHistory } from "@/features/search/searchHistory";
import type { SearchResultItem } from "@/features/search/types";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Progress } from "@/components/ui/progress";
import { Sheet, SheetContent, SheetTitle } from "@/components/ui/sheet";
import { FileTypeIcon, FolderIconSvg } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { ACCEPT_ATTRIBUTE } from "@/lib/constants";
import { formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  clearGuestWorkspace,
  formatGuestBytes,
  getGuestBlob,
  getGuestSnapshot,
  GUEST_QUOTA_BYTES,
  guestCopyItems,
  guestCreateFolder,
  guestMoveItems,
  guestPermanentDelete,
  GuestQuotaExceededError,
  guestRecordRecent,
  guestRenameItem,
  guestRestoreItem,
  GuestStorageUnavailableError,
  guestTogglePin,
  guestToggleStar,
  guestTrashItems,
  guestUploadFiles,
  isIndexedDbAvailable,
  subscribeGuestUpdates,
  type GuestFile,
  type GuestFolder,
  type GuestSnapshot,
} from "./guestDb";
import { GuestLimitDialog } from "./GuestLimitDialog";

type GuestTab = "files" | "recent" | "starred" | "trash";
type SortKey = "updatedAt,desc" | "displayName,asc" | "displayName,desc" | "sizeBytes,desc" | "sizeBytes,asc";

interface ClipboardState {
  mode: "cut" | "copy";
  items: Array<{ itemType: "FILE" | "FOLDER"; id: string }>;
}

/**
 * Complete browser-local interactive guest demo workspace (/demo).
 * Stores everything strictly inside IndexedDB (10 MB = 10,000,000 bytes atomic quota).
 * Makes ZERO backend/cloud/auth/CSRF/bootstrap/storage network requests.
 */
export function GuestWorkspacePage() {
  const { openPreview } = useFilePreview();

  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);

  const [snapshot, setSnapshot] = useState<GuestSnapshot | null>(null);
  const [unavailableMsg, setUnavailableMsg] = useState<string | null>(null);
  const [tab, setTab] = useState<GuestTab>("files");
  const [currentFolderId, setCurrentFolderId] = useState<string | null>(null);
  const [viewMode, setViewMode] = useState<"list" | "grid">("list");
  const [sort, setSort] = useState<SortKey>("updatedAt,desc");
  const [search, setSearch] = useState("");
  const [searchOpen, setSearchOpen] = useState(false);
  const [guestSearchFilter, setGuestSearchFilter] = useState<{ query: string; items: SearchResultItem[] } | null>(null);
  const [dragOver, setDragOver] = useState(false);
  const [mobileNavOpen, setMobileNavOpen] = useState(false);

  const [selected, setSelected] = useState<Set<string>>(new Set());
  const [clipboard, setClipboard] = useState<ClipboardState | null>(null);

  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState("");
  const [renameTarget, setRenameTarget] = useState<{ itemType: "FILE" | "FOLDER"; id: string; name: string } | null>(null);
  const [renameValue, setRenameValue] = useState("");
  const [moveTarget, setMoveTarget] = useState<{ mode: "move" | "copy"; items: Array<{ itemType: "FILE" | "FOLDER"; id: string }> } | null>(null);
  const [moveDestId, setMoveDestId] = useState<string | null>(null);
  const [limitDialog, setLimitDialog] = useState<{ open: boolean; requiredBytes?: number }>({ open: false });
  const [clearDialogOpen, setClearDialogOpen] = useState(false);
  const [infoOpen, setInfoOpen] = useState(false);

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === "k") {
        e.preventDefault();
        setSearchOpen((prev) => !prev);
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, []);

  const reload = useCallback(async () => {
    if (!isIndexedDbAvailable()) {
      setUnavailableMsg("Browser-local storage (IndexedDB) is not available in this browser or private mode.");
      return;
    }
    try {
      const snap = await getGuestSnapshot();
      setSnapshot(snap);
      setUnavailableMsg(null);
    } catch (err) {
      setUnavailableMsg(
        err instanceof GuestStorageUnavailableError
          ? err.message
          : "Could not access browser-local storage. Private browsing restrictions may apply."
      );
    }
  }, []);

  useEffect(() => {
    let active = true;
    const load = () => {
      if (!isIndexedDbAvailable()) {
        if (active) {
          setUnavailableMsg(
            "Browser-local storage (IndexedDB) is not available in this browser or private mode."
          );
        }
        return;
      }
      getGuestSnapshot()
        .then((snap) => {
          if (!active) return;
          setSnapshot(snap);
          setUnavailableMsg(null);
        })
        .catch((err) => {
          if (!active) return;
          setUnavailableMsg(
            err instanceof GuestStorageUnavailableError
              ? err.message
              : "Could not access browser-local storage. Private browsing restrictions may apply."
          );
        });
    };
    const timer = window.setTimeout(load, 0);
    const unsub = subscribeGuestUpdates(load);
    return () => {
      active = false;
      window.clearTimeout(timer);
      unsub();
    };
  }, []);

  const folderMap = useMemo(
    () => new Map((snapshot?.folders ?? []).map((f) => [f.folderId, f])),
    [snapshot?.folders]
  );

  const breadcrumbs = useMemo(() => {
    const trail: GuestFolder[] = [];
    let curr = currentFolderId;
    const seen = new Set<string>();
    while (curr) {
      if (seen.has(curr)) break;
      seen.add(curr);
      const f = folderMap.get(curr);
      if (!f || f.state !== "ACTIVE") break;
      trail.unshift(f);
      curr = f.parentFolderId;
    }
    return trail;
  }, [currentFolderId, folderMap]);

  const usedBytes = snapshot?.quota.usedBytes ?? 0;
  const availableBytes = Math.max(0, GUEST_QUOTA_BYTES - usedBytes);
  const usagePct = Math.min(100, (usedBytes / GUEST_QUOTA_BYTES) * 100);

  const handleUploadEntries = async (
    entries: Array<{ file: File; folderId: string | null; relativeDirPath?: string }>
  ) => {
    try {
      const res = await guestUploadFiles(entries);
      if (res.uploaded.length > 0) {
        toast.success(
          `Saved ${res.uploaded.length} file${res.uploaded.length === 1 ? "" : "s"} locally on this device.`
        );
      }
      if (res.rejectedUnsupported.length > 0) {
        toast.warning(
          `Skipped ${res.rejectedUnsupported.length} unsupported file${res.rejectedUnsupported.length === 1 ? "" : "s"} (HTML/SVG/executables are blocked).`
        );
      }
      await reload();
    } catch (err) {
      if (err instanceof GuestQuotaExceededError) {
        setLimitDialog({ open: true, requiredBytes: err.requiredBytes });
      } else {
        toast.error(err instanceof Error ? err.message : "Upload failed.");
      }
    }
  };

  const handleFilePick = (e: ChangeEvent<HTMLInputElement>) => {
    const list = e.target.files;
    if (!list || list.length === 0) return;
    const entries = Array.from(list).map((file) => ({
      file,
      folderId: currentFolderId,
    }));
    e.target.value = "";
    void handleUploadEntries(entries);
  };

  const handleFolderPick = (e: ChangeEvent<HTMLInputElement>) => {
    const list = e.target.files;
    if (!list || list.length === 0) return;
    const entries = Array.from(list).map((file) => {
      const rel = (file as File & { webkitRelativePath?: string }).webkitRelativePath || "";
      const parts = rel.split("/");
      parts.pop();
      return {
        file,
        folderId: currentFolderId,
        relativeDirPath: parts.join("/") || undefined,
      };
    });
    e.target.value = "";
    void handleUploadEntries(entries);
  };

  const handleDrop = async (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setDragOver(false);
    const items = e.dataTransfer?.items;
    const entries: Array<{ file: File; folderId: string | null; relativeDirPath?: string }> = [];

    if (items && items.length > 0) {
      const readEntry = async (entry: FileSystemEntry, prefix: string): Promise<void> => {
        if (entry.isFile) {
          const f = await new Promise<File>((resolve, reject) =>
            (entry as FileSystemFileEntry).file(resolve, reject)
          );
          entries.push({ file: f, folderId: currentFolderId, relativeDirPath: prefix || undefined });
        } else if (entry.isDirectory) {
          const reader = (entry as FileSystemDirectoryEntry).createReader();
          const subPath = prefix ? `${prefix}/${entry.name}` : entry.name;
          // Loop readEntries until empty (browsers cap each batch at ~100 entries).
          let batch: FileSystemEntry[];
          do {
            batch = await new Promise<FileSystemEntry[]>((resolve, reject) =>
              reader.readEntries(resolve, reject)
            );
            for (const child of batch) {
              await readEntry(child, subPath);
            }
          } while (batch.length > 0);
        }
      };

      const fsEntries: FileSystemEntry[] = [];
      for (const item of Array.from(items)) {
        const entry = item.webkitGetAsEntry?.();
        if (entry) fsEntries.push(entry);
      }
      if (fsEntries.length > 0) {
        for (const entry of fsEntries) {
          await readEntry(entry, "");
        }
      }
    }

    if (entries.length === 0 && e.dataTransfer?.files?.length) {
      for (const f of Array.from(e.dataTransfer.files)) {
        entries.push({ file: f, folderId: currentFolderId });
      }
    }

    if (entries.length > 0) {
      await handleUploadEntries(entries);
    }
  };

  const handleDownloadGuestFile = async (f: GuestFile) => {
    const blob = await getGuestBlob(f.fileId);
    if (!blob) {
      toast.error("File bytes are no longer available in this browser.");
      return;
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = f.displayName;
    document.body.appendChild(a);
    a.click();
    a.remove();
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    await guestRecordRecent(f.fileId);
    await reload();
  };

  const handleOpenPreview = (target: GuestFile, list: GuestFile[]) => {
    const previewItems = list.map((f) => ({
      id: f.fileId,
      displayName: f.displayName,
      contentType: f.contentType,
      sizeBytes: f.sizeBytes,
      updatedAt: f.updatedAt,
      source: "guest" as const,
      getBlob: () => getGuestBlob(f.fileId),
      onDownload: () => handleDownloadGuestFile(f),
    }));
    const idx = list.findIndex((f) => f.fileId === target.fileId);
    openPreview(previewItems, Math.max(0, idx), { recordAccess: false });
    void guestRecordRecent(target.fileId).then(() => reload());
  };

  const activeFolders = useMemo(
    () => (snapshot?.folders ?? []).filter((f) => f.state === "ACTIVE"),
    [snapshot?.folders]
  );
  const activeFiles = useMemo(
    () => (snapshot?.files ?? []).filter((f) => f.state === "ACTIVE"),
    [snapshot?.files]
  );

  const visibleFolders = useMemo(() => {
    const q = search.trim().toLowerCase();
    return activeFolders
      .filter((f) => f.parentFolderId === currentFolderId && (!q || f.displayName.toLowerCase().includes(q)))
      .sort((a, b) => a.displayName.localeCompare(b.displayName));
  }, [activeFolders, currentFolderId, search]);

  const visibleFiles = useMemo(() => {
    const q = search.trim().toLowerCase();
    const list = activeFiles.filter(
      (f) => f.folderId === currentFolderId && (!q || f.displayName.toLowerCase().includes(q))
    );
    return list.sort((a, b) => {
      switch (sort) {
        case "displayName,asc":
          return a.displayName.localeCompare(b.displayName);
        case "displayName,desc":
          return b.displayName.localeCompare(a.displayName);
        case "sizeBytes,desc":
          return b.sizeBytes - a.sizeBytes;
        case "sizeBytes,asc":
          return a.sizeBytes - b.sizeBytes;
        default:
          return b.updatedAt.localeCompare(a.updatedAt);
      }
    });
  }, [activeFiles, currentFolderId, search, sort]);

  const trashedFiles = useMemo(
    () => (snapshot?.files ?? []).filter((f) => f.state === "TRASHED" && f.deletedByFolderId === null),
    [snapshot?.files]
  );
  const trashedFolders = useMemo(
    () => (snapshot?.folders ?? []).filter((f) => f.state === "TRASHED" && f.deletedByFolderId === null),
    [snapshot?.folders]
  );

  const pinnedFolders = useMemo(
    () =>
      (snapshot?.pinnedFolderIds ?? [])
        .map((id) => folderMap.get(id))
        .filter((f): f is GuestFolder => Boolean(f && f.state === "ACTIVE")),
    [snapshot?.pinnedFolderIds, folderMap]
  );

  const recentFiles = useMemo(
    () =>
      (snapshot?.recentFileIds ?? [])
        .map((r) => ({ file: activeFiles.find((f) => f.fileId === r.fileId), accessedAt: r.accessedAt }))
        .filter((x): x is { file: GuestFile; accessedAt: string } => Boolean(x.file)),
    [snapshot?.recentFileIds, activeFiles]
  );

  const starredFiles = useMemo(
    () => activeFiles.filter((f) => snapshot?.starredIds.has(`FILE:${f.fileId}`)),
    [activeFiles, snapshot?.starredIds]
  );
  const starredFolders = useMemo(
    () => activeFolders.filter((f) => snapshot?.starredIds.has(`FOLDER:${f.folderId}`)),
    [activeFolders, snapshot?.starredIds]
  );

  const toggleSelect = (key: string) => {
    setSelected((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const handlePaste = async () => {
    if (!clipboard || clipboard.items.length === 0) return;
    try {
      if (clipboard.mode === "cut") {
        await guestMoveItems(clipboard.items, currentFolderId);
        setClipboard(null);
        toast.success("Moved items.");
      } else {
        await guestCopyItems(clipboard.items, currentFolderId);
        toast.success("Copied items.");
      }
      setSelected(new Set());
      await reload();
    } catch (err) {
      if (err instanceof GuestQuotaExceededError) {
        setLimitDialog({ open: true, requiredBytes: err.requiredBytes });
      } else {
        toast.error(err instanceof Error ? err.message : "Operation failed.");
      }
    }
  };

  const handleClearWorkspace = async () => {
    try {
      await clearGuestWorkspace();
      setClearDialogOpen(false);
      setCurrentFolderId(null);
      setSelected(new Set());
      setClipboard(null);
      toast.success("Demo workspace cleared.");
      await reload();
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Could not clear workspace.");
    }
  };

  const renderSidebar = (onNav?: () => void) => (
    <div className="flex h-full flex-col bg-sidebar text-sidebar-foreground">
      <div className="flex h-14 items-center justify-between border-b border-sidebar-border px-4">
        <Link to="/demo" onClick={() => { setTab("files"); setCurrentFolderId(null); onNav?.(); }} className="flex items-center">
          <ObstrixLogo size="sm" />
        </Link>
        <Badge variant="outline" className="border-amber-500/40 bg-amber-500/10 text-[10px] text-amber-600 dark:text-amber-300">
          Demo
        </Badge>
      </div>

      <div className="p-3">
        <DropdownMenu>
          <DropdownMenuTrigger asChild>
            <Button className="w-full justify-start gap-2">
              <Upload className="h-4 w-4" />
              New / Upload
            </Button>
          </DropdownMenuTrigger>
          <DropdownMenuContent align="start" className="w-52">
            <DropdownMenuItem onClick={() => fileInputRef.current?.click()}>
              <Upload className="mr-2 h-4 w-4" />
              Upload files
            </DropdownMenuItem>
            <DropdownMenuItem onClick={() => folderInputRef.current?.click()}>
              <FolderUp className="mr-2 h-4 w-4" />
              Upload folder
            </DropdownMenuItem>
            <DropdownMenuSeparator />
            <DropdownMenuItem onClick={() => { setNewFolderName(""); setNewFolderOpen(true); }}>
              <FolderPlus className="mr-2 h-4 w-4" />
              New folder
            </DropdownMenuItem>
          </DropdownMenuContent>
        </DropdownMenu>
      </div>

      <nav aria-label="Demo workspace" className="flex-1 space-y-1 overflow-y-auto px-3 py-1">
        {(
          [
            ["files", "My Files", FolderOpen],
            ["recent", "Recent", Clock],
            ["starred", "Starred", Star],
            ["trash", "Recycle Bin", Trash2],
          ] as const
        ).map(([id, label, Icon]) => (
          <button
            key={id}
            type="button"
            onClick={() => {
              setTab(id);
              setSelected(new Set());
              if (id === "files") setCurrentFolderId(null);
              onNav?.();
            }}
            className={cn(
              "flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-sm font-medium transition-colors cursor-pointer",
              tab === id
                ? "bg-sidebar-accent text-sidebar-accent-foreground"
                : "text-muted-foreground hover:bg-sidebar-accent/50 hover:text-foreground"
            )}
          >
            <Icon className="h-4 w-4" />
            {label}
          </button>
        ))}

        {pinnedFolders.length > 0 && (
          <div className="pt-4">
            <p className="px-3 pb-1 text-[10px] font-semibold uppercase tracking-wider text-muted-foreground">
              Pinned
            </p>
            {pinnedFolders.map((pf) => (
              <button
                key={pf.folderId}
                type="button"
                onClick={() => {
                  setTab("files");
                  setCurrentFolderId(pf.folderId);
                  onNav?.();
                }}
                className="flex w-full items-center gap-2 rounded-lg px-3 py-1.5 text-xs text-muted-foreground hover:bg-sidebar-accent/50 hover:text-foreground cursor-pointer"
              >
                <Pin className="h-3 w-3 shrink-0" />
                <span className="truncate">{pf.displayName}</span>
              </button>
            ))}
          </div>
        )}
      </nav>

      {/* Strict 10 MB Guest Storage Meter */}
      <div className="border-t border-sidebar-border p-3.5 space-y-2.5">
        <div className="flex items-center justify-between text-xs">
          <span className="inline-flex items-center gap-1.5 font-medium text-foreground">
            <HardDrive className="h-3.5 w-3.5 text-brand-turquoise-deep" />
            Demo storage
          </span>
          <button
            type="button"
            aria-label="About browser-local demo storage"
            onClick={() => setInfoOpen(true)}
            className="text-muted-foreground hover:text-foreground cursor-pointer"
          >
            <Info className="h-3.5 w-3.5" />
          </button>
        </div>
        <Progress value={usagePct} className="h-1.5" />
        <div className="flex items-center justify-between font-mono text-[11px] text-muted-foreground tabular-nums">
          <span>{formatGuestBytes(usedBytes)} used</span>
          <span>{formatGuestBytes(availableBytes)} free</span>
        </div>
        <p className="text-[10.5px] text-muted-foreground">
          {formatGuestBytes(GUEST_QUOTA_BYTES)} limit · Saved on this device
        </p>

        <div className="space-y-1.5 pt-1">
          <Button size="sm" className="w-full h-8 text-xs" asChild>
            <Link to="/register">
              <UserPlus className="mr-1.5 h-3.5 w-3.5" />
              Create account
            </Link>
          </Button>
          <div className="flex gap-1.5">
            <Button variant="outline" size="sm" className="flex-1 h-7 text-xs" asChild>
              <Link to="/login">
                <LogIn className="mr-1 h-3 w-3" />
                Sign in
              </Link>
            </Button>
            <Button
              variant="ghost"
              size="sm"
              className="h-7 px-2 text-xs text-destructive hover:text-destructive"
              onClick={() => setClearDialogOpen(true)}
            >
              Clear
            </Button>
          </div>
        </div>
      </div>
    </div>
  );

  if (unavailableMsg) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-background p-6">
        <div className="max-w-md rounded-2xl border border-border bg-card p-8 text-center space-y-4">
          <HardDrive className="mx-auto h-10 w-10 text-amber-500" />
          <h1 className="font-display text-lg font-semibold">Demo workspace unavailable</h1>
          <p className="text-sm text-muted-foreground">{unavailableMsg}</p>
          <div className="flex justify-center gap-2 pt-2">
            <Button asChild><Link to="/register">Create account</Link></Button>
            <Button variant="outline" asChild><Link to="/login">Sign in</Link></Button>
          </div>
        </div>
      </div>
    );
  }

  return (
    <div
      className="flex min-h-screen bg-background text-foreground"
      onDragOver={(e) => {
        e.preventDefault();
        setDragOver(true);
      }}
      onDragLeave={(e) => {
        if (e.currentTarget === e.target) setDragOver(false);
      }}
      onDrop={(e) => void handleDrop(e)}
    >
      <input ref={fileInputRef} type="file" multiple accept={ACCEPT_ATTRIBUTE} className="hidden" onChange={handleFilePick} />
      <input
        ref={folderInputRef}
        type="file"
        multiple
        webkitdirectory=""
        className="hidden"
        onChange={handleFolderPick}
      />

      {/* Desktop sidebar */}
      <aside className="hidden w-[252px] shrink-0 border-r border-sidebar-border lg:block">
        {renderSidebar()}
      </aside>

      {/* Mobile sidebar sheet */}
      <Sheet open={mobileNavOpen} onOpenChange={setMobileNavOpen}>
        <SheetContent side="left" className="w-[268px] p-0">
          <SheetTitle className="sr-only">Demo navigation</SheetTitle>
          {renderSidebar(() => setMobileNavOpen(false))}
        </SheetContent>
      </Sheet>

      <div className="flex min-w-0 flex-1 flex-col">
        {/* Top bar */}
        <header className="flex h-14 shrink-0 items-center justify-between gap-3 border-b border-border bg-background/95 px-4 lg:px-6">
          <div className="flex min-w-0 items-center gap-2">
            <Button
              variant="ghost"
              size="icon-sm"
              className="lg:hidden"
              aria-label="Open menu"
              onClick={() => setMobileNavOpen(true)}
            >
              <Menu className="h-4 w-4" />
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="hidden h-8 w-56 items-center justify-between gap-2 px-2.5 text-xs font-normal text-muted-foreground sm:inline-flex md:w-72 cursor-pointer"
              onClick={() => setSearchOpen(true)}
              aria-label="Search local demo files"
            >
              <span className="inline-flex items-center gap-2 truncate">
                <Search className="h-3.5 w-3.5 shrink-0" />
                <span className="truncate">Search demo files…</span>
              </span>
              <kbd className="rounded border border-border bg-muted px-1.5 py-0.5 font-mono text-[10px]">
                Ctrl K
              </kbd>
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="sm:hidden"
              onClick={() => setSearchOpen(true)}
              aria-label="Search local demo files"
            >
              <Search className="h-4 w-4" />
            </Button>
            <Badge
              variant="outline"
              className="hidden items-center gap-1 border-amber-500/30 bg-amber-500/10 text-[11px] text-amber-600 dark:text-amber-300 md:inline-flex"
            >
              Demo workspace · Files saved on this device
            </Badge>
          </div>
          <div className="flex shrink-0 items-center gap-2">
            <ThemeToggle />
            <Button variant="ghost" size="sm" className="h-8 text-xs" asChild>
              <Link to="/login">Exit demo</Link>
            </Button>
          </div>
        </header>

        {/* Main workspace content */}
        <main className="flex-1 overflow-y-auto p-4 lg:p-8 space-y-5">
          {tab === "files" && (
            <>
              <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
                <div className="min-w-0">
                  <div className="flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
                    {breadcrumbs.length > 0 && (
                      <>
                        <button
                          type="button"
                          onClick={() => setCurrentFolderId(null)}
                          className="hover:text-foreground hover:underline cursor-pointer"
                        >
                          My Files
                        </button>
                        {breadcrumbs.map((bc) => (
                          <span key={bc.folderId} className="inline-flex items-center gap-1">
                            <ChevronRight className="h-3 w-3" />
                            <button
                              type="button"
                              onClick={() => setCurrentFolderId(bc.folderId)}
                              className="hover:text-foreground hover:underline cursor-pointer"
                            >
                              {bc.displayName}
                            </button>
                          </span>
                        ))}
                      </>
                    )}
                  </div>
                  <h1 className="font-display text-2xl font-semibold tracking-tight">
                    {breadcrumbs.length > 0 ? breadcrumbs[breadcrumbs.length - 1].displayName : "My Files"}
                  </h1>
                  <p className="mt-0.5 text-xs text-muted-foreground">
                    Local browser workspace · Never uploaded to the cloud
                  </p>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  {clipboard && (
                    <Button size="sm" variant="outline" onClick={() => void handlePaste()}>
                      Paste ({clipboard.items.length})
                    </Button>
                  )}
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => { setNewFolderName(""); setNewFolderOpen(true); }}
                  >
                    <FolderPlus className="mr-1.5 h-3.5 w-3.5" />
                    New folder
                  </Button>
                  <select
                    aria-label="Sort items"
                    value={sort}
                    onChange={(e) => setSort(e.target.value as SortKey)}
                    className="h-8 rounded-md border border-input bg-card px-2.5 text-xs"
                  >
                    <option value="updatedAt,desc">Newest</option>
                    <option value="displayName,asc">Name A–Z</option>
                    <option value="displayName,desc">Name Z–A</option>
                    <option value="sizeBytes,desc">Largest</option>
                    <option value="sizeBytes,asc">Smallest</option>
                  </select>
                  <div className="inline-flex rounded-lg border border-border bg-card p-0.5">
                    <button
                      type="button"
                      aria-label="List view"
                      onClick={() => setViewMode("list")}
                      className={cn("rounded p-1 cursor-pointer", viewMode === "list" && "bg-secondary")}
                    >
                      <List className="h-3.5 w-3.5" />
                    </button>
                    <button
                      type="button"
                      aria-label="Grid view"
                      onClick={() => setViewMode("grid")}
                      className={cn("rounded p-1 cursor-pointer", viewMode === "grid" && "bg-secondary")}
                    >
                      <LayoutGrid className="h-3.5 w-3.5" />
                    </button>
                  </div>
                </div>
              </div>

              {/* Bulk selection bar */}
              {selected.size > 0 && (
                <div className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-border bg-card px-4 py-2 text-xs">
                  <span className="font-medium">{selected.size} selected</span>
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Button
                      size="sm"
                      variant="outline"
                      className="h-7 text-xs"
                      onClick={() => {
                        const list = Array.from(selected).map((k) => {
                          const [t, id] = k.split(":");
                          return { itemType: t as "FILE" | "FOLDER", id };
                        });
                        setClipboard({ mode: "cut", items: list });
                        toast.info(`Cut ${list.length} item(s)`);
                      }}
                    >
                      <Scissors className="mr-1 h-3 w-3" /> Cut
                    </Button>
                    <Button
                      size="sm"
                      variant="outline"
                      className="h-7 text-xs"
                      onClick={() => {
                        const list = Array.from(selected).map((k) => {
                          const [t, id] = k.split(":");
                          return { itemType: t as "FILE" | "FOLDER", id };
                        });
                        setClipboard({ mode: "copy", items: list });
                        toast.info(`Copied ${list.length} item(s)`);
                      }}
                    >
                      <Copy className="mr-1 h-3 w-3" /> Copy
                    </Button>
                    <Button
                      size="sm"
                      variant="destructive"
                      className="h-7 text-xs"
                      onClick={async () => {
                        const list = Array.from(selected).map((k) => {
                          const [t, id] = k.split(":");
                          return { itemType: t as "FILE" | "FOLDER", id };
                        });
                        await guestTrashItems(list);
                        setSelected(new Set());
                        toast.success("Moved to Recycle Bin.");
                        await reload();
                      }}
                    >
                      <Trash2 className="mr-1 h-3 w-3" /> Trash
                    </Button>
                    <Button size="sm" variant="ghost" className="h-7 text-xs" onClick={() => setSelected(new Set())}>
                      <X className="h-3 w-3" />
                    </Button>
                  </div>
                </div>
              )}

              {visibleFolders.length === 0 && visibleFiles.length === 0 ? (
                <EmptyState
                  variant="files"
                  title={currentFolderId ? "This folder is empty" : "Try OBSTRIX locally"}
                  description="Upload or drag-and-drop files and folders here. Everything stays in this browser with a 10 MB free demo quota."
                  action={
                    <div className="flex flex-wrap justify-center gap-2">
                      <Button size="sm" onClick={() => fileInputRef.current?.click()}>
                        <Upload className="mr-1.5 h-3.5 w-3.5" />
                        Upload files
                      </Button>
                      <Button size="sm" variant="outline" onClick={() => { setNewFolderName(""); setNewFolderOpen(true); }}>
                        <FolderPlus className="mr-1.5 h-3.5 w-3.5" />
                        New folder
                      </Button>
                    </div>
                  }
                />
              ) : viewMode === "list" ? (
                <div className="overflow-x-auto rounded-2xl border border-border bg-card">
                  <table className="w-full text-sm">
                    <thead className="border-b border-border bg-muted/40 text-left text-xs text-muted-foreground">
                      <tr>
                        <th className="w-10 pl-4 pr-1 py-2.5"></th>
                        <th className="px-3 py-2.5 font-medium">Name</th>
                        <th className="hidden sm:table-cell px-4 py-2.5 font-medium">Size</th>
                        <th className="hidden md:table-cell px-4 py-2.5 font-medium">Storage</th>
                        <th className="hidden lg:table-cell px-4 py-2.5 font-medium">Modified</th>
                        <th className="px-4 py-2.5 text-right font-medium">Actions</th>
                      </tr>
                    </thead>
                    <tbody className="divide-y divide-border">
                      {visibleFolders.map((folder) => {
                        const key = `FOLDER:${folder.folderId}`;
                        const starred = snapshot?.starredIds.has(key) ?? false;
                        const pinned = snapshot?.pinnedFolderIds.includes(folder.folderId) ?? false;
                        return (
                          <tr key={key} className="group hover:bg-secondary/40">
                            <td className="pl-4 pr-1 py-2.5">
                              <input
                                type="checkbox"
                                checked={selected.has(key)}
                                onChange={() => toggleSelect(key)}
                                aria-label={`Select folder ${folder.displayName}`}
                                className="h-4 w-4 accent-primary cursor-pointer"
                              />
                            </td>
                            <td className="px-3 py-2.5">
                              <button
                                type="button"
                                onClick={() => setCurrentFolderId(folder.folderId)}
                                className="flex items-center gap-3 text-left font-medium hover:text-primary cursor-pointer"
                              >
                                <FolderIconSvg className="h-6 w-7 shrink-0" />
                                <span className="truncate">{folder.displayName}</span>
                              </button>
                            </td>
                            <td className="hidden sm:table-cell px-4 py-2.5 text-xs text-muted-foreground">—</td>
                            <td className="hidden md:table-cell px-4 py-2.5 text-xs text-muted-foreground">Local device</td>
                            <td className="hidden lg:table-cell px-4 py-2.5 text-xs text-muted-foreground">{formatRelativeDate(folder.updatedAt)}</td>
                            <td className="px-4 py-2.5 text-right">
                              <div className="inline-flex items-center gap-0.5">
                                <Button
                                  variant="ghost"
                                  size="icon-sm"
                                  className="h-7 w-7"
                                  aria-label={starred ? "Unstar folder" : "Star folder"}
                                  onClick={async () => { await guestToggleStar("FOLDER", folder.folderId, !starred); await reload(); }}
                                >
                                  <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground")} />
                                </Button>
                                <DropdownMenu>
                                  <DropdownMenuTrigger asChild>
                                    <Button variant="ghost" size="icon-sm" className="h-7 w-7" aria-label={`Actions for ${folder.displayName}`}>
                                      <MoreHorizontal className="h-4 w-4" />
                                    </Button>
                                  </DropdownMenuTrigger>
                                  <DropdownMenuContent align="end">
                                    <DropdownMenuItem onClick={() => setCurrentFolderId(folder.folderId)}>
                                      <FolderOpen className="mr-2 h-3.5 w-3.5" /> Open
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={async () => { await guestTogglePin(folder.folderId, !pinned); await reload(); }}>
                                      <Pin className="mr-2 h-3.5 w-3.5" /> {pinned ? "Unpin" : "Pin to sidebar"}
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setRenameTarget({ itemType: "FOLDER", id: folder.folderId, name: folder.displayName }); setRenameValue(folder.displayName); }}>
                                      <Pencil className="mr-2 h-3.5 w-3.5" /> Rename
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "move", items: [{ itemType: "FOLDER", id: folder.folderId }] }); }}>
                                      <FolderInput className="mr-2 h-3.5 w-3.5" /> Move to…
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "copy", items: [{ itemType: "FOLDER", id: folder.folderId }] }); }}>
                                      <Copy className="mr-2 h-3.5 w-3.5" /> Copy to…
                                    </DropdownMenuItem>
                                    <DropdownMenuSeparator />
                                    <DropdownMenuItem
                                      className="text-destructive focus:text-destructive"
                                      onClick={async () => { await guestTrashItems([{ itemType: "FOLDER", id: folder.folderId }]); await reload(); }}
                                    >
                                      <Trash2 className="mr-2 h-3.5 w-3.5" /> Move to Recycle Bin
                                    </DropdownMenuItem>
                                  </DropdownMenuContent>
                                </DropdownMenu>
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                      {visibleFiles.map((file) => {
                        const key = `FILE:${file.fileId}`;
                        const starred = snapshot?.starredIds.has(key) ?? false;
                        return (
                          <tr key={key} className="group hover:bg-secondary/40">
                            <td className="pl-4 pr-1 py-2.5">
                              <input
                                type="checkbox"
                                checked={selected.has(key)}
                                onChange={() => toggleSelect(key)}
                                aria-label={`Select file ${file.displayName}`}
                                className="h-4 w-4 accent-primary cursor-pointer"
                              />
                            </td>
                            <td className="px-3 py-2.5">
                              <button
                                type="button"
                                onClick={() => handleOpenPreview(file, visibleFiles)}
                                onDoubleClick={() => handleOpenPreview(file, visibleFiles)}
                                className="flex items-center gap-3 text-left font-medium hover:text-primary cursor-pointer"
                              >
                                <FileTypeIcon filename={file.displayName} contentType={file.contentType} />
                                <span className="truncate">{file.displayName}</span>
                              </button>
                            </td>
                            <td className="hidden sm:table-cell px-4 py-2.5 font-mono text-xs text-muted-foreground tabular-nums">
                              {formatGuestBytes(file.sizeBytes)}
                            </td>
                            <td className="hidden md:table-cell px-4 py-2.5">
                              <Badge variant="outline" className="text-[10px] font-normal text-muted-foreground">
                                Local device
                              </Badge>
                            </td>
                            <td className="hidden lg:table-cell px-4 py-2.5 text-xs text-muted-foreground">
                              {formatRelativeDate(file.updatedAt)}
                            </td>
                            <td className="px-4 py-2.5 text-right">
                              <div className="inline-flex items-center gap-0.5">
                                <Button
                                  variant="ghost"
                                  size="icon-sm"
                                  className="h-7 w-7"
                                  aria-label={`Preview ${file.displayName}`}
                                  onClick={() => handleOpenPreview(file, visibleFiles)}
                                >
                                  <Eye className="h-3.5 w-3.5 text-muted-foreground" />
                                </Button>
                                <Button
                                  variant="ghost"
                                  size="icon-sm"
                                  className="h-7 w-7"
                                  aria-label={starred ? "Unstar file" : "Star file"}
                                  onClick={async () => { await guestToggleStar("FILE", file.fileId, !starred); await reload(); }}
                                >
                                  <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground")} />
                                </Button>
                                <DropdownMenu>
                                  <DropdownMenuTrigger asChild>
                                    <Button variant="ghost" size="icon-sm" className="h-7 w-7" aria-label={`Actions for ${file.displayName}`}>
                                      <MoreHorizontal className="h-4 w-4" />
                                    </Button>
                                  </DropdownMenuTrigger>
                                  <DropdownMenuContent align="end">
                                    <DropdownMenuItem onClick={() => handleOpenPreview(file, visibleFiles)}>
                                      <Eye className="mr-2 h-3.5 w-3.5" /> Preview
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => void handleDownloadGuestFile(file)}>
                                      <Download className="mr-2 h-3.5 w-3.5" /> Download
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setRenameTarget({ itemType: "FILE", id: file.fileId, name: file.displayName }); setRenameValue(file.displayName); }}>
                                      <Pencil className="mr-2 h-3.5 w-3.5" /> Rename
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "move", items: [{ itemType: "FILE", id: file.fileId }] }); }}>
                                      <FolderInput className="mr-2 h-3.5 w-3.5" /> Move to…
                                    </DropdownMenuItem>
                                    <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "copy", items: [{ itemType: "FILE", id: file.fileId }] }); }}>
                                      <Copy className="mr-2 h-3.5 w-3.5" /> Copy to…
                                    </DropdownMenuItem>
                                    <DropdownMenuSeparator />
                                    <DropdownMenuItem
                                      className="text-destructive focus:text-destructive"
                                      onClick={async () => { await guestTrashItems([{ itemType: "FILE", id: file.fileId }]); await reload(); }}
                                    >
                                      <Trash2 className="mr-2 h-3.5 w-3.5" /> Move to Recycle Bin
                                    </DropdownMenuItem>
                                  </DropdownMenuContent>
                                </DropdownMenu>
                              </div>
                            </td>
                          </tr>
                        );
                      })}
                    </tbody>
                  </table>
                </div>
              ) : (
                <div className="grid grid-cols-2 gap-3 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5">
                  {visibleFolders.map((folder) => (
                    <button
                      key={folder.folderId}
                      type="button"
                      onClick={() => setCurrentFolderId(folder.folderId)}
                      className="flex flex-col items-start gap-2 rounded-2xl border border-border bg-card p-4 text-left hover:border-primary/50 cursor-pointer"
                    >
                      <FolderIconSvg className="h-9 w-10" />
                      <span className="w-full truncate text-sm font-medium">{folder.displayName}</span>
                      <span className="text-[11px] text-muted-foreground">Folder · Local</span>
                    </button>
                  ))}
                  {visibleFiles.map((file) => (
                    <button
                      key={file.fileId}
                      type="button"
                      onClick={() => handleOpenPreview(file, visibleFiles)}
                      className="flex flex-col items-start gap-2 rounded-2xl border border-border bg-card p-4 text-left hover:border-primary/50 cursor-pointer"
                    >
                      <FileTypeIcon filename={file.displayName} contentType={file.contentType} containerClassName="h-10 w-10" className="h-5 w-5" />
                      <span className="w-full truncate text-sm font-medium">{file.displayName}</span>
                      <span className="font-mono text-[11px] text-muted-foreground tabular-nums">
                        {formatGuestBytes(file.sizeBytes)} · Local
                      </span>
                    </button>
                  ))}
                </div>
              )}
            </>
          )}

          {tab === "recent" && (
            <div className="space-y-4">
              <h1 className="font-display text-2xl font-semibold tracking-tight">Recent</h1>
              {recentFiles.length === 0 ? (
                <EmptyState variant="recent" title="No recent demo files" description="Open or download a local file to see it here." />
              ) : (
                <div className="divide-y divide-border rounded-2xl border border-border bg-card">
                  {recentFiles.map(({ file, accessedAt }) => (
                    <div key={file.fileId} className="flex items-center justify-between gap-3 px-4 py-3">
                      <button
                        type="button"
                        onClick={() => handleOpenPreview(file, recentFiles.map((r) => r.file))}
                        className="flex min-w-0 items-center gap-3 text-left cursor-pointer"
                      >
                        <FileTypeIcon filename={file.displayName} contentType={file.contentType} />
                        <div className="min-w-0">
                          <p className="truncate text-sm font-medium">{file.displayName}</p>
                          <p className="text-xs text-muted-foreground">
                            {formatGuestBytes(file.sizeBytes)} · {formatRelativeDate(accessedAt)}
                          </p>
                        </div>
                      </button>
                      <Button variant="ghost" size="icon-sm" onClick={() => void handleDownloadGuestFile(file)}>
                        <Download className="h-4 w-4" />
                      </Button>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {tab === "starred" && (
            <div className="space-y-4">
              <h1 className="font-display text-2xl font-semibold tracking-tight">Starred</h1>
              {starredFolders.length === 0 && starredFiles.length === 0 ? (
                <EmptyState variant="starred" title="No starred demo items" description="Star files or folders in your local demo workspace for quick access." />
              ) : (
                <div className="divide-y divide-border rounded-2xl border border-border bg-card">
                  {starredFolders.map((f) => (
                    <div key={f.folderId} className="flex items-center justify-between px-4 py-3">
                      <button
                        type="button"
                        onClick={() => { setTab("files"); setCurrentFolderId(f.folderId); }}
                        className="flex items-center gap-3 text-sm font-medium cursor-pointer"
                      >
                        <FolderIconSvg className="h-6 w-7" />
                        {f.displayName}
                      </button>
                      <Button variant="ghost" size="icon-sm" onClick={async () => { await guestToggleStar("FOLDER", f.folderId, false); await reload(); }}>
                        <Star className="h-4 w-4 fill-amber-400 text-amber-400" />
                      </Button>
                    </div>
                  ))}
                  {starredFiles.map((f) => (
                    <div key={f.fileId} className="flex items-center justify-between px-4 py-3">
                      <button
                        type="button"
                        onClick={() => handleOpenPreview(f, starredFiles)}
                        className="flex items-center gap-3 text-sm font-medium cursor-pointer"
                      >
                        <FileTypeIcon filename={f.displayName} contentType={f.contentType} />
                        {f.displayName}
                      </button>
                      <Button variant="ghost" size="icon-sm" onClick={async () => { await guestToggleStar("FILE", f.fileId, false); await reload(); }}>
                        <Star className="h-4 w-4 fill-amber-400 text-amber-400" />
                      </Button>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}

          {tab === "trash" && (
            <div className="space-y-4">
              <div>
                <h1 className="font-display text-2xl font-semibold tracking-tight">Recycle Bin</h1>
                <p className="mt-1 text-xs text-muted-foreground">
                  Trashed files still count toward your 10 MB demo quota until permanently deleted.
                </p>
              </div>
              {trashedFolders.length === 0 && trashedFiles.length === 0 ? (
                <EmptyState variant="trash" title="Recycle Bin is empty" description="Deleted local demo items appear here until permanently removed." />
              ) : (
                <div className="divide-y divide-border rounded-2xl border border-border bg-card">
                  {trashedFolders.map((f) => (
                    <div key={f.folderId} className="flex flex-wrap items-center justify-between gap-2 px-4 py-3">
                      <div className="flex items-center gap-3">
                        <FolderIconSvg className="h-6 w-7" />
                        <span className="text-sm font-medium">{f.displayName}</span>
                      </div>
                      <div className="flex items-center gap-2">
                        <Button size="sm" variant="outline" onClick={async () => { await guestRestoreItem("FOLDER", f.folderId); await reload(); }}>
                          <RotateCcw className="mr-1 h-3.5 w-3.5" /> Restore
                        </Button>
                        <Button size="sm" variant="destructive" onClick={async () => { await guestPermanentDelete("FOLDER", f.folderId); await reload(); }}>
                          Delete forever
                        </Button>
                      </div>
                    </div>
                  ))}
                  {trashedFiles.map((f) => (
                    <div key={f.fileId} className="flex flex-wrap items-center justify-between gap-2 px-4 py-3">
                      <div className="flex items-center gap-3">
                        <FileTypeIcon filename={f.displayName} contentType={f.contentType} />
                        <div>
                          <p className="text-sm font-medium">{f.displayName}</p>
                          <p className="font-mono text-xs text-muted-foreground tabular-nums">{formatGuestBytes(f.sizeBytes)}</p>
                        </div>
                      </div>
                      <div className="flex items-center gap-2">
                        <Button size="sm" variant="outline" onClick={async () => { await guestRestoreItem("FILE", f.fileId); await reload(); }}>
                          <RotateCcw className="mr-1 h-3.5 w-3.5" /> Restore
                        </Button>
                        <Button size="sm" variant="destructive" onClick={async () => { await guestPermanentDelete("FILE", f.fileId); await reload(); }}>
                          Delete forever
                        </Button>
                      </div>
                    </div>
                  ))}
                </div>
              )}
            </div>
          )}
        </main>
      </div>

      {/* Drag-and-drop overlay */}
      {dragOver && (
        <div className="pointer-events-none fixed inset-0 z-40 flex items-center justify-center bg-zinc-950/70 backdrop-blur-xs">
          <div className="rounded-2xl border-2 border-dashed border-[#3FC1C9] bg-zinc-900/95 px-10 py-8 text-center text-white shadow-2xl">
            <Upload className="mx-auto mb-2 h-8 w-8 text-[#3FC1C9]" />
            <p className="text-sm font-semibold">Drop files or folders to save locally</p>
            <p className="mt-1 text-xs text-zinc-400">
              {formatGuestBytes(availableBytes)} remaining of 10 MB demo quota
            </p>
          </div>
        </div>
      )}

      {/* New folder dialog */}
      <Dialog open={newFolderOpen} onOpenChange={setNewFolderOpen}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>New folder</DialogTitle>
            <DialogDescription>Create a folder inside your browser-local demo workspace.</DialogDescription>
          </DialogHeader>
          <div className="space-y-2 py-2">
            <Label htmlFor="guest-folder-name">Folder name</Label>
            <Input
              id="guest-folder-name"
              value={newFolderName}
              onChange={(e) => setNewFolderName(e.target.value)}
              placeholder="e.g. Sample Documents"
              autoFocus
            />
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setNewFolderOpen(false)}>Cancel</Button>
            <Button
              onClick={async () => {
                try {
                  await guestCreateFolder(newFolderName, currentFolderId);
                  setNewFolderOpen(false);
                  await reload();
                } catch (err) {
                  toast.error(err instanceof Error ? err.message : "Could not create folder.");
                }
              }}
            >
              Create
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Rename dialog */}
      <Dialog open={renameTarget !== null} onOpenChange={(o) => !o && setRenameTarget(null)}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>Rename item</DialogTitle>
          </DialogHeader>
          <div className="space-y-2 py-2">
            <Label htmlFor="guest-rename-input">New name</Label>
            <Input
              id="guest-rename-input"
              value={renameValue}
              onChange={(e) => setRenameValue(e.target.value)}
              autoFocus
            />
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRenameTarget(null)}>Cancel</Button>
            <Button
              onClick={async () => {
                if (!renameTarget) return;
                try {
                  await guestRenameItem(renameTarget.itemType, renameTarget.id, renameValue);
                  setRenameTarget(null);
                  await reload();
                } catch (err) {
                  toast.error(err instanceof Error ? err.message : "Rename failed.");
                }
              }}
            >
              Save
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Move / Copy destination picker */}
      <Dialog open={moveTarget !== null} onOpenChange={(o) => !o && setMoveTarget(null)}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{moveTarget?.mode === "copy" ? "Copy to folder" : "Move to folder"}</DialogTitle>
            <DialogDescription>
              {moveTarget?.mode === "copy"
                ? "Copies consume additional space from your 10 MB demo quota."
                : "Moving does not consume additional storage."}
            </DialogDescription>
          </DialogHeader>
          <div className="max-h-60 overflow-y-auto divide-y divide-border rounded-xl border border-border">
            <button
              type="button"
              onClick={() => setMoveDestId(null)}
              className={cn(
                "flex w-full items-center justify-between px-3 py-2 text-sm cursor-pointer",
                moveDestId === null ? "bg-accent font-medium" : "hover:bg-muted/40"
              )}
            >
              <span className="inline-flex items-center gap-2"><FolderOpen className="h-4 w-4" /> Root (My Files)</span>
              {moveDestId === null && <Check className="h-4 w-4 text-primary" />}
            </button>
            {activeFolders.map((f) => (
              <button
                key={f.folderId}
                type="button"
                onClick={() => setMoveDestId(f.folderId)}
                className={cn(
                  "flex w-full items-center justify-between px-3 py-2 text-sm cursor-pointer",
                  moveDestId === f.folderId ? "bg-accent font-medium" : "hover:bg-muted/40"
                )}
              >
                <span className="inline-flex items-center gap-2"><FolderIconSvg className="h-4 w-5" /> {f.displayName}</span>
                {moveDestId === f.folderId && <Check className="h-4 w-4 text-primary" />}
              </button>
            ))}
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setMoveTarget(null)}>Cancel</Button>
            <Button
              onClick={async () => {
                if (!moveTarget) return;
                try {
                  if (moveTarget.mode === "copy") await guestCopyItems(moveTarget.items, moveDestId);
                  else await guestMoveItems(moveTarget.items, moveDestId);
                  setMoveTarget(null);
                  toast.success(moveTarget.mode === "copy" ? "Copied." : "Moved.");
                  await reload();
                } catch (err) {
                  setMoveTarget(null);
                  if (err instanceof GuestQuotaExceededError) {
                    setLimitDialog({ open: true, requiredBytes: err.requiredBytes });
                  } else {
                    toast.error(err instanceof Error ? err.message : "Operation failed.");
                  }
                }
              }}
            >
              {moveTarget?.mode === "copy" ? "Copy here" : "Move here"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Info dialog */}
      <Dialog open={infoOpen} onOpenChange={setInfoOpen}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>About Demo Workspace</DialogTitle>
            <DialogDescription>How browser-local storage works in OBSTRIX</DialogDescription>
          </DialogHeader>
          <ul className="space-y-2 text-sm text-muted-foreground list-disc pl-5">
            <li>Files remain strictly inside this browser (IndexedDB) on this device.</li>
            <li>Files are <strong>not</strong> backed up to the cloud and never leave your device.</li>
            <li>Clearing browser site data may permanently remove your demo workspace.</li>
            <li>Other people using this same browser profile may access the demo workspace.</li>
            <li>Demo files are not scanned by OBSTRIX&apos;s server-side ClamAV antivirus engine.</li>
          </ul>
          <DialogFooter>
            <Button onClick={() => setInfoOpen(false)}>Got it</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Clear confirmation */}
      <Dialog open={clearDialogOpen} onOpenChange={setClearDialogOpen}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>Clear demo workspace?</DialogTitle>
            <DialogDescription>
              This permanently deletes all browser-local demo files, folders, and history from this device.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setClearDialogOpen(false)}>Cancel</Button>
            <Button variant="destructive" onClick={() => void handleClearWorkspace()}>Clear workspace</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <GuestLimitDialog
        open={limitDialog.open}
        usedBytes={usedBytes}
        requiredBytes={limitDialog.requiredBytes}
        onOpenChange={(open) => setLimitDialog((s) => ({ ...s, open }))}
      />

      <SearchCommandPalette
        open={searchOpen}
        onOpenChange={setSearchOpen}
        accountKey="guest-demo"
        mode="guest"
        currentFolderId={currentFolderId}
        guestSuggest={async (q) => {
          if (!snapshot) return [];
          return runGuestSearch(snapshot, { query: q, page: 1, size: 8 }).items;
        }}
        onSelectResult={(item) => {
          if (item.itemType === "FOLDER") {
            setTab("files");
            setCurrentFolderId(item.id);
          } else {
            const f = snapshot?.files.find((x) => x.fileId === item.id);
            if (f) handleOpenPreview(f, snapshot?.files.filter((x) => x.state === "ACTIVE") ?? [f]);
          }
        }}
        onOpenLocation={(item) => {
          setTab("files");
          setCurrentFolderId(item.parentFolderId);
        }}
        onViewAllResults={(q) => {
          if (!snapshot || !q.trim()) {
            setGuestSearchFilter(null);
            setSearch("");
            return;
          }
          const res = runGuestSearch(snapshot, { query: q, page: 1, size: 50 });
          setGuestSearchFilter({ query: q, items: res.items });
          setSearch(q);
          setTab("files");
        }}
      />

      {/* Guest global search results modal when viewing all results */}
      <Dialog open={Boolean(guestSearchFilter)} onOpenChange={(o) => !o && setGuestSearchFilter(null)}>
        <DialogContent className="sm:max-w-xl">
          <DialogHeader>
            <DialogTitle>Local search results</DialogTitle>
            <DialogDescription>
              {guestSearchFilter?.items.length ?? 0} match{(guestSearchFilter?.items.length ?? 0) === 1 ? "" : "es"} for &ldquo;{guestSearchFilter?.query}&rdquo; (browser-local only)
            </DialogDescription>
          </DialogHeader>
          <div className="max-h-80 space-y-1 overflow-y-auto">
            {guestSearchFilter?.items.map((item) => (
              <div
                key={`${item.itemType}-${item.id}`}
                className="flex items-center justify-between gap-2 rounded-lg border border-border px-3 py-2 text-xs hover:bg-muted/50"
              >
                <button
                  type="button"
                  onClick={() => {
                    setGuestSearchFilter(null);
                    if (item.itemType === "FOLDER") {
                      setTab("files");
                      setCurrentFolderId(item.id);
                    } else {
                      const f = snapshot?.files.find((x) => x.fileId === item.id);
                      if (f) handleOpenPreview(f, [f]);
                    }
                  }}
                  className="flex min-w-0 flex-1 cursor-pointer items-center gap-2 text-left font-medium text-foreground"
                >
                  <span className="truncate">{item.displayName}</span>
                </button>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-7 px-2 text-[11px]"
                  onClick={() => {
                    setGuestSearchFilter(null);
                    setTab("files");
                    setCurrentFolderId(item.parentFolderId);
                  }}
                >
                  Locate
                </Button>
              </div>
            ))}
            {guestSearchFilter && guestSearchFilter.items.length === 0 && (
              <p className="py-6 text-center text-xs text-muted-foreground">No matching local items found.</p>
            )}
          </div>
          <DialogFooter>
            <Button
              variant="outline"
              size="sm"
              onClick={() => {
                clearSearchHistory("guest-demo");
                setGuestSearchFilter(null);
                setSearch("");
              }}
            >
              Close & clear history
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
