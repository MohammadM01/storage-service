import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  ArrowDownToLine,
  ArrowUpFromLine,
  FileCheck2,
  HardDrive,
  Users,
} from "lucide-react";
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
import { ADMIN_QUERY_KEY, fetchAdminOverview } from "./api";
import { MetricCard, RangeSelector, StatusBadge, type AdminDateFilter } from "./AdminPrimitives";

export default function AdminOverviewPage() {
  const [dateFilter, setDateFilter] = useState<AdminDateFilter>({ range: "7d" });

  const queryParams =
    dateFilter.range === "custom" && dateFilter.from && dateFilter.to
      ? { from: dateFilter.from, to: dateFilter.to }
      : { range: dateFilter.range === "custom" ? "7d" : dateFilter.range };

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "overview", queryParams],
    queryFn: () => fetchAdminOverview(queryParams),
    refetchInterval: 60_000,
  });

  if (isLoading) {
    return (
      <div className="space-y-6">
        <Skeleton className="h-9 w-56" />
        <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6">
          {Array.from({ length: 6 }).map((_, i) => (
            <Skeleton key={i} className="h-24 rounded-xl" />
          ))}
        </div>
        <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
          <Skeleton className="h-72 rounded-xl" />
          <Skeleton className="h-72 rounded-xl" />
        </div>
      </div>
    );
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

  const successRateLabel =
    data.transfers.successRatePercent !== null
      ? `${data.transfers.successRatePercent.toFixed(1)}%`
      : "—";

  const storageBuckets = [
    { name: "Active", bytes: data.storage.activeBytes },
    { name: "Historical", bytes: data.storage.historicalBytes },
    { name: "Recycle Bin", bytes: data.storage.recycleBinBytes },
    { name: "Pending Cleanup", bytes: data.storage.pendingCleanupBytes },
    { name: "Reserved", bytes: data.storage.reservedBytes },
  ];

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <RangeSelector value={dateFilter} onChange={setDateFilter} timezone={data.window.timezone} />
        <div className="flex items-center gap-2 text-xs text-muted-foreground">
          <span>System:</span>
          <StatusBadge status={data.health.overallStatus} />
          <span className="hidden sm:inline">· Checked {formatRelativeDate(data.health.checkedAt)}</span>
        </div>
      </div>

      {/* KPI Row */}
      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-6">
        <MetricCard
          label="Registered users"
          value={data.users.totalUsers.toLocaleString()}
          sub={`${data.users.activeUsers} active · +${data.users.newRegistrationsInPeriod} in range`}
          icon={<Users className="h-4 w-4 text-muted-foreground" />}
        />
        <MetricCard
          label="Active files"
          value={data.storage.totalActiveFiles.toLocaleString()}
          sub={`${data.storage.totalRetainedVersions} retained versions`}
          icon={<FileCheck2 className="h-4 w-4 text-muted-foreground" />}
        />
        <MetricCard
          label="Logical storage"
          value={formatBytes(data.storage.totalLogicalUsedBytes)}
          sub={`Of ${formatBytes(data.storage.totalAllocatedQuotaBytes)} user quota`}
          icon={<HardDrive className="h-4 w-4 text-primary" />}
        />
        <MetricCard
          label="Uploads succeeded"
          value={data.transfers.uploadsSucceeded.toLocaleString()}
          sub={`${formatBytes(data.transfers.incomingBytes)} · ${data.transfers.uploadsFailed} failed`}
          icon={<ArrowUpFromLine className="h-4 w-4 text-primary" />}
        />
        <MetricCard
          label="Streams completed"
          value={data.transfers.downloadsCompleted.toLocaleString()}
          sub={`${formatBytes(data.transfers.outgoingBytes)} · ${data.transfers.downloadsFailed} failed`}
          icon={<ArrowDownToLine className="h-4 w-4 text-muted-foreground" />}
        />
        <MetricCard
          label="Success rate"
          value={successRateLabel}
          sub={
            data.transfers.successRatePercent === null
              ? "No completed outcomes yet"
              : "Uploads + downloads"
          }
          icon={<Activity className="h-4 w-4 text-muted-foreground" />}
        />
      </div>

      {/* Charts */}
      <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4">
          <div>
            <h2 className="text-sm font-semibold text-foreground">Daily transfer activity</h2>
            <p className="text-xs text-muted-foreground">
              Completed uploads and server-side download streams ({data.window.fromDate} to {data.window.toDate} UTC)
            </p>
          </div>
          {data.dailyTransfers.length === 0 ? (
            <EmptyChart message="No transfer events recorded in this date window." />
          ) : (
            <div className="h-60 w-full">
              <ResponsiveContainer width="100%" height="100%">
                <BarChart data={data.dailyTransfers} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
                  <CartesianGrid strokeDasharray="3 3" stroke="var(--border)" />
                  <XAxis dataKey="date" tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <Tooltip
                    contentStyle={{
                      backgroundColor: "var(--card)",
                      borderColor: "var(--border)",
                      borderRadius: "0.5rem",
                      fontSize: "12px",
                    }}
                  />
                  <Bar dataKey="uploadsSucceeded" name="Uploads OK" fill="var(--chart-primary)" stroke="var(--chart-tertiary)" strokeWidth={0.5} radius={[4, 4, 0, 0]} />
                  <Bar dataKey="downloadsCompleted" name="Downloads OK" fill="var(--chart-secondary)" stroke="var(--chart-primary)" strokeWidth={0.5} radius={[4, 4, 0, 0]} />
                  <Bar dataKey="uploadsFailed" name="Upload Failures" fill="var(--destructive)" radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            </div>
          )}
        </section>

        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4">
          <div>
            <h2 className="text-sm font-semibold text-foreground">Logical storage breakdown</h2>
            <p className="text-xs text-muted-foreground">
              Byte accounting across PostgreSQL quota buckets (physical disk capacity unavailable)
            </p>
          </div>
          {data.storage.totalLogicalUsedBytes === 0 ? (
            <EmptyChart message="No logical storage bytes are currently accounted." />
          ) : (
            <div className="h-60 w-full">
              <ResponsiveContainer width="100%" height="100%">
                <BarChart data={storageBuckets} margin={{ top: 8, right: 8, left: -8, bottom: 0 }}>
                  <CartesianGrid strokeDasharray="3 3" stroke="var(--border)" />
                  <XAxis dataKey="name" tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <YAxis
                    tickFormatter={(v: number) => formatBytes(v)}
                    tick={{ fontSize: 11, fill: "var(--muted-foreground)" }}
                  />
                  <Tooltip
                    formatter={(value) => formatBytes(Number(value ?? 0))}
                    contentStyle={{
                      backgroundColor: "var(--card)",
                      borderColor: "var(--border)",
                      borderRadius: "0.5rem",
                      fontSize: "12px",
                    }}
                  />
                  <Bar dataKey="bytes" name="Logical Bytes" fill="var(--chart-primary)" radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            </div>
          )}
        </section>
      </div>

      {/* Registrations + Health */}
      <div className="grid grid-cols-1 gap-4 lg:grid-cols-3">
        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4 lg:col-span-2">
          <div>
            <h2 className="text-sm font-semibold text-foreground">Account registrations</h2>
            <p className="text-xs text-muted-foreground">
              New accounts created per UTC day ({data.users.newRegistrationsInPeriod} total in range)
            </p>
          </div>
          {data.dailyRegistrations.length === 0 ? (
            <EmptyChart message="No registrations occurred in this date window." height="h-48" />
          ) : (
            <div className="h-48 w-full">
              <ResponsiveContainer width="100%" height="100%">
                <BarChart data={data.dailyRegistrations} margin={{ top: 8, right: 8, left: -16, bottom: 0 }}>
                  <CartesianGrid strokeDasharray="3 3" stroke="var(--border)" />
                  <XAxis dataKey="date" tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <YAxis allowDecimals={false} tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <Tooltip
                    contentStyle={{
                      backgroundColor: "var(--card)",
                      borderColor: "var(--border)",
                      borderRadius: "0.5rem",
                      fontSize: "12px",
                    }}
                  />
                  <Bar dataKey="count" name="Registrations" fill="var(--chart-primary)" radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            </div>
          )}
        </section>

        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-3">
          <h2 className="text-sm font-semibold text-foreground">System health</h2>
          <HealthRow label="API Server" status={data.health.application.status} summary={data.health.application.summary} />
          <HealthRow label="PostgreSQL" status={data.health.database.status} summary={data.health.database.latencyMs !== null ? `${data.health.database.latencyMs} ms` : data.health.database.summary} />
          <HealthRow label="SeaweedFS" status={data.health.objectStorage.status} summary={data.health.objectStorage.latencyMs !== null ? `${data.health.objectStorage.latencyMs} ms` : data.health.objectStorage.summary} />
          <div className="border-t border-border pt-3 text-xs text-muted-foreground space-y-1 tabular-nums">
            <p>Pending cleanup jobs: <span className="font-medium text-foreground">{data.health.jobs.pendingJobs}</span></p>
            <p>Failed jobs: <span className="font-medium text-foreground">{data.health.jobs.failedJobs}</span></p>
            {data.transfers.collectionStartedAt && (
              <p className="pt-1 text-[11px]">
                Tracking since {formatDateTime(data.transfers.collectionStartedAt)}
              </p>
            )}
          </div>
        </section>
      </div>

      {/* Recent genuine activity */}
      <section className="overflow-hidden rounded-xl border border-border bg-card shadow-xs">
        <div className="border-b border-border px-5 py-3.5">
          <h2 className="text-sm font-semibold text-foreground">Recent platform activity</h2>
        </div>
        {data.recentActivity.length === 0 ? (
          <p className="px-5 py-8 text-center text-sm text-muted-foreground">
            No activity recorded in this window.
          </p>
        ) : (
          <div className="overflow-x-auto">
            <table className="w-full text-left border-collapse">
              <thead>
                <tr className="border-b border-border bg-secondary/40 text-xs font-medium text-muted-foreground">
                  <th className="px-5 py-2.5">Event</th>
                  <th className="px-4 py-2.5">Account</th>
                  <th className="px-4 py-2.5">File</th>
                  <th className="hidden sm:table-cell px-4 py-2.5">Bytes</th>
                  <th className="px-4 py-2.5 text-right">Time</th>
                </tr>
              </thead>
              <tbody className="divide-y divide-border text-xs">
                {data.recentActivity.map((ev) => (
                  <tr key={ev.eventId}>
                    <td className="px-5 py-2.5 whitespace-nowrap font-medium text-foreground">
                      {ev.eventType}
                    </td>
                    <td className="px-4 py-2.5 text-muted-foreground truncate max-w-[180px]">
                      {ev.userEmail}
                    </td>
                    <td className="px-4 py-2.5 text-muted-foreground truncate max-w-[180px]">
                      {ev.displayName ?? "—"}
                    </td>
                    <td className="hidden sm:table-cell px-4 py-2.5 font-mono tabular-nums text-muted-foreground">
                      {ev.bytesTransferred !== null ? formatBytes(ev.bytesTransferred) : "—"}
                    </td>
                    <td className="px-4 py-2.5 text-right text-muted-foreground whitespace-nowrap" title={formatDateTime(ev.occurredAt)}>
                      {formatRelativeDate(ev.occurredAt)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
}

function HealthRow({ label, status, summary }: { label: string; status: string; summary: string }) {
  return (
    <div className="flex items-center justify-between gap-2 text-xs">
      <div>
        <p className="font-medium text-foreground">{label}</p>
        <p className="text-[11px] text-muted-foreground">{summary}</p>
      </div>
      <StatusBadge status={status} />
    </div>
  );
}

function EmptyChart({ message, height = "h-60" }: { message: string; height?: string }) {
  return (
    <div className={`${height} flex items-center justify-center rounded-lg border border-dashed border-border text-xs text-muted-foreground text-center px-4`}>
      {message}
    </div>
  );
}
