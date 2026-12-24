import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ChevronLeft,
  ChevronRight,
  Folder,
  Loader2,
  RotateCcw,
  Trash2,
} from "lucide-react";
import { toast } from "sonner";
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
import { FileTypeIcon } from "./FileTypeIcon";
import {
  FOLDERS_QUERY_KEY,
  listTrashedFolders,
  permanentlyDeleteFolder,
  restoreFolder,
  type FolderTrashItem,
} from "./foldersApi";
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
  const [page, setPage] = useState(1);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [confirmItem, setConfirmItem] = useState<TrashItem | null>(null);
  const [confirmFolder, setConfirmFolder] = useState<FolderTrashItem | null>(null);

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
  const totalItems = data?.totalItems ?? 0;
  const totalPages = data?.totalPages ?? 0;

  return (
    <div className="space-y-5">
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

      {trashedFoldersQuery.data && trashedFoldersQuery.data.length > 0 && (
        <div className="overflow-hidden rounded-xl border border-border bg-card">
          <div className="border-b border-border bg-secondary/40 px-4 py-2 text-xs font-medium text-muted-foreground">
            Deleted Folders
          </div>
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <tbody className="divide-y divide-border">
                {trashedFoldersQuery.data.map((folder) => {
                  const isBusy = busyId === folder.folderId;
                  return (
                    <tr key={folder.folderId} className="hover:bg-secondary/40 transition-colors">
                      <td className="px-4 py-3 max-w-0">
                        <div className="flex items-center gap-3 min-w-0">
                          <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                            <Folder className="h-4 w-4" strokeWidth={1.75} />
                          </span>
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
        <div className="flex min-h-[260px] flex-col items-center justify-center rounded-xl border border-dashed border-border-strong bg-card/50 px-6 py-14 text-center">
          <Trash2 className="h-7 w-7 text-muted-foreground" strokeWidth={1.6} />
          <h2 className="mt-3 text-base font-medium text-foreground">Recycle Bin is empty</h2>
          <p className="mt-1 max-w-sm text-sm text-muted-foreground">
            Files moved to trash appear here for 7 days so you can restore them if needed.
          </p>
        </div>
      )}

      {!isLoading && !isError && items.length > 0 && (
        <div className="overflow-hidden rounded-xl border border-border bg-card">
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-4 py-2.5">Name</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-28">Size</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-44">Deleted</th>
                  <th className="px-4 py-2.5 w-32">Retention</th>
                  <th className="px-4 py-2.5 w-44 text-right">Actions</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((item) => {
                  const isBusy = busyId === item.fileId;
                  return (
                    <tr key={item.fileId} className="hover:bg-secondary/40 transition-colors">
                      <td className="px-4 py-3 max-w-0">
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
