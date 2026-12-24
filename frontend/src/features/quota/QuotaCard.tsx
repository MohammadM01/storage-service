import { useQuery } from "@tanstack/react-query";
import { AlertTriangle, HardDrive } from "lucide-react";
import { Skeleton } from "@/components/ui/skeleton";
import { useWorkspaceBootstrap } from "@/features/workspace/WorkspaceBootstrapContext";
import { formatBytes } from "@/lib/format";
import { fetchQuota, QUOTA_QUERY_KEY } from "./api";

/**
 * Integrated sidebar storage usage meter tailored for Deep Blue / Dark Navy rail.
 */
export function QuotaCard() {
  const bootstrap = useWorkspaceBootstrap();
  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: QUOTA_QUERY_KEY,
    queryFn: fetchQuota,
    enabled: bootstrap.settled,
    staleTime: 60_000,
    refetchOnWindowFocus: false,
  });

  if (isLoading) {
    return (
      <div className="px-1.5 py-1 space-y-2">
        <div className="flex items-center justify-between">
          <Skeleton className="h-3 w-16 bg-sidebar-hover" />
          <Skeleton className="h-3 w-8 bg-sidebar-hover" />
        </div>
        <Skeleton className="h-1.5 w-full rounded-full bg-sidebar-hover" />
        <Skeleton className="h-3 w-28 bg-sidebar-hover" />
      </div>
    );
  }

  if (isError || !data) {
    return (
      <div className="px-1.5 py-1 text-xs text-sidebar-muted">
        <p className="font-medium text-sidebar-foreground">Storage unavailable</p>
        <button
          type="button"
          onClick={() => void refetch()}
          className="mt-1 text-brand-turquoise underline-offset-2 hover:underline cursor-pointer"
        >
          Retry
        </button>
      </div>
    );
  }

  const totalUsed = data.committedBytes + data.reservedBytes;
  const percent = data.limitBytes > 0 ? Math.min(100, (totalUsed / data.limitBytes) * 100) : 0;
  const isCritical = percent >= 95 || data.availableBytes === 0;
  const isWarning = !isCritical && percent >= 80;

  return (
    <div className="rounded-xl border border-sidebar-border bg-sidebar-foreground/[0.045] px-3 py-2.5 space-y-2">
      <div className="flex items-center justify-between gap-2">
        <span className="inline-flex items-center gap-1.5 text-[10.5px] font-semibold uppercase tracking-[0.09em] text-sidebar-muted">
          <HardDrive className="h-3.5 w-3.5 text-brand-turquoise" strokeWidth={1.75} />
          Storage
        </span>
        <span className="font-mono text-[11px] font-semibold tabular-nums text-sidebar-foreground">
          {percent < 1 && totalUsed > 0 ? "<1%" : `${Math.round(percent)}%`}
        </span>
      </div>

      <div
        role="progressbar"
        aria-label="Storage usage"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={Math.round(percent)}
        className="h-1.5 w-full overflow-hidden rounded-full bg-sidebar-foreground/14"
      >
        <div
          className={
            isCritical
              ? "h-full rounded-full bg-brand-coral transition-all duration-300"
              : isWarning
                ? "h-full rounded-full bg-amber-300 transition-all duration-300"
                : "h-full rounded-full bg-brand-turquoise transition-all duration-300"
          }
          style={{ width: `${Math.max(percent, totalUsed > 0 ? 3 : 0)}%` }}
        />
      </div>

      <div className="space-y-0.5 text-[11px] text-sidebar-muted tabular-nums">
        <p>
          <span className="font-medium text-sidebar-foreground">{formatBytes(totalUsed)}</span>
          {" of "}
          {formatBytes(data.limitBytes)}
        </p>
        {data.reservedBytes > 0 && (
          <p className="text-brand-turquoise">{formatBytes(data.reservedBytes)} reserved</p>
        )}
      </div>

      {(isWarning || isCritical) && (
        <div
          className={
            isCritical
              ? "flex items-start gap-1.5 rounded-lg bg-brand-coral/20 px-2 py-1.5 text-[11px] text-rose-100"
              : "flex items-start gap-1.5 rounded-lg bg-amber-400/18 px-2 py-1.5 text-[11px] text-amber-100"
          }
        >
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
          <span>{isCritical ? "Storage limit nearly full." : "Approaching storage limit."}</span>
        </div>
      )}
    </div>
  );
}
