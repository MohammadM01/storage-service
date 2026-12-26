import { useCallback, useEffect, useMemo, useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { Link } from "react-router-dom";
import {
  AlertTriangle,
  Check,
  ChevronDown,
  ChevronRight,
  Clock,
  Copy,
  Download,
  Eye,
  FileUp,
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
  PanelLeftClose,
  PanelLeftOpen,
  Pencil,
  Pin,
  RotateCcw,
  Scissors,
  Search,
  Star,
  Trash2,
  Upload,
  UploadCloud,
  UserPlus,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
import { EmptyVaultIllustration } from "@/components/EmptyVaultIllustration";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { ThemeToggle } from "@/components/ThemeToggle";
import { SearchCommandPalette } from "@/features/search/SearchCommandPalette";
import { runGuestSearch } from "@/features/search/guestSearchEngine";
import { clearSearchHistory } from "@/features/search/searchHistory";
import type { SearchResultItem } from "@/features/search/types";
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
import { Sheet, SheetContent, SheetTitle } from "@/components/ui/sheet";
import { FileTypeIcon, FolderIconSvg } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { ACCEPT_ATTRIBUTE } from "@/lib/constants";
import { formatRelativeDate } from "@/lib/format";
import { IS_STANDALONE_DEMO } from "@/lib/runtimeMode";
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
  const [sidebarCollapsed, setSidebarCollapsed] = useState<boolean>(() => {
    try {
      return window.localStorage.getItem("obstrix-sidebar-collapsed") === "1";
    } catch {
      return false;
    }
  });

  const toggleSidebarCollapse = () => {
    setSidebarCollapsed((prev) => {
      const next = !prev;
      try {
        window.localStorage.setItem("obstrix-sidebar-collapsed", next ? "1" : "0");
      } catch {
        // ignore storage errors
      }
      return next;
    });
  };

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

  const isStorageCritical = usagePct >= 95 || availableBytes === 0;
  const isStorageWarning = !isStorageCritical && usagePct >= 80;
  const allVisibleKeys = [
    ...visibleFolders.map((f) => `FOLDER:${f.folderId}`),
    ...visibleFiles.map((f) => `FILE:${f.fileId}`),
  ];
  const allDisplayedSelected =
    allVisibleKeys.length > 0 && allVisibleKeys.every((k) => selected.has(k));
  const totalVisibleItems = visibleFolders.length + visibleFiles.length;

  const renderNavButton = (id: GuestTab, label: string, Icon: typeof FolderOpen, collapsed?: boolean) => {
    const isActive = tab === id;
    return (
      <button
        key={id}
        type="button"
        title={label}
        onClick={() => {
          setTab(id);
          setSelected(new Set());
          if (id === "files") setCurrentFolderId(null);
          if (mobileNavOpen) setMobileNavOpen(false);
        }}
        className={cn(
          "group relative flex w-full items-center gap-2.5 rounded-lg px-3 py-2 text-[13px] font-medium transition-colors duration-150 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent cursor-pointer",
          collapsed && "justify-center px-0",
          isActive
            ? "bg-sidebar-active text-sidebar-foreground shadow-subtle"
            : "text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground"
        )}
      >
        {isActive && !collapsed && (
          <span
            aria-hidden="true"
            className="absolute left-0 top-1.5 bottom-1.5 w-[3px] rounded-r-full bg-brand-turquoise"
          />
        )}
        <Icon
          className={cn(
            "h-[17px] w-[17px] shrink-0 transition-colors",
            isActive
              ? "text-brand-turquoise"
              : "text-sidebar-muted/85 group-hover:text-sidebar-foreground"
          )}
          strokeWidth={1.75}
        />
        {!collapsed && <span className="flex-1 truncate text-left">{label}</span>}
      </button>
    );
  };

  const renderSidebar = (opts?: { collapsed?: boolean; onToggleCollapse?: () => void; onNav?: () => void }) => {
    const collapsed = Boolean(opts?.collapsed);
    return (
      <div className="flex h-full flex-col bg-sidebar text-sidebar-foreground">
        {/* Brand header — matches AppLayout */}
        <div
          className={cn(
            "flex h-15 items-center border-b border-sidebar-border",
            collapsed ? "justify-center px-2" : "justify-between px-4"
          )}
        >
          <Link
            to="/demo"
            onClick={() => {
              setTab("files");
              setCurrentFolderId(null);
              opts?.onNav?.();
            }}
            className="flex items-center focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent rounded-md"
          >
            <ObstrixLogo variant="inverse" showWordmark={!collapsed} size="sm" />
          </Link>
          {opts?.onToggleCollapse && !collapsed && (
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              onClick={opts.onToggleCollapse}
              aria-label="Collapse sidebar"
              title="Collapse sidebar"
              className="h-7 w-7 text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
            >
              <PanelLeftClose className="h-4 w-4" strokeWidth={1.75} />
            </Button>
          )}
        </div>

        {/* Navigation groups — exact authenticated hierarchy & tokens */}
        <nav aria-label="Demo workspace" className="flex-1 overflow-y-auto px-3 py-4 space-y-5">
          <div className="space-y-0.5">
            {!collapsed && (
              <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
                Workspace
              </p>
            )}
            {renderNavButton("files", "My Files", FolderOpen, collapsed)}
            {renderNavButton("recent", "Recent", Clock, collapsed)}
            {renderNavButton("starred", "Starred", Star, collapsed)}
          </div>

          {!collapsed && pinnedFolders.length > 0 && (
            <div className="space-y-1" aria-label="Pinned folders">
              <p className="flex items-center gap-1.5 px-3 pb-1 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
                <Pin className="h-3 w-3" />
                Pinned
              </p>
              <ul className="space-y-0.5">
                {pinnedFolders.map((pf) => (
                  <li
                    key={pf.folderId}
                    className="group/pin flex items-center gap-1 rounded-lg px-2 py-1 text-[12.5px] transition-colors hover:bg-sidebar-hover"
                  >
                    <button
                      type="button"
                      onClick={() => {
                        setTab("files");
                        setCurrentFolderId(pf.folderId);
                        opts?.onNav?.();
                      }}
                      className={cn(
                        "flex min-w-0 flex-1 items-center gap-2 py-0.5 text-left cursor-pointer",
                        tab === "files" && currentFolderId === pf.folderId
                          ? "text-sidebar-foreground font-medium"
                          : "text-sidebar-muted hover:text-sidebar-foreground"
                      )}
                    >
                      <FolderIconSvg className="h-4 w-4.5 shrink-0" />
                      <span className="truncate">{pf.displayName}</span>
                    </button>
                    <button
                      type="button"
                      aria-label={`Unpin ${pf.displayName}`}
                      onClick={async () => {
                        await guestTogglePin(pf.folderId, false);
                        await reload();
                      }}
                      className="hidden group-hover/pin:inline-flex focus:inline-flex shrink-0 rounded p-0.5 text-sidebar-muted hover:text-brand-coral cursor-pointer"
                    >
                      <X className="h-3 w-3" />
                    </button>
                  </li>
                ))}
              </ul>
            </div>
          )}

          <div className="space-y-0.5">
            {!collapsed && (
              <p className="px-3 pb-1.5 text-[10px] font-semibold uppercase tracking-[0.12em] text-sidebar-muted/70">
                Management
              </p>
            )}
            {renderNavButton("trash", "Recycle Bin", Trash2, collapsed)}
          </div>
        </nav>

        {/* Bottom storage meter + guest account footer — matches QuotaCard + AppLayout */}
        <div className="space-y-3 border-t border-sidebar-border px-3 pb-3.5 pt-3">
          {!collapsed && (
            <div className="rounded-xl border border-sidebar-border bg-sidebar-foreground/[0.045] px-3 py-2.5 space-y-2">
              <div className="flex items-center justify-between gap-2">
                <span className="inline-flex items-center gap-1.5 text-[10.5px] font-semibold uppercase tracking-[0.09em] text-sidebar-muted">
                  <HardDrive className="h-3.5 w-3.5 text-brand-turquoise" strokeWidth={1.75} />
                  Storage
                </span>
                <div className="flex items-center gap-1.5">
                  <span className="font-mono text-[11px] font-semibold tabular-nums text-sidebar-foreground">
                    {usagePct < 1 && usedBytes > 0 ? "<1%" : `${Math.round(usagePct)}%`}
                  </span>
                  <button
                    type="button"
                    aria-label="About browser-local demo storage"
                    title="About browser-local demo storage"
                    onClick={() => setInfoOpen(true)}
                    className="rounded text-sidebar-muted transition-colors hover:text-sidebar-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent cursor-pointer"
                  >
                    <Info className="h-3.5 w-3.5" strokeWidth={1.75} />
                  </button>
                </div>
              </div>

              <div
                role="progressbar"
                aria-label="Demo storage usage"
                aria-valuemin={0}
                aria-valuemax={100}
                aria-valuenow={Math.round(usagePct)}
                className="h-1.5 w-full overflow-hidden rounded-full bg-sidebar-foreground/14"
              >
                <div
                  className={cn(
                    "h-full rounded-full transition-all duration-300",
                    isStorageCritical
                      ? "bg-brand-coral"
                      : isStorageWarning
                        ? "bg-amber-300"
                        : "bg-brand-turquoise"
                  )}
                  style={{ width: `${Math.max(usagePct, usedBytes > 0 ? 3 : 0)}%` }}
                />
              </div>

              <div className="space-y-0.5 text-[11px] text-sidebar-muted tabular-nums">
                <p>
                  <span className="font-medium text-sidebar-foreground">{formatGuestBytes(usedBytes)}</span>
                  {" of "}
                  {formatGuestBytes(GUEST_QUOTA_BYTES)}
                </p>
                <p className="text-[10.5px] text-sidebar-muted/85">Saved locally on this device</p>
              </div>

              {(isStorageWarning || isStorageCritical) && (
                <div
                  className={cn(
                    "flex items-start gap-1.5 rounded-lg px-2 py-1.5 text-[11px]",
                    isStorageCritical
                      ? "bg-brand-coral/20 text-rose-100"
                      : "bg-amber-400/18 text-amber-100"
                  )}
                >
                  <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
                  <span>{isStorageCritical ? "Demo limit reached." : "Approaching 10 MB limit."}</span>
                </div>
              )}
            </div>
          )}

          {opts?.onToggleCollapse && collapsed && (
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              onClick={opts.onToggleCollapse}
              aria-label="Expand sidebar"
              title="Expand sidebar"
              className="mx-auto flex text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
            >
              <PanelLeftOpen className="h-4 w-4" strokeWidth={1.75} />
            </Button>
          )}

          <div
            className={cn(
              "flex items-center pt-1",
              collapsed ? "justify-center" : "justify-between px-1"
            )}
          >
            {!collapsed && (
              <div className="min-w-0 pr-2">
                <p className="truncate text-[12px] font-medium text-sidebar-foreground">Guest Demo</p>
                <p className="text-[11px] text-sidebar-muted/85">Local workspace</p>
              </div>
            )}
            <div className="flex items-center gap-1 shrink-0">
              {!collapsed && <ThemeToggle variant="sidebar" />}
              <DropdownMenu>
                <DropdownMenuTrigger asChild>
                  <button
                    type="button"
                    aria-label="Demo workspace menu"
                    className="inline-flex h-8 w-8 items-center justify-center rounded-full border border-brand-turquoise/45 bg-sidebar-active font-display text-[11px] font-bold text-sidebar-foreground transition-colors hover:border-brand-turquoise focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-sidebar-accent cursor-pointer"
                  >
                    GU
                  </button>
                </DropdownMenuTrigger>
                <DropdownMenuContent align="end" side="top" className="w-52">
                  <div className="px-2.5 py-1.5 text-xs">
                    <p className="font-medium text-foreground">Guest Demo</p>
                    <p className="text-[11px] text-muted-foreground">
                      {formatGuestBytes(availableBytes)} free · Browser-local
                    </p>
                  </div>
                  <DropdownMenuSeparator />
                  <DropdownMenuItem onClick={() => setInfoOpen(true)}>
                    <Info className="h-4 w-4" />
                    About local storage
                  </DropdownMenuItem>
                  {!IS_STANDALONE_DEMO && (
                    <>
                      <DropdownMenuItem asChild>
                        <Link to="/register" onClick={opts?.onNav} className="cursor-pointer">
                          <UserPlus className="h-4 w-4" />
                          Create account
                        </Link>
                      </DropdownMenuItem>
                      <DropdownMenuItem asChild>
                        <Link to="/login" onClick={opts?.onNav} className="cursor-pointer">
                          <LogIn className="h-4 w-4" />
                          Sign in
                        </Link>
                      </DropdownMenuItem>
                    </>
                  )}
                  <DropdownMenuSeparator />
                  <DropdownMenuItem
                    onClick={() => setClearDialogOpen(true)}
                    className="text-destructive focus:bg-destructive/10 focus:text-destructive"
                  >
                    <Trash2 className="h-4 w-4" />
                    Clear demo workspace
                  </DropdownMenuItem>
                </DropdownMenuContent>
              </DropdownMenu>
            </div>
          </div>
        </div>
      </div>
    );
  };

  if (unavailableMsg) {
    return (
      <div className="flex min-h-screen items-center justify-center bg-background p-6">
        <div className="max-w-md rounded-2xl border border-border bg-card p-8 text-center space-y-4">
          <HardDrive className="mx-auto h-10 w-10 text-amber-500" />
          <h1 className="font-display text-lg font-semibold">Demo workspace unavailable</h1>
          <p className="text-sm text-muted-foreground">{unavailableMsg}</p>
          <div className="flex justify-center gap-2 pt-2">
            {IS_STANDALONE_DEMO ? (
              <Button type="button" onClick={() => window.location.reload()}>
                Try again
              </Button>
            ) : (
              <>
                <Button asChild><Link to="/register">Create account</Link></Button>
                <Button variant="outline" asChild><Link to="/login">Sign in</Link></Button>
              </>
            )}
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

      {/* Desktop fixed collapsible sidebar — matches AppLayout */}
      <aside
        className={cn(
          "hidden lg:fixed lg:inset-y-0 lg:flex lg:flex-col lg:border-r lg:border-sidebar-border transition-[width] duration-[220ms] ease-out",
          sidebarCollapsed ? "lg:w-[72px]" : "lg:w-[248px]"
        )}
      >
        {renderSidebar({ collapsed: sidebarCollapsed, onToggleCollapse: toggleSidebarCollapse })}
      </aside>

      {/* Mobile sidebar sheet — high-contrast close icon on dark rail */}
      <Sheet open={mobileNavOpen} onOpenChange={setMobileNavOpen}>
        <SheetContent
          side="left"
          className="p-0 w-[272px] border-r-sidebar-border bg-sidebar"
          closeClassName="text-sidebar-muted hover:bg-sidebar-hover hover:text-sidebar-foreground focus-visible:ring-sidebar-accent"
        >
          <SheetTitle className="sr-only">Demo navigation</SheetTitle>
          {renderSidebar({ onNav: () => setMobileNavOpen(false) })}
        </SheetContent>
      </Sheet>

      <div
        className={cn(
          "flex min-w-0 flex-1 flex-col transition-[padding] duration-[220ms] ease-out",
          sidebarCollapsed ? "lg:pl-[72px]" : "lg:pl-[248px]"
        )}
      >
        {/* Clean compact top bar — matches AppLayout */}
        <header className="sticky top-0 z-30 flex h-14 items-center justify-between gap-3 border-b border-border bg-background/90 px-4 backdrop-blur-md lg:px-8">
          <div className="flex min-w-0 flex-1 items-center gap-2.5">
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="lg:hidden shrink-0"
              aria-label="Open navigation menu"
              onClick={() => setMobileNavOpen(true)}
            >
              <Menu className="h-5 w-5" strokeWidth={1.75} />
            </Button>
            <span className="lg:hidden shrink-0">
              <ObstrixLogo showWordmark={false} size="sm" />
            </span>

            <button
              type="button"
              onClick={() => setSearchOpen(true)}
              aria-label="Search local demo files"
              className="hidden sm:inline-flex h-8.5 w-full max-w-[300px] items-center justify-between gap-3 rounded-lg border border-border-subtle bg-card px-3 text-[12.5px] text-muted-foreground shadow-subtle transition-colors duration-[120ms] hover:border-border-strong hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
            >
              <span className="inline-flex items-center gap-2 truncate">
                <Search className="h-3.5 w-3.5 shrink-0" strokeWidth={1.75} />
                <span className="truncate">Search files & folders…</span>
              </span>
              <kbd className="hidden md:inline-block shrink-0 rounded border border-border-subtle bg-muted px-1.5 py-0.5 font-mono text-[10px] text-muted-foreground">
                Ctrl K
              </kbd>
            </button>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="sm:hidden shrink-0"
              onClick={() => setSearchOpen(true)}
              aria-label="Search local demo files"
            >
              <Search className="h-4 w-4" strokeWidth={1.75} />
            </Button>
          </div>

          <div className="flex shrink-0 items-center gap-2">
            <button
              type="button"
              onClick={() => setInfoOpen(true)}
              title="Browser-local demo workspace (10 MB quota, never uploaded)"
              className="hidden md:inline-flex items-center gap-1.5 rounded-full border border-border-subtle bg-card px-2.5 py-1 text-[11px] font-medium text-muted-foreground shadow-subtle transition-colors hover:border-border-strong hover:text-foreground cursor-pointer"
            >
              <span className="h-1.5 w-1.5 rounded-full bg-brand-turquoise" aria-hidden="true" />
              Local demo
            </button>

            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button size="sm" aria-label="Upload files or folder" className="h-8.5 gap-1.5 px-3 shadow-subtle">
                  <Upload className="h-3.5 w-3.5" strokeWidth={2} />
                  <span className="hidden sm:inline">Upload</span>
                  <ChevronDown className="h-3 w-3 opacity-80" />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end" className="w-44">
                <DropdownMenuItem onClick={() => fileInputRef.current?.click()}>
                  <FileUp className="h-4 w-4 text-muted-foreground" />
                  Upload files
                </DropdownMenuItem>
                <DropdownMenuItem onClick={() => folderInputRef.current?.click()}>
                  <FolderUp className="h-4 w-4 text-muted-foreground" />
                  Upload folder
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>

            <div className="lg:hidden">
              <ThemeToggle />
            </div>

            {!IS_STANDALONE_DEMO && (
              <Button variant="ghost" size="sm" className="h-8.5 px-2.5 text-xs text-muted-foreground hover:text-foreground" asChild>
                <Link to="/login">Exit demo</Link>
              </Button>
            )}
          </div>
        </header>

        {/* Main workspace content — matches AppLayout + FilesPage */}
        <main className="flex-1 w-full px-4 py-6 sm:px-6 lg:px-8 space-y-5">
          {tab === "files" && (
            <>
              <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
                <div className="min-w-0">
                  {breadcrumbs.length > 0 && (
                    <nav aria-label="Breadcrumb" className="mb-1 flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
                      <button
                        type="button"
                        onClick={() => setCurrentFolderId(null)}
                        className="font-medium hover:text-foreground hover:underline cursor-pointer"
                      >
                        My Files
                      </button>
                      {breadcrumbs.map((bc) => (
                        <span key={bc.folderId} className="inline-flex items-center gap-1">
                          <ChevronRight className="h-3 w-3 shrink-0" />
                          <button
                            type="button"
                            onClick={() => setCurrentFolderId(bc.folderId)}
                            className="truncate max-w-[160px] hover:text-foreground hover:underline cursor-pointer"
                          >
                            {bc.displayName}
                          </button>
                        </span>
                      ))}
                    </nav>
                  )}
                  <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground truncate">
                    {breadcrumbs.length > 0 ? breadcrumbs[breadcrumbs.length - 1].displayName : "My Files"}
                  </h1>
                  <p className="mt-1 text-sm text-muted-foreground tabular-nums">
                    {totalVisibleItems.toLocaleString()} item{totalVisibleItems === 1 ? "" : "s"}
                    {search.trim() ? ` matching "${search.trim()}"` : " · Saved locally on this device"}
                  </p>
                </div>

                <div className="flex flex-wrap items-center gap-2">
                  {clipboard && (
                    <Button size="sm" variant="outline" className="h-8.5 gap-1.5" onClick={() => void handlePaste()}>
                      Paste ({clipboard.items.length})
                    </Button>
                  )}
                  <Button
                    type="button"
                    size="sm"
                    variant="outline"
                    className="h-8.5 gap-1.5"
                    onClick={() => { setNewFolderName(""); setNewFolderOpen(true); }}
                  >
                    <FolderPlus className="h-3.5 w-3.5" />
                    New Folder
                  </Button>
                  <div className="relative flex-1 sm:w-56 sm:flex-none">
                    <Search
                      className="pointer-events-none absolute left-2.5 top-1/2 h-3.5 w-3.5 -translate-y-1/2 text-muted-foreground"
                      strokeWidth={1.75}
                    />
                    <Input
                      type="search"
                      placeholder="Filter files…"
                      value={search}
                      onChange={(e) => setSearch(e.target.value)}
                      aria-label="Filter files by name"
                      className="h-8.5 pl-8 pr-7 text-[13px]"
                    />
                    {search && (
                      <button
                        type="button"
                        onClick={() => setSearch("")}
                        aria-label="Clear filter"
                        className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
                      >
                        <X className="h-3.5 w-3.5" />
                      </button>
                    )}
                  </div>
                  <select
                    aria-label="Sort items"
                    value={sort}
                    onChange={(e) => setSort(e.target.value as SortKey)}
                    className="h-8.5 rounded-lg border border-input bg-card px-2.5 text-[13px] text-foreground transition-colors hover:border-border-strong focus:outline-none focus:ring-2 focus:ring-ring"
                  >
                    <option value="updatedAt,desc">Last modified (newest)</option>
                    <option value="displayName,asc">Name (A–Z)</option>
                    <option value="displayName,desc">Name (Z–A)</option>
                    <option value="sizeBytes,desc">Size (largest)</option>
                    <option value="sizeBytes,asc">Size (smallest)</option>
                  </select>
                  <div
                    className="inline-flex h-8.5 items-center rounded-lg border border-border bg-card p-0.5"
                    role="group"
                    aria-label="View mode"
                  >
                    <button
                      type="button"
                      aria-label="List view"
                      aria-pressed={viewMode === "list"}
                      onClick={() => setViewMode("list")}
                      className={cn(
                        "rounded-md p-1.5 transition-colors cursor-pointer",
                        viewMode === "list"
                          ? "bg-secondary text-foreground"
                          : "text-muted-foreground hover:text-foreground"
                      )}
                    >
                      <List className="h-3.5 w-3.5" strokeWidth={1.75} />
                    </button>
                    <button
                      type="button"
                      aria-label="Grid view"
                      aria-pressed={viewMode === "grid"}
                      onClick={() => setViewMode("grid")}
                      className={cn(
                        "rounded-md p-1.5 transition-colors cursor-pointer",
                        viewMode === "grid"
                          ? "bg-secondary text-foreground"
                          : "text-muted-foreground hover:text-foreground"
                      )}
                    >
                      <LayoutGrid className="h-3.5 w-3.5" strokeWidth={1.75} />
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
                  variant={search.trim() ? "search" : currentFolderId ? "folder" : "files"}
                  title={
                    search.trim()
                      ? "No matching items"
                      : currentFolderId
                        ? "This folder is empty"
                        : "Your workspace is ready"
                  }
                  description={
                    search.trim()
                      ? `No local files or folders matched "${search.trim()}".`
                      : "Upload files or drag and drop an entire folder anywhere on this page. Stored locally with a 10 MB demo quota."
                  }
                  action={
                    search.trim() ? (
                      <Button variant="outline" size="sm" onClick={() => setSearch("")}>
                        Clear filter
                      </Button>
                    ) : (
                      <>
                        <Button size="sm" onClick={() => fileInputRef.current?.click()}>
                          <UploadCloud className="h-4 w-4" />
                          Upload files
                        </Button>
                        <Button size="sm" variant="outline" onClick={() => { setNewFolderName(""); setNewFolderOpen(true); }}>
                          <FolderPlus className="h-4 w-4" />
                          New folder
                        </Button>
                      </>
                    )
                  }
                />
              ) : viewMode === "list" ? (
                <div className="overflow-hidden rounded-2xl border border-border bg-card shadow-card">
                  <div className="overflow-x-auto">
                    <table className="w-full text-left border-collapse">
                      <thead>
                        <tr className="border-b border-border bg-muted/60 text-xs font-medium text-muted-foreground">
                          <th className="w-10 pl-4 pr-1 py-2.5">
                            <input
                              type="checkbox"
                              aria-label="Select all items"
                              checked={allDisplayedSelected}
                              onChange={() => {
                                if (allDisplayedSelected) setSelected(new Set());
                                else setSelected(new Set(allVisibleKeys));
                              }}
                              className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                            />
                          </th>
                          <th className="px-3 py-2.5">Name</th>
                          <th className="hidden sm:table-cell px-4 py-2.5 w-28">Size</th>
                          <th className="hidden md:table-cell px-4 py-2.5 w-40">Last modified</th>
                          <th className="px-4 py-2.5 w-24 text-right">
                            <span className="sr-only">Actions</span>
                          </th>
                        </tr>
                      </thead>
                      <tbody className="divide-y divide-border">
                        {visibleFolders.map((folder) => {
                          const key = `FOLDER:${folder.folderId}`;
                          const isSelected = selected.has(key);
                          const starred = snapshot?.starredIds.has(key) ?? false;
                          const pinned = snapshot?.pinnedFolderIds.includes(folder.folderId) ?? false;
                          return (
                            <tr
                              key={key}
                              className={cn(
                                "group transition-colors duration-150 hover:bg-secondary/50",
                                isSelected && "bg-primary/10"
                              )}
                            >
                              <td className="w-10 pl-4 pr-1 py-2.5">
                                <input
                                  type="checkbox"
                                  checked={isSelected}
                                  onChange={() => toggleSelect(key)}
                                  aria-label={`Select folder ${folder.displayName}`}
                                  className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                                />
                              </td>
                              <td className="px-3 py-2.5 max-w-0">
                                <button
                                  type="button"
                                  onClick={() => setCurrentFolderId(folder.folderId)}
                                  className="flex w-full items-center gap-3 text-left rounded-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
                                >
                                  <FolderIconSvg className="h-7 w-8 shrink-0" />
                                  <div className="min-w-0 flex-1">
                                    <p
                                      className="truncate text-[14px] font-medium text-foreground group-hover:text-primary transition-colors"
                                      title={folder.displayName}
                                    >
                                      {folder.displayName}
                                    </p>
                                    <p className="text-xs text-muted-foreground sm:hidden">
                                      Folder · {formatRelativeDate(folder.updatedAt)}
                                    </p>
                                  </div>
                                </button>
                              </td>
                              <td className="hidden sm:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap">—</td>
                              <td className="hidden md:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap">{formatRelativeDate(folder.updatedAt)}</td>
                              <td className="px-4 py-2.5 text-right">
                                <div className="inline-flex items-center justify-end gap-0.5">
                                  <Button
                                    type="button"
                                    variant="ghost"
                                    size="icon-sm"
                                    className="h-7 w-7"
                                    aria-label={starred ? "Unstar folder" : "Star folder"}
                                    onClick={async () => { await guestToggleStar("FOLDER", folder.folderId, !starred); await reload(); }}
                                  >
                                    <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-60 group-hover:opacity-100")} />
                                  </Button>
                                  <DropdownMenu>
                                    <DropdownMenuTrigger asChild>
                                      <Button
                                        type="button"
                                        variant="ghost"
                                        size="icon-sm"
                                        className="h-7 w-7 text-muted-foreground hover:text-foreground"
                                        aria-label={`Actions for ${folder.displayName}`}
                                      >
                                        <MoreHorizontal className="h-4 w-4" />
                                      </Button>
                                    </DropdownMenuTrigger>
                                    <DropdownMenuContent align="end" className="w-48">
                                      <DropdownMenuItem onClick={() => setCurrentFolderId(folder.folderId)}>
                                        <FolderOpen className="h-4 w-4" /> Open
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={async () => { await guestTogglePin(folder.folderId, !pinned); await reload(); }}>
                                        <Pin className="h-4 w-4" /> {pinned ? "Unpin from sidebar" : "Pin to sidebar"}
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setRenameTarget({ itemType: "FOLDER", id: folder.folderId, name: folder.displayName }); setRenameValue(folder.displayName); }}>
                                        <Pencil className="h-4 w-4" /> Rename
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "move", items: [{ itemType: "FOLDER", id: folder.folderId }] }); }}>
                                        <FolderInput className="h-4 w-4" /> Move to…
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "copy", items: [{ itemType: "FOLDER", id: folder.folderId }] }); }}>
                                        <Copy className="h-4 w-4" /> Copy to…
                                      </DropdownMenuItem>
                                      <DropdownMenuSeparator />
                                      <DropdownMenuItem
                                        className="text-destructive focus:text-destructive"
                                        onClick={async () => { await guestTrashItems([{ itemType: "FOLDER", id: folder.folderId }]); await reload(); }}
                                      >
                                        <Trash2 className="h-4 w-4" /> Move to Recycle Bin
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
                          const isSelected = selected.has(key);
                          const starred = snapshot?.starredIds.has(key) ?? false;
                          return (
                            <tr
                              key={key}
                              className={cn(
                                "group transition-colors duration-150 hover:bg-secondary/50",
                                isSelected && "bg-primary/10"
                              )}
                            >
                              <td className="w-10 pl-4 pr-1 py-2.5">
                                <input
                                  type="checkbox"
                                  checked={isSelected}
                                  onChange={() => toggleSelect(key)}
                                  aria-label={`Select file ${file.displayName}`}
                                  className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                                />
                              </td>
                              <td className="px-3 py-2.5 max-w-0">
                                <button
                                  type="button"
                                  onClick={() => handleOpenPreview(file, visibleFiles)}
                                  onDoubleClick={() => handleOpenPreview(file, visibleFiles)}
                                  className="flex w-full items-center gap-3 text-left rounded-md focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
                                >
                                  <FileTypeIcon filename={file.displayName} contentType={file.contentType} />
                                  <div className="min-w-0 flex-1">
                                    <p
                                      className="truncate text-[14px] font-medium text-foreground group-hover:text-primary transition-colors"
                                      title={file.displayName}
                                    >
                                      {file.displayName}
                                    </p>
                                    <p className="text-xs text-muted-foreground sm:hidden font-mono tabular-nums">
                                      {formatGuestBytes(file.sizeBytes)} · {formatRelativeDate(file.updatedAt)}
                                    </p>
                                  </div>
                                </button>
                              </td>
                              <td className="hidden sm:table-cell px-4 py-2.5 font-mono text-xs text-muted-foreground tabular-nums whitespace-nowrap">
                                {formatGuestBytes(file.sizeBytes)}
                              </td>
                              <td className="hidden md:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap">
                                {formatRelativeDate(file.updatedAt)}
                              </td>
                              <td className="px-4 py-2.5 text-right">
                                <div className="inline-flex items-center justify-end gap-0.5">
                                  <Button
                                    type="button"
                                    variant="ghost"
                                    size="icon-sm"
                                    className="h-7 w-7 text-muted-foreground opacity-60 hover:text-foreground group-hover:opacity-100"
                                    aria-label={`Preview ${file.displayName}`}
                                    title="Preview"
                                    onClick={() => handleOpenPreview(file, visibleFiles)}
                                  >
                                    <Eye className="h-3.5 w-3.5" />
                                  </Button>
                                  <Button
                                    type="button"
                                    variant="ghost"
                                    size="icon-sm"
                                    className="h-7 w-7"
                                    aria-label={starred ? "Unstar file" : "Star file"}
                                    onClick={async () => { await guestToggleStar("FILE", file.fileId, !starred); await reload(); }}
                                  >
                                    <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-60 group-hover:opacity-100")} />
                                  </Button>
                                  <DropdownMenu>
                                    <DropdownMenuTrigger asChild>
                                      <Button
                                        type="button"
                                        variant="ghost"
                                        size="icon-sm"
                                        className="h-7 w-7 text-muted-foreground hover:text-foreground"
                                        aria-label={`Actions for ${file.displayName}`}
                                      >
                                        <MoreHorizontal className="h-4 w-4" />
                                      </Button>
                                    </DropdownMenuTrigger>
                                    <DropdownMenuContent align="end" className="w-48">
                                      <DropdownMenuItem onClick={() => handleOpenPreview(file, visibleFiles)}>
                                        <Eye className="h-4 w-4" /> Preview
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => void handleDownloadGuestFile(file)}>
                                        <Download className="h-4 w-4" /> Download
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setRenameTarget({ itemType: "FILE", id: file.fileId, name: file.displayName }); setRenameValue(file.displayName); }}>
                                        <Pencil className="h-4 w-4" /> Rename
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "move", items: [{ itemType: "FILE", id: file.fileId }] }); }}>
                                        <FolderInput className="h-4 w-4" /> Move to…
                                      </DropdownMenuItem>
                                      <DropdownMenuItem onClick={() => { setMoveDestId(null); setMoveTarget({ mode: "copy", items: [{ itemType: "FILE", id: file.fileId }] }); }}>
                                        <Copy className="h-4 w-4" /> Copy to…
                                      </DropdownMenuItem>
                                      <DropdownMenuSeparator />
                                      <DropdownMenuItem
                                        className="text-destructive focus:text-destructive"
                                        onClick={async () => { await guestTrashItems([{ itemType: "FILE", id: file.fileId }]); await reload(); }}
                                      >
                                        <Trash2 className="h-4 w-4" /> Move to Recycle Bin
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
                </div>
              ) : (
                <div className="grid grid-cols-2 gap-3.5 sm:grid-cols-3 lg:grid-cols-4 xl:grid-cols-5">
                  {visibleFolders.map((folder) => {
                    const key = `FOLDER:${folder.folderId}`;
                    const isSelected = selected.has(key);
                    const starred = snapshot?.starredIds.has(key) ?? false;
                    return (
                      <div
                        key={key}
                        className={cn(
                          "group relative flex flex-col gap-3 rounded-2xl border border-border-subtle bg-card p-4 shadow-card transition-all duration-150 hover:border-border-strong hover:shadow-panel",
                          isSelected && "border-primary/50 bg-primary/5"
                        )}
                      >
                        <div className="flex items-start justify-between">
                          <button
                            type="button"
                            onClick={() => setCurrentFolderId(folder.folderId)}
                            className="cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-md"
                          >
                            <FolderIconSvg className="h-9 w-10" />
                          </button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-7 w-7 -mr-1 -mt-1"
                            aria-label={starred ? "Unstar folder" : "Star folder"}
                            onClick={async () => { await guestToggleStar("FOLDER", folder.folderId, !starred); await reload(); }}
                          >
                            <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-50 group-hover:opacity-100")} />
                          </Button>
                        </div>
                        <button
                          type="button"
                          onClick={() => setCurrentFolderId(folder.folderId)}
                          className="min-w-0 text-left cursor-pointer"
                        >
                          <p className="truncate text-[14px] font-medium text-foreground group-hover:text-primary transition-colors">
                            {folder.displayName}
                          </p>
                          <p className="mt-0.5 text-[11px] text-muted-foreground">Folder</p>
                        </button>
                      </div>
                    );
                  })}
                  {visibleFiles.map((file) => {
                    const key = `FILE:${file.fileId}`;
                    const isSelected = selected.has(key);
                    const starred = snapshot?.starredIds.has(key) ?? false;
                    return (
                      <div
                        key={key}
                        className={cn(
                          "group relative flex flex-col gap-3 rounded-2xl border border-border-subtle bg-card p-4 shadow-card transition-all duration-150 hover:border-border-strong hover:shadow-panel",
                          isSelected && "border-primary/50 bg-primary/5"
                        )}
                      >
                        <div className="flex items-start justify-between">
                          <button
                            type="button"
                            onClick={() => handleOpenPreview(file, visibleFiles)}
                            className="cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-md"
                          >
                            <FileTypeIcon filename={file.displayName} contentType={file.contentType} containerClassName="h-10 w-10" className="h-5 w-5" />
                          </button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-7 w-7 -mr-1 -mt-1"
                            aria-label={starred ? "Unstar file" : "Star file"}
                            onClick={async () => { await guestToggleStar("FILE", file.fileId, !starred); await reload(); }}
                          >
                            <Star className={cn("h-3.5 w-3.5", starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-50 group-hover:opacity-100")} />
                          </Button>
                        </div>
                        <button
                          type="button"
                          onClick={() => handleOpenPreview(file, visibleFiles)}
                          className="min-w-0 text-left cursor-pointer"
                        >
                          <p className="truncate text-[14px] font-medium text-foreground group-hover:text-primary transition-colors">
                            {file.displayName}
                          </p>
                          <p className="mt-0.5 font-mono text-[11px] text-muted-foreground tabular-nums">
                            {formatGuestBytes(file.sizeBytes)}
                          </p>
                        </button>
                      </div>
                    );
                  })}
                </div>
              )}
            </>
          )}

          {tab === "recent" && (
            <div className="space-y-5">
              <div>
                <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">Recent</h1>
                <p className="mt-1 text-sm text-muted-foreground">Recently previewed or downloaded local demo files</p>
              </div>
              {recentFiles.length === 0 ? (
                <EmptyState variant="recent" title="No recent demo files" description="Open or download a local file to see it here." />
              ) : (
                <div className="divide-y divide-border overflow-hidden rounded-2xl border border-border bg-card shadow-card">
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
            <div className="space-y-5">
              <div>
                <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">Starred</h1>
                <p className="mt-1 text-sm text-muted-foreground">Quick access to your starred local demo items</p>
              </div>
              {starredFolders.length === 0 && starredFiles.length === 0 ? (
                <EmptyState variant="starred" title="No starred demo items" description="Star files or folders in your local demo workspace for quick access." />
              ) : (
                <div className="divide-y divide-border overflow-hidden rounded-2xl border border-border bg-card shadow-card">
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
            <div className="space-y-5">
              <div>
                <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">Recycle Bin</h1>
                <p className="mt-1 text-sm text-muted-foreground">
                  Trashed files still count toward your 10 MB demo quota until permanently deleted.
                </p>
              </div>
              {trashedFolders.length === 0 && trashedFiles.length === 0 ? (
                <EmptyState variant="trash" title="Recycle Bin is empty" description="Deleted local demo items appear here until permanently removed." />
              ) : (
                <div className="divide-y divide-border overflow-hidden rounded-2xl border border-border bg-card shadow-card">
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

      {/* Drag-and-drop overlay — matches FilesPage theme-aware overlay */}
      {dragOver && (
        <div className="pointer-events-none fixed inset-0 z-50 flex items-center justify-center bg-background/80 backdrop-blur-[3px]">
          <div className="rounded-2xl border-2 border-dashed border-brand-turquoise bg-card px-10 py-8 text-center shadow-panel">
            <EmptyVaultIllustration variant="files" className="mx-auto h-22 w-36" />
            <p className="mt-3 font-display text-[17px] font-semibold text-foreground">
              Drop files or folders to save locally
            </p>
            <p className="mt-1 text-xs text-muted-foreground tabular-nums">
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
