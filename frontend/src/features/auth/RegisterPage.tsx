import { useState, type FormEvent } from "react";
import { Link, Navigate, useNavigate } from "react-router-dom";
import { Loader2, Mail, ShieldCheck } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { AuthLayout } from "@/layouts/AuthLayout";
import { ApiClientError, toApiClientError } from "@/lib/errors";
import { useAuth } from "./AuthContext";

const EMAIL_RE = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;

export function RegisterPage() {
  const { register, status } = useAuth();
  const navigate = useNavigate();

  const [email, setEmail] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [emailError, setEmailError] = useState<string | null>(null);

  if (status === "authenticated") {
    return <Navigate to="/" replace />;
  }

  const handleSubmit = async (event: FormEvent) => {
    event.preventDefault();
    setErrorMessage(null);
    setEmailError(null);

    const trimmedEmail = email.trim();
    if (!EMAIL_RE.test(trimmedEmail)) {
      setEmailError("Enter a valid email address.");
      return;
    }

    setSubmitting(true);
    try {
      const created = await register({ email: trimmedEmail });
      if (created.verificationEmailSent) {
        toast.success("Check your email to verify your address and set your password.");
      } else {
        toast.warning("Request recorded, but the verification email could not be sent yet.");
      }
      navigate("/check-email", {
        replace: true,
        state: {
          email: created.email,
          justRegistered: true,
          verificationEmailSent: created.verificationEmailSent,
        },
      });
    } catch (err) {
      const apiErr = err instanceof ApiClientError ? err : toApiClientError(err);
      if (apiErr.fieldErrors.length > 0) {
        setEmailError(apiErr.fieldErrors[0].message);
      } else {
        setErrorMessage(apiErr.message);
      }
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <AuthLayout
      title="Create your OBSTRIX account"
      subtitle="Verify your email address first, then choose your password securely."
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
          <Label htmlFor="register-email">Email address</Label>
          <Input
            id="register-email"
            type="email"
            autoComplete="email"
            placeholder="you@company.com"
            value={email}
            onChange={(e) => setEmail(e.target.value)}
            disabled={submitting}
            aria-invalid={Boolean(emailError)}
            required
          />
          {emailError && <p className="text-xs text-destructive">{emailError}</p>}
        </div>

        <div className="flex items-start gap-2.5 rounded-xl border border-border bg-secondary/50 px-3.5 py-3 text-xs text-muted-foreground">
          <ShieldCheck className="mt-0.5 h-4 w-4 shrink-0 text-primary" aria-hidden="true" />
          <p className="leading-relaxed">
            No password is created until you open the single-use verification link sent to your
            inbox. This prevents others from pre-registering your email with a password you did not
            choose.
          </p>
        </div>

        <Button type="submit" className="w-full" disabled={submitting}>
          {submitting ? <Loader2 className="h-4 w-4 animate-spin" /> : <Mail className="h-4 w-4" />}
          {submitting ? "Sending verification link…" : "Send verification link"}
        </Button>
      </form>

      <p className="mt-6 text-center text-sm text-muted-foreground">
        Already have an account?{" "}
        <Link to="/login" className="font-medium text-brand-turquoise-deep hover:underline">
          Sign in
        </Link>
      </p>
    </AuthLayout>
  );
}
