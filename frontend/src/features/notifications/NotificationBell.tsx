import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Bell, CheckCheck } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { formatDateTime } from "@/lib/format";
import {
  fetchNotifications,
  fetchUnreadCount,
  markAllNotificationsRead,
  markNotificationRead,
  NOTIFICATIONS_QUERY_KEY,
  type SecuritySeverity,
} from "./api";

function severityVariant(sev: SecuritySeverity): "secondary" | "warning" | "destructive" {
  if (sev === "HIGH" || sev === "CRITICAL") return "destructive";
  if (sev === "MEDIUM") return "warning";
  return "secondary";
}

export function NotificationBell() {
  const [open, setOpen] = useState(false);
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const { data: unreadCount = 0 } = useQuery({
    queryKey: [...NOTIFICATIONS_QUERY_KEY, "unread-count"],
    queryFn: fetchUnreadCount,
    staleTime: 60_000,
    refetchInterval: 120_000,
    refetchOnWindowFocus: false,
  });

  const listQuery = useQuery({
    queryKey: [...NOTIFICATIONS_QUERY_KEY, "recent"],
    queryFn: () => fetchNotifications({ page: 1, size: 6 }),
    enabled: open,
    staleTime: 15_000,
  });

  const refresh = async () => {
    await queryClient.invalidateQueries({ queryKey: NOTIFICATIONS_QUERY_KEY });
  };

  const handleItemClick = async (id: string, route: string | null, isRead: boolean) => {
    if (!isRead) {
      await markNotificationRead(id).catch(() => {});
      await refresh();
    }
    setOpen(false);
    if (route && route.startsWith("/")) {
      navigate(route);
    }
  };

  const handleMarkAll = async () => {
    await markAllNotificationsRead().catch(() => {});
    await refresh();
  };

  return (
    <DropdownMenu open={open} onOpenChange={setOpen}>
      <DropdownMenuTrigger asChild>
        <Button
          type="button"
          variant="ghost"
          size="icon-sm"
          aria-label={`Notifications${unreadCount > 0 ? `, ${unreadCount} unread` : ""}`}
          className="relative"
        >
          <Bell className="h-4.5 w-4.5" strokeWidth={1.75} />
          {unreadCount > 0 && (
            <span
              data-testid="notification-unread-badge"
              className="absolute -right-0.5 -top-0.5 flex h-4 min-w-4 items-center justify-center rounded-full bg-destructive px-1 font-mono text-[10px] font-semibold text-destructive-foreground tabular-nums"
            >
              {unreadCount > 99 ? "99+" : unreadCount}
            </span>
          )}
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-[340px] p-0">
        <div className="flex items-center justify-between px-3.5 py-2.5">
          <span className="text-xs font-semibold text-foreground">Notifications</span>
          {unreadCount > 0 && (
            <button
              type="button"
              onClick={() => void handleMarkAll()}
              className="inline-flex items-center gap-1 text-[11px] font-medium text-primary hover:underline cursor-pointer"
            >
              <CheckCheck className="h-3.5 w-3.5" />
              Mark all read
            </button>
          )}
        </div>
        <DropdownMenuSeparator className="my-0" />
        <div className="max-h-80 overflow-y-auto divide-y divide-border">
          {listQuery.isLoading ? (
            <p className="p-4 text-center text-xs text-muted-foreground">Loading…</p>
          ) : !listQuery.data || listQuery.data.items.length === 0 ? (
            <p className="p-6 text-center text-xs text-muted-foreground">You&apos;re all caught up.</p>
          ) : (
            listQuery.data.items.map((n) => (
              <button
                key={n.notificationId}
                type="button"
                onClick={() => void handleItemClick(n.notificationId, n.actionRoute, n.read)}
                className={`w-full px-3.5 py-2.5 text-left transition-colors hover:bg-muted/60 cursor-pointer ${
                  !n.read ? "bg-primary/5" : ""
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <span className="truncate text-xs font-medium text-foreground">{n.title}</span>
                  <Badge variant={severityVariant(n.severity)} className="text-[9px] shrink-0">
                    {n.severity}
                  </Badge>
                </div>
                <p className="mt-0.5 line-clamp-2 text-[11px] text-muted-foreground">{n.message}</p>
                <p className="mt-1 font-mono text-[10px] text-muted-foreground tabular-nums">
                  {formatDateTime(n.createdAt)}
                </p>
              </button>
            ))
          )}
        </div>
        <DropdownMenuSeparator className="my-0" />
        <div className="p-2">
          <Button
            type="button"
            variant="ghost"
            size="sm"
            className="w-full text-xs"
            onClick={() => {
              setOpen(false);
              navigate("/notifications");
            }}
          >
            View all notifications
          </Button>
        </div>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}
