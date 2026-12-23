import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Ban, ChevronLeft, ChevronRight, Link2, Loader2 } from "lucide-react";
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
import { toApiClientError } from "@/lib/errors";
import { formatDateTime, formatRelativeDate } from "@/lib/format";
import { listShareLinks, revokeShareLink, SHARES_QUERY_KEY } from "./api";
import type { ShareLinkItem, ShareLinkStatus } from "./types";

const PAGE_SIZE = 20;

const STATUS_BADGE: Record<
  ShareLinkStatus,
  { label: string; variant: "success" | "secondary" | "destructive" }
> = {
  ACTIVE: { label: "Active", variant: "success" },
  EXPIRED: { label: "Expired", variant: "secondary" },
  REVOKED: { label: "Revoked", variant: "destructive" },
};

export function SharesPage() {
  const queryClient = useQueryClient();
  const [page, setPage] = useState(1);
  const [revokeTarget, setRevokeTarget] = useState<ShareLinkItem | null>(null);
  const [revoking, setRevoking] = useState(false);

  const { data, isLoading, isFetching, isError, error, refetch } = useQuery({
    queryKey: [...SHARES_QUERY_KEY, { page, size: PAGE_SIZE }],
    queryFn: () => listShareLinks({ page, size: PAGE_SIZE }),
    placeholderData: (prev) => prev,
  });

  const handleConfirmRevoke = async () => {
    if (!revokeTarget) return;
    setRevoking(true);
    try {
      await revokeShareLink(revokeTarget.shareLinkId);
      toast.success(`Revoked sharing link for "${revokeTarget.displayName}" (v${revokeTarget.versionNumber})`);
      setRevokeTarget(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setRevoking(false);
    }
  };

  const items = data?.items ?? [];
  const totalItems = data?.totalItems ?? 0;
  const totalPages = data?.totalPages ?? 0;

  return (
    <div className="space-y-5">
      <div>
        <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">
          Sharing Links
        </h1>
        <p className="mt-1 text-sm text-muted-foreground">
          {isLoading
            ? "Loading sharing links… "
            : `${totalItems.toLocaleString()} link${totalItems === 1 ? "" : "s"} created. `}
          Only token hashes are stored, so raw URLs cannot be viewed again after creation.
        </p>
      </div>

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

      {isLoading && (
        <div className="overflow-hidden rounded-xl border border-border bg-card divide-y divide-border">
          {Array.from({ length: 4 }).map((_, i) => (
            <div key={i} className="flex items-center justify-between gap-4 px-5 py-3.5">
              <Skeleton className="h-4 w-56" />
              <Skeleton className="h-5 w-20" />
            </div>
          ))}
        </div>
      )}

      {!isLoading && !isError && items.length === 0 && (
        <div className="flex min-h-[280px] flex-col items-center justify-center rounded-xl border border-dashed border-border-strong bg-card/50 px-6 py-14 text-center">
          <span className="inline-flex h-11 w-11 items-center justify-center rounded-xl bg-secondary text-muted-foreground">
            <Link2 className="h-5 w-5" strokeWidth={1.75} />
          </span>
          <h2 className="mt-4 text-base font-semibold text-foreground">No sharing links yet</h2>
          <p className="mt-1 max-w-sm text-sm text-muted-foreground">
            Open any file&rsquo;s menu or version history in My Files to generate an expiring, revocable link.
          </p>
        </div>
      )}

      {!isLoading && !isError && items.length > 0 && (
        <div
          className={`overflow-hidden rounded-xl border border-border bg-card transition-opacity ${
            isFetching ? "opacity-75" : ""
          }`}
        >
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-4 py-2.5">File &amp; pinned version</th>
                  <th className="px-4 py-2.5 w-28">Status</th>
                  <th className="hidden md:table-cell px-4 py-2.5 w-36">Created</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 w-40">Expires</th>
                  <th className="hidden lg:table-cell px-4 py-2.5 w-40 text-right">
                    Version downloads
                  </th>
                  <th className="px-4 py-2.5 w-28 text-right">
                    <span className="sr-only">Actions</span>
                  </th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {items.map((link) => {
                  const statusMeta = STATUS_BADGE[link.status] ?? {
                    label: link.status,
                    variant: "secondary" as const,
                  };
                  return (
                    <tr key={link.shareLinkId} className="hover:bg-secondary/40 transition-colors">
                      <td className="px-4 py-3 max-w-xs">
                        <p className="truncate text-[13px] font-medium text-foreground" title={link.displayName}>
                          {link.displayName}
                        </p>
                        <div className="mt-0.5 flex items-center gap-1.5 text-[11px] text-muted-foreground">
                          <Badge variant="outline" className="font-mono text-[10px] py-0">
                            v{link.versionNumber}
                          </Badge>
                          <span>
                            {(link.versionState.charAt(0).toUpperCase() + link.versionState.slice(1).toLowerCase()).replace(/_/g, " ")}
                          </span>
                        </div>
                      </td>
                      <td className="px-4 py-3 whitespace-nowrap">
                        <Badge variant={statusMeta.variant}>{statusMeta.label}</Badge>
                      </td>
                      <td
                        className="hidden md:table-cell px-4 py-3 text-xs text-muted-foreground whitespace-nowrap"
                        title={formatDateTime(link.createdAt)}
                      >
                        {formatRelativeDate(link.createdAt)}
                      </td>
                      <td
                        className="hidden sm:table-cell px-4 py-3 text-xs text-muted-foreground whitespace-nowrap"
                        title={formatDateTime(link.expiresAt)}
                      >
                        {link.status === "REVOKED" && link.revokedAt
                          ? `Revoked ${formatRelativeDate(link.revokedAt)}`
                          : formatRelativeDate(link.expiresAt)}
                      </td>
                      <td
                        className="hidden lg:table-cell px-4 py-3 text-xs font-mono text-muted-foreground tabular-nums text-right whitespace-nowrap"
                        title="Completed public downloads recorded for this pinned version"
                      >
                        {link.versionPublicDownloads.toLocaleString()}
                      </td>
                      <td className="px-4 py-3 text-right whitespace-nowrap">
                        {link.status === "ACTIVE" ? (
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            onClick={() => setRevokeTarget(link)}
                            className="h-7 px-2.5 text-xs text-destructive hover:bg-destructive/10 hover:text-destructive"
                          >
                            <Ban className="h-3.5 w-3.5" strokeWidth={1.75} />
                            Revoke
                          </Button>
                        ) : (
                          <span className="text-xs text-muted-foreground">—</span>
                        )}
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

      <p className="text-[11px] text-muted-foreground">
        &ldquo;Version downloads&rdquo; reflects completed public streams recorded for the pinned file version
        (not per-link private analytics).
      </p>

      <Dialog
        open={Boolean(revokeTarget)}
        onOpenChange={(next) => (!revoking && !next ? setRevokeTarget(null) : undefined)}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Revoke sharing link?</DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              Anyone with the link for{" "}
              <span className="font-medium text-foreground">{revokeTarget?.displayName}</span> (v
              {revokeTarget?.versionNumber}) will immediately lose access. Revoked links cannot be
              reactivated.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRevokeTarget(null)} disabled={revoking}>
              Cancel
            </Button>
            <Button variant="destructive" onClick={() => void handleConfirmRevoke()} disabled={revoking}>
              {revoking && <Loader2 className="h-4 w-4 animate-spin" />}
              {revoking ? "Revoking…" : "Revoke link"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
