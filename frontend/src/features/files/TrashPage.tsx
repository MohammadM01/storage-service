import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ChevronLeft,
  ChevronRight,
  Loader2,
  RotateCcw,
  Trash2,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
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
import { Skeleton } from "@/components/ui/skeleton";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import {
  FILES_QUERY_KEY,
  listTrash,
  permanentlyDeleteTrashFile,
  restoreTrashFile,
  TRASH_QUERY_KEY,
} from "./api";
import { FileTypeIcon, FolderIconSvg } from "./FileTypeIcon";
import {
  FOLDERS_QUERY_KEY,
  listTrashedFolders,
  permanentlyDeleteFolder,
  restoreFolder,
  type FolderTrashItem,
} from "./foldersApi";
import { bulkRestore, isOperationActive, type OperationTarget } from "./operationsApi";
import { useOperationProgress } from "./OperationProgressContext";
import type { TrashItem } from "./types";

const PAGE_SIZE = 20;

function formatRemaining(seconds: number, expired: boolean): string {
  if (expired || seconds <= 0) return "Expired";
  const days = Math.floor(seconds / 86_400);
  const hours = Math.floor((seconds % 86_400) / 3_600);
  if (days >= 1) return `${days}d ${hours}h left`;
  const mins = Math.floor((seconds % 3_600) / 60);
  if (hours >= 1) return `${hours}h ${mins}m left`;
  return `${Math.max(1, mins)}m left`;
}

