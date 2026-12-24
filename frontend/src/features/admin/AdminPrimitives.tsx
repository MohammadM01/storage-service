import { useState } from "react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import type { AdminRangePreset } from "./types";

export interface AdminDateFilter {
  range: AdminRangePreset | "custom";
  from?: string;
  to?: string;
}

export function StatusBadge({ status }: { status: string }) {
  if (status === "UP" || status === "ACTIVE" || status === "APPROVED") {
    return <Badge variant="success">{status === "APPROVED" ? "Approved" : status}</Badge>;
  }
  if (status === "PENDING_APPROVAL") {
    return <Badge variant="warning">Pending</Badge>;
  }
  if (status === "SUSPENDED") {
    return <Badge variant="warning">Suspended</Badge>;
  }
  if (status === "REJECTED") {
    return <Badge variant="destructive">Rejected</Badge>;
  }
  if (status === "DEGRADED" || status === "DISABLED" || status === "SOFT_DELETED") {
    return <Badge variant="warning">{status}</Badge>;
  }
  if (status === "DOWN" || status === "FAILED" || status === "PURGED") {
    return <Badge variant="destructive">{status}</Badge>;
  }
  return <Badge variant="secondary">{status}</Badge>;
}

export function RangeSelector({
  value,
  onChange,
  timezone,
}: {
  value: AdminDateFilter;
  onChange: (next: AdminDateFilter) => void;
  timezone?: string;
}) {
  const [draftFrom, setDraftFrom] = useState(value.from ?? "");
  const [draftTo, setDraftTo] = useState(value.to ?? "");

  const options: { value: AdminRangePreset; label: string }[] = [
    { value: "today", label: "Today" },
    { value: "7d", label: "Last 7 days" },
    { value: "30d", label: "Last 30 days" },
  ];

  const applyCustom = () => {
    if (!draftFrom || !draftTo) return;
    onChange({ range: "custom", from: draftFrom, to: draftTo });
  };

  return (
    <div className="flex flex-wrap items-center gap-2">
      <div
        className="inline-flex rounded-lg border border-border bg-card p-0.5"
        role="group"
        aria-label="Date range"
      >
        {options.map((opt) => (
          <button
            key={opt.value}
            type="button"
            onClick={() => onChange({ range: opt.value })}
            className={
              value.range === opt.value
                ? "rounded-md bg-secondary px-2.5 py-1 text-xs font-medium text-foreground cursor-pointer"
                : "rounded-md px-2.5 py-1 text-xs font-medium text-muted-foreground hover:text-foreground cursor-pointer"
            }
          >
            {opt.label}
          </button>
        ))}
      </div>

      <div className="flex items-center gap-1.5">
        <input
          type="date"
          aria-label="Start date (UTC)"
          value={draftFrom}
          onChange={(e) => setDraftFrom(e.target.value)}
          className="h-7 rounded-md border border-input bg-card px-2 text-xs font-mono text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
        />
        <span className="text-xs text-muted-foreground">to</span>
        <input
          type="date"
          aria-label="End date (UTC)"
          value={draftTo}
          onChange={(e) => setDraftTo(e.target.value)}
          className="h-7 rounded-md border border-input bg-card px-2 text-xs font-mono text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
        />
        <Button
          type="button"
          variant="outline"
          size="sm"
          className="h-7 px-2.5 text-xs"
          disabled={!draftFrom || !draftTo}
          onClick={applyCustom}
        >
          Apply
        </Button>
      </div>

      {timezone && (
        <span className="text-[11px] font-mono text-muted-foreground">{timezone}</span>
      )}
    </div>
  );
}

export function MetricCard({
  label,
  value,
  sub,
  icon,
}: {
  label: string;
  value: string;
  sub?: string;
  icon?: React.ReactNode;
}) {
  return (
    <div className="rounded-2xl border border-border bg-card p-4.5 shadow-card space-y-1.5 transition-colors hover:border-border-strong">
      <div className="flex items-center justify-between gap-2">
        <span className="text-[12px] font-medium text-muted-foreground">{label}</span>
        {icon}
      </div>
      <p className="font-display text-[26px] font-semibold leading-tight tracking-[-0.03em] text-foreground tabular-nums">
        {value}
      </p>
      {sub && <p className="text-[11px] text-muted-foreground tabular-nums">{sub}</p>}
    </div>
  );
}
