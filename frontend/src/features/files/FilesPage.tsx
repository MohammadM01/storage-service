import { useRef, useEffect, useState, type ChangeEvent, type DragEvent } from "react";
import { Link, useNavigate, useOutletContext, useParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Folder,
  FolderOpen,
  FolderPlus,
  History,
  Info,
  LayoutGrid,
  Link2,
  List,
  MoreHorizontal,
  Pencil,
  Search,
  Trash2,
  UploadCloud,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyVaultIllustration } from "@/components/EmptyVaultIllustration";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { Input } from "@/components/ui/input";
import { Skeleton } from "@/components/ui/skeleton";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import { ShareDialog, type ShareTarget } from "@/features/shares/ShareDialog";
import { useUploads } from "@/features/uploads/UploadContext";
import { ACCEPT_ATTRIBUTE, SORT_OPTIONS, type SortOptionValue } from "@/lib/constants";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime, formatRelativeDate, getFileExtension } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  downloadFileContent,
  fetchSafeImagePreview,
  FILES_QUERY_KEY,
  renameFile,
  softDeleteFile,
  TRASH_QUERY_KEY,
} from "./api";
import {
  createFolder,
  FOLDERS_QUERY_KEY,
  listDirectoryContents,
  renameFolder,
  softDeleteFolder,
  type DirectoryEntry,
} from "./foldersApi";
import {
  CreateFolderDialog,
  DeleteFolderDialog,
  FolderPropertiesDialog,
  RenameFolderDialog,
} from "./FolderDialogs";
import { DeleteFileDialog } from "./DeleteFileDialog";
import { FileDetailsDrawer } from "./FileDetailsDrawer";
import { FileTypeIcon } from "./FileTypeIcon";
import { RenameFileDialog } from "./RenameFileDialog";
import { VersionHistoryDrawer } from "./VersionHistoryDrawer";
import type { FileListItem } from "./types";

const PAGE_SIZE = 20;
const MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024; // 2 MiB safe preview limit
const SAFE_IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "webp"]);

interface AppOutletContext {
  openUploadDialog?: () => void;
}

