import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Bell, CheckCheck, ChevronLeft, ChevronRight } from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import {
  fetchNotificationPreferences,
  fetchNotifications,
  markAllNotificationsRead,
  markNotificationRead,
  NOTIFICATIONS_QUERY_KEY,
  updateNotificationPreferences,
  type SecuritySeverity,
} from "./api";

function severityVariant(sev: SecuritySeverity): "secondary" | "warning" | "destructive" {
  if (sev === "HIGH" || sev === "CRITICAL") return "destructive";
  if (sev === "MEDIUM") return "warning";
  return "secondary";
}

export function NotificationsPage() {
  const [page, setPage] = useState(1);
  const [unreadOnly, setUnreadOnly] = useState(false);
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...NOTIFICATIONS_QUERY_KEY, "list", page, unreadOnly],
    queryFn: () => fetchNotifications({ page, size: 15, unreadOnly }),
    staleTime: 20_000,
  });

  const prefsQuery = useQuery({
    queryKey: [...NOTIFICATIONS_QUERY_KEY, "prefs"],
    queryFn: fetchNotificationPreferences,
  });

  const refreshAll = async () => {
    await queryClient.invalidateQueries({ queryKey: NOTIFICATIONS_QUERY_KEY });
  };

  const handleMarkRead = async (id: string) => {
    await markNotificationRead(id);
    await refreshAll();
  };

  const handleMarkAll = async () => {
    await markAllNotificationsRead();
    toast.success("All notifications marked as read.");
    await refreshAll();
  };

  const togglePref = async (key: "quotaEmailEnabled" | "suspiciousActivityEmailEnabled", next: boolean) => {
    if (!prefsQuery.data) return;
    await updateNotificationPreferences({
      quotaEmailEnabled: key === "quotaEmailEnabled" ? next : prefsQuery.data.quotaEmailEnabled,
      suspiciousActivityEmailEnabled:
        key === "suspiciousActivityEmailEnabled" ? next : prefsQuery.data.suspiciousActivityEmailEnabled,
    });
    await queryClient.invalidateQueries({ queryKey: [...NOTIFICATIONS_QUERY_KEY, "prefs"] });
    toast.success("Notification preferences saved.");
  };

  return (
    <div className="mx-auto max-w-4xl space-y-6">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div>
          <h1 className="text-[28px] font-semibold tracking-[-0.03em] text-foreground">Notifications</h1>
          <p className="mt-1 text-sm text-muted-foreground">
            Account activity, security alerts, and storage quota updates.
          </p>
        </div>
        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant={unreadOnly ? "default" : "outline"}
            size="sm"
            onClick={() => {
              setUnreadOnly((v) => !v);
              setPage(1);
            }}
          >
            {unreadOnly ? "Showing unread" : "Filter unread"}
          </Button>
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={!data || data.unreadCount === 0}
            onClick={() => void handleMarkAll()}
          >
            <CheckCheck className="h-3.5 w-3.5" />
            Mark all read
          </Button>
        </div>
      </div>

      {isLoading ? (
        <div className="space-y-2">
          <Skeleton className="h-16 rounded-xl" />
          <Skeleton className="h-16 rounded-xl" />
          <Skeleton className="h-16 rounded-xl" />
        </div>
      ) : isError || !data ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
          <p className="text-sm text-destructive">{toApiClientError(error).message}</p>
          <Button variant="outline" size="sm" className="mt-3" onClick={() => void refetch()}>
            Retry
          </Button>
        </div>
      ) : data.items.length === 0 ? (
        <div className="rounded-xl border border-border bg-card p-10 text-center space-y-2">
          <Bell className="mx-auto h-6 w-6 text-muted-foreground" />
          <p className="text-sm font-medium text-foreground">No notifications to display</p>
          <p className="text-xs text-muted-foreground">
            Security alerts, sign-ins, and quota warnings will appear here.
          </p>
        </div>
      ) : (
        <div className="rounded-xl border border-border bg-card shadow-subtle divide-y divide-border overflow-hidden">
          {data.items.map((n) => (
            <div
              key={n.notificationId}
              className={`flex flex-col gap-2 p-4 sm:flex-row sm:items-center sm:justify-between ${
                !n.read ? "bg-primary/5" : ""
              }`}
            >
              <div className="space-y-1 min-w-0">
                <div className="flex flex-wrap items-center gap-2">
                  <span className="text-sm font-medium text-foreground">{n.title}</span>
                  <Badge variant={severityVariant(n.severity)} className="text-[10px]">
                    {n.severity}
                  </Badge>
                  {!n.read && <span className="h-2 w-2 rounded-full bg-primary" aria-label="Unread" />}
                </div>
                <p className="text-xs text-muted-foreground">{n.message}</p>
                <p className="font-mono text-[11px] text-muted-foreground tabular-nums">
                  {formatDateTime(n.createdAt)}
                </p>
              </div>
              <div className="flex items-center gap-2 shrink-0">
                {n.actionRoute && (
                  <Button type="button" variant="ghost" size="sm" onClick={() => navigate(n.actionRoute!)}>
                    Open
                  </Button>
                )}
                {!n.read && (
                  <Button type="button" variant="outline" size="sm" onClick={() => void handleMarkRead(n.notificationId)}>
                    Mark read
                  </Button>
                )}
              </div>
            </div>
          ))}
        </div>
      )}

      {data && data.totalPages > 1 && (
        <div className="flex items-center justify-end gap-2">
          <Button variant="outline" size="icon-sm" disabled={page <= 1} onClick={() => setPage((p) => p - 1)}>
            <ChevronLeft className="h-4 w-4" />
          </Button>
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {page} / {data.totalPages}
          </span>
          <Button variant="outline" size="icon-sm" disabled={page >= data.totalPages} onClick={() => setPage((p) => p + 1)}>
            <ChevronRight className="h-4 w-4" />
          </Button>
        </div>
      )}

      {/* Email notification preferences */}
      {prefsQuery.data && (
        <section className="rounded-xl border border-border bg-card p-5 shadow-subtle space-y-3">
          <h2 className="text-sm font-semibold text-foreground">Email notification preferences</h2>
          <p className="text-xs text-muted-foreground">
            Essential account-security alerts (password resets, malware detections, repeated failed 2FA)
            are mandatory and cannot be disabled.
          </p>
          <div className="space-y-2.5 text-xs">
            <label className="flex items-center gap-2.5 cursor-pointer">
              <input
                type="checkbox"
                checked={prefsQuery.data.suspiciousActivityEmailEnabled}
                onChange={(e) => void togglePref("suspiciousActivityEmailEnabled", e.target.checked)}
                className="h-4 w-4 rounded border-input accent-primary"
              />
              <span className="text-foreground">Suspicious activity alerts (failed login spikes, sharing/download spikes)</span>
            </label>
            <label className="flex items-center gap-2.5 cursor-pointer">
              <input
                type="checkbox"
                checked={prefsQuery.data.quotaEmailEnabled}
                onChange={(e) => void togglePref("quotaEmailEnabled", e.target.checked)}
                className="h-4 w-4 rounded border-input accent-primary"
              />
              <span className="text-foreground">Storage quota threshold emails (80%, 90%, 100%)</span>
            </label>
          </div>
        </section>
      )}
    </div>
  );
}
