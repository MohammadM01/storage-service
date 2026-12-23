import { Navigate, Outlet, useLocation } from "react-router-dom";
import { ObstrixLogo } from "@/components/ObstrixLogo";
import { useAuth } from "./AuthContext";

export function ProtectedRoute() {
  const { status, user } = useAuth();
  const location = useLocation();

  if (status === "loading") {
    return (
      <div className="flex min-h-screen flex-col items-center justify-center gap-4 bg-background">
        <ObstrixLogo size="lg" />
        <p className="text-sm text-muted-foreground">Checking your session…</p>
      </div>
    );
  }

  if (status === "unauthenticated") {
    return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  }

  if (!user?.emailVerified) {
    return <Navigate to="/check-email" replace />;
  }

  if (user?.approvalStatus === "PENDING_APPROVAL") {
    return <Navigate to="/pending-approval" replace />;
  }

  return <Outlet />;
}
