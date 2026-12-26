import { useRef, useEffect, useState, type ChangeEvent, type DragEvent } from "react";
import { Link, useNavigate, useOutletContext, useParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  ClipboardPaste,
  Copy,
  Download,
  Eye,
  FolderInput,
  FolderOpen,
  FolderPlus,
  History,
  Info,
  LayoutGrid,
  Link2,
  List,
  Loader2,
  MoreHorizontal,
  Pencil,
  Pin,
  Scissors,
  Search,
  Star,
  Trash2,
  UploadCloud,
  Users,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
import { EmptyVaultIllustration } from "@/components/EmptyVaultIllustration";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Skeleton } from "@/components/ui/skeleton";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import {
  bulkSetStar,
  NAVIGATION_QUERY_KEY,
  pinFolder,
  starItem,
  unpinFolder,
  unstarItem,
} from "@/features/navigation/api";
import { QuickAccessSection } from "@/features/navigation/QuickAccessSection";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import { ShareDialog, type ShareTarget } from "@/features/shares/ShareDialog";
import { useUploads } from "@/features/uploads/UploadContext";
import { ACCEPT_ATTRIBUTE, SORT_OPTIONS, type SortOptionValue } from "@/lib/constants";
import {
  cancelFolderPrefetch,
  scheduleFolderPrefetch,
} from "@/lib/prefetch";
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
import { useFileClipboard, type ClipboardItem } from "./FileClipboardContext";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { FileDetailsDrawer } from "./FileDetailsDrawer";
import { FileTypeIcon, FolderIconSvg } from "./FileTypeIcon";
import { MoveCopyDialog } from "./MoveCopyDialog";
import { useOperationProgress } from "./OperationProgressContext";
import {
  bulkSoftDelete,
  copyItems,
  generateIdempotencyKey,
  isOperationActive,
  moveItems,
  type ConflictPolicy,
  type OperationResult,
  type OperationTarget,
} from "./operationsApi";
import { RenameFileDialog } from "./RenameFileDialog";
import { VersionHistoryDrawer } from "./VersionHistoryDrawer";
import type { FileListItem } from "./types";

const PAGE_SIZE = 20;
const MAX_THUMBNAIL_BYTES = 2 * 1024 * 1024; // 2 MiB safe preview limit
const SAFE_IMAGE_EXTS = new Set(["png", "jpg", "jpeg", "webp"]);

interface AppOutletContext {
  openUploadDialog?: () => void;
  openFolderPicker?: () => void;
  handleDroppedDataTransfer?: (dt: DataTransfer, destId: string | null, destLabel: string) => void;
}

