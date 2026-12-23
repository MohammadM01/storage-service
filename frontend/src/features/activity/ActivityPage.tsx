import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  ArrowDownToLine,
  ArrowUpFromLine,
  ChevronLeft,
  ChevronRight,
  Trash2,
} from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime, formatRelativeDate } from "@/lib/format";
import { ACTIVITY_QUERY_KEY, fetchMyActivity, fetchMyActivitySummary } from "./api";
import type { ActivityEventType } from "./types";

const PAGE_SIZE = 20;

const EVENT_LABELS: Record<
  ActivityEventType,
  { label: string; variant: "success" | "destructive" | "secondary" | "outline" | "warning" }
> = {
  UPLOAD_ATTEMPT: { label: "Upload started", variant: "secondary" },
  UPLOAD_SUCCEEDED: { label: "Upload succeeded", variant: "success" },
  UPLOAD_FAILED: { label: "Upload failed", variant: "destructive" },
  DOWNLOAD_REQUESTED: { label: "Download requested", variant: "secondary" },
  DOWNLOAD_STREAM_COMPLETED: { label: "Download streamed", variant: "success" },
  DOWNLOAD_FAILED: { label: "Download failed", variant: "destructive" },
  FILE_SOFT_DELETED: { label: "Moved to trash", variant: "warning" },
  FILE_RENAMED: { label: "Renamed", variant: "secondary" },
  FILE_RESTORED: { label: "Restored", variant: "success" },
  FILE_PERMANENTLY_DELETED: { label: "Deleted permanently", variant: "destructive" },
  VERSION_UPLOADED: { label: "Version uploaded", variant: "success" },
  VERSION_DOWNLOADED: { label: "Version downloaded", variant: "success" },
  VERSION_RESTORED: { label: "Version restored", variant: "success" },
  VERSION_PRUNED: { label: "Old version pruned", variant: "warning" },
  SHARE_LINK_CREATED: { label: "Share link created", variant: "secondary" },
  SHARE_LINK_REVOKED: { label: "Share link revoked", variant: "warning" },
  SHARE_PUBLIC_DOWNLOAD_REQUESTED: { label: "Shared download started", variant: "secondary" },
  SHARE_PUBLIC_DOWNLOAD_COMPLETED: { label: "Shared download completed", variant: "success" },
  SHARE_PUBLIC_DOWNLOAD_FAILED: { label: "Shared download failed", variant: "destructive" },
  MULTIPART_UPLOAD_INITIATED: { label: "Multipart started", variant: "secondary" },
  MULTIPART_UPLOAD_PAUSED: { label: "Upload paused", variant: "secondary" },
  MULTIPART_UPLOAD_RESUMED: { label: "Upload resumed", variant: "secondary" },
  MULTIPART_UPLOAD_COMPLETED: { label: "Multipart completed", variant: "success" },
  MULTIPART_UPLOAD_FAILED: { label: "Multipart failed", variant: "destructive" },
  MULTIPART_UPLOAD_CANCELLED: { label: "Multipart cancelled", variant: "warning" },
  MULTIPART_UPLOAD_EXPIRED: { label: "Multipart expired", variant: "warning" },
  DOWNLOAD_URL_ISSUED: { label: "Download URL issued", variant: "secondary" },
  DIRECT_PART_URL_ISSUED: { label: "Direct part signed", variant: "secondary" },
  DIRECT_PART_CONFIRMED: { label: "Direct part confirmed", variant: "success" },
};

const FILTER_OPTIONS: { value: ActivityEventType | ""; label: string }[] = [
  { value: "", label: "All events" },
  { value: "UPLOAD_SUCCEEDED", label: "Upload succeeded" },
  { value: "UPLOAD_FAILED", label: "Upload failed" },
  { value: "DOWNLOAD_STREAM_COMPLETED", label: "Download streamed" },
  { value: "DOWNLOAD_FAILED", label: "Download failed" },
  { value: "VERSION_UPLOADED", label: "Version uploaded" },
  { value: "VERSION_DOWNLOADED", label: "Version downloaded" },
  { value: "VERSION_RESTORED", label: "Version restored" },
  { value: "VERSION_PRUNED", label: "Old version pruned" },
  { value: "SHARE_LINK_CREATED", label: "Share link created" },
  { value: "SHARE_LINK_REVOKED", label: "Share link revoked" },
  { value: "SHARE_PUBLIC_DOWNLOAD_COMPLETED", label: "Shared download completed" },
  { value: "SHARE_PUBLIC_DOWNLOAD_FAILED", label: "Shared download failed" },
  { value: "MULTIPART_UPLOAD_INITIATED", label: "Multipart started" },
  { value: "MULTIPART_UPLOAD_COMPLETED", label: "Multipart completed" },
  { value: "MULTIPART_UPLOAD_RESUMED", label: "Multipart resumed" },
  { value: "MULTIPART_UPLOAD_CANCELLED", label: "Multipart cancelled" },
  { value: "MULTIPART_UPLOAD_FAILED", label: "Multipart failed" },
  { value: "MULTIPART_UPLOAD_EXPIRED", label: "Multipart expired" },
  { value: "DOWNLOAD_URL_ISSUED", label: "Download URL issued" },
  { value: "DIRECT_PART_CONFIRMED", label: "Direct part confirmed" },
  { value: "FILE_SOFT_DELETED", label: "Moved to trash" },
  { value: "FILE_RENAMED", label: "Renamed" },
  { value: "FILE_RESTORED", label: "Restored" },
  { value: "FILE_PERMANENTLY_DELETED", label: "Deleted permanently" },
];

