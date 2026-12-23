import { useQuery } from "@tanstack/react-query";
import { AlertTriangle, HardDrive } from "lucide-react";
import { Skeleton } from "@/components/ui/skeleton";
import { formatBytes } from "@/lib/format";
import { fetchQuota, QUOTA_QUERY_KEY } from "./api";

/**
 * Integrated sidebar storage usage display designed directly for the
 * Deep Burgundy navigation rail (zero disconnected white box).
 */
export function QuotaCard() {
  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: QUOTA_QUERY_KEY,
    queryFn: fetchQuota,
    staleTime: 15_000,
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
          className="mt-1 text-brand-rose underline-offset-2 hover:underline cursor-pointer"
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
    <div className="px-1.5 py-1 space-y-2">
      <div className="flex items-center justify-between gap-2">
        <span className="inline-flex items-center gap-1.5 text-[11px] font-medium uppercase tracking-[0.08em] text-sidebar-muted">
          <HardDrive className="h-3.5 w-3.5" strokeWidth={1.75} />
          Storage
        </span>
        <span className="font-display text-xs font-semibold tabular-nums text-sidebar-foreground">
          {percent < 1 && totalUsed > 0 ? "<1%" : `${Math.round(percent)}%`}
        </span>
      </div>

      <div
        role="progressbar"
        aria-label="Storage usage"
        aria-valuemin={0}
        aria-valuemax={100}
        aria-valuenow={Math.round(percent)}
        className="h-1.5 w-full overflow-hidden rounded-full bg-sidebar-foreground/12"
      >
        <div
          className={
            isCritical
              ? "h-full rounded-full bg-red-400 transition-all duration-200"
              : isWarning
                ? "h-full rounded-full bg-amber-300 transition-all duration-200"
                : "h-full rounded-full bg-brand-rose transition-all duration-200"
          }
          style={{ width: `${Math.max(percent, totalUsed > 0 ? 2 : 0)}%` }}
        />
      </div>

      <div className="space-y-0.5 text-[11px] text-sidebar-muted tabular-nums">
        <p>
          <span className="font-medium text-sidebar-foreground">{formatBytes(totalUsed)}</span>
          {" of "}
          {formatBytes(data.limitBytes)} used
        </p>
        <p>{formatBytes(data.availableBytes)} available</p>
        {data.reservedBytes > 0 && (
          <p className="text-brand-rose">{formatBytes(data.reservedBytes)} reserved</p>
        )}
      </div>

      {(isWarning || isCritical) && (
        <div
          className={
            isCritical
              ? "flex items-start gap-1.5 rounded-md bg-red-500/15 px-2 py-1.5 text-[11px] text-red-200"
              : "flex items-start gap-1.5 rounded-md bg-amber-400/15 px-2 py-1.5 text-[11px] text-amber-200"
          }
        >
          <AlertTriangle className="mt-0.5 h-3 w-3 shrink-0" />
          <span>
            {isCritical
              ? "Storage limit nearly full."
              : "Approaching your storage limit."}
          </span>
        </div>
      )}
    </div>
  );
}