export function TrashPage() {
  const queryClient = useQueryClient();
  const { trackOperation } = useOperationProgress();
  const [page, setPage] = useState(1);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [confirmItem, setConfirmItem] = useState<TrashItem | null>(null);
  const [confirmFolder, setConfirmFolder] = useState<FolderTrashItem | null>(null);
  const [selectedKeys, setSelectedKeys] = useState<Set<string>>(() => new Set());
  const [bulkRestoring, setBulkRestoring] = useState(false);

  const selectionKey = (entryType: "FILE" | "FOLDER", id: string) => `${entryType}:${id}`;
  const toggleSelected = (entryType: "FILE" | "FOLDER", id: string) => {
    const key = selectionKey(entryType, id);
    setSelectedKeys((prev) => {
      const next = new Set(prev);
      if (next.has(key)) next.delete(key);
      else next.add(key);
      return next;
    });
  };

  const { data, isLoading, isFetching, isError, error, refetch } = useQuery({
    queryKey: [...TRASH_QUERY_KEY, { page, size: PAGE_SIZE }],
    queryFn: () => listTrash({ page, size: PAGE_SIZE }),
    placeholderData: (prev) => prev,
  });

  const trashedFoldersQuery = useQuery({
    queryKey: [...FOLDERS_QUERY_KEY, "trash"],
    queryFn: listTrashedFolders,
  });

  const refreshAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: TRASH_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
    ]);
  };

  const handleRestoreFolder = async (folder: FolderTrashItem) => {
    setBusyId(folder.folderId);
    try {
      const res = await restoreFolder(folder.folderId, `"v${folder.lockVersion}"`);
      const note = res.restoredToRoot ? " to My Files (original parent deleted)" : "";
      toast.success(
        res.renamedOnConflict
          ? `Restored folder as "${res.displayName}"${note}`
          : `Restored folder "${res.displayName}"${note}`
      );
      await refreshAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
      await refreshAll();
    } finally {
      setBusyId(null);
    }
  };

  const handlePermanentDeleteFolder = async () => {
    if (!confirmFolder) return;
    setBusyId(confirmFolder.folderId);
    try {
      await permanentlyDeleteFolder(confirmFolder.folderId, `"v${confirmFolder.lockVersion}"`);
      toast.success(`Scheduled permanent cleanup for folder "${confirmFolder.displayName}"`);
      setConfirmFolder(null);
      await refreshAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
      setConfirmFolder(null);
      await refreshAll();
    } finally {
      setBusyId(null);
    }
  };

  const handleRestore = async (item: TrashItem) => {
    setBusyId(item.fileId);
    try {
      const restored = await restoreTrashFile(item.fileId, `"v${item.lockVersion}"`);
      if (restored.displayName !== item.displayName) {
        toast.success(`Restored as "${restored.displayName}" (name collision resolved)`);
      } else {
        toast.success(`Restored "${restored.displayName}"`);
      }
      await refreshAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
      await refreshAll();
    } finally {
      setBusyId(null);
    }
  };

  const handlePermanentDelete = async () => {
    if (!confirmItem) return;
    setBusyId(confirmItem.fileId);
    try {
      await permanentlyDeleteTrashFile(confirmItem.fileId, `"v${confirmItem.lockVersion}"`);
      toast.success(`Scheduled permanent cleanup for "${confirmItem.displayName}"`);
      setConfirmItem(null);
      await refreshAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
      setConfirmItem(null);
      await refreshAll();
    } finally {
      setBusyId(null);
    }
  };

  const items = data?.items ?? [];
  const trashedFolders = trashedFoldersQuery.data ?? [];
  const totalItems = data?.totalItems ?? 0;
  const totalPages = data?.totalPages ?? 0;

  const eligibleFiles = items.filter((i) => !i.expired);
  const eligibleFolders = trashedFolders.filter((f) => !f.expired);
  const activeSelectedTargets: OperationTarget[] = [
    ...eligibleFolders
      .filter((f) => selectedKeys.has(selectionKey("FOLDER", f.folderId)))
      .map((f) => ({ entryType: "FOLDER" as const, id: f.folderId })),
    ...eligibleFiles
      .filter((i) => selectedKeys.has(selectionKey("FILE", i.fileId)))
      .map((i) => ({ entryType: "FILE" as const, id: i.fileId })),
  ];

  const handleBulkRestore = async () => {
    if (activeSelectedTargets.length === 0) return;
    setBulkRestoring(true);
    try {
      const res = await bulkRestore(activeSelectedTargets);
      trackOperation(res, isOperationActive(res));
      if (isOperationActive(res)) {
        toast.info(`Restore started in background (${res.totalItems} items)`);
      } else if (res.failedItems === 0) {
        toast.success(`Restored ${res.completedItems} item${res.completedItems === 1 ? "" : "s"}`);
      } else {
        toast.warning(
          `Restored ${res.completedItems} item${res.completedItems === 1 ? "" : "s"}; ${res.failedItems} could not be restored`
        );
      }
      setSelectedKeys(new Set());
      await refreshAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBulkRestoring(false);
    }
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">
            Recycle Bin
          </h1>
          <p className="mt-1 text-sm text-muted-foreground">
            {isLoading
              ? "Loading deleted files…"
              : `${totalItems.toLocaleString()} item${totalItems === 1 ? "" : "s"} in retention`}
          </p>
        </div>
        {activeSelectedTargets.length > 0 && (
          <div className="flex flex-wrap items-center gap-2 rounded-lg border border-primary/30 bg-primary/5 px-3 py-1.5">
            <span className="text-xs font-medium text-foreground tabular-nums">
              {activeSelectedTargets.length} selected
            </span>
            <Button
              type="button"
              size="sm"
              className="h-7 gap-1 px-2.5 text-xs"
              disabled={bulkRestoring}
              onClick={() => void handleBulkRestore()}
            >
              {bulkRestoring ? <Loader2 className="h-3 w-3 animate-spin" /> : <RotateCcw className="h-3 w-3" />}
              Restore selected
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 px-2 text-xs"
              disabled={bulkRestoring}
              onClick={() => setSelectedKeys(new Set())}
            >
              Clear
            </Button>
          </div>
        )}
      </div>

      <div className="rounded-lg border border-border bg-card px-4 py-3 text-xs text-muted-foreground leading-relaxed">
        Deleted files are retained for <strong className="text-foreground">7 days</strong> before
        scheduled purge. Storage quota remains charged during retention and is released only after
        background cleanup confirms physical deletion from object storage.
      </div>

      {isError && (
        <div role="alert" className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
          <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
            Try again
          </Button>
        </div>
      )}

      {isLoading && (
        <div className="overflow-hidden rounded-xl border border-border bg-card divide-y divide-border">
          {Array.from({ length: 4 }).map((_, i) => (
            <div key={i} className="flex items-center gap-4 px-4 py-3.5">
              <Skeleton className="h-8 w-8 rounded-lg" />
              <Skeleton className="h-4 flex-1 max-w-xs" />
              <Skeleton className="h-4 w-20" />
            </div>
          ))}
        </div>
      )}

      {trashedFolders.length > 0 && (
        <div className="overflow-hidden rounded-xl border border-border bg-card">
          <div className="flex items-center justify-between border-b border-border bg-secondary/40 px-4 py-2 text-xs font-medium text-muted-foreground">
            <span>Deleted Folders</span>
            {eligibleFolders.length > 0 && (
              <button
                type="button"
                className="text-xs text-primary hover:underline cursor-pointer"
                onClick={() => {
                  const allSelected = eligibleFolders.every((f) =>
                    selectedKeys.has(selectionKey("FOLDER", f.folderId))
                  );
                  setSelectedKeys((prev) => {
                    const next = new Set(prev);
                    for (const f of eligibleFolders) {
                      const k = selectionKey("FOLDER", f.folderId);
                      if (allSelected) next.delete(k);
                      else next.add(k);
                    }
                    return next;
                  });
                }}
              >
                {eligibleFolders.every((f) => selectedKeys.has(selectionKey("FOLDER", f.folderId)))
                  ? "Deselect folders"
                  : "Select all folders"}
              </button>
            )}
          </div>
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <tbody className="divide-y divide-border">
                {trashedFolders.map((folder) => {
                  const isBusy = busyId === folder.folderId;
                  const fKey = selectionKey("FOLDER", folder.folderId);
                  const checked = selectedKeys.has(fKey);
                  return (
                    <tr key={folder.folderId} className="hover:bg-secondary/40 transition-colors">
                      <td className="w-10 pl-4 pr-1 py-3">
                        <input
                          type="checkbox"
                          checked={checked}
                          disabled={folder.expired || bulkRestoring}
                          onChange={() => toggleSelected("FOLDER", folder.folderId)}
                          aria-label={`Select folder ${folder.displayName}`}
                          className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                        />
                      </td>
                      <td className="px-3 py-3 max-w-0">
                        <div className="flex items-center gap-3 min-w-0">
                          <FolderIconSvg className="h-7 w-8" />
                          <div className="min-w-0">
                            <p className="truncate text-[14px] font-medium text-foreground">{folder.displayName}</p>
                            <p className="text-[11px] text-muted-foreground">
                              {folder.affectedSubfolders} subfolder(s), {folder.affectedFiles} file(s)
                            </p>
                          </div>
                        </div>
                      </td>
                      <td className="hidden md:table-cell px-4 py-3 text-xs text-muted-foreground whitespace-nowrap">
                        {formatDateTime(folder.deletedAt)}
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <Badge variant={folder.expired ? "destructive" : "warning"}>
                          {formatRemaining(folder.remainingSeconds, folder.expired)}
                        </Badge>
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        <div className="inline-flex items-center gap-1.5">
                          <Button
                            variant="outline"
                            size="sm"
                            disabled={folder.expired || isBusy}
                            onClick={() => void handleRestoreFolder(folder)}
                            className="h-7 px-2.5 text-xs gap-1"
                          >
                            {isBusy ? <Loader2 className="h-3 w-3 animate-spin" /> : <RotateCcw className="h-3 w-3" />}
                            Restore
                          </Button>
                          <Button
                            variant="ghost"
                            size="icon-sm"
                            disabled={isBusy}
                            onClick={() => setConfirmFolder(folder)}
                            aria-label={`Permanently delete folder ${folder.displayName}`}
                            className="h-7 w-7 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </Button>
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

      {!isLoading && !isError && items.length === 0 && (!trashedFoldersQuery.data || trashedFoldersQuery.data.length === 0) && (
        <EmptyState
          variant="trash"
          title="Recycle Bin is empty"
          description="Deleted files and folders stay here for 7 days so you can restore them before permanent cleanup."
        />
      )}

      {!isLoading && !isError && items.length > 0 && (
        <div className="overflow-hidden rounded-xl border border-border bg-card">
          {/* Mobile stacked cards for trashed files */}
          <div className="divide-y divide-border md:hidden">
            {items.map((item) => {
              const isBusy = busyId === item.fileId;
              const iKey = selectionKey("FILE", item.fileId);
              return (
                <div key={`m-${item.fileId}`} className="p-4 space-y-2.5">
                  <div className="flex items-start gap-2.5 min-w-0">
                    <input
                      type="checkbox"
                      checked={selectedKeys.has(iKey)}
                      disabled={item.expired || bulkRestoring}
                      onChange={() => toggleSelected("FILE", item.fileId)}
                      aria-label={`Select ${item.displayName}`}
                      className="mt-1 h-4 w-4 shrink-0 rounded border-border accent-primary cursor-pointer"
                    />
                    <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                    <div className="min-w-0 flex-1">
                      <p className="break-words text-sm font-medium text-foreground">{item.displayName}</p>
                      <p className="mt-0.5 text-[11px] font-mono text-muted-foreground tabular-nums">
                        {formatBytes(item.sizeBytes)} · Deleted {formatDateTime(item.deletedAt)}
                      </p>
                    </div>
                  </div>
                  <div className="flex flex-wrap items-center justify-between gap-2 pl-6">
                    <Badge variant={item.expired ? "destructive" : "warning"}>
                      {formatRemaining(item.remainingSeconds, item.expired)}
                    </Badge>
                    <div className="flex items-center gap-1.5">
                      <Button
                        variant="outline"
                        size="sm"
                        disabled={item.expired || isBusy}
                        onClick={() => void handleRestore(item)}
                        className="h-9 px-3 text-xs gap-1"
                      >
                        {isBusy ? <Loader2 className="h-3.5 w-3.5 animate-spin" /> : <RotateCcw className="h-3.5 w-3.5" />}
                        Restore
                      </Button>
                      <Button
                        variant="outline"
                        size="icon"
                        disabled={isBusy}
                        onClick={() => setConfirmItem(item)}
                        aria-label={`Permanently delete ${item.displayName}`}
                        className="h-9 w-9 text-destructive hover:bg-destructive/10 hover:text-destructive"
                      >
                        <Trash2 className="h-4 w-4" />
                      </Button>
                    </div>
                  </div>
                </div>
              );
            })}
          </div>
          <div className="hidden md:block overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="w-10 pl-4 pr-1 py-2.5">
                    <input
                      type="checkbox"
                      aria-label="Select all displayed deleted files"
                      disabled={eligibleFiles.length === 0 || bulkRestoring}
                      checked={
                        eligibleFiles.length > 0 &&
                        eligibleFiles.every((i) => selectedKeys.has(selectionKey("FILE", i.fileId)))
                      }
                      onChange={() => {
                        const allSelected = eligibleFiles.every((i) =>
                          selectedKeys.has(selectionKey("FILE", i.fileId))
                        );
                        setSelectedKeys((prev) => {
                          const next = new Set(prev);
                          for (const i of eligibleFiles) {
                            const k = selectionKey("FILE", i.fileId);
                            if (allSelected) next.delete(k);
                            else next.add(k);
                          }
                          return next;
                        });
                      }}
                      className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                    />
                  </th>
                  <th className="px-3 py-2.5">Name</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-28">Size</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-44">Deleted</th>
                  <th className="px-4 py-2.5 w-32">Retention</th>
                  <th className="px-4 py-2.5 w-44 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((item) => {
                  const isBusy = busyId === item.fileId;
                  const iKey = selectionKey("FILE", item.fileId);
                  return (
                    <tr key={item.fileId} className="hover:bg-secondary/40 transition-colors">
                      <td className="w-10 pl-4 pr-1 py-3">
                        <input
                          type="checkbox"
                          checked={selectedKeys.has(iKey)}
                          disabled={item.expired || bulkRestoring}
                          onChange={() => toggleSelected("FILE", item.fileId)}
                          aria-label={`Select ${item.displayName}`}
                          className="h-4 w-4 rounded border-border accent-primary cursor-pointer"
                        />
                      </td>
                      <td className="px-3 py-3 max-w-0">
                        <div className="flex items-center gap-3 min-w-0">
                          <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                          <span className="truncate text-[14px] font-medium text-foreground" title={item.displayName}>
                            {item.displayName}
                          </span>
                        </div>
                      </td>
                      <td className="hidden sm:table-cell px-4 py-3 text-xs font-mono tabular-nums text-muted-foreground whitespace-nowrap">
                        {formatBytes(item.sizeBytes)}
                      </td>
                      <td className="hidden md:table-cell px-4 py-3 text-xs text-muted-foreground whitespace-nowrap">
                        {formatDateTime(item.deletedAt)}
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <Badge variant={item.expired ? "destructive" : "warning"}>
                          {formatRemaining(item.remainingSeconds, item.expired)}
                        </Badge>
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        <div className="inline-flex items-center gap-1.5">
                          <Button
                            variant="outline"
                            size="sm"
                            disabled={item.expired || isBusy}
                            onClick={() => void handleRestore(item)}
                            className="h-7 px-2.5 text-xs gap-1"
                          >
                            {isBusy ? (
                              <Loader2 className="h-3 w-3 animate-spin" />
                            ) : (
                              <RotateCcw className="h-3 w-3" />
                            )}
                            Restore
                          </Button>
                          <Button
                            variant="ghost"
                            size="icon-sm"
                            disabled={isBusy}
                            onClick={() => setConfirmItem(item)}
                            aria-label={`Permanently delete ${item.displayName}`}
                            title="Delete permanently"
                            className="h-7 w-7 text-muted-foreground hover:bg-destructive/10 hover:text-destructive"
                          >
                            <Trash2 className="h-3.5 w-3.5" />
                          </Button>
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

      {totalPages > 1 && (
        <div className="flex items-center justify-between pt-1">
          <p className="text-xs font-mono text-muted-foreground tabular-nums">
            Page {page} of {totalPages}
          </p>
          <div className="flex gap-2">
            <Button variant="outline" size="sm" disabled={page <= 1 || isFetching} onClick={() => setPage((p) => p - 1)}>
              <ChevronLeft className="h-3.5 w-3.5" />
              Previous
            </Button>
            <Button variant="outline" size="sm" disabled={page >= totalPages || isFetching} onClick={() => setPage((p) => p + 1)}>
              Next
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      <Dialog open={Boolean(confirmFolder)} onOpenChange={(open) => (!busyId && !open ? setConfirmFolder(null) : undefined)}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-destructive/10 text-destructive">
                <AlertTriangle className="h-4 w-4" strokeWidth={1.75} />
              </span>
              Permanently delete folder?
            </DialogTitle>
            <DialogDescription className="pt-1.5 leading-relaxed">
              <span className="font-medium text-foreground">{confirmFolder?.displayName}</span> and
              all nested files ({confirmFolder?.affectedFiles ?? 0} file(s), {confirmFolder?.affectedSubfolders ?? 0} subfolder(s))
              will be queued for irreversible physical removal.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setConfirmFolder(null)} disabled={Boolean(busyId)}>
              Cancel
            </Button>
            <Button variant="destructive" onClick={() => void handlePermanentDeleteFolder()} disabled={Boolean(busyId)}>
              {busyId && <Loader2 className="h-4 w-4 animate-spin" />}
              Delete permanently
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={Boolean(confirmItem)} onOpenChange={(open) => (!busyId && !open ? setConfirmItem(null) : undefined)}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle className="flex items-center gap-2">
              <span className="inline-flex h-8 w-8 items-center justify-center rounded-lg bg-destructive/10 text-destructive">
                <AlertTriangle className="h-4 w-4" strokeWidth={1.75} />
              </span>
              Delete permanently?
            </DialogTitle>
            <DialogDescription className="pt-1.5 leading-relaxed">
              <span className="font-medium text-foreground">{confirmItem?.displayName}</span> will
              be queued for irreversible physical removal from object storage. You cannot restore it afterward.
            </DialogDescription>
          </DialogHeader>
          <div className="rounded-lg border border-border bg-secondary/50 px-3.5 py-2.5 text-xs text-muted-foreground">
            Quota moves to pending cleanup immediately and is released once storage confirms the object is removed.
          </div>
          <DialogFooter>
            <Button variant="outline" onClick={() => setConfirmItem(null)} disabled={Boolean(busyId)}>
              Cancel
            </Button>
            <Button variant="destructive" onClick={() => void handlePermanentDelete()} disabled={Boolean(busyId)}>
              {busyId && <Loader2 className="h-4 w-4 animate-spin" />}
              Delete permanently
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
