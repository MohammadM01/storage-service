import { useEffect, useState, type FormEvent } from "react";
import { Link, useNavigate } from "react-router-dom";
import { CheckCircle2, Eye, EyeOff, KeyRound, Loader2, ShieldAlert } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { ApiClientError, toApiClientError } from "@/lib/errors";
import { confirmPasswordReset } from "./api";
import { useAuth } from "./AuthContext";

type ViewState = "form" | "success" | "invalid";

function extractResetToken(): string {
  const hash = window.location.hash.startsWith("#")
    ? window.location.hash.slice(1)
    : window.location.hash;
  if (hash) {
    const fromHash = new URLSearchParams(hash).get("token")?.trim();
    if (fromHash) return fromHash;
  }
  return new URLSearchParams(window.location.search).get("token")?.trim() ?? "";
}

export function ResetPasswordPage() {
  const navigate = useNavigate();
  const { refreshUser } = useAuth();

  const [token] = useState<string>(() => extractResetToken());
  const [view, setView] = useState<ViewState>(token ? "form" : "invalid");
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [message, setMessage] = useState<string>(
    token
      ? ""
      : "This password reset link is missing its token or is malformed. Request a new link below."
  );

  // Immediately scrub fragment/query token from URL bar and browser history.
  useEffect(() => {
    if (window.location.hash.includes("token=") || window.location.search.includes("token=")) {
      window.history.replaceState({}, "", window.location.pathname);
    }
  }, []);

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!token || submitting) return;

    setErrorMessage(null);
    setFieldErrors({});
    const nextErrors: Record<string, string> = {};
    if (password.length < 12 || password.length > 128) {
      nextErrors.password = "Password must be between 12 and 128 characters.";
    }
    if (password !== confirmPassword) {
      nextErrors.confirmPassword = "Passwords do not match.";
    }
    if (Object.keys(nextErrors).length > 0) {
      setFieldErrors(nextErrors);
      return;
    }

    setSubmitting(true);
    try {
      const res = await confirmPasswordReset(token, password);
      setMessage(res.message);
      setPassword("");
      setConfirmPassword("");
      setView("success");
      // Server revoked all existing sessions — refresh auth state so UI reflects signed-out state.
      await refreshUser().catch(() => {});
      toast.success("Password updated! Please sign in with your new password.");
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      if (apiErr.errorCode === "INVALID_OR_EXPIRED_TOKEN") {
        setMessage(apiErr.message);
        setView("invalid");
      } else if (apiErr.fieldErrors.length > 0) {
        const mapped: Record<string, string> = {};
        for (const fe of apiErr.fieldErrors) mapped[fe.field] = fe.message;
        setFieldErrors(mapped);
      } else {
        setErrorMessage(apiErr.message);
      }
      toast.error(apiErr.message);
    } finally {
      setSubmitting(false);
    }
  };

  if (view === "form") {
    return (
      <AuthLayout
        title="Create a new password"
        subtitle="Choose a strong password for your OBSTRIX account."
      >
        <div className="space-y-5">
          <div className="mx-auto flex h-16 w-16 items-center justify-center rounded-2xl border border-border bg-secondary/70 shadow-subtle">
            <KeyRound className="h-8 w-8 text-primary" aria-hidden="true" />
          </div>

          <p className="rounded-lg border border-border bg-secondary/40 px-3 py-2 text-center text-[11px] leading-relaxed text-muted-foreground">
            Updating your password will sign out all existing sessions across every device.
          </p>

          <form onSubmit={(e) => void handleSubmit(e)} className="space-y-4" noValidate>
            {errorMessage && (
              <div
                role="alert"
                className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-sm text-destructive"
              >
                {errorMessage}
              </div>
            )}

            <div className="space-y-1.5">
              <Label htmlFor="reset-password">New password</Label>
              <div className="relative">
                <Input
                  id="reset-password"
                  type={showPassword ? "text" : "password"}
                  autoComplete="new-password"
                  placeholder="At least 12 characters"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={submitting}
                  aria-invalid={Boolean(fieldErrors.password)}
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
              {fieldErrors.password ? (
                <p className="text-xs text-destructive">{fieldErrors.password}</p>
              ) : (
                <p className="text-xs text-muted-foreground">
                  Use 12–128 characters. Spaces are allowed.
                </p>
              )}
            </div>

            <div className="space-y-1.5">
              <Label htmlFor="reset-confirm">Confirm new password</Label>
              <Input
                id="reset-confirm"
                type={showPassword ? "text" : "password"}
                autoComplete="new-password"
                placeholder="Re-enter your new password"
                value={confirmPassword}
                onChange={(e) => setConfirmPassword(e.target.value)}
                disabled={submitting}
                aria-invalid={Boolean(fieldErrors.confirmPassword)}
                required
              />
              {fieldErrors.confirmPassword && (
                <p className="text-xs text-destructive">{fieldErrors.confirmPassword}</p>
              )}
            </div>

            <Button type="submit" className="w-full" disabled={submitting}>
              {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
              {submitting ? "Updating password…" : "Update password"}
            </Button>
          </form>

          <Button type="button" variant="ghost" className="w-full" asChild>
            <Link to="/login">Cancel and return to sign in</Link>
          </Button>
        </div>
      </AuthLayout>
    );
  }

  if (view === "success") {
    return (
      <AuthLayout
        title="Password updated"
        subtitle="Your password has been changed and all previous sessions were signed out."
      >
        <div className="space-y-5">
          <div className="mx-auto flex h-20 w-20 items-center justify-center rounded-2xl border border-success/30 bg-success/10 shadow-subtle">
            <CheckCircle2 className="h-9 w-9 text-success" aria-hidden="true" />
          </div>

          <div className="rounded-xl border border-border bg-secondary/50 px-4 py-3 text-center text-xs leading-relaxed text-muted-foreground">
            {message}
          </div>

          <Button
            type="button"
            className="w-full"
            onClick={() => navigate("/login", { replace: true })}
          >
            Return to sign in
          </Button>
        </div>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title="Invalid or expired link"
      subtitle="We could not reset your password with this link."
    >
      <div className="space-y-5">
        <div className="mx-auto flex h-20 w-20 items-center justify-center rounded-2xl border border-destructive/30 bg-destructive/10 shadow-subtle">
          <ShieldAlert className="h-9 w-9 text-destructive" aria-hidden="true" />
        </div>

        <div className="rounded-xl border border-border bg-secondary/50 px-4 py-3 text-center text-xs leading-relaxed text-muted-foreground">
          {message ||
            "This password reset link is invalid, has already been used, or has expired. Request a new link to continue."}
        </div>

        <Button type="button" className="w-full" asChild>
          <Link to="/forgot-password">Request a new reset link</Link>
        </Button>

        <Button type="button" variant="outline" className="w-full" asChild>
          <Link to="/login">Return to sign in</Link>
        </Button>
      </div>
    </AuthLayout>
  );
}
