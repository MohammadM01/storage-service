import { useEffect, useState, type FormEvent } from "react";
import { Link, useLocation } from "react-router-dom";
import { CheckCircle2, Eye, EyeOff, Loader2, Mail, RotateCcw } from "lucide-react";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { toApiClientError } from "@/lib/errors";
import { confirmAccountRecovery, requestAccountRecovery } from "./api";

function extractHashToken(): string | null {
  const hash = window.location.hash || "";
  const match = hash.match(/token=([^&]+)/);
  return match ? decodeURIComponent(match[1]) : null;
}

export function RecoverAccountPage() {
  const location = useLocation();
  const [token, setToken] = useState<string | null>(() => extractHashToken());
  const [seenHash, setSeenHash] = useState(location.hash);

  // Request mode state
  const [email, setEmail] = useState("");
  const [requestSent, setRequestSent] = useState(false);

  // Confirm mode state
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [otpCode, setOtpCode] = useState("");
  const [recoveryCode, setRecoveryCode] = useState("");
  const [useRecoveryCode, setUseRecoveryCode] = useState(false);
  const [recovered, setRecovered] = useState(false);
  const [expiredError, setExpiredError] = useState(false);

  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  // React-recommended render-time sync when hash fragment changes on the same route.
  if (location.hash !== seenHash) {
    setSeenHash(location.hash);
    if (location.hash && location.hash.includes("token=")) {
      const next = extractHashToken();
      if (next) {
        setToken(next);
        setExpiredError(false);
        setErrorMessage(null);
      }
    }
  }

  // Immediately clear token fragment from address bar so it is not leaked in referrer/history.
  useEffect(() => {
    if (window.location.hash && window.location.hash.includes("token=")) {
      window.history.replaceState(null, "", window.location.pathname);
    }
  }, [location.hash]);

  const handleRequest = async (e: FormEvent) => {
    e.preventDefault();
    setErrorMessage(null);
    if (!email.trim()) {
      setErrorMessage("Enter your account email address.");
      return;
    }
    setSubmitting(true);
    try {
      await requestAccountRecovery(email.trim());
      setRequestSent(true);
    } catch (err) {
      setErrorMessage(toApiClientError(err).message);
    } finally {
      setSubmitting(false);
    }
  };

  const handleConfirm = async (e: FormEvent) => {
    e.preventDefault();
    setErrorMessage(null);
    if (!token) {
      setExpiredError(true);
      return;
    }
    if (password.length < 12) {
      setErrorMessage("Choose a password of at least 12 characters.");
      return;
    }
    if (password !== confirmPassword) {
      setErrorMessage("Passwords do not match.");
      return;
    }
    setSubmitting(true);
    try {
      await confirmAccountRecovery({
        token,
        password,
        otpCode: useRecoveryCode ? undefined : otpCode.trim() || undefined,
        recoveryCode: useRecoveryCode ? recoveryCode.trim() || undefined : undefined,
      });
      setToken(null);
      setRecovered(true);
    } catch (err) {
      const apiErr = toApiClientError(err);
      if (apiErr.errorCode === "INVALID_RECOVERY_TOKEN" || apiErr.errorCode === "RECOVERY_WINDOW_EXPIRED") {
        setExpiredError(true);
      }
      setErrorMessage(apiErr.message);
    } finally {
      setSubmitting(false);
    }
  };

  if (recovered) {
    return (
      <AuthLayout
        title="Account recovered"
        subtitle="Your OBSTRIX account has been reactivated."
      >
        <div className="space-y-4 text-center">
          <div className="mx-auto flex h-14 w-14 items-center justify-center rounded-2xl border border-border bg-secondary/70">
            <CheckCircle2 className="h-7 w-7 text-primary" />
          </div>
          <p className="text-sm text-muted-foreground">
            Your files, versions, and quota remain intact. Previously revoked sessions and sharing
            links were not restored. Sign in with your new password (and 2FA if enabled).
          </p>
          <Button asChild className="w-full">
            <Link to="/login">Return to sign in</Link>
          </Button>
        </div>
      </AuthLayout>
    );
  }

  if (token) {
    return (
      <AuthLayout
        title="Recover your account"
        subtitle="Set a new password to complete recovery before your 7-day deadline."
      >
        {expiredError ? (
          <div className="space-y-4 text-center">
            <p className="text-sm text-destructive">
              {errorMessage || "This recovery link is invalid, expired, or has already been used."}
            </p>
            <Button
              type="button"
              variant="outline"
              className="w-full"
              onClick={() => {
                setToken(null);
                setExpiredError(false);
                setErrorMessage(null);
              }}
            >
              Request a new recovery link
            </Button>
          </div>
        ) : (
          <form onSubmit={(e) => void handleConfirm(e)} className="space-y-4" noValidate>
            {errorMessage && (
              <div
                role="alert"
                className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-sm text-destructive"
              >
                {errorMessage}
              </div>
            )}

            <div className="space-y-1.5">
              <Label htmlFor="recover-password">New password</Label>
              <div className="relative">
                <Input
                  id="recover-password"
                  type={showPassword ? "text" : "password"}
                  autoComplete="new-password"
                  placeholder="At least 12 characters"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={submitting}
                  className="pr-10"
                  required
                />
                <button
                  type="button"
                  onClick={() => setShowPassword((p) => !p)}
                  aria-label={showPassword ? "Hide password" : "Show password"}
                  className="absolute right-2.5 top-1/2 -translate-y-1/2 rounded p-1 text-muted-foreground hover:text-foreground cursor-pointer"
                >
                  {showPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
                </button>
              </div>
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="recover-confirm-password">Confirm new password</Label>
              <Input
                id="recover-confirm-password"
                type={showPassword ? "text" : "password"}
                autoComplete="new-password"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                disabled={submitting}
                required
              />
            </div>

            <div className="space-y-1.5">
              <div className="flex items-center justify-between">
                <Label htmlFor="recover-mfa">
                  {useRecoveryCode ? "2FA recovery code (if enabled)" : "2FA authenticator code (if enabled)"}
                </Label>
                <button
                  type="button"
                  onClick={() => {
                    setUseRecoveryCode((v) => !v);
                    setOtpCode("");
                    setRecoveryCode("");
                  }}
                  className="text-[11px] font-medium text-primary hover:underline cursor-pointer"
                >
                  {useRecoveryCode ? "Use 6-digit code" : "Use recovery code"}
                </button>
              </div>
              {useRecoveryCode ? (
                <Input
                  id="recover-mfa"
                  placeholder="Optional if 2FA disabled"
                  value={recoveryCode}
                  onChange={(e) => setRecoveryCode(e.target.value)}
                  disabled={submitting}
                  className="font-mono"
                />
              ) : (
                <Input
                  id="recover-mfa"
                  inputMode="numeric"
                  maxLength={6}
                  placeholder="Optional if 2FA disabled"
                  value={otpCode}
                  onChange={(e) => setOtpCode(e.target.value.replace(/\D/g, ""))}
                  disabled={submitting}
                  className="font-mono tracking-widest"
                />
              )}
            </div>

            <Button type="submit" className="w-full" disabled={submitting}>
              {submitting ? <Loader2 className="h-4 w-4 animate-spin" /> : <RotateCcw className="h-4 w-4" />}
              {submitting ? "Recovering account…" : "Recover account"}
            </Button>
          </form>
        )}

        <p className="mt-6 text-center text-sm text-muted-foreground">
          <Link to="/login" className="font-medium text-primary hover:underline">
            Back to sign in
          </Link>
        </p>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title="Recover a deleted account"
      subtitle="Accounts pending deletion can be restored within their 7-day recovery window."
    >
      {requestSent ? (
        <div className="space-y-4 text-center">
          <div className="mx-auto flex h-14 w-14 items-center justify-center rounded-2xl border border-border bg-secondary/70">
            <Mail className="h-7 w-7 text-primary" />
          </div>
          <p className="text-sm text-muted-foreground">
            If an eligible account pending deletion matches that email address, a recovery link
            has been sent.
          </p>
          <Button asChild variant="outline" className="w-full">
            <Link to="/login">Return to sign in</Link>
          </Button>
        </div>
      ) : (
        <form onSubmit={(e) => void handleRequest(e)} className="space-y-4" noValidate>
          {errorMessage && (
            <div
              role="alert"
              className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-sm text-destructive"
            >
              {errorMessage}
            </div>
          )}
          <div className="space-y-1.5">
            <Label htmlFor="recover-email">Account email address</Label>
            <Input
              id="recover-email"
              type="email"
              autoComplete="email"
              placeholder="you@company.com"
              value={email}
              onChange={(e) => setEmail(e.target.value)}
              disabled={submitting}
              required
            />
          </div>
          <Button type="submit" className="w-full" disabled={submitting}>
            {submitting ? <Loader2 className="h-4 w-4 animate-spin" /> : <Mail className="h-4 w-4" />}
            {submitting ? "Sending recovery link…" : "Send recovery link"}
          </Button>
        </form>
      )}
      <p className="mt-6 text-center text-sm text-muted-foreground">
        <Link to="/login" className="font-medium text-primary hover:underline">
          Back to sign in
        </Link>
      </p>
    </AuthLayout>
  );
}
