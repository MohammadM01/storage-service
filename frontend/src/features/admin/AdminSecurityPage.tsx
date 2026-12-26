import { useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Bar, BarChart, CartesianGrid, ResponsiveContainer, Tooltip, XAxis, YAxis } from "recharts";
import { ChevronLeft, ChevronRight, Loader2, RefreshCw, ShieldAlert } from "lucide-react";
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
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Skeleton } from "@/components/ui/skeleton";
import {
  ADMIN_SECURITY_KEY,
  fetchAdminSecurityEvents,
  fetchAdminSecuritySummary,
  updateSecurityIncident,
  type IncidentStatus,
  type SecurityEventAdminItem,
} from "@/features/notifications/api";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import { MetricCard } from "./AdminPrimitives";

export default function AdminSecurityPage() {
  const queryClient = useQueryClient();
  const [trendDays, setTrendDays] = useState<7 | 30>(7);
  const [severity, setSeverity] = useState("ALL");
  const [status, setStatus] = useState("ALL");
  const [search, setSearch] = useState("");
  const [page, setPage] = useState(1);

  const [selected, setSelected] = useState<SecurityEventAdminItem | null>(null);
  const [nextStatus, setNextStatus] = useState<IncidentStatus>("INVESTIGATING");
  const [notes, setNotes] = useState("");
  const [saving, setSaving] = useState(false);

  const summaryQuery = useQuery({
    queryKey: [...ADMIN_SECURITY_KEY, "summary"],
    queryFn: fetchAdminSecuritySummary,
    staleTime: 30_000,
  });

  const eventsQuery = useQuery({
    queryKey: [...ADMIN_SECURITY_KEY, "events", severity, status, search, page],
    queryFn: () =>
      fetchAdminSecurityEvents({
        severity: severity === "ALL" ? undefined : severity,
        status: status === "ALL" ? undefined : status,
        q: search.trim() || undefined,
        page,
        size: 15,
      }),
    staleTime: 20_000,
  });

  const openIncident = (ev: SecurityEventAdminItem) => {
    setSelected(ev);
    setNextStatus(ev.incidentStatus);
    setNotes(ev.internalNotes ?? "");
  };

  const handleSaveIncident = async (e: FormEvent) => {
    e.preventDefault();
    if (!selected) return;
    setSaving(true);
    try {
      await updateSecurityIncident(selected.eventId, {
        incidentStatus: nextStatus,
        internalNotes: notes.trim() || undefined,
      });
      toast.success("Incident updated and logged to admin audit history.");
      setSelected(null);
      await queryClient.invalidateQueries({ queryKey: ADMIN_SECURITY_KEY });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setSaving(false);
    }
  };

  if (summaryQuery.isLoading) {
    return <Skeleton className="h-72 rounded-xl" />;
  }

  if (summaryQuery.isError || !summaryQuery.data) {
    return (
      <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
        <p className="text-sm text-destructive">{toApiClientError(summaryQuery.error).message}</p>
        <Button variant="outline" size="sm" className="mt-3" onClick={() => void summaryQuery.refetch()}>
          Retry
        </Button>
      </div>
    );
  }

  const s = summaryQuery.data;
  const trendData = trendDays === 7 ? s.trend7d : s.trend30d;

  return (
    <div className="space-y-6">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div className="flex items-center gap-2">
          <ShieldAlert className="h-5 w-5 text-primary" />
          <h2 className="text-lg font-semibold text-foreground">Security Monitoring &amp; Incidents</h2>
        </div>
        <Button
          variant="outline"
          size="sm"
          onClick={() => void queryClient.invalidateQueries({ queryKey: ADMIN_SECURITY_KEY })}
        >
          <RefreshCw className="h-3.5 w-3.5" />
          Refresh
        </Button>
      </div>

      <div className="grid grid-cols-2 gap-3 md:grid-cols-4 xl:grid-cols-7">
        <MetricCard label="Events (24h)" value={String(s.eventsLast24h)} />
        <MetricCard label="Failed logins" value={String(s.failedLoginsLast24h)} />
        <MetricCard label="Failed MFA" value={String(s.failedMfaLast24h)} />
        <MetricCard label="Rate-limit spikes" value={String(s.rateLimitViolationsLast24h)} />
        <MetricCard label="Malware (24h)" value={String(s.malwareDetectionsLast24h)} />
        <MetricCard label="Open incidents" value={String(s.openIncidents)} />
        <MetricCard label="High / Critical" value={String(s.highOrCriticalOpen)} />
      </div>

      {/* Real PostgreSQL trend chart */}
      <section className="rounded-xl border border-border bg-card p-5 shadow-xs space-y-3">
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-semibold text-foreground">Security event trend</h3>
          <div className="flex gap-1">
            <Button size="sm" variant={trendDays === 7 ? "default" : "outline"} onClick={() => setTrendDays(7)}>
              7 days
            </Button>
            <Button size="sm" variant={trendDays === 30 ? "default" : "outline"} onClick={() => setTrendDays(30)}>
              30 days
            </Button>
          </div>
        </div>
        {trendData.length === 0 ? (
          <p className="py-8 text-center text-xs text-muted-foreground">No security events recorded in this period.</p>
        ) : (
          <div className="h-52 w-full">
            <ResponsiveContainer width="100%" height="100%">
              <BarChart data={trendData}>
                <CartesianGrid strokeDasharray="3 3" opacity={0.2} />
                <XAxis dataKey="date" tick={{ fontSize: 11 }} />
                <YAxis allowDecimals={false} tick={{ fontSize: 11 }} />
                <Tooltip />
                <Bar dataKey="totalEvents" name="Total events" fill="var(--chart-primary)" radius={[6, 6, 0, 0]} maxBarSize={48} />
                <Bar dataKey="highOrCritical" name="High / Critical" fill="var(--chart-tertiary)" radius={[6, 6, 0, 0]} maxBarSize={48} />
              </BarChart>
            </ResponsiveContainer>
          </div>
        )}
      </section>

      {/* Filters + paginated incidents table */}
      <section className="space-y-3">
        <div className="flex flex-wrap items-center gap-2">
          <Input
            placeholder="Search account email…"
            value={search}
            onChange={(e) => {
              setSearch(e.target.value);
              setPage(1);
            }}
            className="max-w-xs h-9 text-xs"
          />
          <select
            aria-label="Filter severity"
            value={severity}
            onChange={(e) => {
              setSeverity(e.target.value);
              setPage(1);
            }}
            className="h-9 rounded-md border border-input bg-background px-2.5 text-xs text-foreground"
          >
            <option value="ALL">All severities</option>
            <option value="INFO">Info</option>
            <option value="LOW">Low</option>
            <option value="MEDIUM">Medium</option>
            <option value="HIGH">High</option>
            <option value="CRITICAL">Critical</option>
          </select>
          <select
            aria-label="Filter status"
            value={status}
            onChange={(e) => {
              setStatus(e.target.value);
              setPage(1);
            }}
            className="h-9 rounded-md border border-input bg-background px-2.5 text-xs text-foreground"
          >
            <option value="ALL">All statuses</option>
            <option value="OPEN">Open</option>
            <option value="INVESTIGATING">Investigating</option>
            <option value="RESOLVED">Resolved</option>
            <option value="FALSE_POSITIVE">False positive</option>
          </select>
        </div>

        {/* Mobile stacked cards */}
        <div className="divide-y divide-border rounded-xl border border-border bg-card shadow-xs md:hidden">
          {eventsQuery.isLoading ? (
            <p className="px-4 py-6 text-center text-xs text-muted-foreground">Loading events…</p>
          ) : !eventsQuery.data || eventsQuery.data.items.length === 0 ? (
            <p className="px-4 py-8 text-center text-xs text-muted-foreground">No matching security events found.</p>
          ) : (
            eventsQuery.data.items.map((ev) => (
              <div key={`m-${ev.eventId}`} className="p-4 space-y-2 text-xs">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex flex-wrap items-center gap-1.5">
                    <Badge
                      variant={ev.severity === "HIGH" || ev.severity === "CRITICAL" ? "destructive" : ev.severity === "MEDIUM" ? "warning" : "secondary"}
                      className="text-[10px]"
                    >
                      {ev.severity}
                    </Badge>
                    <Badge variant="outline" className="text-[10px]">{ev.incidentStatus}</Badge>
                  </div>
                  <span className="font-mono text-[11px] text-muted-foreground tabular-nums">
                    ×{ev.occurrenceCount}
                  </span>
                </div>
                <p className="break-words font-medium text-foreground">{ev.eventType}</p>
                <p className="break-words text-[11px] text-muted-foreground">{ev.description}</p>
                <div className="flex flex-wrap items-center justify-between gap-2 pt-1">
                  <div className="min-w-0 text-[11px] text-muted-foreground">
                    <p className="break-all font-mono">{ev.affectedEmail ?? "—"}</p>
                    <p className="font-mono tabular-nums">{formatDateTime(ev.lastSeenAt)}</p>
                  </div>
                  <Button size="sm" variant="outline" className="h-9 shrink-0" onClick={() => openIncident(ev)}>
                    Inspect
                  </Button>
                </div>
              </div>
            ))
          )}
        </div>

        <div className="hidden md:block overflow-x-auto rounded-xl border border-border bg-card shadow-xs">
          <table className="w-full text-left text-xs">
            <thead className="border-b border-border bg-muted/40 text-muted-foreground">
              <tr>
                <th className="px-4 py-2.5 font-medium">Severity</th>
                <th className="px-4 py-2.5 font-medium">Event</th>
                <th className="px-4 py-2.5 font-medium">Account</th>
                <th className="px-4 py-2.5 font-medium">Status</th>
                <th className="px-4 py-2.5 font-medium">Count</th>
                <th className="px-4 py-2.5 font-medium">Last seen</th>
                <th className="px-4 py-2.5 font-medium text-right">Action</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {eventsQuery.isLoading ? (
                <tr>
                  <td colSpan={7} className="px-4 py-6 text-center text-muted-foreground">Loading events…</td>
                </tr>
              ) : !eventsQuery.data || eventsQuery.data.items.length === 0 ? (
                <tr>
                  <td colSpan={7} className="px-4 py-8 text-center text-muted-foreground">
                    No matching security events found.
                  </td>
                </tr>
              ) : (
                eventsQuery.data.items.map((ev) => (
                  <tr key={ev.eventId} className="hover:bg-muted/30">
                    <td className="px-4 py-2.5">
                      <Badge
                        variant={ev.severity === "HIGH" || ev.severity === "CRITICAL" ? "destructive" : ev.severity === "MEDIUM" ? "warning" : "secondary"}
                        className="text-[10px]"
                      >
                        {ev.severity}
                      </Badge>
                    </td>
                    <td className="px-4 py-2.5">
                      <p className="font-medium text-foreground">{ev.eventType}</p>
                      <p className="max-w-md truncate text-[11px] text-muted-foreground">{ev.description}</p>
                    </td>
                    <td className="px-4 py-2.5 font-mono text-[11px] text-muted-foreground">
                      {ev.affectedEmail ?? "—"}
                    </td>
                    <td className="px-4 py-2.5">
                      <Badge variant="outline" className="text-[10px]">{ev.incidentStatus}</Badge>
                    </td>
                    <td className="px-4 py-2.5 font-mono tabular-nums">{ev.occurrenceCount}</td>
                    <td className="px-4 py-2.5 font-mono text-[11px] text-muted-foreground tabular-nums">
                      {formatDateTime(ev.lastSeenAt)}
                    </td>
                    <td className="px-4 py-2.5 text-right">
                      <Button size="sm" variant="outline" onClick={() => openIncident(ev)}>
                        Inspect
                      </Button>
                    </td>
                  </tr>
                ))
              )}
            </tbody>
          </table>
        </div>

        {eventsQuery.data && eventsQuery.data.totalPages > 1 && (
          <div className="flex items-center justify-end gap-2">
            <Button size="icon-sm" variant="outline" disabled={page <= 1} onClick={() => setPage((p) => p - 1)}>
              <ChevronLeft className="h-4 w-4" />
            </Button>
            <span className="font-mono text-xs text-muted-foreground tabular-nums">
              {page} / {eventsQuery.data.totalPages}
            </span>
            <Button size="icon-sm" variant="outline" disabled={page >= eventsQuery.data.totalPages} onClick={() => setPage((p) => p + 1)}>
              <ChevronRight className="h-4 w-4" />
            </Button>
          </div>
        )}
      </section>

      <Dialog open={selected !== null} onOpenChange={(o) => !o && setSelected(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>{selected?.eventType}</DialogTitle>
            <DialogDescription>
              {selected?.description} ({selected?.category} · Occurred {selected ? formatDateTime(selected.occurredAt) : ""})
            </DialogDescription>
          </DialogHeader>
          <form onSubmit={(e) => void handleSaveIncident(e)} className="space-y-4">
            <div className="grid grid-cols-2 gap-2 text-xs text-muted-foreground">
              <span>Account: <strong className="text-foreground">{selected?.affectedEmail ?? "N/A"}</strong></span>
              <span>Masked IP: <strong className="font-mono text-foreground">{selected?.maskedIp ?? "N/A"}</strong></span>
              <span>Occurrences: <strong className="font-mono text-foreground">{selected?.occurrenceCount}</strong></span>
              <span>Correlation: <strong className="font-mono text-foreground">{selected?.correlationId ?? "N/A"}</strong></span>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="incident-status">Investigation status</Label>
              <select
                id="incident-status"
                value={nextStatus}
                onChange={(e) => setNextStatus(e.target.value as IncidentStatus)}
                className="h-9 w-full rounded-md border border-input bg-background px-3 text-sm text-foreground"
              >
                <option value="OPEN">OPEN</option>
                <option value="INVESTIGATING">INVESTIGATING</option>
                <option value="RESOLVED">RESOLVED</option>
                <option value="FALSE_POSITIVE">FALSE_POSITIVE</option>
              </select>
            </div>
            <div className="space-y-1.5">
              <Label htmlFor="incident-notes">Internal investigation notes</Label>
              <Input
                id="incident-notes"
                value={notes}
                onChange={(e) => setNotes(e.target.value)}
                maxLength={1000}
                placeholder="Document findings or false-positive rationale…"
              />
            </div>
            <DialogFooter>
              <Button type="button" variant="outline" disabled={saving} onClick={() => setSelected(null)}>
                Cancel
              </Button>
              <Button type="submit" disabled={saving}>
                {saving && <Loader2 className="h-4 w-4 animate-spin" />}
                Save incident
              </Button>
            </DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </div>
  );
}
