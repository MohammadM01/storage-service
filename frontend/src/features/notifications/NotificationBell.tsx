import { useState } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Bell, CheckCheck } from "lucide-react";
import { EmptyVaultIllustration } from "@/components/EmptyVaultIllustration";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@/components/ui/dropdown-menu";
import { formatDateTime } from "@/lib/format";
import { useWorkspaceBootstrap } from "@/features/workspace/WorkspaceBootstrapContext";
import {
  fetchNotifications,
  fetchUnreadCount,
  markAllNotificationsRead,
  markNotificationRead,
  NOTIFICATIONS_QUERY_KEY,
  type SecuritySeverity,
} from "./api";

function severityVariant(sev: SecuritySeverity): "secondary" | "warning" | "coral" {
  if (sev === "HIGH" || sev === "CRITICAL") return "coral";
  if (sev === "MEDIUM") return "warning";
  return "secondary";
}

export function NotificationBell() {
  const [open, setOpen] = useState(false);
  const navigate = useNavigate();
  const queryClient = useQueryClient();

  const bootstrap = useWorkspaceBootstrap();
  const { data: unreadCount = 0 } = useQuery({
    queryKey: [...NOTIFICATIONS_QUERY_KEY, "unread-count"],
    queryFn: fetchUnreadCount,
    enabled: bootstrap.settled,
    staleTime: 60_000,
    refetchInterval: false,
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
          className="relative text-muted-foreground hover:text-foreground"
        >
          <Bell className="h-[18px] w-[18px]" strokeWidth={1.75} />
          {unreadCount > 0 && (
            <span
              data-testid="notification-unread-badge"
              className="absolute -right-0.5 -top-0.5 flex h-4 min-w-4 items-center justify-center rounded-full bg-brand-coral px-1 font-mono text-[10px] font-bold leading-none text-[#09090B] tabular-nums ring-2 ring-background"
            >
              {unreadCount > 99 ? "99+" : unreadCount}
            </span>
          )}
        </Button>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-[348px] max-w-[calc(100vw-2rem)] p-0">
        <div className="flex items-center justify-between px-4 py-3">
          <div className="flex items-center gap-2">
            <span className="font-display text-[13px] font-semibold text-foreground">Notifications</span>
            {unreadCount > 0 && (
              <Badge variant="coral" className="px-1.5 py-0 font-mono text-[10px] tabular-nums">
                {unreadCount} new
              </Badge>
            )}
          </div>
          {unreadCount > 0 && (
            <button
              type="button"
              onClick={() => void handleMarkAll()}
              className="inline-flex items-center gap-1 text-[11.5px] font-medium text-brand-turquoise-deep hover:underline cursor-pointer"
            >
              <CheckCheck className="h-3.5 w-3.5" />
              Mark all read
            </button>
          )}
        </div>
        <DropdownMenuSeparator className="my-0" />
        <div className="max-h-80 overflow-y-auto divide-y divide-border">
          {listQuery.isLoading ? (
            <p className="p-6 text-center text-xs text-muted-foreground">Loading…</p>
          ) : !listQuery.data || listQuery.data.items.length === 0 ? (
            <div className="flex flex-col items-center justify-center px-4 py-7 text-center">
              <EmptyVaultIllustration variant="notifications" className="h-18 w-28 mb-1.5" />
              <p className="text-[12.5px] font-medium text-foreground">All caught up</p>
              <p className="mt-0.5 text-[11.5px] text-muted-foreground">
                No new security or account alerts.
              </p>
            </div>
          ) : (
            listQuery.data.items.map((n) => (
              <button
                key={n.notificationId}
                type="button"
                onClick={() => void handleItemClick(n.notificationId, n.actionRoute, n.read)}
                className={`relative w-full px-4 py-3 text-left transition-colors hover:bg-muted/70 cursor-pointer ${
                  !n.read ? "bg-accent/50" : ""
                }`}
              >
                {!n.read && (
                  <span
                    aria-hidden="true"
                    className="absolute left-1.5 top-4 h-1.5 w-1.5 rounded-full bg-brand-coral"
                  />
                )}
                <div className="flex items-center justify-between gap-2">
                  <span className="truncate text-[12.5px] font-medium text-foreground">{n.title}</span>
                  <Badge variant={severityVariant(n.severity)} className="text-[9.5px] shrink-0">
                    {n.severity}
                  </Badge>
                </div>
                <p className="mt-0.5 line-clamp-2 text-[11.5px] leading-relaxed text-muted-foreground">
                  {n.message}
                </p>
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
            className="w-full text-xs text-brand-turquoise-deep hover:text-brand-turquoise-deep"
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