export function FilesPage() {
  const { folderId: routeFolderId } = useParams<{ folderId?: string }>();
  const currentFolderId = routeFolderId ?? null;
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { enqueueFiles, enqueueNewVersion } = useUploads();
  const outletCtx = useOutletContext<AppOutletContext | null>();
  const newVersionInputRef = useRef<HTMLInputElement>(null);
  const newVersionTargetRef = useRef<FileListItem | null>(null);

  const [searchInput, setSearchInput] = useState("");
  const [debouncedQuery, setDebouncedQuery] = useState("");
  const [sort, setSort] = useState<SortOptionValue>("updatedAt,desc");
  const [pageState, setPageState] = useState<{ folderId: string | null; value: number }>({
    folderId: currentFolderId,
    value: 1,
  });
  const page = pageState.folderId === currentFolderId ? pageState.value : 1;
  const setPage = (next: number | ((prev: number) => number)) => {
    setPageState((prev) => {
      const current = prev.folderId === currentFolderId ? prev.value : 1;
      const value = typeof next === "function" ? next(current) : next;
      return { folderId: currentFolderId, value };
    });
  };
  const [viewMode, setViewMode] = useState<"list" | "grid">("list");
  const [dragOverlay, setDragOverlay] = useState(false);

  const [createFolderOpen, setCreateFolderOpen] = useState(false);
  const [createFolderBusy, setCreateFolderBusy] = useState(false);
  const [createFolderError, setCreateFolderError] = useState<string | null>(null);
  const [renameFolderTarget, setRenameFolderTarget] = useState<DirectoryEntry | null>(null);
  const [renameFolderBusy, setRenameFolderBusy] = useState(false);
  const [renameFolderError, setRenameFolderError] = useState<string | null>(null);
  const [propsFolderId, setPropsFolderId] = useState<string | null>(null);
  const [deleteFolderTarget, setDeleteFolderTarget] = useState<DirectoryEntry | null>(null);
  const [deleteFolderBusy, setDeleteFolderBusy] = useState(false);

  const [selectedFile, setSelectedFile] = useState<FileListItem | null>(null);
  const [detailsOpen, setDetailsOpen] = useState(false);
  const [versionsFile, setVersionsFile] = useState<FileListItem | null>(null);
  const [versionsOpen, setVersionsOpen] = useState(false);
  const [shareTarget, setShareTarget] = useState<ShareTarget | null>(null);
  const [shareOpen, setShareOpen] = useState(false);

  const [renameTarget, setRenameTarget] = useState<{ file: FileListItem; etag?: string } | null>(null);
  const [renaming, setRenaming] = useState(false);
  const [renameError, setRenameError] = useState<string | null>(null);

  const [deleteTarget, setDeleteTarget] = useState<{ file: FileListItem; etag?: string } | null>(null);
  const [deleting, setDeleting] = useState(false);

  useEffect(() => {
    const timer = window.setTimeout(() => {
      setDebouncedQuery(searchInput.trim());
      setPageState((prev) => ({ folderId: prev.folderId, value: 1 }));
    }, 300);
    return () => window.clearTimeout(timer);
  }, [searchInput]);

  const { data, isLoading, isFetching, isError, error, refetch } = useQuery({
    queryKey: [...FOLDERS_QUERY_KEY, "contents", currentFolderId, { page, size: PAGE_SIZE, sort, q: debouncedQuery }],
    queryFn: () => listDirectoryContents({ folderId: currentFolderId, page, size: PAGE_SIZE, sort, q: debouncedQuery }),
    placeholderData: (prev) => prev,
  });

  const refreshDirectory = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: TRASH_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
    ]);
  };

  const handleCreateFolder = async (name: string) => {
    setCreateFolderBusy(true);
    setCreateFolderError(null);
    try {
      await createFolder({ name, parentFolderId: currentFolderId });
      toast.success(`Created folder "${name}"`);
      setCreateFolderOpen(false);
      await refreshDirectory();
    } catch (err) {
      setCreateFolderError(toApiClientError(err).message);
    } finally {
      setCreateFolderBusy(false);
    }
  };

  const handleRenameFolder = async (name: string) => {
    if (!renameFolderTarget) return;
    setRenameFolderBusy(true);
    setRenameFolderError(null);
    try {
      await renameFolder(renameFolderTarget.id, name, `"v${renameFolderTarget.lockVersion}"`);
      toast.success(`Renamed folder to "${name}"`);
      setRenameFolderTarget(null);
      await refreshDirectory();
    } catch (err) {
      setRenameFolderError(toApiClientError(err).message);
    } finally {
      setRenameFolderBusy(false);
    }
  };

  const handleDeleteFolder = async () => {
    if (!deleteFolderTarget) return;
    setDeleteFolderBusy(true);
    try {
      await softDeleteFolder(deleteFolderTarget.id, `"v${deleteFolderTarget.lockVersion}"`);
      toast.success(`Moved folder "${deleteFolderTarget.displayName}" to Recycle Bin`);
      setDeleteFolderTarget(null);
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setDeleteFolderBusy(false);
    }
  };

  const entryToFileItem = (entry: DirectoryEntry): FileListItem => ({
    fileId: entry.id,
    displayName: entry.displayName,
    sizeBytes: entry.sizeBytes ?? 0,
    contentType: entry.contentType ?? "application/octet-stream",
    versionCount: entry.versionCount ?? 1,
    lockVersion: entry.lockVersion,
    updatedAt: entry.updatedAt,
  });

  const handleOpenDetails = (file: FileListItem) => {
    setSelectedFile(file);
    setDetailsOpen(true);
  };

  const handleOpenVersions = (file: FileListItem) => {
    setVersionsFile(file);
    setVersionsOpen(true);
  };

  const handleOpenShare = (target: ShareTarget) => {
    setShareTarget(target);
    setShareOpen(true);
  };

  const handleTriggerNewVersion = (file: FileListItem) => {
    newVersionTargetRef.current = file;
    newVersionInputRef.current?.click();
  };

  const handleNewVersionPicked = (e: ChangeEvent<HTMLInputElement>) => {
    const picked = e.target.files?.[0];
    const target = newVersionTargetRef.current;
    e.target.value = "";
    newVersionTargetRef.current = null;
    if (!picked || !target) return;
    enqueueNewVersion(picked, target.fileId, target.displayName, `"v${target.lockVersion}"`);
  };

  const handleDownload = async (file: FileListItem) => {
    const toastId = toast.loading(`Preparing ${file.displayName}…`);
    try {
      const savedName = await downloadFileContent(file.fileId, file.displayName);
      toast.success(`Downloaded ${savedName}`, { id: toastId });
    } catch (err) {
      toast.error(toApiClientError(err).message, { id: toastId });
    } finally {
      void queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY });
    }
  };

  const handleRequestRename = (file: FileListItem, etag?: string) => {
    setRenameError(null);
    setRenameTarget({ file, etag: etag ?? `"v${file.lockVersion}"` });
  };

  const handleConfirmRename = async (nextName: string) => {
    if (!renameTarget) return;
    setRenaming(true);
    setRenameError(null);
    try {
      const updated = await renameFile(renameTarget.file.fileId, nextName, renameTarget.etag);
      toast.success(`Renamed to "${updated.displayName}"`);
      if (selectedFile?.fileId === updated.fileId) {
        setSelectedFile({
          ...selectedFile,
          displayName: updated.displayName,
          lockVersion: updated.lockVersion,
          updatedAt: updated.updatedAt,
        });
      }
      setRenameTarget(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      const apiErr = toApiClientError(err);
      setRenameError(apiErr.message);
      if (apiErr.status === 412 || apiErr.status === 404) {
        await queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY });
      }
    } finally {
      setRenaming(false);
    }
  };

  const handleRequestDelete = (file: FileListItem, etag?: string) => {
    setDeleteTarget({ file, etag: etag ?? `"v${file.lockVersion}"` });
  };

  const handleConfirmDelete = async () => {
    if (!deleteTarget) return;
    setDeleting(true);
    try {
      await softDeleteFile(deleteTarget.file.fileId, deleteTarget.etag);
      toast.success(`Moved "${deleteTarget.file.displayName}" to Recycle Bin`);
      if (selectedFile?.fileId === deleteTarget.file.fileId) {
        setDetailsOpen(false);
        setSelectedFile(null);
      }
      setDeleteTarget(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: TRASH_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      const apiErr = toApiClientError(err);
      toast.error(apiErr.message);
      if (apiErr.status === 412 || apiErr.status === 404) {
        await queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY });
        setDeleteTarget(null);
      }
    } finally {
      setDeleting(false);
    }
  };

  const handlePageDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setDragOverlay(false);
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      enqueueFiles(Array.from(e.dataTransfer.files), "KEEP_BOTH", currentFolderId);
    }
  };

  const items = data?.items ?? [];
  const breadcrumbs = data?.breadcrumbs ?? [];
  const currentTitle = data?.currentFolder?.displayName ?? "My Files";
  const totalItems = data?.totalItems ?? 0;
  const totalPages = data?.totalPages ?? 0;
  const hasSearch = debouncedQuery.length > 0;
  const visibleCrumbs =
    breadcrumbs.length > 4
      ? [
          { folderId: "__ellipsis__", displayName: "…", depth: 0 },
          ...breadcrumbs.slice(breadcrumbs.length - 3),
        ]
      : breadcrumbs;

  return (
    <div
      className="relative space-y-5"
      onDragOver={(e) => {
        if (e.dataTransfer.types.includes("Files")) {
          e.preventDefault();
          setDragOverlay(true);
        }
      }}
      onDragLeave={(e) => {
        if (!e.currentTarget.contains(e.relatedTarget as Node | null)) {
          setDragOverlay(false);
        }
      }}
      onDrop={handlePageDrop}
    >
      {dragOverlay && (
        <div className="pointer-events-none fixed inset-0 z-50 flex items-center justify-center bg-background/80 backdrop-blur-[2px]">
          <div className="rounded-xl border border-dashed border-primary bg-card px-10 py-8 text-center shadow-lg">
            <EmptyVaultIllustration className="mx-auto h-20 w-32" />
            <p className="mt-3 text-base font-medium text-foreground">Drop files to upload</p>
            <p className="mt-1 text-xs text-muted-foreground">
              Existing names receive a numeric suffix automatically
            </p>
          </div>
        </div>
      )}

      {/* Workspace heading & breadcrumbs */}
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div className="min-w-0">
          <nav aria-label="Breadcrumb" className="mb-1 flex flex-wrap items-center gap-1 text-xs text-muted-foreground">
            <Link to="/" className="hover:text-foreground hover:underline font-medium">
              My Files
            </Link>
            {visibleCrumbs.map((crumb, idx) => (
              <span key={`${crumb.folderId}-${idx}`} className="inline-flex items-center gap-1">
                <ChevronRight className="h-3 w-3 shrink-0" />
                {crumb.folderId === "__ellipsis__" ? (
                  <span>…</span>
                ) : crumb.folderId === currentFolderId ? (
                  <span className="font-medium text-foreground truncate max-w-[160px]">{crumb.displayName}</span>
                ) : (
                  <Link
                    to={`/folders/${crumb.folderId}`}
                    className="hover:text-foreground hover:underline truncate max-w-[140px]"
                  >
                    {crumb.displayName}
                  </Link>
                )}
              </span>
            ))}
          </nav>
          <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground truncate">
            {currentTitle}
          </h1>
          <p className="mt-1 text-sm text-muted-foreground tabular-nums">
            {isLoading
              ? "Loading workspace…"
              : `${totalItems.toLocaleString()} item${totalItems === 1 ? "" : "s"}`}
            {hasSearch && !isLoading ? ` matching "${debouncedQuery}"` : ""}
          </p>
        </div>

        {/* Controls */}
        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="h-8.5 gap-1.5"
            onClick={() => {
              setCreateFolderError(null);
              setCreateFolderOpen(true);
            }}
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
              id="obstrix-file-search"
              type="search"
              placeholder="Filter files…"
              value={searchInput}
              onChange={(e) => setSearchInput(e.target.value)}
              aria-label="Search files by name"
              className="h-8.5 pl-8 pr-7 text-[13px]"
            />
            {searchInput && (
              <button
                type="button"
                onClick={() => setSearchInput("")}
                aria-label="Clear search"
                className="absolute right-2 top-1/2 -translate-y-1/2 rounded p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            )}
          </div>

          <label htmlFor="sort-files" className="sr-only">
            Sort files
          </label>
          <select
            id="sort-files"
            value={sort}
            onChange={(e) => {
              setSort(e.target.value as SortOptionValue);
              setPage(1);
            }}
            className="h-8.5 rounded-lg border border-input bg-card px-2.5 text-[13px] text-foreground transition-colors hover:border-border-strong focus:outline-none focus:ring-2 focus:ring-ring"
          >
            {SORT_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </select>

          <div
            className="inline-flex h-8.5 items-center rounded-lg border border-border bg-card p-0.5"
            role="group"
            aria-label="View mode"
          >
            <button
              type="button"
              onClick={() => setViewMode("list")}
              aria-pressed={viewMode === "list"}
              aria-label="List view"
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
              onClick={() => setViewMode("grid")}
              aria-pressed={viewMode === "grid"}
              aria-label="Grid view"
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

      {/* Error state */}
      {isError && (
        <div
          role="alert"
          className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center"
        >
          <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
            Try again
          </Button>
        </div>
      )}

      {/* Loading skeleton */}
      {isLoading && (
        <div className="overflow-hidden rounded-xl border border-border bg-card divide-y divide-border">
          {Array.from({ length: 6 }).map((_, i) => (
            <div key={i} className="flex items-center gap-4 px-4 py-3">
              <Skeleton className="h-8 w-8 rounded-lg" />
              <Skeleton className="h-4 flex-1 max-w-xs" />
              <Skeleton className="hidden sm:block h-3.5 w-16" />
              <Skeleton className="hidden md:block h-3.5 w-24" />
            </div>
          ))}
        </div>
      )}

      {/* Empty state (single functional dropzone; no competing second upload button) */}
      {!isLoading && !isError && items.length === 0 && (
        <div
          onClick={() => {
            if (!hasSearch) outletCtx?.openUploadDialog?.();
          }}
          role={hasSearch ? undefined : "button"}
          tabIndex={hasSearch ? undefined : 0}
          onKeyDown={(e) => {
            if (!hasSearch && (e.key === "Enter" || e.key === " ")) {
              e.preventDefault();
              outletCtx?.openUploadDialog?.();
            }
          }}
          className={cn(
            "flex min-h-[340px] flex-col items-center justify-center rounded-xl border border-dashed border-border-strong bg-card/50 px-6 py-16 text-center transition-colors",
            !hasSearch && "hover:border-primary/60 hover:bg-card cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring"
          )}
        >
          <EmptyVaultIllustration className="h-28 w-44" />
          <h2 className="mt-5 text-lg font-medium tracking-[-0.01em] text-foreground">
            {hasSearch ? "No matching files" : "Your vault is empty"}
          </h2>
          <p className="mt-1.5 max-w-sm text-sm text-muted-foreground">
            {hasSearch
              ? `No files matched "${debouncedQuery}".`
              : "Upload your first file or drag it here to get started."}
          </p>
          {hasSearch && (
            <Button variant="outline" size="sm" className="mt-5" onClick={() => setSearchInput("")}>
              Clear search
            </Button>
          )}
        </div>
      )}

      {/* List view */}
      {!isLoading && !isError && items.length > 0 && viewMode === "list" && (
        <div
          className={cn(
            "overflow-hidden rounded-xl border border-border bg-card transition-opacity duration-150",
            isFetching && "opacity-75"
          )}
        >
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-muted/60 text-xs font-medium text-muted-foreground">
                  <th className="px-4 py-2.5">Name</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-28">Size</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-40">Last modified</th>
                  <th className="px-4 py-2.5 w-14 text-right">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((entry) => {
                  if (entry.entryType === "FOLDER") {
                    return (
                      <tr
                        key={`folder-${entry.id}`}
                        className="group transition-colors duration-150 hover:bg-secondary/50"
                      >
                        <td className="px-4 py-2.5 max-w-0">
                          <button
                            type="button"
                            onClick={() => navigate(`/folders/${entry.id}`)}
                            onDoubleClick={() => navigate(`/folders/${entry.id}`)}
                            className="flex w-full items-center gap-3 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-md cursor-pointer"
                          >
                            <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                              <Folder className="h-4.5 w-4.5" strokeWidth={1.75} />
                            </span>
                            <div className="min-w-0 flex-1">
                              <p
                                className="truncate text-[14px] font-medium text-foreground group-hover:text-primary transition-colors"
                                title={entry.displayName}
                              >
                                {entry.displayName}
                              </p>
                              <p className="text-xs text-muted-foreground sm:hidden">
                                Folder · {formatRelativeDate(entry.updatedAt)}
                              </p>
                            </div>
                          </button>
                        </td>
                        <td className="hidden sm:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap">
                          —
                        </td>
                        <td
                          className="hidden md:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap"
                          title={formatDateTime(entry.updatedAt)}
                        >
                          {formatRelativeDate(entry.updatedAt)}
                        </td>
                        <td className="px-4 py-2.5 text-right">
                          <DropdownMenu>
                            <DropdownMenuTrigger asChild>
                              <Button
                                type="button"
                                variant="ghost"
                                size="icon-sm"
                                aria-label={`Actions for folder ${entry.displayName}`}
                                className="h-7 w-7 text-muted-foreground hover:text-foreground"
                              >
                                <MoreHorizontal className="h-4 w-4" />
                              </Button>
                            </DropdownMenuTrigger>
                            <DropdownMenuContent align="end" className="w-44">
                              <DropdownMenuItem onClick={() => navigate(`/folders/${entry.id}`)}>
                                <FolderOpen className="h-4 w-4" />
                                Open
                              </DropdownMenuItem>
                              <DropdownMenuItem onClick={() => setPropsFolderId(entry.id)}>
                                <Info className="h-4 w-4" />
                                Properties
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                onClick={() => {
                                  setRenameFolderError(null);
                                  setRenameFolderTarget(entry);
                                }}
                              >
                                <Pencil className="h-4 w-4" />
                                Rename
                              </DropdownMenuItem>
                              <DropdownMenuSeparator />
                              <DropdownMenuItem
                                className="text-destructive focus:text-destructive"
                                onClick={() => setDeleteFolderTarget(entry)}
                              >
                                <Trash2 className="h-4 w-4" />
                                Move to Recycle Bin
                              </DropdownMenuItem>
                            </DropdownMenuContent>
                          </DropdownMenu>
                        </td>
                      </tr>
                    );
                  }
                  const file = entryToFileItem(entry);
                  return (
                    <tr
                      key={file.fileId}
                      className={cn(
                        "group transition-colors duration-150 hover:bg-secondary/50",
                        selectedFile?.fileId === file.fileId && detailsOpen && "bg-accent"
                      )}
                    >
                      <td className="px-4 py-2.5 max-w-0">
                        <button
                          type="button"
                          onClick={() => handleOpenDetails(file)}
                          className="flex w-full items-center gap-3 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-md cursor-pointer"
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
                              {formatBytes(file.sizeBytes)} · {formatRelativeDate(file.updatedAt)}
                            </p>
                          </div>
                        </button>
                      </td>
                      <td className="hidden sm:table-cell px-4 py-2.5 text-xs font-mono text-muted-foreground tabular-nums whitespace-nowrap">
                        {formatBytes(file.sizeBytes)}
                      </td>
                      <td
                        className="hidden md:table-cell px-4 py-2.5 text-xs text-muted-foreground whitespace-nowrap"
                        title={formatDateTime(file.updatedAt)}
                      >
                        {formatRelativeDate(file.updatedAt)}
                      </td>
                      <td className="px-4 py-2.5 text-right">
                        <FileActionsMenu
                          file={file}
                          onDetails={() => handleOpenDetails(file)}
                          onVersions={() => handleOpenVersions(file)}
                          onNewVersion={() => handleTriggerNewVersion(file)}
                          onShare={() =>
                            handleOpenShare({ fileId: file.fileId, displayName: file.displayName })
                          }
                          onRename={() => handleRequestRename(file)}
                          onDownload={() => void handleDownload(file)}
                          onDelete={() => handleRequestDelete(file)}
                        />
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {/* Grid view with safe bounded authenticated image previews */}
      {!isLoading && !isError && items.length > 0 && viewMode === "grid" && (
        <div
          className={cn(
            "grid grid-cols-1 gap-3.5 sm:grid-cols-2 md:grid-cols-3 xl:grid-cols-4 transition-opacity duration-150",
            isFetching && "opacity-75"
          )}
        >
          {items.map((entry) => {
            if (entry.entryType === "FOLDER") {
              return (
                <div
                  key={`folder-${entry.id}`}
                  className="group flex flex-col overflow-hidden rounded-xl border border-border bg-card transition-colors duration-150 hover:border-border-strong"
                >
                  <button
                    type="button"
                    aria-label={`Open folder ${entry.displayName}`}
                    onClick={() => navigate(`/folders/${entry.id}`)}
                    className="flex h-32 w-full items-center justify-center border-b border-border bg-primary/5 cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                  >
                    <Folder className="h-12 w-12 text-primary/80" strokeWidth={1.5} />
                  </button>
                  <div className="flex items-start justify-between gap-2 p-3">
                    <button
                      type="button"
                      onClick={() => navigate(`/folders/${entry.id}`)}
                      className="min-w-0 flex-1 text-left cursor-pointer"
                    >
                      <p className="truncate text-[13px] font-medium text-foreground group-hover:text-primary transition-colors">
                        {entry.displayName}
                      </p>
                      <p className="mt-0.5 text-[11px] text-muted-foreground">
                        Folder · {formatRelativeDate(entry.updatedAt)}
                      </p>
                    </button>
                    <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button type="button" variant="ghost" size="icon-sm" className="h-7 w-7 text-muted-foreground">
                          <MoreHorizontal className="h-4 w-4" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end" className="w-44">
                        <DropdownMenuItem onClick={() => setPropsFolderId(entry.id)}>
                          <Info className="h-4 w-4" /> Properties
                        </DropdownMenuItem>
                        <DropdownMenuItem onClick={() => { setRenameFolderError(null); setRenameFolderTarget(entry); }}>
                          <Pencil className="h-4 w-4" /> Rename
                        </DropdownMenuItem>
                        <DropdownMenuSeparator />
                        <DropdownMenuItem className="text-destructive focus:text-destructive" onClick={() => setDeleteFolderTarget(entry)}>
                          <Trash2 className="h-4 w-4" /> Move to Recycle Bin
                        </DropdownMenuItem>
                      </DropdownMenuContent>
                    </DropdownMenu>
                  </div>
                </div>
              );
            }
            const file = entryToFileItem(entry);
            return (
              <div
                key={file.fileId}
                className={cn(
                  "group flex flex-col overflow-hidden rounded-xl border border-border bg-card transition-colors duration-150 hover:border-border-strong",
                  selectedFile?.fileId === file.fileId && detailsOpen && "border-primary/50 bg-accent/40"
                )}
              >
                <button
                  type="button"
                  aria-label={`Open details for ${file.displayName}`}
                  onClick={() => handleOpenDetails(file)}
                  className="flex h-32 w-full items-center justify-center border-b border-border bg-muted/75 overflow-hidden cursor-pointer focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                >
                  <FileThumbnail file={file} />
                </button>

                <div className="flex items-start justify-between gap-2 p-3">
                  <button
                    type="button"
                    onClick={() => handleOpenDetails(file)}
                    className="min-w-0 flex-1 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded cursor-pointer"
                  >
                    <p
                      className="truncate text-[13px] font-medium text-foreground group-hover:text-primary transition-colors"
                      title={file.displayName}
                    >
                      {file.displayName}
                    </p>
                    <p className="mt-0.5 text-[11px] font-mono text-muted-foreground tabular-nums">
                      {formatBytes(file.sizeBytes)} · {formatRelativeDate(file.updatedAt)}
                    </p>
                  </button>
                  <FileActionsMenu
                    file={file}
                    onDetails={() => handleOpenDetails(file)}
                    onVersions={() => handleOpenVersions(file)}
                    onNewVersion={() => handleTriggerNewVersion(file)}
                    onShare={() =>
                      handleOpenShare({ fileId: file.fileId, displayName: file.displayName })
                    }
                    onRename={() => handleRequestRename(file)}
                    onDownload={() => void handleDownload(file)}
                    onDelete={() => handleRequestDelete(file)}
                  />
                </div>
              </div>
            );
          })}
        </div>
      )}

      {/* Pagination */}
      {totalPages > 1 && (
        <div className="flex items-center justify-between gap-4 pt-1">
          <p className="text-xs font-mono text-muted-foreground tabular-nums">
            Page {page} of {totalPages}
          </p>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1 || isFetching}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-3.5 w-3.5" />
              Previous
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= totalPages || isFetching}
              onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
            >
              Next
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      <FileDetailsDrawer
        file={selectedFile}
        open={detailsOpen}
        onOpenChange={setDetailsOpen}
        onDownload={(file) => void handleDownload(file)}
        onRequestVersions={handleOpenVersions}
        onRequestShare={handleOpenShare}
        onRequestRename={handleRequestRename}
        onRequestDelete={handleRequestDelete}
      />

      <VersionHistoryDrawer
        file={versionsFile}
        open={versionsOpen}
        onOpenChange={setVersionsOpen}
        onRequestShare={handleOpenShare}
      />

      <CreateFolderDialog
        open={createFolderOpen}
        onOpenChange={setCreateFolderOpen}
        onSubmit={handleCreateFolder}
        busy={createFolderBusy}
        error={createFolderError}
      />

      <RenameFolderDialog
        open={Boolean(renameFolderTarget)}
        initialName={renameFolderTarget?.displayName ?? ""}
        onOpenChange={(open) => !open && setRenameFolderTarget(null)}
        onSubmit={handleRenameFolder}
        busy={renameFolderBusy}
        error={renameFolderError}
      />

      <FolderPropertiesDialog
        folderId={propsFolderId}
        open={Boolean(propsFolderId)}
        onOpenChange={(open) => !open && setPropsFolderId(null)}
      />

      <DeleteFolderDialog
        folderId={deleteFolderTarget?.id ?? null}
        folderName={deleteFolderTarget?.displayName ?? ""}
        open={Boolean(deleteFolderTarget)}
        onOpenChange={(open) => !open && setDeleteFolderTarget(null)}
        onConfirm={handleDeleteFolder}
        busy={deleteFolderBusy}
      />

      <ShareDialog
        target={shareTarget}
        open={shareOpen}
        onOpenChange={setShareOpen}
      />

      <input
        ref={newVersionInputRef}
        type="file"
        aria-label="Upload new version file"
        accept={ACCEPT_ATTRIBUTE}
        onChange={handleNewVersionPicked}
        className="hidden"
      />

      <RenameFileDialog
        currentName={renameTarget?.file.displayName ?? null}
        open={Boolean(renameTarget)}
        saving={renaming}
        errorMessage={renameError}
        onOpenChange={(open) => {
          if (!open) {
            setRenameTarget(null);
            setRenameError(null);
          }
        }}
        onSubmit={(nextName) => void handleConfirmRename(nextName)}
      />

      <DeleteFileDialog
        filename={deleteTarget?.file.displayName ?? null}
        open={Boolean(deleteTarget)}
        deleting={deleting}
        onOpenChange={(open) => {
          if (!open) setDeleteTarget(null);
        }}
        onConfirm={() => void handleConfirmDelete()}
      />
    </div>
  );
}

/**
 * Safe authenticated preview ONLY for small raster images (<= 2 MiB; never HTML/SVG).
 */
function FileThumbnail({ file }: { file: FileListItem }) {
  const ext = getFileExtension(file.displayName);
  const canPreview = SAFE_IMAGE_EXTS.has(ext) && file.sizeBytes > 0 && file.sizeBytes <= MAX_THUMBNAIL_BYTES;
  const [src, setSrc] = useState<string | null>(null);

  useEffect(() => {
    if (!canPreview) return;
    let active = true;
    let objectUrl: string | null = null;
    fetchSafeImagePreview(file.fileId)
      .then((url) => {
        if (!active) {
          window.URL.revokeObjectURL(url);
          return;
        }
        objectUrl = url;
        setSrc(url);
      })
      .catch(() => {
        // Fall back silently to clean file icon if preview fails.
      });
    return () => {
      active = false;
      if (objectUrl) window.URL.revokeObjectURL(objectUrl);
    };
  }, [canPreview, file.fileId]);

  if (src) {
    return (
      <img
        src={src}
        alt={file.displayName}
        loading="lazy"
        className="h-full w-full object-cover"
      />
    );
  }

  return (
    <FileTypeIcon
      filename={file.displayName}
      contentType={file.contentType}
      containerClassName="h-11 w-11"
      className="h-5 w-5"
    />
  );
}

function FileActionsMenu({
  file,
  onDetails,
  onVersions,
  onNewVersion,
  onShare,
  onRename,
  onDownload,
  onDelete,
}: {
  file: FileListItem;
  onDetails: () => void;
  onVersions: () => void;
  onNewVersion: () => void;
  onShare: () => void;
  onRename: () => void;
  onDownload: () => void;
  onDelete: () => void;
}) {
  return (
    <DropdownMenu>
      <DropdownMenuTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          aria-label={`Actions for ${file.displayName}`}
          className="h-7 w-7 text-muted-foreground hover:text-foreground shrink-0"
        >
          <MoreHorizontal className="h-4 w-4" strokeWidth={1.75} />
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end">
        <DropdownMenuItem onClick={onDetails}>
          <Info className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Details
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onVersions}>
          <History className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Version history
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onNewVersion}>
          <UploadCloud className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Upload new version
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onShare}>
          <Link2 className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Share
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onRename}>
          <Pencil className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Rename
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onDownload}>
          <Download className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Download
        </DropdownMenuItem>
        <DropdownMenuSeparator />
        <DropdownMenuItem
          onClick={onDelete}
          className="text-destructive focus:bg-destructive/10 focus:text-destructive"
        >
          <Trash2 className="h-3.5 w-3.5" strokeWidth={1.75} />
          Move to Recycle Bin
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
