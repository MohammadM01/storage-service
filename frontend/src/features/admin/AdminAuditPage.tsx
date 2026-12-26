import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { ChevronLeft, ChevronRight, ClipboardList } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import { ADMIN_QUERY_KEY, fetchAdminAuditLogs } from "./api";

const PAGE_SIZE = 25;
const ACTION_FILTERS = [
  { value: "ALL", label: "All Actions" },
  { value: "APPROVE", label: "Approve" },
  { value: "BULK_APPROVE", label: "Bulk Approve" },
  { value: "REJECT", label: "Reject" },
  { value: "SUSPEND", label: "Suspend" },
  { value: "REACTIVATE", label: "Reactivate" },
  { value: "QUOTA_UPDATE", label: "Quota Update" },
];

function ActionBadge({ action }: { action: string }) {
  if (action === "APPROVE" || action === "BULK_APPROVE" || action === "REACTIVATE") {
    return <Badge variant="success">{action.replace("_", " ")}</Badge>;
  }
  if (action === "REJECT" || action === "SUSPEND") {
    return <Badge variant="destructive">{action}</Badge>;
  }
  if (action === "QUOTA_UPDATE") {
    return <Badge variant="default">QUOTA UPDATE</Badge>;
  }
  return <Badge variant="secondary">{action}</Badge>;
}

export default function AdminAuditPage() {
  const [actionType, setActionType] = useState("ALL");
  const [page, setPage] = useState(1);

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "audit-logs", { actionType, page, size: PAGE_SIZE }],
    queryFn: () => fetchAdminAuditLogs({ actionType, page, size: PAGE_SIZE }),
    placeholderData: (prev) => prev,
  });

  const items = data?.items ?? [];
  const totalPages = data?.totalPages ?? 0;

  return (
    <div className="space-y-4">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div className="flex flex-wrap gap-1.5" role="group" aria-label="Filter audit actions">
          {ACTION_FILTERS.map((opt) => (
            <button
              key={opt.value}
              type="button"
              onClick={() => {
                setActionType(opt.value);
                setPage(1);
              }}
              className={cn(
                "rounded-lg border px-2.5 py-1 text-xs font-medium transition-colors cursor-pointer",
                actionType === opt.value
                  ? "border-primary bg-primary text-primary-foreground"
                  : "border-border bg-card text-muted-foreground hover:bg-secondary hover:text-foreground"
              )}
            >
              {opt.label}
            </button>
          ))}
        </div>
        <p className="text-xs text-muted-foreground tabular-nums">
          {data ? `${data.totalItems.toLocaleString()} record${data.totalItems === 1 ? "" : "s"} · Read-only` : "Loading…"}
        </p>
      </div>

      {isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
          <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
            Retry
          </Button>
        </div>
      ) : isLoading ? (
        <Skeleton className="h-64 rounded-xl" />
      ) : items.length === 0 ? (
        <div className="rounded-xl border border-dashed border-border bg-card p-12 text-center">
          <ClipboardList className="mx-auto h-8 w-8 text-muted-foreground/60" />
          <p className="mt-3 text-sm font-medium text-foreground">No audit history yet</p>
          <p className="mt-1 text-xs text-muted-foreground">
            Account approvals, rejections, suspensions, reactivations, and quota updates appear here automatically.
          </p>
        </div>
      ) : (
        <div className="overflow-hidden rounded-xl border border-border bg-card shadow-xs">
          {/* Mobile stacked cards */}
          <div className="divide-y divide-border md:hidden">
            {items.map((item) => (
              <div key={`m-${item.auditId}`} className="p-4 space-y-2 text-xs">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <ActionBadge action={item.actionType} />
                  <span className="font-mono text-[11px] text-muted-foreground">{formatDateTime(item.createdAt)}</span>
                </div>
                <p className="break-all font-medium text-foreground">{item.targetEmail}</p>
                <p className="font-mono text-muted-foreground">
                  {item.actionType === "QUOTA_UPDATE" &&
                  item.previousQuotaBytes != null &&
                  item.newQuotaBytes != null
                    ? `${formatBytes(item.previousQuotaBytes)} → ${formatBytes(item.newQuotaBytes)}`
                    : `${item.previousState ?? "—"} → ${item.newState ?? "—"}`}
                </p>
                <div className="flex flex-wrap gap-x-3 gap-y-1 text-[11px] text-muted-foreground">
                  <span className="break-all">By: {item.actorEmail}</span>
                  {item.reason && <span className="break-words">Note: {item.reason}</span>}
                </div>
              </div>
            ))}
          </div>
          <div className="hidden md:block overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-4 py-3">Timestamp</th>
                  <th className="px-3 py-3">Action</th>
                  <th className="px-3 py-3">Target Account</th>
                  <th className="px-3 py-3">Change</th>
                  <th className="hidden md:table-cell px-3 py-3">Acting Admin</th>
                  <th className="hidden lg:table-cell px-4 py-3">Note</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border text-sm">
                {items.map((item) => (
                  <tr key={item.auditId} className="hover:bg-secondary/30 transition-colors">
                    <td className="px-4 py-3 text-xs font-mono text-muted-foreground whitespace-nowrap">
                      {formatDateTime(item.createdAt)}
                    </td>
                    <td className="px-3 py-3 whitespace-nowrap">
                      <ActionBadge action={item.actionType} />
                    </td>
                    <td className="px-3 py-3 text-xs font-medium text-foreground">
                      {item.targetEmail}
                    </td>
                    <td className="px-3 py-3 text-xs font-mono text-muted-foreground whitespace-nowrap">
                      {item.actionType === "QUOTA_UPDATE" &&
                      item.previousQuotaBytes != null &&
                      item.newQuotaBytes != null
                        ? `${formatBytes(item.previousQuotaBytes)} → ${formatBytes(item.newQuotaBytes)}`
                        : `${item.previousState ?? "—"} → ${item.newState ?? "—"}`}
                    </td>
                    <td className="hidden md:table-cell px-3 py-3 text-xs text-muted-foreground">
                      {item.actorEmail}
                    </td>
                    <td className="hidden lg:table-cell px-4 py-3 text-xs text-muted-foreground max-w-[220px] truncate">
                      {item.reason ?? "—"}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </div>
      )}

      {totalPages > 1 && (
        <div className="flex items-center justify-between">
          <p className="text-xs text-muted-foreground tabular-nums">
            Page {page} of {totalPages}
          </p>
          <div className="flex gap-2">
            <Button variant="outline" size="sm" disabled={page <= 1} onClick={() => setPage((p) => p - 1)}>
              <ChevronLeft className="h-4 w-4" />
              Previous
            </Button>
            <Button
              variant="outline"
              size="sm"
              disabled={page >= totalPages}
              onClick={() => setPage((p) => p + 1)}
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
