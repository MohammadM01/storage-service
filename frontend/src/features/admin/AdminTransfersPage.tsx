import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Bar,
  BarChart,
  CartesianGrid,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime, formatRelativeDate } from "@/lib/format";
import { ADMIN_QUERY_KEY, fetchAdminTransfers } from "./api";
import { MetricCard, RangeSelector, type AdminDateFilter } from "./AdminPrimitives";

export default function AdminTransfersPage() {
  const [dateFilter, setDateFilter] = useState<AdminDateFilter>({ range: "7d" });

  const queryParams =
    dateFilter.range === "custom" && dateFilter.from && dateFilter.to
      ? { from: dateFilter.from, to: dateFilter.to, limit: 40 }
      : { range: dateFilter.range === "custom" ? "7d" : dateFilter.range, limit: 40 };

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "transfers", queryParams],
    queryFn: () => fetchAdminTransfers(queryParams),
    refetchInterval: 60_000,
  });

  if (isLoading) {
    return <Skeleton className="h-80 rounded-xl" />;
  }

  if (isError || !data) {
    return (
      <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
        <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
        <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
          Retry
        </Button>
      </div>
    );
  }

  const t = data.summary;

  return (
    <div className="space-y-6">
      <RangeSelector value={dateFilter} onChange={setDateFilter} timezone={data.window.timezone} />

      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <MetricCard label="Incoming bytes" value={formatBytes(t.incomingBytes)} sub={`${t.uploadsSucceeded} succeeded · ${t.uploadsFailed} failed`} />
        <MetricCard label="Outgoing bytes" value={formatBytes(t.outgoingBytes)} sub={`${t.downloadsCompleted} streamed · ${t.downloadsFailed} failed`} />
        <MetricCard label="Avg upload time" value={t.averageUploadDurationMs !== null ? `${Math.round(t.averageUploadDurationMs)} ms` : "—"} sub="Server-measured" />
        <MetricCard label="Success rate" value={t.successRatePercent !== null ? `${t.successRatePercent.toFixed(1)}%` : "—"} sub={t.collectionStartedAt ? `Since ${formatDateTime(t.collectionStartedAt)}` : undefined} />
      </div>

      <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4">
        <h2 className="text-sm font-semibold text-foreground">Daily incoming vs outgoing bytes (UTC)</h2>
        {data.dailyTransfers.length === 0 ? (
          <div className="h-64 flex items-center justify-center rounded-lg border border-dashed border-border text-xs text-muted-foreground">
            No transfer records exist in this period.
          </div>
        ) : (
          <div className="h-64 w-full">
            <ResponsiveContainer width="100%" height="100%">
              <BarChart data={data.dailyTransfers} margin={{ top: 8, right: 8, left: -4, bottom: 0 }}>
                <CartesianGrid strokeDasharray="3 3" stroke="var(--border)" />
                <XAxis dataKey="date" tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                <YAxis tickFormatter={(v: number) => formatBytes(v)} tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                <Tooltip formatter={(value) => formatBytes(Number(value ?? 0))} contentStyle={{ backgroundColor: "var(--card)", borderColor: "var(--border)", borderRadius: "0.5rem", fontSize: "12px" }} />
                <Bar dataKey="incomingBytes" name="Incoming" fill="var(--chart-primary)" stroke="var(--chart-tertiary)" strokeWidth={0.5} radius={[4, 4, 0, 0]} />
                <Bar dataKey="outgoingBytes" name="Outgoing" fill="var(--chart-secondary)" stroke="var(--chart-primary)" strokeWidth={0.5} radius={[4, 4, 0, 0]} />
              </BarChart>
            </ResponsiveContainer>
          </div>
        )}
      </section>

      <section className="overflow-hidden rounded-xl border border-border bg-card shadow-xs">
        <div className="border-b border-border px-5 py-3.5">
          <h2 className="text-sm font-semibold text-foreground">Recent transfers &amp; events</h2>
        </div>
        {data.recentTransfers.length === 0 ? (
          <p className="px-5 py-8 text-center text-sm text-muted-foreground">No events recorded in this period.</p>
        ) : (
          <>
          {/* Mobile stacked cards */}
          <div className="divide-y divide-border md:hidden">
            {data.recentTransfers.map((ev) => (
              <div key={`m-${ev.eventId}`} className="p-4 space-y-1.5 text-xs">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="font-medium text-foreground">
                    {ev.eventType}
                    {ev.errorCode && <span className="ml-2 font-mono text-destructive">{ev.errorCode}</span>}
                  </span>
                  <span className="text-muted-foreground whitespace-nowrap" title={formatDateTime(ev.occurredAt)}>
                    {formatRelativeDate(ev.occurredAt)}
                  </span>
                </div>
                <p className="break-all text-muted-foreground">{ev.userEmail}</p>
                {ev.displayName && <p className="break-words text-foreground">{ev.displayName}</p>}
                <div className="flex flex-wrap gap-x-3 font-mono tabular-nums text-[11px] text-muted-foreground">
                  <span>{ev.bytesTransferred !== null ? formatBytes(ev.bytesTransferred) : "—"}</span>
                  {ev.durationMs !== null && <span>{ev.durationMs} ms</span>}
                </div>
              </div>
            ))}
          </div>
          <div className="hidden md:block overflow-x-auto">
            <table className="w-full text-left border-collapse text-xs">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-muted-foreground">
                  <th className="px-5 py-2.5">Event</th>
                  <th className="px-4 py-2.5">User</th>
                  <th className="px-4 py-2.5">File</th>
                  <th className="px-4 py-2.5 text-right">Bytes</th>
                  <th className="hidden sm:table-cell px-4 py-2.5 text-right">Duration</th>
                  <th className="px-4 py-2.5 text-right">Time</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border">
                {data.recentTransfers.map((ev) => (
                  <tr key={ev.eventId}>
                    <td className="px-5 py-2.5 font-medium text-foreground whitespace-nowrap">
                      {ev.eventType}
                      {ev.errorCode && <span className="ml-2 font-mono text-destructive">{ev.errorCode}</span>}
                    </td>
                    <td className="px-4 py-2.5 text-muted-foreground truncate max-w-[180px]">{ev.userEmail}</td>
                    <td className="px-4 py-2.5 text-muted-foreground truncate max-w-[180px]">{ev.displayName ?? "—"}</td>
                    <td className="px-4 py-2.5 text-right font-mono tabular-nums text-muted-foreground">
                      {ev.bytesTransferred !== null ? formatBytes(ev.bytesTransferred) : "—"}
                    </td>
                    <td className="hidden sm:table-cell px-4 py-2.5 text-right font-mono tabular-nums text-muted-foreground">
                      {ev.durationMs !== null ? `${ev.durationMs} ms` : "—"}
                    </td>
                    <td className="px-4 py-2.5 text-right text-muted-foreground whitespace-nowrap" title={formatDateTime(ev.occurredAt)}>
                      {formatRelativeDate(ev.occurredAt)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          </>
        )}
      </section>
    </div>
  );
}