export function ActivityPage() {
  const [page, setPage] = useState(1);
  const [filterType, setFilterType] = useState<ActivityEventType | "">("");

  const summaryQuery = useQuery({
    queryKey: [...ACTIVITY_QUERY_KEY, "summary"],
    queryFn: fetchMyActivitySummary,
    staleTime: 15_000,
  });

  const listQuery = useQuery({
    queryKey: [...ACTIVITY_QUERY_KEY, "list", { page, size: PAGE_SIZE, type: filterType }],
    queryFn: () => fetchMyActivity({ page, size: PAGE_SIZE, type: filterType }),
    placeholderData: (prev) => prev,
  });

  const summary = summaryQuery.data;
  const items = listQuery.data?.items ?? [];
  const totalPages = listQuery.data?.totalPages ?? 0;

  return (
    <div className="space-y-6">
      <div className="flex flex-col gap-1">
        <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">My Activity</h1>
        <p className="text-sm text-muted-foreground">
          Genuine upload, download, and deletion events recorded for your account.
          {summary?.collectionStartedAt
            ? ` Tracking since ${formatDateTime(summary.collectionStartedAt)}.`
            : ""}
        </p>
      </div>

      {/* Summary KPI cards */}
      {summaryQuery.isLoading ? (
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
          {Array.from({ length: 4 }).map((_, i) => (
            <Skeleton key={i} className="h-24 rounded-xl" />
          ))}
        </div>
      ) : summaryQuery.isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-4 text-sm text-destructive flex items-center justify-between gap-4">
          <span>{toApiClientError(summaryQuery.error).message}</span>
          <Button variant="outline" size="sm" onClick={() => void summaryQuery.refetch()}>
            Retry
          </Button>
        </div>
      ) : summary ? (
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
          <StatCard
            icon={<ArrowUpFromLine className="h-4 w-4 text-primary" />}
            label="Successful uploads"
            value={summary.uploadsSucceeded.toLocaleString()}
            sub={`${formatBytes(summary.incomingBytes)} uploaded · ${summary.uploadsFailed} failed`}
          />
          <StatCard
            icon={<ArrowDownToLine className="h-4 w-4 text-primary" />}
            label="Completed streams"
            value={summary.downloadsCompleted.toLocaleString()}
            sub={`${formatBytes(summary.outgoingBytes)} streamed · ${summary.downloadsFailed} failed`}
          />
          <StatCard
            icon={<Trash2 className="h-4 w-4 text-amber-600 dark:text-amber-400" />}
            label="Files moved to trash"
            value={summary.filesSoftDeleted.toLocaleString()}
            sub="Soft-deleted during tracking"
          />
          <StatCard
            icon={<Activity className="h-4 w-4 text-muted-foreground" />}
            label="Avg. upload duration"
            value={
              summary.averageUploadDurationMs !== null
                ? `${Math.round(summary.averageUploadDurationMs)} ms`
                : "—"
            }
            sub={
              summary.averageDownloadDurationMs !== null
                ? `Download avg: ${Math.round(summary.averageDownloadDurationMs)} ms`
                : "Server-side stream timing"
            }
          />
        </div>
      ) : null}

      {/* Filter bar */}
      <div className="flex flex-wrap items-center justify-between gap-3">
        <p className="text-xs text-muted-foreground">
          Note: &ldquo;Download streamed&rdquo; confirms the server finished writing bytes; it cannot guarantee client-side disk receipt.
        </p>

        <div className="flex items-center gap-2">
          <label htmlFor="activity-filter" className="sr-only">
            Filter event type
          </label>
          <select
            id="activity-filter"
            value={filterType}
            onChange={(e) => {
              setFilterType(e.target.value as ActivityEventType | "");
              setPage(1);
            }}
            className="h-9 rounded-lg border border-input bg-card px-3 text-sm text-foreground shadow-xs focus:outline-none focus:ring-2 focus:ring-ring"
          >
            {FILTER_OPTIONS.map((opt) => (
              <option key={opt.value} value={opt.value}>
                {opt.label}
              </option>
            ))}
          </select>
        </div>
      </div>

      {/* Activity list */}
      {listQuery.isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
          <p className="text-sm font-medium text-destructive">
            {toApiClientError(listQuery.error).message}
          </p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void listQuery.refetch()}>
            Try again
          </Button>
        </div>
      ) : listQuery.isLoading ? (
        <div className="overflow-hidden rounded-xl border border-border bg-card divide-y divide-border">
          {Array.from({ length: 5 }).map((_, i) => (
            <div key={i} className="flex items-center justify-between gap-4 px-5 py-3.5">
              <Skeleton className="h-5 w-44" />
              <Skeleton className="h-4 w-24" />
            </div>
          ))}
        </div>
      ) : items.length === 0 ? (
        <div className="flex flex-col items-center justify-center rounded-2xl border border-dashed border-border bg-card px-6 py-14 text-center">
          <Activity className="h-8 w-8 text-muted-foreground" />
          <h2 className="mt-3 text-base font-semibold text-foreground">No activity yet</h2>
          <p className="mt-1 max-w-sm text-sm text-muted-foreground">
            {filterType
              ? "No events match the selected filter."
              : "Upload, download, or delete a file to see real transfer history here."}
          </p>
        </div>
      ) : (
        <div className="overflow-hidden rounded-xl border border-border bg-card shadow-xs">
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-5 py-3">Event</th>
                  <th className="px-4 py-3">File</th>
                  <th className="hidden sm:table-cell px-4 py-3">Bytes</th>
                  <th className="hidden md:table-cell px-4 py-3">Duration</th>
                  <th className="px-4 py-3 text-right">Time</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((item) => {
                  const meta = EVENT_LABELS[item.eventType] ?? {
                    label: item.eventType,
                    variant: "outline" as const,
                  };
                  return (
                    <tr key={item.eventId} className="hover:bg-secondary/30 transition-colors">
                      <td className="px-5 py-3 whitespace-nowrap">
                        <div className="flex items-center gap-2">
                          <Badge variant={meta.variant}>{meta.label}</Badge>
                          {item.errorCode && (
                            <span className="font-mono text-[11px] text-destructive">
                              {item.errorCode}
                            </span>
                          )}
                        </div>
                      </td>
                      <td className="px-4 py-3 max-w-xs">
                        <p className="truncate text-sm text-foreground">
                          {item.displayName ?? "—"}
                        </p>
                      </td>
                      <td className="hidden sm:table-cell px-4 py-3 text-xs text-muted-foreground font-mono tabular-nums whitespace-nowrap">
                        {item.bytesTransferred !== null ? formatBytes(item.bytesTransferred) : "—"}
                      </td>
                      <td className="hidden md:table-cell px-4 py-3 text-xs text-muted-foreground font-mono tabular-nums whitespace-nowrap">
                        {item.durationMs !== null ? `${item.durationMs} ms` : "—"}
                      </td>
                      <td
                        className="px-4 py-3 text-xs text-muted-foreground text-right whitespace-nowrap"
                        title={formatDateTime(item.occurredAt)}
                      >
                        {formatRelativeDate(item.occurredAt)}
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
        <div className="flex items-center justify-between gap-4">
          <p className="text-xs text-muted-foreground tabular-nums">
            Page {page} of {totalPages}
          </p>
          <div className="flex items-center gap-2">
            <Button
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-4 w-4" />
              Previous
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= totalPages}
              onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
            >
              Next
              <ChevronRight className="h-4 w-4" />
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}

function StatCard({
  icon,
  label,
  value,
  sub,
}: {
  icon: React.ReactNode;
  label: string;
  value: string;
  sub: string;
}) {
  return (
    <div className="rounded-xl border border-border bg-card p-4 shadow-subtle space-y-2">
      <div className="flex items-center justify-between gap-2">
        <span className="text-xs font-medium text-muted-foreground">{label}</span>
        {icon}
      </div>
      <p className="font-display text-[26px] font-semibold leading-tight tracking-[-0.03em] text-foreground tabular-nums">
        {value}
      </p>
      <p className="text-[11px] text-muted-foreground tabular-nums">{sub}</p>
    </div>
  );
}
