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
import { formatBytes } from "@/lib/format";
import { ADMIN_QUERY_KEY, fetchAdminStorage } from "./api";
import { MetricCard } from "./AdminPrimitives";

export default function AdminStoragePage() {
  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "storage"],
    queryFn: fetchAdminStorage,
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

  const s = data.summary;
  const buckets = [
    { name: "Active", bytes: s.activeBytes },
    { name: "Historical", bytes: s.historicalBytes },
    { name: "Recycle Bin", bytes: s.recycleBinBytes },
    { name: "Pending Cleanup", bytes: s.pendingCleanupBytes },
    { name: "Reserved", bytes: s.reservedBytes },
  ];

  return (
    <div className="space-y-6">
      <div className="rounded-lg border border-border bg-secondary/40 px-4 py-2.5 text-xs text-muted-foreground">
        Metrics below represent <strong className="text-foreground">logical accounted storage</strong> in PostgreSQL.
        Physical disk capacity is <strong className="text-foreground">unavailable</strong> from the S3 adapter and is never inferred from allocated user quotas.
      </div>

      <div className="grid grid-cols-1 gap-4 sm:grid-cols-2 lg:grid-cols-4">
        <MetricCard label="Active files" value={s.totalActiveFiles.toLocaleString()} sub={`${s.totalSoftDeletedFiles} in recycle bin`} />
        <MetricCard label="Retained versions" value={s.totalRetainedVersions.toLocaleString()} sub="ACTIVE + SUPERSEDED" />
        <MetricCard label="Logical used" value={formatBytes(s.totalLogicalUsedBytes)} sub={`Allocated quota: ${formatBytes(s.totalAllocatedQuotaBytes)}`} />
        <MetricCard label="Pending cleanup" value={formatBytes(s.pendingCleanupBytes)} sub={`Recycle bin: ${formatBytes(s.recycleBinBytes)}`} />
      </div>

      <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4">
          <h2 className="text-sm font-semibold text-foreground">Quota bucket distribution</h2>
          {s.totalLogicalUsedBytes === 0 ? (
            <div className="h-64 flex items-center justify-center rounded-lg border border-dashed border-border text-xs text-muted-foreground">
              No storage bytes currently allocated.
            </div>
          ) : (
            <div className="h-64 w-full">
              <ResponsiveContainer width="100%" height="100%">
                <BarChart data={buckets} margin={{ top: 8, right: 8, left: -8, bottom: 0 }}>
                  <CartesianGrid strokeDasharray="3 3" stroke="var(--border)" />
                  <XAxis dataKey="name" tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <YAxis tickFormatter={(v: number) => formatBytes(v)} tick={{ fontSize: 11, fill: "var(--muted-foreground)" }} />
                  <Tooltip formatter={(value) => formatBytes(Number(value ?? 0))} contentStyle={{ backgroundColor: "var(--card)", borderColor: "var(--border)", borderRadius: "0.5rem", fontSize: "12px" }} />
                  <Bar dataKey="bytes" name="Bytes" fill="var(--chart-primary)" stroke="var(--chart-tertiary)" strokeWidth={0.5} radius={[4, 4, 0, 0]} />
                </BarChart>
              </ResponsiveContainer>
            </div>
          )}
        </section>

        <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-4">
          <h2 className="text-sm font-semibold text-foreground">Distribution by file category</h2>
          {data.byCategory.length === 0 ? (
            <div className="h-64 flex items-center justify-center rounded-lg border border-dashed border-border text-xs text-muted-foreground">
              No retained file versions exist yet.
            </div>
          ) : (
            <div className="overflow-x-auto">
              <table className="w-full text-left border-collapse text-xs">
                <thead>
                  <tr className="border-b border-border text-muted-foreground">
                    <th className="py-2 pr-4">Category</th>
                    <th className="py-2 pr-4">MIME</th>
                    <th className="py-2 pr-4 text-right">Versions</th>
                    <th className="py-2 text-right">Bytes</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-border">
                  {data.byCategory.map((row) => (
                    <tr key={row.contentType}>
                      <td className="py-2.5 pr-4 font-medium text-foreground">{row.category}</td>
                      <td className="py-2.5 pr-4 font-mono text-muted-foreground truncate max-w-[180px]">{row.contentType}</td>
                      <td className="py-2.5 pr-4 text-right font-mono tabular-nums text-foreground">{row.versionCount}</td>
                      <td className="py-2.5 text-right font-mono tabular-nums text-foreground">{formatBytes(row.totalBytes)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      </div>
    </div>
  );
}