export function FilesPage() {
  const { folderId: routeFolderId } = useParams<{ folderId?: string }>();
  const currentFolderId = routeFolderId ?? null;
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { enqueueFiles, enqueueNewVersion } = useUploads();
  const outletCtx = useOutletContext<AppOutletContext | null>();
  const { clipboard, setCut, setCopy, clearClipboard, isCut } = useFileClipboard();
  const { openPreview, isOpen: previewOpen } = useFilePreview();
  const { trackOperation } = useOperationProgress();
  const newVersionInputRef = useRef<HTMLInputElement>(null);
  const newVersionTargetRef = useRef<FileListItem | null>(null);
  const lastClickedKeyRef = useRef<string | null>(null);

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

  // Phase 13 multi-selection (scoped to currentFolderId; reset automatically on navigation).
  const [selectionState, setSelectionState] = useState<{ folderId: string | null; keys: Set<string> }>({
    folderId: currentFolderId,
    keys: new Set(),
  });
  const selectedKeys =
    selectionState.folderId === currentFolderId ? selectionState.keys : new Set<string>();
  const setSelectedKeys = (next: Set<string> | ((prev: Set<string>) => Set<string>)) => {
    setSelectionState((prev) => {
      const current = prev.folderId === currentFolderId ? prev.keys : new Set<string>();
      const resolved = typeof next === "function" ? next(current) : next;
      return { folderId: currentFolderId, keys: resolved };
    });
  };
  const clearSelection = () => {
    lastClickedKeyRef.current = null;
    setSelectedKeys(new Set());
  };

  const [moveCopyState, setMoveCopyState] = useState<{
    mode: "move" | "copy";
    items: OperationTarget[];
    label: string;
  } | null>(null);
  const [opBusy, setOpBusy] = useState(false);
  const [bulkDeleteItems, setBulkDeleteItems] = useState<ClipboardItem[] | null>(null);
  const [bulkDeleting, setBulkDeleting] = useState(false);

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
    // Keep previous rows strictly within the SAME folder (pagination/sort) — never flash Folder A's files in Folder B!
    placeholderData: (prev, prevQuery) =>
      prevQuery?.queryKey?.[2] === currentFolderId ? prev : undefined,
    staleTime: 60_000,
  });

  const refreshDirectory = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: TRASH_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY }),
    ]);
  };

  const handleToggleStar = async (entry: DirectoryEntry) => {
    const qKey = [...FOLDERS_QUERY_KEY, "contents", currentFolderId, { page, size: PAGE_SIZE, sort, q: debouncedQuery }];
    const prev = queryClient.getQueryData(qKey);
    const nextStarred = !entry.starred;
    // Optimistic update with rollback on failure
    queryClient.setQueryData(qKey, (old: typeof data) =>
      old
        ? {
            ...old,
            items: old.items.map((it) =>
              it.entryType === entry.entryType && it.id === entry.id
                ? { ...it, starred: nextStarred }
                : it
            ),
          }
        : old
    );
    try {
      if (nextStarred) await starItem(entry.entryType, entry.id);
      else await unstarItem(entry.entryType, entry.id);
      await queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY });
    } catch (err) {
      queryClient.setQueryData(qKey, prev);
      toast.error(toApiClientError(err).message);
    }
  };

  const handleTogglePin = async (entry: DirectoryEntry) => {
    if (entry.entryType !== "FOLDER") return;
    try {
      if (entry.pinned) {
        await unpinFolder(entry.id);
        toast.success(`Unpinned "${entry.displayName}"`);
      } else {
        await pinFolder(entry.id);
        toast.success(`Pinned "${entry.displayName}"`);
      }
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const handleBulkStar = async (action: "STAR" | "UNSTAR") => {
    if (selectedEntries.length === 0) return;
    setOpBusy(true);
    try {
      const payload = selectedEntries.map((e) => ({ itemType: e.entryType, itemId: e.id }));
      const res = await bulkSetStar(action, payload);
      toast.success(
        action === "STAR"
          ? `Starred ${res.updatedCount} item${res.updatedCount === 1 ? "" : "s"}`
          : `Unstarred ${res.updatedCount} item${res.updatedCount === 1 ? "" : "s"}`
      );
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setOpBusy(false);
    }
  };

  const entryKey = (entryType: "FILE" | "FOLDER", id: string) => `${entryType}:${id}`;

  const summarizeOperationResult = (verb: string, res: OperationResult) => {
    trackOperation(res, isOperationActive(res));
    if (isOperationActive(res)) {
      toast.info(`${verb} started in background (${res.totalItems} item${res.totalItems === 1 ? "" : "s"})`);
      return;
    }
    const parts: string[] = [];
    if (res.completedItems > 0) parts.push(`${res.completedItems} completed`);
    if (res.skippedItems > 0) parts.push(`${res.skippedItems} skipped`);
    if (res.failedItems > 0) parts.push(`${res.failedItems} failed`);
    const detail = parts.length > 0 ? parts.join(", ") : "no changes";
    if (res.failedItems > 0) {
      toast.warning(`${verb}: ${detail}`);
    } else if (res.skippedItems > 0 && res.completedItems === 0) {
      toast.info(`${verb}: ${detail}`);
    } else {
      toast.success(`${verb}: ${detail}`);
    }
  };

  const handleConfirmMoveCopy = async (
    destinationFolderId: string | null,
    conflictPolicy: ConflictPolicy
  ) => {
    if (!moveCopyState) return;
    setOpBusy(true);
    try {
      const payload = {
        items: moveCopyState.items,
        destinationFolderId,
        conflictPolicy,
        idempotencyKey: generateIdempotencyKey(),
      };
      const res = moveCopyState.mode === "move" ? await moveItems(payload) : await copyItems(payload);
      summarizeOperationResult(
        isOperationActive(res)
          ? moveCopyState.mode === "move" ? "Move" : "Copy"
          : moveCopyState.mode === "move" ? "Move finished" : "Copy finished",
        res
      );
      setMoveCopyState(null);
      clearSelection();
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setOpBusy(false);
    }
  };

  const handlePasteHere = async () => {
    if (!clipboard || clipboard.items.length === 0 || opBusy) return;
    setOpBusy(true);
    try {
      const targets: OperationTarget[] = clipboard.items.map(({ entryType, id }) => ({
        entryType,
        id,
      }));
      const payload = {
        items: targets,
        destinationFolderId: currentFolderId,
        conflictPolicy: "KEEP_BOTH" as ConflictPolicy,
        idempotencyKey: generateIdempotencyKey(),
      };
      const res = clipboard.mode === "cut" ? await moveItems(payload) : await copyItems(payload);
      summarizeOperationResult(clipboard.mode === "cut" ? "Moved" : "Copied", res);
      if (clipboard.mode === "cut") {
        clearClipboard();
      }
      clearSelection();
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setOpBusy(false);
    }
  };

  const handleConfirmBulkDelete = async () => {
    if (!bulkDeleteItems || bulkDeleteItems.length === 0) return;
    setBulkDeleting(true);
    try {
      const targets: OperationTarget[] = bulkDeleteItems.map(({ entryType, id }) => ({
        entryType,
        id,
      }));
      const res = await bulkSoftDelete(targets);
      summarizeOperationResult("Moved to Recycle Bin", res);
      setBulkDeleteItems(null);
      clearSelection();
      await refreshDirectory();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBulkDeleting(false);
    }
  };

  const handleSelectionClick = (
    entry: DirectoryEntry,
    index: number,
    allEntries: DirectoryEntry[],
    opts: { shiftKey?: boolean; toggle?: boolean }
  ) => {
    const key = entryKey(entry.entryType, entry.id);
    if (opts.shiftKey && lastClickedKeyRef.current) {
      const prevIdx = allEntries.findIndex((it) => entryKey(it.entryType, it.id) === lastClickedKeyRef.current);
      if (prevIdx >= 0) {
        const start = Math.min(prevIdx, index);
        const end = Math.max(prevIdx, index);
        setSelectedKeys((prev) => {
          const next = new Set(prev);
          for (let i = start; i <= end; i++) {
            next.add(entryKey(allEntries[i].entryType, allEntries[i].id));
          }
          return next;
        });
        lastClickedKeyRef.current = key;
        return;
      }
    }
    setSelectedKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
    lastClickedKeyRef.current = key;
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
    const deletedId = deleteFolderTarget.id;
    const deletedName = deleteFolderTarget.displayName;
    setDeleteFolderBusy(true);
    try {
      await softDeleteFolder(deletedId, `"v${deleteFolderTarget.lockVersion}"`);
      // Cancel & evict the deleted folder's properties query BEFORE refreshDirectory()
      // invalidates FOLDERS_QUERY_KEY; otherwise React's batched unmount leaves the
      // DeleteFolderDialog observer active and triggers a spurious 404 refetch.
      await queryClient.cancelQueries({ queryKey: [...FOLDERS_QUERY_KEY, "properties", deletedId] });
      queryClient.removeQueries({ queryKey: [...FOLDERS_QUERY_KEY, "properties", deletedId] });
      if (propsFolderId === deletedId) setPropsFolderId(null);
      toast.success(`Moved folder "${deletedName}" to Recycle Bin`);
      setDeleteFolderTarget(null);
      await refreshDirectory();
    } catch (err) {
      const apiErr = toApiClientError(err);
      toast.error(apiErr.message);
      if (apiErr.status === 404) {
        await queryClient.cancelQueries({ queryKey: [...FOLDERS_QUERY_KEY, "properties", deletedId] });
        queryClient.removeQueries({ queryKey: [...FOLDERS_QUERY_KEY, "properties", deletedId] });
        if (propsFolderId === deletedId) setPropsFolderId(null);
        setDeleteFolderTarget(null);
        await refreshDirectory();
      }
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

  const handleOpenPreview = (target: FileListItem) => {
    const fileEntries = (data?.items ?? []).filter((e) => e.entryType === "FILE");
    const previewItems = fileEntries.map((e) => ({
      id: e.id,
      displayName: e.displayName,
      contentType: e.contentType ?? "application/octet-stream",
      sizeBytes: e.sizeBytes ?? 0,
      updatedAt: e.updatedAt,
      source: "cloud" as const,
    }));
    const idx = fileEntries.findIndex((e) => e.id === target.fileId);
    openPreview(previewItems, Math.max(0, idx));
  };

  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key !== " " || e.ctrlKey || e.metaKey || e.altKey || previewOpen) return;
      const target = e.target as HTMLElement | null;
      if (
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.tagName === "SELECT" ||
          target.tagName === "BUTTON" ||
          target.tagName === "A" ||
          target.isContentEditable ||
          target.closest("[role='dialog']"))
      ) {
        return;
      }
      if (selectedKeys.size !== 1) return;
      const [soleKey] = Array.from(selectedKeys);
      if (!soleKey.startsWith("FILE:")) return;
      const fileId = soleKey.slice(5);
      const match = (data?.items ?? []).find((x) => x.entryType === "FILE" && x.id === fileId);
      if (!match) return;
      e.preventDefault();
      handleOpenPreview({
        fileId: match.id,
        displayName: match.displayName,
        contentType: match.contentType ?? "application/octet-stream",
        sizeBytes: match.sizeBytes ?? 0,
        versionCount: match.versionCount ?? 1,
        lockVersion: match.lockVersion,
        updatedAt: match.updatedAt,
      });
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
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
        queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      const apiErr = toApiClientError(err);
      setRenameError(apiErr.message);
      if (apiErr.status === 412 || apiErr.status === 404) {
        await Promise.all([
          queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
          queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        ]);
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
    if (!e.dataTransfer.types.includes("Files")) return;
    e.preventDefault();
    setDragOverlay(false);
    const destLabel = data?.currentFolder?.displayName ?? "My Files";
    if (outletCtx?.handleDroppedDataTransfer) {
      outletCtx.handleDroppedDataTransfer(e.dataTransfer, currentFolderId, destLabel);
      return;
    }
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

  const selectedEntries = items.filter((entry) => selectedKeys.has(entryKey(entry.entryType, entry.id)));
  const selectedTargets: OperationTarget[] = selectedEntries.map((entry) => ({
    entryType: entry.entryType,
    id: entry.id,
  }));
  const selectedClipboardItems: ClipboardItem[] = selectedEntries.map((entry) => ({
    entryType: entry.entryType,
    id: entry.id,
    displayName: entry.displayName,
  }));
  const selectedFileBytes = selectedEntries.reduce(
    (sum, entry) => (entry.entryType === "FILE" ? sum + (entry.sizeBytes ?? 0) : sum),
    0
  );
  const allDisplayedSelected = items.length > 0 && selectedEntries.length === items.length;
  const selectionSummaryLabel =
    selectedEntries.length === 1
      ? selectedEntries[0].displayName
      : `${selectedEntries.length} selected items`;

  const openMoveDialog = (targets: OperationTarget[], label: string) => {
    setMoveCopyState({ mode: "move", items: targets, label });
  };
  const openCopyDialog = (targets: OperationTarget[], label: string) => {
    setMoveCopyState({ mode: "copy", items: targets, label });
  };

  // Keyboard shortcuts when file manager is active and focus is NOT inside a form control or dialog.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const tag = target?.tagName?.toLowerCase();
      const inputType = tag === "input" ? (target as HTMLInputElement).type?.toLowerCase() : "";
      const isTextInput = tag === "input" && inputType !== "checkbox" && inputType !== "radio";
      if (
        isTextInput ||
        tag === "textarea" ||
        tag === "select" ||
        target?.isContentEditable ||
        document.querySelector('[role="dialog"]')
      ) {
        return;
      }
      const mod = e.ctrlKey || e.metaKey;
      const lower = e.key.toLowerCase();

      if (mod && lower === "a" && items.length > 0) {
        e.preventDefault();
        setSelectionState({
          folderId: currentFolderId,
          keys: new Set(items.map((entry) => `${entry.entryType}:${entry.id}`)),
        });
      } else if (mod && lower === "c" && selectedClipboardItems.length > 0) {
        e.preventDefault();
        setCopy(selectedClipboardItems, currentFolderId);
        toast.info(`Copied ${selectedClipboardItems.length} item${selectedClipboardItems.length === 1 ? "" : "s"} to clipboard`);
      } else if (mod && lower === "x" && selectedClipboardItems.length > 0) {
        e.preventDefault();
        setCut(selectedClipboardItems, currentFolderId);
        toast.info(`Cut ${selectedClipboardItems.length} item${selectedClipboardItems.length === 1 ? "" : "s"} to clipboard`);
      } else if (mod && lower === "v" && clipboard && clipboard.items.length > 0) {
        e.preventDefault();
        void handlePasteHere();
      } else if (e.key === "F2" && selectedEntries.length === 1) {
        e.preventDefault();
        const entry = selectedEntries[0];
        if (entry.entryType === "FOLDER") {
          setRenameFolderError(null);
          setRenameFolderTarget(entry);
        } else {
          handleRequestRename(entryToFileItem(entry));
        }
      } else if (e.key === "Delete" && selectedClipboardItems.length > 0) {
        e.preventDefault();
        setBulkDeleteItems(selectedClipboardItems);
      } else if (e.key === "Escape" && selectedEntries.length > 0) {
        e.preventDefault();
        lastClickedKeyRef.current = null;
        setSelectionState({ folderId: currentFolderId, keys: new Set() });
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  });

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
        <div className="pointer-events-none fixed inset-0 z-50 flex items-center justify-center bg-background/80 backdrop-blur-[3px]">
          <div className="rounded-2xl border-2 border-dashed border-brand-turquoise bg-card px-10 py-8 text-center shadow-panel">
            <EmptyVaultIllustration variant="files" className="mx-auto h-22 w-36" />
            <p className="mt-3 font-display text-[17px] font-semibold text-foreground">
              Drop files or folders to upload
            </p>
            <p className="mt-1 text-xs text-muted-foreground">
              Nested directories are preserved and previewed before uploading
            </p>
          </div>
        </div>
      )}

      {/* Workspace heading & breadcrumbs */}
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div className="min-w-0">
          {breadcrumbs.length > 0 && (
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
          )}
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
          {clipboard && clipboard.items.length > 0 && (
            <div className="inline-flex items-center gap-1 rounded-lg border border-primary/40 bg-primary/10 px-2 py-1">
              <Button
                type="button"
                size="sm"
                className="h-6.5 gap-1 px-2 text-xs"
                disabled={opBusy}
                onClick={() => void handlePasteHere()}
              >
                {opBusy ? (
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                ) : (
                  <ClipboardPaste className="h-3.5 w-3.5" />
                )}
                Paste here ({clipboard.items.length})
              </Button>
              <button
                type="button"
                aria-label="Clear clipboard"
                onClick={clearClipboard}
                className="rounded p-0.5 text-muted-foreground hover:text-foreground cursor-pointer"
              >
                <X className="h-3.5 w-3.5" />
              </button>
            </div>
          )}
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

      {/* Quick Access (root only, non-cluttering for nested folders) */}
      {!currentFolderId && !debouncedQuery && <QuickAccessSection />}

      {/* Contextual selection toolbar */}
      {selectedEntries.length > 0 && (
        <div
          role="region"
          aria-label="Selection actions"
          className="flex flex-wrap items-center justify-between gap-2 rounded-xl border border-primary/30 bg-primary/5 px-3 py-2"
        >
          <div className="flex flex-wrap items-center gap-2 text-xs">
            <span className="font-semibold text-foreground tabular-nums">
              {selectedEntries.length} selected
            </span>
            {totalPages > 1 && (
              <span className="text-muted-foreground">(this page only)</span>
            )}
            {selectedFileBytes > 0 && (
              <span className="font-mono text-muted-foreground tabular-nums">
                · {formatBytes(selectedFileBytes)}
              </span>
            )}
          </div>
          <div className="flex flex-wrap items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs"
              disabled={opBusy}
              onClick={() => openMoveDialog(selectedTargets, selectionSummaryLabel)}
            >
              <FolderInput className="h-3.5 w-3.5" />
              Move
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs"
              disabled={opBusy}
              onClick={() => openCopyDialog(selectedTargets, selectionSummaryLabel)}
            >
              <Copy className="h-3.5 w-3.5" />
              Copy
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs"
              disabled={opBusy}
              onClick={() => {
                setCut(selectedClipboardItems, currentFolderId);
                toast.info(`Cut ${selectedClipboardItems.length} item${selectedClipboardItems.length === 1 ? "" : "s"}`);
              }}
            >
              <Scissors className="h-3.5 w-3.5" />
              Cut
            </Button>
            {selectedEntries.length === 1 && (
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="h-7.5 gap-1 px-2.5 text-xs"
                onClick={() => {
                  const entry = selectedEntries[0];
                  if (entry.entryType === "FOLDER") {
                    setRenameFolderError(null);
                    setRenameFolderTarget(entry);
                  } else {
                    handleRequestRename(entryToFileItem(entry));
                  }
                }}
              >
                <Pencil className="h-3.5 w-3.5" />
                Rename
              </Button>
            )}
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs"
              disabled={opBusy}
              onClick={() => void handleBulkStar("STAR")}
            >
              <Star className="h-3.5 w-3.5" />
              Star
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs"
              disabled={opBusy}
              onClick={() => void handleBulkStar("UNSTAR")}
            >
              Unstar
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7.5 gap-1 px-2.5 text-xs text-destructive hover:bg-destructive/10 hover:text-destructive"
              disabled={bulkDeleting}
              onClick={() => setBulkDeleteItems(selectedClipboardItems)}
            >
              <Trash2 className="h-3.5 w-3.5" />
              Delete
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7.5 px-2 text-xs"
              onClick={clearSelection}
            >
              Clear
            </Button>
          </div>
        </div>
      )}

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

      {/* Empty state — calm, spacious, custom SVG illustration */}
      {!isLoading && !isError && items.length === 0 && (
        <EmptyState
          variant={hasSearch ? "search" : currentFolderId ? "folder" : "files"}
          title={
            hasSearch
              ? "No matching items"
              : currentFolderId
                ? "This folder is empty"
                : "Your workspace is ready"
          }
          description={
            hasSearch
              ? `No files or folders matched "${debouncedQuery}".`
              : "Upload files or drag and drop an entire folder anywhere on this page."
          }
          action={
            hasSearch ? (
              <Button variant="outline" size="sm" onClick={() => setSearchInput("")}>
                Clear search
              </Button>
            ) : (
              <>
                <Button size="sm" onClick={() => outletCtx?.openUploadDialog?.()}>
                  <UploadCloud className="h-4 w-4" />
                  Upload files
                </Button>
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    setCreateFolderError(null);
                    setCreateFolderOpen(true);
                  }}
                >
                  <FolderPlus className="h-4 w-4" />
                  New folder
                </Button>
              </>
            )
          }
        />
      )}

      {/* List view */}
      {!isLoading && !isError && items.length > 0 && viewMode === "list" && (
        <div
          className={cn(
            "overflow-hidden rounded-2xl border border-border bg-card shadow-card transition-opacity duration-150",
            isFetching && "opacity-75"
          )}
        >
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-muted/60 text-xs font-medium text-muted-foreground">
                  <th className="w-10 pl-4 pr-1 py-2.5">
                    <input
                      type="checkbox"
                      aria-label={totalPages > 1 ? "Select all items on this page" : "Select all items"}
                      checked={allDisplayedSelected}
                      onChange={() => {
                        if (allDisplayedSelected) clearSelection();
                        else {
                          setSelectedKeys(new Set(items.map((it) => entryKey(it.entryType, it.id))));
                        }
                      }}
                      className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                    />
                  </th>
                  <th className="px-3 py-2.5">Name</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-28">Size</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-40">Last modified</th>
                  <th className="px-4 py-2.5 w-14 text-right">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((entry, idx) => {
                  const key = entryKey(entry.entryType, entry.id);
                  const isSelected = selectedKeys.has(key);
                  const cutDim = isCut(entry.entryType, entry.id);
                  if (entry.entryType === "FOLDER") {
                    return (
                      <tr
                        key={`folder-${entry.id}`}
                        className={cn(
                          "group transition-colors duration-150 hover:bg-secondary/50",
                          isSelected && "bg-primary/10",
                          cutDim && "opacity-50"
                        )}
                      >
                        <td className="w-10 pl-4 pr-1 py-2.5">
                          <input
                            type="checkbox"
                            checked={isSelected}
                            onChange={(e) => {
                              const native = e.nativeEvent as MouseEvent;
                              handleSelectionClick(entry, idx, items, { shiftKey: native.shiftKey, toggle: true });
                            }}
                            aria-label={`Select folder ${entry.displayName}`}
                            className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                          />
                        </td>
                        <td className="px-3 py-2.5 max-w-0">
                          <button
                            type="button"
                            onMouseEnter={() => scheduleFolderPrefetch(entry.id, queryClient)}
                            onMouseLeave={() => cancelFolderPrefetch(entry.id)}
                            onClick={(e) => {
                              if (e.ctrlKey || e.metaKey || e.shiftKey) {
                                handleSelectionClick(entry, idx, items, { shiftKey: e.shiftKey, toggle: true });
                                return;
                              }
                              navigate(`/folders/${entry.id}`);
                            }}
                            onDoubleClick={() => navigate(`/folders/${entry.id}`)}
                            className="flex w-full items-center gap-3 text-left focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring rounded-md cursor-pointer"
                          >
                            <FolderIconSvg className="h-7 w-8" />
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
                          <div className="inline-flex items-center justify-end gap-0.5">
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              aria-label={entry.starred ? `Unstar folder ${entry.displayName}` : `Star folder ${entry.displayName}`}
                              onClick={() => void handleToggleStar(entry)}
                              className="h-7 w-7"
                            >
                              <Star
                                className={cn(
                                  "h-3.5 w-3.5",
                                  entry.starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-60 group-hover:opacity-100"
                                )}
                              />
                            </Button>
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
                            <DropdownMenuContent align="end" className="w-48">
                              <DropdownMenuItem onClick={() => navigate(`/folders/${entry.id}`)}>
                                <FolderOpen className="h-4 w-4" />
                                Open
                              </DropdownMenuItem>
                              <DropdownMenuItem onClick={() => void handleTogglePin(entry)}>
                                <Pin className="h-4 w-4" />
                                {entry.pinned ? "Unpin from sidebar" : "Pin to sidebar"}
                              </DropdownMenuItem>
                              <DropdownMenuItem onClick={() => void handleToggleStar(entry)}>
                                <Star className={cn("h-4 w-4", entry.starred && "fill-amber-400 text-amber-400")} />
                                {entry.starred ? "Remove star" : "Add star"}
                              </DropdownMenuItem>
                              <DropdownMenuItem onClick={() => setPropsFolderId(entry.id)}>
                                <Info className="h-4 w-4" />
                                Properties
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                onClick={() =>
                                  handleOpenShare({
                                    resourceType: "FOLDER",
                                    folderId: entry.id,
                                    displayName: entry.displayName,
                                  })
                                }
                              >
                                <Users className="h-4 w-4" />
                                Share
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                onClick={() => openMoveDialog([{ entryType: "FOLDER", id: entry.id }], entry.displayName)}
                              >
                                <FolderInput className="h-4 w-4" />
                                Move to…
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                onClick={() => openCopyDialog([{ entryType: "FOLDER", id: entry.id }], entry.displayName)}
                              >
                                <Copy className="h-4 w-4" />
                                Copy to…
                              </DropdownMenuItem>
                              <DropdownMenuItem
                                onClick={() => {
                                  setCut([{ entryType: "FOLDER", id: entry.id, displayName: entry.displayName }], currentFolderId);
                                  toast.info(`Cut "${entry.displayName}"`);
                                }}
                              >
                                <Scissors className="h-4 w-4" />
                                Cut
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
                          </div>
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
                        selectedFile?.fileId === file.fileId && detailsOpen && "bg-accent",
                        isSelected && "bg-primary/10",
                        cutDim && "opacity-50"
                      )}
                    >
                      <td className="w-10 pl-4 pr-1 py-2.5">
                        <input
                          type="checkbox"
                          checked={isSelected}
                          onChange={(e) => {
                            const native = e.nativeEvent as MouseEvent;
                            handleSelectionClick(entry, idx, items, { shiftKey: native.shiftKey, toggle: true });
                          }}
                          aria-label={`Select file ${file.displayName}`}
                          className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                        />
                      </td>
                      <td className="px-3 py-2.5 max-w-0">
                        <button
                          type="button"
                          onClick={(e) => {
                            if (e.ctrlKey || e.metaKey || e.shiftKey) {
                              handleSelectionClick(entry, idx, items, { shiftKey: e.shiftKey, toggle: true });
                              return;
                            }
                            handleOpenDetails(file);
                          }}
                          onDoubleClick={() => handleOpenPreview(file)}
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
                        <div className="inline-flex items-center justify-end gap-0.5">
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            aria-label={`Preview file ${file.displayName}`}
                            title="Preview"
                            onClick={() => handleOpenPreview(file)}
                            className="h-7 w-7 text-muted-foreground opacity-60 hover:text-foreground group-hover:opacity-100"
                          >
                            <Eye className="h-3.5 w-3.5" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            aria-label={entry.starred ? `Unstar file ${file.displayName}` : `Star file ${file.displayName}`}
                            onClick={() => void handleToggleStar(entry)}
                            className="h-7 w-7"
                          >
                            <Star
                              className={cn(
                                "h-3.5 w-3.5",
                                entry.starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground opacity-60 group-hover:opacity-100"
                              )}
                            />
                          </Button>
                          <FileActionsMenu
                          file={file}
                          onPreview={() => handleOpenPreview(file)}
                          onDetails={() => handleOpenDetails(file)}
                          onVersions={() => handleOpenVersions(file)}
                          onNewVersion={() => handleTriggerNewVersion(file)}
                          onShare={() =>
                            handleOpenShare({ fileId: file.fileId, displayName: file.displayName })
                          }
                          onMove={() => openMoveDialog([{ entryType: "FILE", id: file.fileId }], file.displayName)}
                          onCopy={() => openCopyDialog([{ entryType: "FILE", id: file.fileId }], file.displayName)}
                          onCut={() => {
                            setCut([{ entryType: "FILE", id: file.fileId, displayName: file.displayName }], currentFolderId);
                            toast.info(`Cut "${file.displayName}"`);
                          }}
                          onRename={() => handleRequestRename(file)}
                          onDownload={() => void handleDownload(file)}
                          onDelete={() => handleRequestDelete(file)}
                        />
                        </div>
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
          {items.map((entry, idx) => {
            const key = entryKey(entry.entryType, entry.id);
            const isSelected = selectedKeys.has(key);
            const cutDim = isCut(entry.entryType, entry.id);
            if (entry.entryType === "FOLDER") {
              return (
                <div
                  key={`folder-${entry.id}`}
                  className={cn(
                    "group relative flex flex-col overflow-hidden rounded-xl border border-border bg-card transition-colors duration-150 hover:border-border-strong",
                    isSelected && "border-primary bg-primary/5 ring-1 ring-primary/40",
                    cutDim && "opacity-50"
                  )}
                >
                  <label className="absolute left-2 top-2 z-10 flex h-6 w-6 items-center justify-center rounded-md bg-background/85 backdrop-blur-xs border border-border cursor-pointer">
                    <input
                      type="checkbox"
                      checked={isSelected}
                      onChange={(e) => {
                        const native = e.nativeEvent as MouseEvent;
                        handleSelectionClick(entry, idx, items, { shiftKey: native.shiftKey, toggle: true });
                      }}
                      aria-label={`Select folder ${entry.displayName}`}
                      className="h-3.5 w-3.5 accent-primary cursor-pointer"
                    />
                  </label>
                  <button
                    type="button"
                    aria-label={`Open folder ${entry.displayName}`}
                    onClick={(e) => {
                      if (e.ctrlKey || e.metaKey || e.shiftKey) {
                        handleSelectionClick(entry, idx, items, { shiftKey: e.shiftKey, toggle: true });
                        return;
                      }
                      navigate(`/folders/${entry.id}`);
                    }}
                    className="flex h-32 w-full items-center justify-center border-b border-border bg-muted/50 cursor-pointer transition-colors group-hover:bg-accent/40 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                  >
                    <FolderIconSvg className="h-14 w-16 transition-transform duration-200 group-hover:scale-[1.04]" />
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
                    <div className="flex shrink-0 items-center gap-0.5">
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={entry.starred ? `Unstar folder ${entry.displayName}` : `Star folder ${entry.displayName}`}
                        onClick={() => void handleToggleStar(entry)}
                        className="h-7 w-7"
                      >
                        <Star
                          className={cn(
                            "h-3.5 w-3.5",
                            entry.starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground"
                          )}
                        />
                      </Button>
                      <DropdownMenu>
                      <DropdownMenuTrigger asChild>
                        <Button type="button" variant="ghost" size="icon-sm" className="h-7 w-7 text-muted-foreground">
                          <MoreHorizontal className="h-4 w-4" />
                        </Button>
                      </DropdownMenuTrigger>
                      <DropdownMenuContent align="end" className="w-48">
                        <DropdownMenuItem onClick={() => void handleTogglePin(entry)}>
                          <Pin className="h-4 w-4" /> {entry.pinned ? "Unpin from sidebar" : "Pin to sidebar"}
                        </DropdownMenuItem>
                        <DropdownMenuItem onClick={() => void handleToggleStar(entry)}>
                          <Star className={cn("h-4 w-4", entry.starred && "fill-amber-400 text-amber-400")} /> {entry.starred ? "Remove star" : "Add star"}
                        </DropdownMenuItem>
                        <DropdownMenuItem onClick={() => setPropsFolderId(entry.id)}>
                          <Info className="h-4 w-4" /> Properties
                        </DropdownMenuItem>
                        <DropdownMenuItem onClick={() => openMoveDialog([{ entryType: "FOLDER", id: entry.id }], entry.displayName)}>
                          <FolderInput className="h-4 w-4" /> Move to…
                        </DropdownMenuItem>
                        <DropdownMenuItem onClick={() => openCopyDialog([{ entryType: "FOLDER", id: entry.id }], entry.displayName)}>
                          <Copy className="h-4 w-4" /> Copy to…
                        </DropdownMenuItem>
                        <DropdownMenuItem
                          onClick={() => {
                            setCut([{ entryType: "FOLDER", id: entry.id, displayName: entry.displayName }], currentFolderId);
                            toast.info(`Cut "${entry.displayName}"`);
                          }}
                        >
                          <Scissors className="h-4 w-4" /> Cut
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
                </div>
              );
            }
            const file = entryToFileItem(entry);
            return (
              <div
                key={file.fileId}
                className={cn(
                  "group relative flex flex-col overflow-hidden rounded-xl border border-border bg-card transition-colors duration-150 hover:border-border-strong",
                  selectedFile?.fileId === file.fileId && detailsOpen && "border-primary/50 bg-accent/40",
                  isSelected && "border-primary bg-primary/5 ring-1 ring-primary/40",
                  cutDim && "opacity-50"
                )}
              >
                <label className="absolute left-2 top-2 z-10 flex h-6 w-6 items-center justify-center rounded-md bg-background/85 backdrop-blur-xs border border-border cursor-pointer">
                  <input
                    type="checkbox"
                    checked={isSelected}
                    onChange={(e) => {
                      const native = e.nativeEvent as MouseEvent;
                      handleSelectionClick(entry, idx, items, { shiftKey: native.shiftKey, toggle: true });
                    }}
                    aria-label={`Select file ${file.displayName}`}
                    className="h-3.5 w-3.5 accent-primary cursor-pointer"
                  />
                </label>
                <button
                  type="button"
                  aria-label={`Open details for ${file.displayName}`}
                  onClick={(e) => {
                    if (e.ctrlKey || e.metaKey || e.shiftKey) {
                      handleSelectionClick(entry, idx, items, { shiftKey: e.shiftKey, toggle: true });
                      return;
                    }
                    handleOpenDetails(file);
                  }}
                  onDoubleClick={() => handleOpenPreview(file)}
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
                  <div className="flex shrink-0 items-center gap-0.5">
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon-sm"
                      aria-label={entry.starred ? `Unstar file ${file.displayName}` : `Star file ${file.displayName}`}
                      onClick={() => void handleToggleStar(entry)}
                      className="h-7 w-7"
                    >
                      <Star
                        className={cn(
                          "h-3.5 w-3.5",
                          entry.starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground"
                        )}
                      />
                    </Button>
                    <FileActionsMenu
                    file={file}
                    onPreview={() => handleOpenPreview(file)}
                    onDetails={() => handleOpenDetails(file)}
                    onVersions={() => handleOpenVersions(file)}
                    onNewVersion={() => handleTriggerNewVersion(file)}
                    onShare={() =>
                      handleOpenShare({ fileId: file.fileId, displayName: file.displayName })
                    }
                    onMove={() => openMoveDialog([{ entryType: "FILE", id: file.fileId }], file.displayName)}
                    onCopy={() => openCopyDialog([{ entryType: "FILE", id: file.fileId }], file.displayName)}
                    onCut={() => {
                      setCut([{ entryType: "FILE", id: file.fileId, displayName: file.displayName }], currentFolderId);
                      toast.info(`Cut "${file.displayName}"`);
                    }}
                    onRename={() => handleRequestRename(file)}
                    onDownload={() => void handleDownload(file)}
                    onDelete={() => handleRequestDelete(file)}
                  />
                  </div>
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

      <MoveCopyDialog
        open={Boolean(moveCopyState)}
        mode={moveCopyState?.mode ?? "move"}
        items={moveCopyState?.items ?? []}
        itemSummaryLabel={moveCopyState?.label ?? ""}
        currentFolderId={currentFolderId}
        busy={opBusy}
        onOpenChange={(open) => {
          if (!open && !opBusy) setMoveCopyState(null);
        }}
        onConfirm={handleConfirmMoveCopy}
      />

      <Dialog
        open={Boolean(bulkDeleteItems)}
        onOpenChange={(open) => {
          if (!open && !bulkDeleting) setBulkDeleteItems(null);
        }}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Move selected items to Recycle Bin?</DialogTitle>
            <DialogDescription>
              {bulkDeleteItems?.length ?? 0} selected item{(bulkDeleteItems?.length ?? 0) === 1 ? "" : "s"} will be
              moved to the Recycle Bin and retained for 7 days before permanent removal.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter className="gap-2 sm:gap-0">
            <Button
              type="button"
              variant="outline"
              disabled={bulkDeleting}
              onClick={() => setBulkDeleteItems(null)}
            >
              Cancel
            </Button>
            <Button
              type="button"
              variant="destructive"
              disabled={bulkDeleting}
              onClick={() => void handleConfirmBulkDelete()}
            >
              {bulkDeleting && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Move to Recycle Bin
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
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
  onPreview,
  onDetails,
  onVersions,
  onNewVersion,
  onShare,
  onMove,
  onCopy,
  onCut,
  onRename,
  onDownload,
  onDelete,
}: {
  file: FileListItem;
  onPreview: () => void;
  onDetails: () => void;
  onVersions: () => void;
  onNewVersion: () => void;
  onShare: () => void;
  onMove: () => void;
  onCopy: () => void;
  onCut: () => void;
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
        <DropdownMenuItem onClick={onPreview}>
          <Eye className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Preview
        </DropdownMenuItem>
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
        <DropdownMenuSeparator />
        <DropdownMenuItem onClick={onMove}>
          <FolderInput className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Move to…
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onCopy}>
          <Copy className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Copy to…
        </DropdownMenuItem>
        <DropdownMenuItem onClick={onCut}>
          <Scissors className="h-3.5 w-3.5 text-muted-foreground" strokeWidth={1.75} />
          Cut
        </DropdownMenuItem>
        <DropdownMenuSeparator />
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
