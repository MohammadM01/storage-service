import { NavLink, Outlet } from "react-router-dom";
import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  BarChart3,
  ClipboardList,
  HardDrive,
  HeartPulse,
  ShieldAlert,
  Users,
} from "lucide-react";
import { cn } from "@/lib/utils";
import { ADMIN_QUERY_KEY, fetchAdminPendingCount } from "./api";

const ADMIN_TABS = [
  { to: "/admin", label: "Overview", icon: BarChart3, end: true },
  { to: "/admin/users", label: "Users", icon: Users, end: false },
  { to: "/admin/storage", label: "Storage", icon: HardDrive, end: false },
  { to: "/admin/transfers", label: "Transfers", icon: Activity, end: false },
  { to: "/admin/audit", label: "Audit History", icon: ClipboardList, end: false },
  { to: "/admin/security", label: "Security", icon: ShieldAlert, end: false },
  { to: "/admin/health", label: "System Health", icon: HeartPulse, end: false },
];

export function AdminLayout() {
  const { data: pendingData } = useQuery({
    queryKey: [...ADMIN_QUERY_KEY, "pending-count"],
    queryFn: fetchAdminPendingCount,
    staleTime: 60_000,
    refetchInterval: 120_000,
    refetchIntervalInBackground: false,
  });
  const pendingCount = pendingData?.pendingCount ?? 0;

  return (
    <div className="space-y-6">
      <div className="space-y-3 border-b border-border pb-4">
        <div>
          <h1 className="text-[28px] font-semibold tracking-[-0.03em] leading-tight text-foreground">
            Administration
          </h1>
          <p className="mt-0.5 text-sm text-muted-foreground">
            User approvals, storage quotas, audit history, and live platform health from PostgreSQL.
          </p>
        </div>

        <nav className="flex flex-wrap gap-1.5" aria-label="Admin sections">
          {ADMIN_TABS.map((tab) => {
            const Icon = tab.icon;
            const showBadge = tab.to === "/admin/users" && pendingCount > 0;
            return (
              <NavLink
                key={tab.to}
                to={tab.to}
                end={tab.end}
                className={({ isActive }) =>
                  cn(
                    "inline-flex items-center gap-2 rounded-lg px-3 py-1.5 text-[12.5px] font-medium transition-colors",
                    isActive
                      ? "bg-primary text-primary-foreground shadow-subtle"
                      : "bg-card border border-border text-muted-foreground hover:bg-muted hover:text-foreground"
                  )
                }
              >
                {({ isActive }) => (
                  <>
                    <Icon className="h-3.5 w-3.5" />
                    <span>{tab.label}</span>
                    {showBadge && (
                      <span
                        aria-label={`${pendingCount} pending approval`}
                        className={cn(
                          "rounded-full px-1.5 py-0.5 font-mono text-[10px] font-bold leading-none tabular-nums",
                          isActive
                            ? "bg-brand-coral text-[#09090B]"
                            : "bg-brand-coral/20 text-brand-coral-deep"
                        )}
                      >
                        {pendingCount}
                      </span>
                    )}
                  </>
                )}
              </NavLink>
            );
          })}
        </nav>
      </div>

      <Outlet />
    </div>
  );
}
