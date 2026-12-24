import { useEffect, useState, type FormEvent } from "react";
import { Link } from "react-router-dom";
import { CheckCircle2, Loader2, Mail, Send } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { ApiClientError, toApiClientError } from "@/lib/errors";
import { requestPasswordReset } from "./api";

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
const COOLDOWN_SECONDS = 60;

export function ForgotPasswordPage() {
  const [email, setEmail] = useState("");
  const [submitted, setSubmitted] = useState(false);
  const [message, setMessage] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [cooldown, setCooldown] = useState(0);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  useEffect(() => {
    if (cooldown <= 0) return;
    const timer = window.setInterval(() => {
      setCooldown((prev) => (prev <= 1 ? 0 : prev - 1));
    }, 1000);
    return () => window.clearInterval(timer);
  }, [cooldown]);

  const sendRequest = async () => {
    setErrorMessage(null);
    const trimmed = email.trim();
    if (!EMAIL_RE.test(trimmed)) {
      setErrorMessage("Enter a valid email address.");
      return;
    }

    setSubmitting(true);
    try {
      const res = await requestPasswordReset(trimmed);
      setMessage(res.message);
      setSubmitted(true);
      setCooldown(COOLDOWN_SECONDS);
      toast.success("Reset request submitted.");
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      if (apiErr.status === 429 && apiErr.retryAfterSeconds && apiErr.retryAfterSeconds > 0) {
        setCooldown(apiErr.retryAfterSeconds);
      }
      setErrorMessage(apiErr.fieldErrors[0]?.message ?? apiErr.message);
      toast.error(apiErr.message);
    } finally {
      setSubmitting(false);
    }
  };

  const handleSubmit = (e: FormEvent) => {
    e.preventDefault();
    if (cooldown > 0 || submitting) return;
    void sendRequest();
  };

  if (submitted) {
    return (
      <AuthLayout
        title="Check your email"
        subtitle="If your account is eligible, password reset instructions are on the way."
      >
        <div className="space-y-5">
          <div className="mx-auto flex h-20 w-20 items-center justify-center rounded-2xl border border-border bg-secondary/70 shadow-subtle">
            <Mail className="h-9 w-9 text-primary" aria-hidden="true" />
          </div>

          <div className="flex items-start gap-2.5 rounded-xl border border-border bg-secondary/50 px-3.5 py-3 text-xs text-foreground">
            <CheckCircle2 className="mt-0.5 h-4 w-4 shrink-0 text-primary" />
            <div className="space-y-1">
              <p className="font-medium">Reset request received</p>
              <p className="text-muted-foreground leading-relaxed">
                {message ||
                  "If an eligible verified account matches that email address, a password reset link has been sent."}{" "}
                Links expire after 15 minutes.
              </p>
            </div>
          </div>

          {errorMessage && (
            <div
              role="alert"
              className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-center text-xs text-destructive"
            >
              {errorMessage}
            </div>
          )}

          <Button
            type="button"
            className="w-full"
            disabled={submitting || cooldown > 0}
            onClick={() => void sendRequest()}
          >
            {submitting ? <Loader2 className="h-4 w-4 animate-spin" /> : <Send className="h-4 w-4" />}
            {submitting
              ? "Sending…"
              : cooldown > 0
                ? `Resend reset link (${cooldown}s)`
                : "Resend reset link"}
          </Button>

          <Button type="button" variant="outline" className="w-full" asChild>
            <Link to="/login">Return to sign in</Link>
          </Button>
        </div>
      </AuthLayout>
    );
  }

  return (
    <AuthLayout
      title="Forgot your password?"
      subtitle="Enter your registered, verified email address to receive a single-use reset link."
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
          <Label htmlFor="forgot-email">Email address</Label>
          <Input
            id="forgot-email"
            type="email"
            autoComplete="email"
            placeholder="you@company.com"
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            disabled={submitting}
            required
          />
        </div>

        <Button type="submit" className="w-full" disabled={submitting || cooldown > 0}>
          {submitting && <Loader2 className="h-4 w-4 animate-spin" />}
          {submitting ? "Sending…" : "Send reset link"}
        </Button>
      </form>

      <p className="mt-6 text-center text-sm text-muted-foreground">
        Remembered your password?{" "}
        <Link to="/login" className="font-medium text-brand-turquoise-deep hover:underline">
          Back to sign in
        </Link>
      </p>
    </AuthLayout>
  );
}
