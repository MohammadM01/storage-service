import { useState } from "react";
import { Navigate, useLocation, useNavigate } from "react-router-dom";
import { CheckCircle2, Loader2, LogIn, RefreshCw } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { AuthLayout } from "@/layouts/AuthLayout";
import { toApiClientError } from "@/lib/errors";
import { useAuth } from "./AuthContext";

function PendingReviewIllustration() {
  return (
    <div className="mx-auto flex h-24 w-24 items-center justify-center rounded-2xl border border-border bg-secondary/70 shadow-subtle">
      <svg
        width="56"
        height="56"
        viewBox="0 0 56 56"
        fill="none"
        xmlns="http://www.w3.org/2000/svg"
        aria-hidden="true"
      >
        {/* Layered folded storage cards echoing the OBSTRIX identity */}
        <rect x="10" y="13" width="28" height="22" rx="4" fill="currentColor" className="text-brand-turquoise/35" />
        <rect x="14" y="18" width="28" height="22" rx="4" fill="currentColor" className="text-primary/18 stroke-primary/45" strokeWidth="1.25" />
        <circle cx="38" cy="36" r="10" className="fill-primary" />
        <path
          d="M38 31.5V36L41 37.8"
          stroke="currentColor"
          className="text-primary-foreground"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
        <path
          d="M20 26H32M20 31H26"
          stroke="currentColor"
          className="text-primary"
          strokeWidth="2"
          strokeLinecap="round"
        />
      </svg>
    </div>
  );
}

export function PendingApprovalPage() {
  const { user, status, refreshUser, logout } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const state = (location.state as { email?: string; justRegistered?: boolean } | null) ?? null;

  const [checking, setChecking] = useState(false);
  const [returning, setReturning] = useState(false);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);

  if (status === "authenticated" && !user?.emailVerified) {
    return <Navigate to="/check-email" replace />;
  }

  if (status === "authenticated" && user?.approvalStatus === "APPROVED") {
    return <Navigate to="/" replace />;
  }

  const displayEmail = user?.email ?? state?.email ?? null;

  const handleCheckStatus = async () => {
    if (status !== "authenticated") {
      navigate("/login", {
        state: displayEmail ? { email: displayEmail } : undefined,
      });
      return;
    }

    setChecking(true);
    setStatusMessage(null);
    try {
      const updated = await refreshUser();
      if (!updated) {
        toast.info("Please sign in to check your current account status.");
        navigate("/login", { replace: true });
        return;
      }
      if (updated.approvalStatus === "APPROVED") {
        toast.success("Your account has been approved. Welcome to OBSTRIX!");
        navigate("/", { replace: true });
      } else {
        setStatusMessage("Your account is still awaiting administrator review.");
        toast.info("Still under review.");
      }
    } catch (err) {
      const apiErr = toApiClientError(err);
      setStatusMessage(apiErr.message);
      toast.error(apiErr.message);
    } finally {
      setChecking(false);
    }
  };

  const handleReturnToSignIn = async () => {
    setReturning(true);
    try {
      if (status === "authenticated") {
        await logout();
      }
      navigate("/login", {
        replace: true,
        state: displayEmail ? { email: displayEmail } : undefined,
      });
    } finally {
      setReturning(false);
    }
  };

  return (
    <AuthLayout
      title="Your account is under review"
      subtitle="Your email is verified. An administrator must manually approve your account before you can access OBSTRIX storage."
    >
      <div className="space-y-5">
        <PendingReviewIllustration />

        {(state?.justRegistered || status === "authenticated") && (
          <div className="flex items-start gap-2.5 rounded-xl border border-border bg-secondary/50 px-3.5 py-3 text-xs text-foreground">
            <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
            <div className="space-y-1">
              <p className="font-medium">
                {displayEmail
                  ? `Registration recorded for ${displayEmail}`
                  : "Registration recorded"}
              </p>
              <p className="text-muted-foreground leading-relaxed">
                Storage access remains locked until an administrator reviews and approves your account.
                Please check back using the button below.
              </p>
            </div>
          </div>
        )}

        {statusMessage && (
          <div
            role="status"
            className="rounded-lg border border-border bg-muted/60 px-3.5 py-2.5 text-center text-xs text-muted-foreground"
          >
            {statusMessage}
          </div>
        )}

        <div className="space-y-2.5">
          <Button
            type="button"
            className="w-full"
            onClick={() => void handleCheckStatus()}
            disabled={checking || returning}
          >
            {checking ? (
              <Loader2 className="h-4 w-4 animate-spin" />
            ) : status === "authenticated" ? (
              <RefreshCw className="h-4 w-4" />
            ) : (
              <LogIn className="h-4 w-4" />
            )}
            {checking ? "Checking status…" : "Check approval status"}
          </Button>

          <Button
            type="button"
            variant="outline"
            className="w-full"
            onClick={() => void handleReturnToSignIn()}
            disabled={checking || returning}
          >
            {returning && <Loader2 className="h-4 w-4 animate-spin" />}
            Return to sign in
          </Button>
        </div>

        <p className="text-center text-[11px] leading-relaxed text-muted-foreground">
          Email ownership is verified separately. Manual administrator approval is still required
          before storage access is granted.
        </p>
      </div>
    </AuthLayout>
  );
}
