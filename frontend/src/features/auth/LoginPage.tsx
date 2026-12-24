import { useState, type FormEvent } from "react";
import { Link, Navigate, useLocation, useNavigate } from "react-router-dom";
import { ArrowLeft, Eye, EyeOff, KeyRound, Loader2, ShieldCheck } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { ApiClientError, toApiClientError } from "@/lib/errors";
import { useAuth } from "./AuthContext";

export function LoginPage() {
  const { login, completeMfaLogin, status, user } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const from = (location.state as { from?: string } | null)?.from ?? "/";
  const registeredEmail = (location.state as { email?: string } | null)?.email ?? "";

  const [email, setEmail] = useState(registeredEmail);
  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  // Server-bound 5-minute MFA login challenge state (in-memory only — never stored in Web Storage).
  const [challengeId, setChallengeId] = useState<string | null>(null);
  const [useRecovery, setUseRecovery] = useState(false);
  const [otpCode, setOtpCode] = useState("");
  const [recoveryCode, setRecoveryCode] = useState("");

  if (status === "authenticated") {
    if (!user?.emailVerified) {
      return <Navigate to="/check-email" replace />;
    }
    if (user?.approvalStatus === "PENDING_APPROVAL") {
      return <Navigate to="/pending-approval" replace />;
    }
    return <Navigate to={from} replace />;
  }

  const routeAfterAuth = (signedInEmail: string, emailVerified: boolean, approvalStatus: string) => {
    if (!emailVerified) {
      toast.info("Please verify your email address to continue.");
      navigate("/check-email", { replace: true, state: { email: signedInEmail } });
    } else if (approvalStatus === "PENDING_APPROVAL") {
      toast.info("Your account is still under administrator review.");
      navigate("/pending-approval", { replace: true });
    } else {
      toast.success("Signed in to OBSTRIX");
      navigate(from, { replace: true });
    }
  };

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    setErrorMessage(null);

    const trimmedEmail = email.trim();
    if (!trimmedEmail || !password) {
      setErrorMessage("Please enter both your email address and password.");
      return;
    }

    setSubmitting(true);
    try {
      const outcome = await login({ email: trimmedEmail, password });
      if (outcome.kind === "mfa_required") {
        setPassword("");
        setChallengeId(outcome.challengeId);
        setOtpCode("");
        setRecoveryCode("");
        setUseRecovery(false);
        return;
      }
      routeAfterAuth(outcome.user.email, outcome.user.emailVerified, outcome.user.approvalStatus);
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      if (apiErr.errorCode === "ACCOUNT_REJECTED") {
        setErrorMessage(
          "Your registration request was not approved by an administrator. Access to OBSTRIX is denied."
        );
      } else if (apiErr.errorCode === "ACCOUNT_SUSPENDED") {
        setErrorMessage(
          "Your account has been suspended by an administrator. Access is currently restricted."
        );
      } else if (apiErr.fieldErrors.length > 0) {
        setErrorMessage(apiErr.fieldErrors[0].message);
      } else {
        setErrorMessage(apiErr.message);
      }
    } finally {
      setSubmitting(false);
    }
  };

  const handleMfaSubmit = async (event: FormEvent) => {
    event.preventDefault();
    if (!challengeId) return;
    setErrorMessage(null);

    if (!useRecovery && !/^[0-9]{6}$/.test(otpCode.trim())) {
      setErrorMessage("Enter a valid 6-digit authenticator code.");
      return;
    }
    if (useRecovery && recoveryCode.trim().length < 16) {
      setErrorMessage("Enter a valid recovery code (XXXX-XXXX-XXXX-XXXX).");
      return;
    }

    setSubmitting(true);
    try {
      const signedIn = await completeMfaLogin({
        challengeId,
        otpCode: useRecovery ? undefined : otpCode.trim(),
        recoveryCode: useRecovery ? recoveryCode.trim() : undefined,
      });
      setChallengeId(null);
      routeAfterAuth(signedIn.email, signedIn.emailVerified, signedIn.approvalStatus);
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      setErrorMessage(apiErr.message);
      if (
        apiErr.errorCode === "INVALID_MFA_CHALLENGE" ||
        apiErr.errorCode === "MFA_CHALLENGE_LOCKED"
      ) {
        setChallengeId(null);
        setOtpCode("");
        setRecoveryCode("");
      }
    } finally {
      setSubmitting(false);
    }
  };

  if (challengeId) {
    return (
      <AuthLayout
        title="Two-factor verification"
        subtitle={
          useRecovery
            ? "Enter one of your single-use OBSTRIX recovery codes."
            : "Enter the 6-digit code from your authenticator app."
        }
      >
        <div className="space-y-5">
          <div className="mx-auto flex h-16 w-16 items-center justify-center rounded-2xl border border-border bg-secondary/70 shadow-subtle">
            {useRecovery ? (
              <KeyRound className="h-8 w-8 text-primary" aria-hidden="true" />
            ) : (
              <ShieldCheck className="h-8 w-8 text-primary" aria-hidden="true" />
            )}
          </div>

          <form onSubmit={(e) => void handleMfaSubmit(e)} className="space-y-4" noValidate>
            {errorMessage && (
              <div
                role="alert"
                className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-sm text-destructive"
              >
                {errorMessage}
              </div>
            )}

            {useRecovery ? (
              <div className="space-y-1.5">
                <Label htmlFor="mfa-recovery-code">Recovery code</Label>
                <Input
                  id="mfa-recovery-code"
                  type="text"
                  autoComplete="one-time-code"
                  placeholder="XXXX-XXXX-XXXX-XXXX"
                  value={recoveryCode}
                  onChange={(e) => setRecoveryCode(e.target.value)}
                  disabled={submitting}
                  className="font-mono tracking-wider uppercase"
                  required
                />
              </div>
            ) : (
              <div className="space-y-1.5">
                <Label htmlFor="mfa-otp-code">6-digit authenticator code</Label>
                <Input
                  id="mfa-otp-code"
                  type="text"
                  inputMode="numeric"
                  autoComplete="one-time-code"
                  maxLength={6}
                  placeholder="000000"
                  value={otpCode}
                  onChange={(e) => setOtpCode(e.target.value.replace(/\D/g, "").slice(0, 6))}
                  disabled={submitting}
                  className="text-center font-mono text-lg tracking-[0.35em]"
                  required
                />
              </div>
            )}

            <p className="text-center text-[11px] text-muted-foreground">
              This sign-in challenge expires after 5 minutes (maximum 5 attempts).
            </p>

            <Button type="submit" className="w-full" disabled={submitting}>
              {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
              {submitting ? "Verifying…" : "Verify and sign in"}
            </Button>
          </form>

          <div className="flex flex-col gap-2">
            <Button
              type="button"
              variant="outline"
              className="w-full"
              disabled={submitting}
              onClick={() => {
                setErrorMessage(null);
                setUseRecovery((prev) => !prev);
                setOtpCode("");
                setRecoveryCode("");
              }}
            >
              {useRecovery ? "Use authenticator app code" : "Use a recovery code instead"}
            </Button>

            <Button
              type="button"
              variant="ghost"
              className="w-full"
              disabled={submitting}
              onClick={() => {
                setChallengeId(null);
                setErrorMessage(null);
                setOtpCode("");
                setRecoveryCode("");
              }}
            >
              <ArrowLeft className="h-4 w-4" />
              Back to sign in
            </Button>
          </div>
        </div>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title="Sign in to OBSTRIX"
      subtitle="Access your private files and cloud storage workspace."
    >
      <form onSubmit={handleSubmit} className="space-y-4" noValidate>
        {errorMessage && (
          <div
            role="alert"
            className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-sm text-destructive"
          >
            {errorMessage}
          </div>
        )}

        <div className="space-y-1.5">
          <Label htmlFor="login-email">Email address</Label>
          <Input
            id="login-email"
            type="email"
            autoComplete="email"
            placeholder="you@company.com"
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            disabled={submitting}
            required
          />
        </div>

        <div className="space-y-1.5">
          <div className="flex items-center justify-between gap-2">
            <Label htmlFor="login-password">Password</Label>
            <Link to="/forgot-password" className="text-xs font-medium text-brand-turquoise-deep hover:underline">
              Forgot password?
            </Link>
          </div>
          <div className="relative">
            <Input
              id="login-password"
              type={showPassword ? "text" : "password"}
              autoComplete="current-password"
              placeholder="Enter your password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              disabled={submitting}
              className="pr-10"
              required
            />
            <button
              type="button"
              onClick={() => setShowPassword((prev) => !prev)}
              aria-label={showPassword ? "Hide password" : "Show password"}
              className="absolute right-2.5 top-1/2 -translate-y-1/2 rounded p-1 text-muted-foreground hover:text-foreground focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring cursor-pointer"
            >
              {showPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
            </button>
          </div>
        </div>

        <Button type="submit" className="w-full" disabled={submitting}>
          {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
          {submitting ? "Signing in…" : "Sign in"}
        </Button>

        <div className="relative py-1">
          <div className="absolute inset-0 flex items-center" aria-hidden="true">
            <span className="w-full border-t border-border" />
          </div>
          <div className="relative flex justify-center text-[11px] uppercase tracking-wider">
            <span className="bg-background px-2 text-muted-foreground">or</span>
          </div>
        </div>

        <Button
          type="button"
          variant="outline"
          className="w-full"
          disabled={submitting}
          asChild
        >
          <Link to="/demo">Try without an account</Link>
        </Button>
        <p className="text-center text-xs text-muted-foreground">
          Explore OBSTRIX with 10 MB of free demo space.
        </p>
      </form>

      <p className="mt-6 text-center text-sm text-muted-foreground">
        Don&apos;t have an account?{" "}
        <Link to="/register" className="font-medium text-brand-turquoise-deep hover:underline">
          Create one
        </Link>
      </p>
      <p className="mt-2 text-center text-xs text-muted-foreground">
        Unverified email?{" "}
        <Link to="/check-email" className="font-medium text-brand-turquoise-deep hover:underline whitespace-nowrap">
          Resend verification
        </Link>
      </p>
      <p className="mt-1.5 text-center text-xs text-muted-foreground">
        Deleted your account recently?{" "}
        <Link to="/recover-account" className="font-medium text-brand-turquoise-deep hover:underline">
          Recover Account
        </Link>
      </p>
    </AuthLayout>
  );
}
