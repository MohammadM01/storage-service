import { useState, type FormEvent } from "react";
import { AlertTriangle, Loader2, Trash2 } from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import { clearCsrfToken } from "@/api/client";
import { useAuth } from "./AuthContext";
import { requestAccountDeletion } from "./api";

interface AccountDangerZoneProps {
  mfaEnabled: boolean;
}

export function AccountDangerZone({ mfaEnabled }: AccountDangerZoneProps) {
  const { logout } = useAuth();
  const [open, setOpen] = useState(false);
  const [password, setPassword] = useState("");
  const [useRecovery, setUseRecovery] = useState(false);
  const [otpCode, setOtpCode] = useState("");
  const [recoveryCode, setRecoveryCode] = useState("");
  const [confirmation, setConfirmation] = useState("");
  const [submitting, setSubmitting] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [scheduledDeadline, setScheduledDeadline] = useState<string | null>(null);

  const resetForm = () => {
    setPassword("");
    setOtpCode("");
    setRecoveryCode("");
    setConfirmation("");
    setErrorMessage(null);
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    setErrorMessage(null);
    if (confirmation.trim() !== "DELETE") {
      setErrorMessage("Type DELETE exactly to confirm.");
      return;
    }
    if (!password) {
      setErrorMessage("Enter your current password.");
      return;
    }
    if (mfaEnabled && !useRecovery && !/^[0-9]{6}$/.test(otpCode.trim())) {
      setErrorMessage("Enter a valid 6-digit authenticator code.");
      return;
    }
    if (mfaEnabled && useRecovery && recoveryCode.trim().length < 16) {
      setErrorMessage("Enter a valid recovery code.");
      return;
    }

    setSubmitting(true);
    try {
      const res = await requestAccountDeletion({
        password,
        otpCode: mfaEnabled && !useRecovery ? otpCode.trim() : undefined,
        recoveryCode: mfaEnabled && useRecovery ? recoveryCode.trim() : undefined,
        confirmation: confirmation.trim(),
      });
      setScheduledDeadline(res.purgeAfter);
      clearCsrfToken();
      toast.success("Account deletion scheduled. You have 7 days to recover your account.");
      setTimeout(() => {
        void logout().catch(() => {
          window.location.href = "/login";
        });
      }, 2500);
    } catch (err) {
      setErrorMessage(toApiClientError(err).message);
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <section className="rounded-xl border border-destructive/40 bg-destructive/5 p-6 shadow-subtle space-y-4">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-start sm:justify-between">
        <div className="space-y-1">
          <div className="flex items-center gap-2 text-destructive">
            <AlertTriangle className="h-4.5 w-4.5 shrink-0" />
            <h2 className="text-sm font-semibold">Danger Zone</h2>
          </div>
          <p className="text-xs text-muted-foreground max-w-2xl leading-relaxed">
            Deleting your account immediately revokes all active sessions, pending 2FA challenges,
            sharing links, and unfinished uploads. Your files, versions, and storage quota are
            preserved for a <strong>7-day recovery window</strong> before permanent deletion begins.
            Previously issued presigned download URLs remain valid only until their short expiry.
          </p>
        </div>
        <Button
          type="button"
          variant="destructive"
          size="sm"
          className="shrink-0"
          onClick={() => {
            resetForm();
            setOpen(true);
          }}
        >
          <Trash2 className="h-3.5 w-3.5" />
          Delete account
        </Button>
      </div>

      <Dialog
        open={open}
        onOpenChange={(next) => {
          if (!submitting && !scheduledDeadline) {
            setOpen(next);
          }
        }}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle className="text-destructive">Delete your OBSTRIX account?</DialogTitle>
            <DialogDescription>
              All sessions and sharing links will be revoked immediately. You can recover your
              account via email within 7 days before permanent storage cleanup begins.
            </DialogDescription>
          </DialogHeader>

          {scheduledDeadline ? (
            <div className="space-y-3 py-2 text-sm">
              <div className="rounded-lg border border-border bg-secondary/50 p-3.5 text-xs space-y-1">
                <p className="font-medium text-foreground">Account deletion scheduled</p>
                <p className="text-muted-foreground">
                  Permanent deletion deadline:{" "}
                  <span className="font-mono font-semibold text-foreground">
                    {formatDateTime(scheduledDeadline)}
                  </span>
                </p>
                <p className="text-muted-foreground">
                  Signing you out now. Use &quot;Recover Account&quot; on the sign-in page if you
                  change your mind before this deadline.
                </p>
              </div>
            </div>
          ) : (
            <form onSubmit={(e) => void handleSubmit(e)} className="space-y-4" noValidate>
              {errorMessage && (
                <div
                  role="alert"
                  className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
                >
                  {errorMessage}
                </div>
              )}

              <div className="space-y-1.5">
                <Label htmlFor="delete-account-password">Current password</Label>
                <Input
                  id="delete-account-password"
                  type="password"
                  autoComplete="current-password"
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                  disabled={submitting}
                  required
                />
              </div>

              {mfaEnabled && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between">
                    <Label htmlFor="delete-account-mfa">
                      {useRecovery ? "Recovery code" : "Authenticator code"}
                    </Label>
                    <button
                      type="button"
                      onClick={() => {
                        setUseRecovery((v) => !v);
                        setOtpCode("");
                        setRecoveryCode("");
                      }}
                      className="text-[11px] font-medium text-primary hover:underline cursor-pointer"
                    >
                      {useRecovery ? "Use 6-digit code" : "Use recovery code"}
                    </button>
                  </div>
                  {useRecovery ? (
                    <Input
                      id="delete-account-mfa"
                      placeholder="XXXX-XXXX-XXXX-XXXX"
                      value={recoveryCode}
                      onChange={(e) => setRecoveryCode(e.target.value)}
                      disabled={submitting}
                      className="font-mono"
                    />
                  ) : (
                    <Input
                      id="delete-account-mfa"
                      inputMode="numeric"
                      maxLength={6}
                      placeholder="123456"
                      value={otpCode}
                      onChange={(e) => setOtpCode(e.target.value.replace(/\D/g, ""))}
                      disabled={submitting}
                      className="font-mono tracking-widest"
                    />
                  )}
                </div>
              )}

              <div className="space-y-1.5">
                <Label htmlFor="delete-account-confirm">
                  Type <span className="font-mono font-semibold text-destructive">DELETE</span> to
                  confirm
                </Label>
                <Input
                  id="delete-account-confirm"
                  placeholder="DELETE"
                  value={confirmation}
                  onChange={(e) => setConfirmation(e.target.value)}
                  disabled={submitting}
                  className="font-mono"
                  autoComplete="off"
                />
              </div>

              <DialogFooter className="gap-2 sm:gap-0">
                <Button
                  type="button"
                  variant="outline"
                  onClick={() => setOpen(false)}
                  disabled={submitting}
                >
                  Cancel
                </Button>
                <Button
                  type="submit"
                  variant="destructive"
                  disabled={submitting || confirmation.trim() !== "DELETE"}
                >
                  {submitting && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                  {submitting ? "Scheduling deletion…" : "Confirm deletion"}
                </Button>
              </DialogFooter>
            </form>
          )}
        </DialogContent>
      </Dialog>
    </section>
  );
}
