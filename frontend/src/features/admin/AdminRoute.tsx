import { Navigate, Outlet } from "react-router-dom";
import { ShieldAlert } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useAuth } from "@/features/auth/AuthContext";

/**
 * Client-side convenience guard only — backend RBAC enforces ROLE_ADMIN on all /api/v1/admin/**.
 */
export function AdminRoute() {
  const { user, status } = useAuth();

  if (status === "unauthenticated") {
    return <Navigate to="/login" replace />;
  }

  if (user?.role !== "ADMIN") {
    return (
      <div className="mx-auto max-w-md rounded-2xl border border-border bg-card p-8 text-center shadow-xs my-12">
        <span className="mx-auto inline-flex h-11 w-11 items-center justify-center rounded-xl bg-destructive/10 text-destructive">
          <ShieldAlert className="h-5 w-5" />
        </span>
        <h1 className="mt-4 text-base font-semibold text-foreground">Administrator access required</h1>
        <p className="mt-1.5 text-sm text-muted-foreground">
          Your account does not have permission to view administrative analytics.
        </p>
        <Button asChild variant="outline" className="mt-5">
          <a href="/">Return to My Files</a>
        </Button>
      </div>
    );
  }

  return <Outlet />;
}
