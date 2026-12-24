import { useMemo, useState } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Eye,
  FolderOpen,
  ShieldCheck,
  Star,
  Trash2,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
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
import { downloadFileContent } from "@/features/files/api";
import { FOLDERS_QUERY_KEY } from "@/features/files/foldersApi";
import { FileTypeIcon } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  clearRecentHistory,
  folderLocationPath,
  listRecent,
  NAVIGATION_QUERY_KEY,
  RECENT_QUERY_KEY,
  removeRecentFile,
  starItem,
  unstarItem,
  updateNavigationPreferences,
  type RecentFileItem,
} from "./api";

const PAGE_SIZE = 30;

function groupLabel(iso: string, now: Date): string {
  const dt = new Date(iso);
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const dtDay = new Date(dt.getFullYear(), dt.getMonth(), dt.getDate()).getTime();
  const diffDays = Math.floor((startOfToday - dtDay) / 86_400_000);
  if (diffDays <= 0) return "Today";
  if (diffDays === 1) return "Yesterday";
  if (diffDays < 7) return "Previous 7 Days";
  if (diffDays < 30) return "Previous 30 Days";
  return "Older";
}

const GROUP_ORDER = ["Today", "Yesterday", "Previous 7 Days", "Previous 30 Days", "Older"] as const;

