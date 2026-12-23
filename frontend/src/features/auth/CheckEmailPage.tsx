import { useEffect, useState, type FormEvent } from "react";
import { Navigate, useLocation, useNavigate } from "react-router-dom";
import { AlertTriangle, CheckCircle2, Loader2, LogIn, Mail, RefreshCw, Send } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { ApiClientError, toApiClientError } from "@/lib/errors";
import { resendVerificationEmail } from "./api";
import { useAuth } from "./AuthContext";

const DEFAULT_COOLDOWN_SECONDS = 60;
const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

interface CheckEmailState {
  email?: string;
  justRegistered?: boolean;
  verificationEmailSent?: boolean;
}

export function CheckEmailPage() {
  const { user, status, refreshUser, logout } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const state = (location.state as CheckEmailState | null) ?? null;

  const isAuthenticated = status === "authenticated";
  const initialEmail = user?.email ?? state?.email ?? "";

  const [emailInput, setEmailInput] = useState(initialEmail);
  const [cooldown, setCooldown] = useState(
    state?.justRegistered && state?.verificationEmailSent !== false ? DEFAULT_COOLDOWN_SECONDS : 0
  );
  const [resending, setResending] = useState(false);
  const [checking, setChecking] = useState(false);
  const [returning, setReturning] = useState(false);
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [deliveryFailed, setDeliveryFailed] = useState(state?.verificationEmailSent === false);

  useEffect(() => {
    if (cooldown <= 0) return;
    const timer = window.setInterval(() => {
      setCooldown((prev) => (prev <= 1 ? 0 : prev - 1));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [cooldown]);

  if (isAuthenticated && user?.emailVerified) {
    if (user.approvalStatus === "PENDING_APPROVAL") {
      return <Navigate to="/pending-approval" replace />;
    }
    return <Navigate to="/" replace />;
  }

  const displayEmail = user?.email ?? (state?.email || null);

  const handleResend = async (e?: FormEvent) => {
    e?.preventDefault();
    if (cooldown > 0 || resending) return;

    const targetEmail = isAuthenticated ? undefined : emailInput.trim();
    if (!isAuthenticated && (!targetEmail || !EMAIL_RE.test(targetEmail))) {
      setStatusMessage("Enter a valid email address to request a verification link.");
      return;
    }

    setResending(true);
    setStatusMessage(null);
    try {
      const res = await resendVerificationEmail(targetEmail);
      setDeliveryFailed(false);
      if (res.alreadyVerified) {
        toast.success("Your email address is already verified.");
        if (isAuthenticated) {
          const updated = await refreshUser();
          navigate(updated?.approvalStatus === "PENDING_APPROVAL" ? "/pending-approval" : "/", {
            replace: true,
          });
        } else {
          navigate("/login", { replace: true });
        }
        return;
      }
      const nextCooldown = res.cooldownSeconds > 0 ? res.cooldownSeconds : DEFAULT_COOLDOWN_SECONDS;
      setCooldown(nextCooldown);
      setStatusMessage(res.message);
      toast.success(isAuthenticated ? "Verification email sent." : "Request received.");
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      if (apiErr.status === 429 && apiErr.retryAfterSeconds && apiErr.retryAfterSeconds > 0) {
        setCooldown(apiErr.retryAfterSeconds);
      }
      if (apiErr.errorCode === "EMAIL_DELIVERY_UNAVAILABLE") {
        setDeliveryFailed(true);
      }
      setStatusMessage(apiErr.message);
      toast.error(apiErr.message);
    } finally {
      setResending(false);
    }
  };

  const handleCheckStatus = async () => {
    if (!isAuthenticated) {
      navigate("/login", { state: displayEmail ? { email: displayEmail } : undefined });
      return;
    }
    setChecking(true);
    setStatusMessage(null);
    try {
      const updated = await refreshUser();
      if (!updated) {
        navigate("/login", { replace: true });
        return;
      }
      if (updated.emailVerified) {
        toast.success("Email verified!");
        navigate(updated.approvalStatus === "PENDING_APPROVAL" ? "/pending-approval" : "/", {
          replace: true,
        });
      } else {
        setStatusMessage("Your email address has not been verified yet.");
        toast.info("Still awaiting verification.");
      }
    } catch (err) {
      const apiErr = toApiClientError(err);
      setStatusMessage(apiErr.message);
      toast.error(apiErr.message);
    } finally {
      setChecking(false);
    }
  };

  const handleReturn = async () => {
    setReturning(true);
    try {
      if (isAuthenticated) {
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
      title="Check your email"
      subtitle="Confirm ownership of your email address before accessing OBSTRIX storage."
    >
      <div className="space-y-5">
        <div className="mx-auto flex h-20 w-20 items-center justify-center rounded-2xl border border-border bg-secondary/70 shadow-subtle">
          <Mail className="h-9 w-9 text-primary" aria-hidden="true" />
        </div>

        {deliveryFailed ? (
          <div className="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning/10 px-3.5 py-3 text-xs text-foreground">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" />
            <div className="space-y-1">
              <p className="font-medium">Verification email could not be sent</p>
              <p className="text-muted-foreground leading-relaxed">
                Your account was created, but our mail service was temporarily unavailable. Use the
                resend button below to try again.
              </p>
            </div>
          </div>
        ) : (
          <div className="flex items-start gap-2.5 rounded-xl border border-border bg-secondary/50 px-3.5 py-3 text-xs text-foreground">
            <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
            <div className="space-y-1">
              <p className="font-medium">
                {displayEmail
                  ? `Verification link sent to ${displayEmail}`
                  : "Verification link instructions"}
              </p>
              <p className="text-muted-foreground leading-relaxed">
                Open the link in your inbox (expires in 30 minutes) and click confirm to complete
                verification. Storage remains locked until your email is verified.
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

        <form onSubmit={(e) => void handleResend(e)} className="space-y-3" noValidate>
          {!isAuthenticated && (
            <div className="space-y-1.5">
              <Label htmlFor="resend-email">Email address</Label>
              <Input
                id="resend-email"
                type="email"
                autoComplete="email"
                placeholder="you@company.com"
                value={emailInput}
                onChange={(e) => setEmailInput(e.target.value)}
                disabled={resending}
                required
              />
            </div>
          )}

          <Button
            type="submit"
            className="w-full"
            disabled={resending || cooldown > 0 || checking || returning}
          >
            {resending ? <Loader2 className="h-4 w-4 animate-spin" /> : <Send className="h-4 w-4" />}
            {resending
              ? "Sending…"
              : cooldown > 0
                ? `Resend verification (${cooldown}s)`
                : "Resend verification email"}
          </Button>
        </form>

        <div className="space-y-2.5">
          {isAuthenticated && (
            <Button
              type="button"
              variant="outline"
              className="w-full"
              onClick={() => void handleCheckStatus()}
              disabled={checking || resending || returning}
            >
              {checking ? (
                <Loader2 className="h-4 w-4 animate-spin" />
              ) : (
                <RefreshCw className="h-4 w-4" />
              )}
              {checking ? "Checking…" : "I have verified my email"}
            </Button>
          )}

          <Button
            type="button"
            variant="ghost"
            className="w-full"
            onClick={() => void handleReturn()}
            disabled={checking || resending || returning}
          >
            {returning ? <Loader2 className="h-4 w-4 animate-spin" /> : <LogIn className="h-4 w-4" />}
            Return to sign in
          </Button>
        </div>
      </div>
    </AuthLayout>
  );
}
