import { useEffect, useRef, useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import QRCode from "qrcode";
import {
  CheckCircle2,
  Copy,
  Download,
  KeyRound,
  Loader2,
  RefreshCw,
  ShieldAlert,
  ShieldCheck,
  ShieldOff,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Label } from "@/components/ui/label";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import {
  confirmMfaEnrollment,
  disableMfa,
  fetchMfaStatus,
  regenerateMfaRecoveryCodes,
  startMfaEnrollment,
} from "./api";
import { AccountDangerZone } from "./AccountDangerZone";
import { DevicesSessionsSection } from "./DevicesSessionsSection";
import type { MfaEnrollmentStart } from "./types";

const MFA_STATUS_KEY = ["auth", "mfa", "status"] as const;

const EVENT_LABELS: Record<string, string> = {
  ENROLLMENT_STARTED: "2FA setup started",
  MFA_ENABLED: "2FA enabled",
  MFA_CHALLENGE_FAILED: "Failed 2FA verification",
  MFA_CHALLENGE_PASSED: "Signed in with authenticator",
  RECOVERY_CODE_USED: "Signed in with recovery code",
  RECOVERY_CODES_REGENERATED: "Recovery codes regenerated",
  MFA_DISABLED: "2FA disabled",
};

export function SecuritySettingsPage() {
  const queryClient = useQueryClient();
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  const { data: status, isLoading, isError, error, refetch } = useQuery({
    queryKey: MFA_STATUS_KEY,
    queryFn: fetchMfaStatus,
  });

  // In-memory only — NEVER stored in localStorage or sessionStorage.
  const [enrollData, setEnrollData] = useState<MfaEnrollmentStart | null>(null);
  const [recoveryCodes, setRecoveryCodes] = useState<string[] | null>(null);
  const [codesAcknowledged, setCodesAcknowledged] = useState(false);

  const [enrollPassword, setEnrollPassword] = useState("");
  const [enrollOtp, setEnrollOtp] = useState("");
  const [regenPassword, setRegenPassword] = useState("");
  const [regenOtp, setRegenOtp] = useState("");
  const [disablePassword, setDisablePassword] = useState("");
  const [disableUseRecovery, setDisableUseRecovery] = useState(false);
  const [disableOtp, setDisableOtp] = useState("");
  const [disableRecovery, setDisableRecovery] = useState("");

  const [busy, setBusy] = useState<string | null>(null);

  // Render QR code locally in the browser canvas — ZERO external QR services.
  useEffect(() => {
    if (!enrollData?.otpauthUri || !canvasRef.current) return;
    QRCode.toCanvas(canvasRef.current, enrollData.otpauthUri, {
      width: 200,
      margin: 2,
      color: { dark: "#172B40", light: "#FFFFFF" },
    }).catch(() => {
      toast.error("Failed to render QR code locally. Use the manual setup key below.");
    });
  }, [enrollData?.otpauthUri]);

  const refreshStatus = async () => {
    await queryClient.invalidateQueries({ queryKey: MFA_STATUS_KEY });
  };

  const handleStartEnroll = async (e: FormEvent) => {
    e.preventDefault();
    if (!enrollPassword) return;
    setBusy("enroll-start");
    try {
      const started = await startMfaEnrollment(enrollPassword);
      setEnrollData(started);
      setEnrollPassword("");
      setEnrollOtp("");
      await refreshStatus();
      toast.info("Scan the QR code with your authenticator app and enter the 6-digit code.");
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(null);
    }
  };

  const handleConfirmEnroll = async (e: FormEvent) => {
    e.preventDefault();
    if (!/^[0-9]{6}$/.test(enrollOtp.trim())) {
      toast.error("Enter a valid 6-digit code.");
      return;
    }
    setBusy("enroll-confirm");
    try {
      const res = await confirmMfaEnrollment(enrollOtp.trim());
      setEnrollData(null);
      setEnrollOtp("");
      setRecoveryCodes(res.recoveryCodes);
      setCodesAcknowledged(false);
      await refreshStatus();
      toast.success("Two-factor authentication enabled! Save your recovery codes now.");
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(null);
    }
  };

  const handleRegenerate = async (e: FormEvent) => {
    e.preventDefault();
    if (!regenPassword || !/^[0-9]{6}$/.test(regenOtp.trim())) {
      toast.error("Enter your current password and a valid 6-digit code.");
      return;
    }
    setBusy("regen");
    try {
      const res = await regenerateMfaRecoveryCodes(regenPassword, regenOtp.trim());
      setRegenPassword("");
      setRegenOtp("");
      setRecoveryCodes(res.recoveryCodes);
      setCodesAcknowledged(false);
      await refreshStatus();
      toast.success("New recovery codes generated. Previous codes are now invalid.");
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(null);
    }
  };

  const handleDisable = async (e: FormEvent) => {
    e.preventDefault();
    if (!disablePassword) {
      toast.error("Enter your current password.");
      return;
    }
    setBusy("disable");
    try {
      await disableMfa({
        password: disablePassword,
        otpCode: disableUseRecovery ? undefined : disableOtp.trim(),
        recoveryCode: disableUseRecovery ? disableRecovery.trim() : undefined,
      });
      setDisablePassword("");
      setDisableOtp("");
      setDisableRecovery("");
      setRecoveryCodes(null);
      await refreshStatus();
      toast.success("Two-factor authentication disabled.");
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(null);
    }
  };

  const copyText = async (value: string, label: string) => {
    try {
      await navigator.clipboard.writeText(value);
      toast.success(`${label} copied.`);
    } catch {
      toast.error(`Could not copy ${label.toLowerCase()}.`);
    }
  };

  const downloadRecoveryCodes = () => {
    if (!recoveryCodes) return;
    const text = [
      "OBSTRIX Two-Factor Authentication Recovery Codes",
      "Each code is single-use. Store this file somewhere safe and offline.",
      "",
      ...recoveryCodes,
      "",
    ].join("\n");
    const blob = new Blob([text], { type: "text/plain;charset=utf-8" });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = "obstrix-recovery-codes.txt";
    a.click();
    URL.revokeObjectURL(url);
  };

  if (isLoading) {
    return (
      <div className="max-w-4xl space-y-4">
        <Skeleton className="h-9 w-56" />
        <Skeleton className="h-44 rounded-xl" />
      </div>
    );
  }

  if (isError || !status) {
    return (
      <div className="max-w-4xl rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center">
        <p className="text-sm font-medium text-destructive">{toApiClientError(error).message}</p>
        <Button variant="outline" size="sm" className="mt-4" onClick={() => void refetch()}>
          Retry
        </Button>
      </div>
    );
  }

  return (
    <div className="max-w-4xl space-y-6">
      <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="font-display text-2xl font-semibold tracking-tight text-foreground">
            Security Settings
          </h1>
          <p className="text-sm text-muted-foreground">
            Protect your OBSTRIX account with RFC 6238 authenticator-based two-factor authentication.
          </p>
        </div>
        <Badge variant={status.enabled ? "success" : status.pendingEnrollment ? "warning" : "secondary"}>
          {status.enabled ? "2FA Enabled" : status.pendingEnrollment ? "Setup Pending" : "2FA Disabled"}
        </Badge>
      </div>

      {/* One-time recovery codes banner */}
      {recoveryCodes && (
        <section
          aria-label="Recovery codes"
          className="rounded-xl border border-warning/40 bg-warning/10 p-5 space-y-4"
        >
          <div className="flex items-start gap-2.5">
            <ShieldAlert className="mt-0.5 h-5 w-5 shrink-0 text-warning" />
            <div className="space-y-1">
              <h2 className="text-sm font-semibold text-foreground">Save your recovery codes</h2>
              <p className="text-xs leading-relaxed text-muted-foreground">
                These 10 single-use codes are shown <strong>only once</strong>. Use them if you lose
                access to your authenticator app. Store them safely offline.
              </p>
            </div>
          </div>

          <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
            {recoveryCodes.map((code) => (
              <div
                key={code}
                className="rounded-lg border border-border bg-card px-3 py-2 text-center font-mono text-sm tracking-wider text-foreground select-all"
              >
                {code}
              </div>
            ))}
          </div>

          <div className="flex flex-wrap items-center gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => void copyText(recoveryCodes.join("\n"), "Recovery codes")}
            >
              <Copy className="h-3.5 w-3.5" />
              Copy all
            </Button>
            <Button type="button" variant="outline" size="sm" onClick={downloadRecoveryCodes}>
              <Download className="h-3.5 w-3.5" />
              Download .txt
            </Button>
          </div>

          <label className="flex items-center gap-2 text-xs text-foreground cursor-pointer">
            <input
              type="checkbox"
              checked={codesAcknowledged}
              onChange={(e) => setCodesAcknowledged(e.target.checked)}
              className="h-4 w-4 rounded border-input accent-primary"
            />
            I have saved these recovery codes in a safe place.
          </label>

          <Button
            type="button"
            size="sm"
            disabled={!codesAcknowledged}
            onClick={() => setRecoveryCodes(null)}
          >
            Done
          </Button>
        </section>
      )}

      {/* Status + Enrollment / Management card */}
      <section className="rounded-xl border border-border bg-card p-6 shadow-subtle space-y-5">
        <div className="flex items-start gap-3">
          <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-border bg-secondary/70">
            <ShieldCheck className="h-5 w-5 text-primary" />
          </div>
          <div className="space-y-1">
            <h2 className="text-base font-semibold text-foreground">
              Authenticator App (TOTP)
            </h2>
            <p className="text-xs leading-relaxed text-muted-foreground">
              Compatible with Google Authenticator, Microsoft Authenticator, and other RFC 6238
              apps (6-digit codes, 30-second rotation, OBSTRIX issuer).
            </p>
            {status.enabled && (
              <p className="text-xs text-foreground">
                Enabled {status.enabledAt ? formatDateTime(status.enabledAt) : ""} ·{" "}
                <span className="font-mono font-medium">{status.remainingRecoveryCodes}</span>{" "}
                recovery code{status.remainingRecoveryCodes === 1 ? "" : "s"} remaining
              </p>
            )}
          </div>
        </div>

        {!status.mfaAvailable ? (
          <p className="rounded-lg border border-border bg-muted/50 p-3 text-xs text-muted-foreground">
            Two-factor authentication is currently unavailable in this environment (encryption key
            not configured).
          </p>
        ) : !status.enabled && !enrollData ? (
          <form onSubmit={(e) => void handleStartEnroll(e)} className="max-w-sm space-y-3 pt-1">
            <div className="space-y-1.5">
              <Label htmlFor="mfa-enroll-password">Confirm current password to enable 2FA</Label>
              <Input
                id="mfa-enroll-password"
                type="password"
                autoComplete="current-password"
                value={enrollPassword}
                onChange={(e) => setEnrollPassword(e.target.value)}
                disabled={busy !== null}
                required
              />
            </div>
            <Button type="submit" disabled={busy !== null || !enrollPassword}>
              {busy === "enroll-start" ? (
                <Loader2 className="h-4 w-4 animate-spin" />
              ) : (
                <ShieldCheck className="h-4 w-4" />
              )}
              Enable 2FA
            </Button>
          </form>
        ) : !status.enabled && enrollData ? (
          <div className="grid gap-6 md:grid-cols-[220px_1fr] pt-2">
            <div className="flex flex-col items-center gap-2 rounded-xl border border-border bg-white p-3">
              <canvas ref={canvasRef} aria-label="Authenticator QR code" />
              <span className="text-[10px] text-zinc-600">Generated locally in your browser</span>
            </div>

            <div className="space-y-4">
              <div className="space-y-1.5">
                <p className="text-xs font-medium text-foreground">Manual setup key</p>
                <div className="flex items-center gap-2">
                  <code className="flex-1 rounded-lg border border-border bg-muted px-3 py-2 font-mono text-xs break-all text-foreground select-all">
                    {enrollData.manualKey}
                  </code>
                  <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    onClick={() => void copyText(enrollData.manualKey, "Setup key")}
                  >
                    <Copy className="h-3.5 w-3.5" />
                  </Button>
                </div>
                <p className="text-[11px] text-muted-foreground">
                  Issuer: <strong className="text-foreground">OBSTRIX</strong> · Time-based · 6
                  digits · 30s. Setup expires {formatDateTime(enrollData.expiresAt)}.
                </p>
              </div>

              <form onSubmit={(e) => void handleConfirmEnroll(e)} className="max-w-xs space-y-3">
                <div className="space-y-1.5">
                  <Label htmlFor="mfa-enroll-otp">Enter 6-digit code to confirm</Label>
                  <Input
                    id="mfa-enroll-otp"
                    type="text"
                    inputMode="numeric"
                    autoComplete="one-time-code"
                    maxLength={6}
                    placeholder="000000"
                    value={enrollOtp}
                    onChange={(e) => setEnrollOtp(e.target.value.replace(/\D/g, "").slice(0, 6))}
                    disabled={busy !== null}
                    className="font-mono tracking-[0.25em]"
                    required
                  />
                </div>
                <div className="flex gap-2">
                  <Button type="submit" disabled={busy !== null || enrollOtp.length !== 6}>
                    {busy === "enroll-confirm" && <Loader2 className="h-4 w-4 animate-spin" />}
                    Verify &amp; activate
                  </Button>
                  <Button
                    type="button"
                    variant="ghost"
                    disabled={busy !== null}
                    onClick={() => {
                      setEnrollData(null);
                      setEnrollOtp("");
                    }}
                  >
                    Cancel
                  </Button>
                </div>
              </form>
            </div>
          </div>
        ) : (
          <div className="grid gap-6 border-t border-border pt-5 md:grid-cols-2">
            {/* Regenerate recovery codes */}
            <form onSubmit={(e) => void handleRegenerate(e)} className="space-y-3">
              <div className="flex items-center gap-2">
                <KeyRound className="h-4 w-4 text-primary" />
                <h3 className="text-sm font-semibold text-foreground">Regenerate recovery codes</h3>
              </div>
              <p className="text-xs text-muted-foreground">
                Replaces all existing recovery codes and signs out your other sessions.
              </p>
              <div className="space-y-1.5">
                <Label htmlFor="regen-pw">Current password</Label>
                <Input
                  id="regen-pw"
                  type="password"
                  autoComplete="current-password"
                  value={regenPassword}
                  onChange={(e) => setRegenPassword(e.target.value)}
                  disabled={busy !== null}
                  required
                />
              </div>
              <div className="space-y-1.5">
                <Label htmlFor="regen-otp">6-digit authenticator code</Label>
                <Input
                  id="regen-otp"
                  type="text"
                  inputMode="numeric"
                  maxLength={6}
                  placeholder="000000"
                  value={regenOtp}
                  onChange={(e) => setRegenOtp(e.target.value.replace(/\D/g, "").slice(0, 6))}
                  disabled={busy !== null}
                  className="font-mono tracking-[0.25em]"
                  required
                />
              </div>
              <Button type="submit" variant="outline" size="sm" disabled={busy !== null}>
                {busy === "regen" ? (
                  <Loader2 className="h-3.5 w-3.5 animate-spin" />
                ) : (
                  <RefreshCw className="h-3.5 w-3.5" />
                )}
                Regenerate codes
              </Button>
            </form>

            {/* Disable 2FA */}
            <form onSubmit={(e) => void handleDisable(e)} className="space-y-3">
              <div className="flex items-center gap-2">
                <ShieldOff className="h-4 w-4 text-destructive" />
                <h3 className="text-sm font-semibold text-foreground">Disable 2FA</h3>
              </div>
              <p className="text-xs text-muted-foreground">
                Requires your password plus an authenticator code or unused recovery code.
              </p>
              <div className="space-y-1.5">
                <Label htmlFor="disable-pw">Current password</Label>
                <Input
                  id="disable-pw"
                  type="password"
                  autoComplete="current-password"
                  value={disablePassword}
                  onChange={(e) => setDisablePassword(e.target.value)}
                  disabled={busy !== null}
                  required
                />
              </div>
              {disableUseRecovery ? (
                <div className="space-y-1.5">
                  <Label htmlFor="disable-rec">Recovery code</Label>
                  <Input
                    id="disable-rec"
                    type="text"
                    placeholder="XXXX-XXXX-XXXX-XXXX"
                    value={disableRecovery}
                    onChange={(e) => setDisableRecovery(e.target.value)}
                    disabled={busy !== null}
                    className="font-mono uppercase"
                    required
                  />
                </div>
              ) : (
                <div className="space-y-1.5">
                  <Label htmlFor="disable-otp">6-digit authenticator code</Label>
                  <Input
                    id="disable-otp"
                    type="text"
                    inputMode="numeric"
                    maxLength={6}
                    placeholder="000000"
                    value={disableOtp}
                    onChange={(e) => setDisableOtp(e.target.value.replace(/\D/g, "").slice(0, 6))}
                    disabled={busy !== null}
                    className="font-mono tracking-[0.25em]"
                    required
                  />
                </div>
              )}
              <div className="flex flex-wrap items-center gap-2">
                <Button type="submit" variant="destructive" size="sm" disabled={busy !== null}>
                  {busy === "disable" && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                  Disable 2FA
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  disabled={busy !== null}
                  onClick={() => setDisableUseRecovery((prev) => !prev)}
                >
                  {disableUseRecovery ? "Use OTP code" : "Use recovery code"}
                </Button>
              </div>
            </form>
          </div>
        )}
      </section>

      {/* Recent MFA audit events */}
      <section className="rounded-xl border border-border bg-card p-6 shadow-subtle space-y-3">
        <h2 className="text-sm font-semibold text-foreground">Recent two-factor activity</h2>
        {status.recentEvents.length === 0 ? (
          <p className="text-xs text-muted-foreground">No two-factor authentication events recorded yet.</p>
        ) : (
          <ul className="divide-y divide-border text-xs">
            {status.recentEvents.map((ev) => (
              <li key={ev.eventId} className="flex items-center justify-between gap-4 py-2.5">
                <div className="flex items-center gap-2 min-w-0">
                  <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-primary" />
                  <span className="font-medium text-foreground">
                    {EVENT_LABELS[ev.eventType] ?? ev.eventType}
                  </span>
                  {ev.detailCode && (
                    <Badge variant="outline" className="text-[10px] font-mono">
                      {ev.detailCode}
                    </Badge>
                  )}
                </div>
                <span className="shrink-0 font-mono text-[11px] text-muted-foreground tabular-nums">
                  {formatDateTime(ev.occurredAt)}
                </span>
              </li>
            ))}
          </ul>
        )}
      </section>

      <DevicesSessionsSection mfaEnabled={status.enabled} />
      <AccountDangerZone mfaEnabled={status.enabled} />
    </div>
  );
}