export function RecentPage() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { openPreview } = useFilePreview();

  const [page, setPage] = useState(1);
  const [clearOpen, setClearOpen] = useState(false);
  const [clearing, setClearing] = useState(false);
  const [togglingTrack, setTogglingTrack] = useState(false);

  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: [...RECENT_QUERY_KEY, { page }],
    queryFn: () => listRecent({ page, size: PAGE_SIZE }),
    placeholderData: (prev) => prev,
    refetchOnWindowFocus: true,
  });

  const invalidateAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
    ]);
  };

  const grouped = useMemo(() => {
    const items = data?.items ?? [];
    const now = new Date();
    const map = new Map<string, RecentFileItem[]>();
    for (const item of items) {
      const g = groupLabel(item.lastAccessedAt, now);
      const bucket = map.get(g) ?? [];
      bucket.push(item);
      map.set(g, bucket);
    }
    return GROUP_ORDER.filter((g) => map.has(g)).map((g) => ({ label: g, items: map.get(g)! }));
  }, [data?.items]);

  const handleToggleTracking = async () => {
    if (!data) return;
    setTogglingTrack(true);
    try {
      const next = !data.trackingEnabled;
      await updateNavigationPreferences({ recentTrackingEnabled: next });
      toast.success(next ? "Recent activity tracking enabled" : "Recent activity tracking disabled");
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setTogglingTrack(false);
    }
  };

  const handleRemove = async (item: RecentFileItem) => {
    try {
      await removeRecentFile(item.fileId);
      toast.success(`Removed "${item.displayName}" from Recent`);
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const handleClearAll = async () => {
    setClearing(true);
    try {
      await clearRecentHistory();
      setClearOpen(false);
      setPage(1);
      toast.success("Recent history cleared");
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setClearing(false);
    }
  };

  const handleToggleStar = async (item: RecentFileItem) => {
    try {
      if (item.starred) await unstarItem("FILE", item.fileId);
      else await starItem("FILE", item.fileId);
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const openRecentPreview = (target: RecentFileItem) => {
    const all = data?.items ?? [];
    const previewItems = all.map((r) => ({
      id: r.fileId,
      displayName: r.displayName,
      contentType: r.contentType,
      sizeBytes: r.sizeBytes,
      updatedAt: r.lastAccessedAt,
      source: "cloud" as const,
    }));
    const idx = all.findIndex((r) => r.fileId === target.fileId);
    openPreview(previewItems, Math.max(0, idx));
  };

  const handleDownload = async (item: RecentFileItem) => {
    try {
      await downloadFileContent(item.fileId, item.displayName);
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const sourceLabel = (s: string) => {
    switch (s) {
      case "DOWNLOAD_REQUEST":
        return "Download requested";
      case "DOWNLOAD_URL":
        return "Download link issued";
      case "VERSION_ACCESS":
        return "Version accessed";
      case "DETAILS_VIEW":
        return "Details opened";
      default:
        return "Accessed";
    }
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="font-display text-2xl font-semibold tracking-tight text-foreground">Recent</h1>
          <p className="mt-1 text-sm text-muted-foreground">
            Latest meaningful access per file (kept for {data?.retentionDays ?? 90} days, max {data?.maxItems ?? 500} items).
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            variant={data?.trackingEnabled === false ? "outline" : "secondary"}
            size="sm"
            disabled={togglingTrack || !data}
            onClick={() => void handleToggleTracking()}
          >
            {data?.trackingEnabled === false ? "Enable tracking" : "Pause tracking"}
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={!data || data.totalItems === 0}
            onClick={() => setClearOpen(true)}
          >
            <Trash2 className="h-3.5 w-3.5" />
            Clear history
          </Button>
        </div>
      </div>

      <div className="flex items-start gap-2.5 rounded-xl border border-border bg-muted/25 px-4 py-3 text-xs text-muted-foreground">
        <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
        <p>
          Background polling, thumbnail previews, and malware scans are never counted as recent access.
          Disabling personal recent history stops recording entries here only — mandatory security events
          and administrative audit logging remain active. Issuing a pre-signed download link does not confirm
          that a download completed.
        </p>
      </div>

      {data?.trackingEnabled === false && (
        <div className="rounded-xl border border-amber-500/35 bg-amber-500/10 px-4 py-2.5 text-xs text-foreground">
          Personal recent activity tracking is currently paused. New file accesses will not be added until re-enabled.
        </div>
      )}

      {isLoading ? (
        <div className="space-y-2 rounded-xl border border-border bg-card p-4">
          {Array.from({ length: 5 }).map((_, i) => (
            <Skeleton key={i} className="h-12 w-full rounded-lg" />
          ))}
        </div>
      ) : isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center text-sm text-destructive">
          <p>Could not load recent files.</p>
          <Button variant="outline" size="sm" className="mt-3" onClick={() => void refetch()}>
            Retry
          </Button>
        </div>
      ) : grouped.length === 0 ? (
        <EmptyState
          variant="recent"
          title="No recent files yet"
          description="Open file details, inspect versions, or download files from My Files to build your history."
          action={
            <Button variant="outline" size="sm" onClick={() => navigate("/")}>
              Browse My Files
            </Button>
          }
        />
      ) : (
        <div className="space-y-5">
          {grouped.map((group) => (
            <section key={group.label} className="space-y-2">
              <h2 className="text-xs font-semibold uppercase tracking-wider text-muted-foreground px-1">
                {group.label}
              </h2>
              <div className="overflow-x-auto rounded-xl border border-border bg-card divide-y divide-border">
                {group.items.map((item) => (
                  <div
                    key={item.fileId}
                    className="flex flex-wrap items-center justify-between gap-3 px-4 py-3 hover:bg-muted/25 transition-colors"
                  >
                    <div className="flex min-w-0 flex-1 items-center gap-3">
                      <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                      <div className="min-w-0 flex-1">
                        <p className="truncate text-sm font-medium text-foreground">{item.displayName}</p>
                        <div className="mt-0.5 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-muted-foreground">
                          <button
                            type="button"
                            onClick={() => navigate(folderLocationPath(item.parentFolderId))}
                            className="inline-flex items-center gap-1 hover:text-foreground hover:underline cursor-pointer"
                          >
                            <FolderOpen className="h-3 w-3" />
                            <span>{item.locationLabel}</span>
                          </button>
                          <span>·</span>
                          <span className="font-mono tabular-nums">{formatBytes(item.sizeBytes)}</span>
                          <span>·</span>
                          <span>{sourceLabel(item.lastAccessSource)}</span>
                          <span>·</span>
                          <span title={item.lastAccessedAt}>{formatDateTime(item.lastAccessedAt)}</span>
                        </div>
                      </div>
                    </div>
                    <div className="flex shrink-0 items-center gap-1">
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={item.starred ? `Unstar ${item.displayName}` : `Star ${item.displayName}`}
                        onClick={() => void handleToggleStar(item)}
                      >
                        <Star
                          className={cn(
                            "h-4 w-4",
                            item.starred ? "fill-amber-400 text-amber-400" : "text-muted-foreground"
                          )}
                        />
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Open location for ${item.displayName}`}
                        title="Open location"
                        onClick={() => navigate(folderLocationPath(item.parentFolderId))}
                      >
                        <FolderOpen className="h-4 w-4 text-muted-foreground" />
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Preview ${item.displayName}`}
                        title="Preview"
                        onClick={() => openRecentPreview(item)}
                      >
                        <Eye className="h-4 w-4 text-muted-foreground" />
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Download ${item.displayName}`}
                        title="Download"
                        onClick={() => void handleDownload(item)}
                      >
                        <Download className="h-4 w-4 text-muted-foreground" />
                      </Button>
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Remove ${item.displayName} from Recent`}
                        title="Remove from Recent"
                        onClick={() => void handleRemove(item)}
                      >
                        <X className="h-4 w-4 text-muted-foreground" />
                      </Button>
                    </div>
                  </div>
                ))}
              </div>
            </section>
          ))}
        </div>
      )}

      {data && data.totalPages > 1 && (
        <div className="flex items-center justify-between text-xs text-muted-foreground">
          <span>
            Page {data.page} of {data.totalPages} · {data.totalItems} files
          </span>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-4 w-4" />
              Previous
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page >= data.totalPages}
              onClick={() => setPage((p) => p + 1)}
            >
              Next
              <ChevronRight className="h-4 w-4" />
            </Button>
          </div>
        </div>
      )}

      <Dialog open={clearOpen} onOpenChange={(o) => (!clearing ? setClearOpen(o) : undefined)}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Clear recent history?</DialogTitle>
            <DialogDescription>
              This removes all entries from your personal Recent list. Your files, starred items,
              pinned folders, and security audit logs will not be affected.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setClearOpen(false)} disabled={clearing}>
              Cancel
            </Button>
            <Button variant="destructive" onClick={() => void handleClearAll()} disabled={clearing}>
              Clear history
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
