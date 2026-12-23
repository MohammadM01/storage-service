import { useState, type FormEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  CheckCircle2,
  ChevronLeft,
  ChevronRight,
  Globe,
  Info,
  Laptop,
  Loader2,
  LogOut,
  Monitor,
  Smartphone,
  Tablet,
  XCircle,
} from "lucide-react";
import { toast } from "sonner";
import { useNavigate } from "react-router-dom";
import { Badge } from "@/components/ui/badge";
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
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import {
  fetchActiveSessions,
  fetchLoginHistory,
  revokeAllSessions,
  revokeOtherSessions,
  revokeSession,
} from "./api";
import { useAuth } from "./AuthContext";
import type { ActiveSessionItem, DeviceCategory, SessionAuthMethod } from "./types";

const SESSIONS_QUERY_KEY = ["auth", "sessions"] as const;
const HISTORY_QUERY_KEY = ["auth", "sessions", "history"] as const;

const AUTH_METHOD_LABELS: Record<SessionAuthMethod, string> = {
  PASSWORD: "Password",
  MFA_TOTP: "MFA (TOTP)",
  MFA_RECOVERY_CODE: "Recovery Code",
};

const HISTORY_LABELS: Record<string, string> = {
  LOGIN_SUCCEEDED: "Signed in",
  LOGIN_FAILED: "Failed sign-in attempt",
  MFA_LOGIN_SUCCEEDED: "Signed in with authenticator",
  RECOVERY_CODE_LOGIN_SUCCEEDED: "Signed in with recovery code",
  SESSION_REVOKED: "Device session signed out remotely",
  OTHER_SESSIONS_REVOKED: "Signed out all other devices",
  ALL_SESSIONS_REVOKED: "Signed out everywhere",
  LOGOUT: "Signed out",
  PASSWORD_RESET_INVALIDATION: "Sessions cleared by password reset",
  SESSION_EXPIRED: "Session expired",
};

function DeviceIcon({ category, className }: { category: DeviceCategory; className?: string }) {
  switch (category) {
    case "MOBILE":
      return <Smartphone className={className} aria-hidden="true" />;
    case "TABLET":
      return <Tablet className={className} aria-hidden="true" />;
    case "DESKTOP":
      return <Monitor className={className} aria-hidden="true" />;
    default:
      return <Globe className={className} aria-hidden="true" />;
  }
}

function formatDeviceTitle(s: ActiveSessionItem): string {
  const browser = s.browserVersion ? `${s.browserName} ${s.browserVersion}` : s.browserName;
  const os = s.osVersion ? `${s.osName} ${s.osVersion}` : s.osName;
  return `${browser} · ${os}`;
}

export function DevicesSessionsSection({ mfaEnabled }: { mfaEnabled: boolean }) {
  const queryClient = useQueryClient();
  const navigate = useNavigate();
  const { refreshUser } = useAuth();
  const [historyPage, setHistoryPage] = useState(1);

  const [singleTarget, setSingleTarget] = useState<ActiveSessionItem | null>(null);
  const [bulkMode, setBulkMode] = useState<"others" | "all" | null>(null);
  const [reauthPassword, setReauthPassword] = useState("");
  const [reauthUseRecovery, setReauthUseRecovery] = useState(false);
  const [reauthOtp, setReauthOtp] = useState("");
  const [reauthRecovery, setReauthRecovery] = useState("");
  const [busy, setBusy] = useState(false);

  const sessionsQuery = useQuery({
    queryKey: SESSIONS_QUERY_KEY,
    queryFn: fetchActiveSessions,
    staleTime: 30_000,
    refetchOnWindowFocus: false,
  });

  const historyQuery = useQuery({
    queryKey: [...HISTORY_QUERY_KEY, historyPage],
    queryFn: () => fetchLoginHistory(historyPage, 10),
    staleTime: 30_000,
    refetchOnWindowFocus: false,
  });

  const invalidateSessions = async () => {
    await queryClient.invalidateQueries({ queryKey: SESSIONS_QUERY_KEY });
    await queryClient.invalidateQueries({ queryKey: HISTORY_QUERY_KEY });
  };

  const resetBulkDialog = () => {
    setBulkMode(null);
    setReauthPassword("");
    setReauthOtp("");
    setReauthRecovery("");
    setReauthUseRecovery(false);
  };

  const handleConfirmSingleRevoke = async () => {
    if (!singleTarget) return;
    setBusy(true);
    try {
      await revokeSession(singleTarget.sessionId);
      toast.success("Device session signed out.");
      setSingleTarget(null);
      await invalidateSessions();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(false);
    }
  };

  const handleBulkSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!bulkMode || !reauthPassword) return;
    const payload = {
      password: reauthPassword,
      ...(mfaEnabled
        ? reauthUseRecovery
          ? { recoveryCode: reauthRecovery.trim() }
          : { otpCode: reauthOtp.trim() }
        : {}),
    };
    setBusy(true);
    try {
      if (bulkMode === "others") {
        const res = await revokeOtherSessions(payload);
        toast.success(
          res.revokedCount > 0
            ? `Signed out ${res.revokedCount} other device session${res.revokedCount === 1 ? "" : "s"}.`
            : "No other active sessions to sign out."
        );
        resetBulkDialog();
        await invalidateSessions();
      } else {
        await revokeAllSessions(payload);
        toast.success("Signed out of all devices everywhere.");
        resetBulkDialog();
        queryClient.clear();
        await refreshUser().catch(() => {});
        navigate("/login", { replace: true });
      }
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusy(false);
    }
  };

  const otherSessionCount = Math.max(
    0,
    (sessionsQuery.data?.sessions ?? []).filter((s) => !s.current).length
  );

  return (
    <section
      aria-labelledby="devices-sessions-heading"
      className="space-y-5 border-t border-border pt-6"
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="space-y-1">
          <div className="flex items-center gap-2.5">
            <h2
              id="devices-sessions-heading"
              className="text-lg font-semibold tracking-tight text-foreground"
            >
              Devices &amp; Sessions
            </h2>
            {sessionsQuery.data && (
              <Badge variant="secondary" className="font-mono tabular-nums">
                {sessionsQuery.data.activeCount} active
              </Badge>
            )}
          </div>
          <p className="text-xs leading-relaxed text-muted-foreground">
            Review signed-in browsers and devices. Revoking a session blocks protected API requests
            immediately. Note: already-issued pre-signed file download URLs may remain usable until
            their short expiration (up to 5 minutes).
          </p>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={busy || otherSessionCount === 0}
            onClick={() => setBulkMode("others")}
          >
            <LogOut className="h-3.5 w-3.5" />
            Sign out all other devices
          </Button>
          <Button
            type="button"
            variant="destructive"
            size="sm"
            disabled={busy || !sessionsQuery.data?.activeCount}
            onClick={() => setBulkMode("all")}
          >
            Sign out everywhere
          </Button>
        </div>
      </div>

      {/* Active Sessions list */}
      <div className="rounded-xl border border-border bg-card shadow-subtle overflow-hidden">
        {sessionsQuery.isLoading ? (
          <div className="space-y-3 p-5">
            <Skeleton className="h-14 w-full" />
            <Skeleton className="h-14 w-full" />
          </div>
        ) : sessionsQuery.isError ? (
          <div className="flex items-center justify-between gap-3 p-5 text-xs text-destructive">
            <span>{toApiClientError(sessionsQuery.error).message}</span>
            <Button type="button" variant="outline" size="sm" onClick={() => void sessionsQuery.refetch()}>
              Retry
            </Button>
          </div>
        ) : !sessionsQuery.data || sessionsQuery.data.sessions.length === 0 ? (
          <div className="flex flex-col items-center gap-2 p-8 text-center">
            <Laptop className="h-6 w-6 text-muted-foreground" />
            <p className="text-xs text-muted-foreground">No active authenticated sessions found.</p>
          </div>
        ) : (
          <ul className="divide-y divide-border" aria-label="Active device sessions">
            {sessionsQuery.data.sessions.map((s) => (
              <li
                key={s.sessionId}
                data-testid={s.current ? "current-session-row" : "other-session-row"}
                className="flex flex-col gap-3 p-4 sm:flex-row sm:items-center sm:justify-between"
              >
                <div className="flex items-start gap-3 min-w-0">
                  <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl border border-border bg-secondary/60">
                    <DeviceIcon category={s.deviceCategory} className="h-5 w-5 text-primary" />
                  </div>
                  <div className="min-w-0 space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="truncate text-sm font-medium text-foreground">
                        {formatDeviceTitle(s)}
                      </span>
                      {s.current && (
                        <Badge variant="success" className="text-[10px]">
                          This device
                        </Badge>
                      )}
                      <Badge variant="outline" className="text-[10px]">
                        {AUTH_METHOD_LABELS[s.authMethod] ?? s.authMethod}
                      </Badge>
                    </div>
                    <p className="text-xs text-muted-foreground">
                      IP range: <span className="font-mono">{s.maskedIp}</span> · Signed in{" "}
                      <span className="font-mono tabular-nums">{formatDateTime(s.loginAt)}</span>
                    </p>
                    <p className="text-[11px] text-muted-foreground">
                      Last active{" "}
                      <span className="font-mono tabular-nums">{formatDateTime(s.lastActivityAt)}</span>{" "}
                      · Expires{" "}
                      <span className="font-mono tabular-nums">{formatDateTime(s.expiresAt)}</span>
                    </p>
                  </div>
                </div>

                <div className="shrink-0 sm:pl-4">
                  {s.current ? (
                    <span className="text-[11px] text-muted-foreground">
                      Use account menu to sign out
                    </span>
                  ) : (
                    <Button
                      type="button"
                      variant="outline"
                      size="sm"
                      disabled={busy}
                      onClick={() => setSingleTarget(s)}
                    >
                      Sign out
                    </Button>
                  )}
                </div>
              </li>
            ))}
          </ul>
        )}
      </div>

      {/* Paginated login history */}
      <div className="rounded-xl border border-border bg-card p-5 shadow-subtle space-y-3">
        <div className="flex items-center justify-between gap-2">
          <h3 className="text-sm font-semibold text-foreground">Recent login activity</h3>
          {historyQuery.data && historyQuery.data.totalPages > 1 && (
            <div className="flex items-center gap-1.5">
              <Button
                type="button"
                variant="outline"
                size="icon-sm"
                aria-label="Previous login history page"
                disabled={historyPage <= 1 || historyQuery.isFetching}
                onClick={() => setHistoryPage((p) => Math.max(1, p - 1))}
              >
                <ChevronLeft className="h-4 w-4" />
              </Button>
              <span className="px-1.5 font-mono text-[11px] text-muted-foreground tabular-nums">
                {historyPage} / {historyQuery.data.totalPages}
              </span>
              <Button
                type="button"
                variant="outline"
                size="icon-sm"
                aria-label="Next login history page"
                disabled={historyPage >= historyQuery.data.totalPages || historyQuery.isFetching}
                onClick={() => setHistoryPage((p) => p + 1)}
              >
                <ChevronRight className="h-4 w-4" />
              </Button>
            </div>
          )}
        </div>

        {historyQuery.isLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-9 w-full" />
            <Skeleton className="h-9 w-full" />
          </div>
        ) : historyQuery.isError ? (
          <p className="text-xs text-destructive">{toApiClientError(historyQuery.error).message}</p>
        ) : !historyQuery.data || historyQuery.data.items.length === 0 ? (
          <p className="text-xs text-muted-foreground">No login activity recorded yet.</p>
        ) : (
          <ul className="divide-y divide-border text-xs" aria-label="Recent login history">
            {historyQuery.data.items.map((ev) => (
              <li
                key={ev.eventId}
                className="flex flex-col gap-1 py-2.5 sm:flex-row sm:items-center sm:justify-between sm:gap-4"
              >
                <div className="flex items-center gap-2 min-w-0">
                  {ev.outcome === "SUCCESS" ? (
                    <CheckCircle2 className="h-3.5 w-3.5 shrink-0 text-emerald-600 dark:text-emerald-400" aria-hidden="true" />
                  ) : ev.outcome === "FAILURE" ? (
                    <XCircle className="h-3.5 w-3.5 shrink-0 text-destructive" aria-hidden="true" />
                  ) : (
                    <Info className="h-3.5 w-3.5 shrink-0 text-muted-foreground" aria-hidden="true" />
                  )}
                  <span className="font-medium text-foreground">
                    {HISTORY_LABELS[ev.eventType] ?? ev.eventType}
                  </span>
                  {ev.failureCode && (
                    <Badge variant="outline" className="text-[10px] font-mono text-destructive border-destructive/40">
                      {ev.failureCode}
                    </Badge>
                  )}
                  <span className="truncate text-muted-foreground">
                    {ev.browserName} · {ev.osName} · {ev.maskedIp}
                  </span>
                </div>
                <span className="shrink-0 font-mono text-[11px] text-muted-foreground tabular-nums">
                  {formatDateTime(ev.occurredAt)}
                </span>
              </li>
            ))}
          </ul>
        )}
      </div>

      {/* Confirm individual remote revocation */}
      <Dialog open={singleTarget !== null} onOpenChange={(open) => !open && setSingleTarget(null)}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>Sign out this device?</DialogTitle>
            <DialogDescription>
              {singleTarget ? formatDeviceTitle(singleTarget) : ""} ({singleTarget?.maskedIp}) will
              be signed out immediately and lose access to protected OBSTRIX APIs.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button type="button" variant="outline" disabled={busy} onClick={() => setSingleTarget(null)}>
              Cancel
            </Button>
            <Button type="button" variant="destructive" disabled={busy} onClick={() => void handleConfirmSingleRevoke()}>
              {busy && <Loader2 className="h-4 w-4 animate-spin" />}
              Sign out device
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Confirm bulk revocation with fresh re-authentication */}
      <Dialog open={bulkMode !== null} onOpenChange={(open) => !open && resetBulkDialog()}>
        <DialogContent>
          <DialogHeader>
            <DialogTitle>
              {bulkMode === "all" ? "Sign out everywhere?" : "Sign out all other devices?"}
            </DialogTitle>
            <DialogDescription>
              {bulkMode === "all"
                ? "This ends every active session, including this device, and requires signing in again."
                : "This immediately signs out all other browsers and devices while keeping this device signed in."}{" "}
              Confirm your password{mfaEnabled ? " and second factor" : ""} to continue.
            </DialogDescription>
          </DialogHeader>
          <form onSubmit={(e) => void handleBulkSubmit(e)} className="space-y-4">
            <div className="space-y-1.5">
              <Label htmlFor="bulk-revoke-password">Current password</Label>
              <Input
                id="bulk-revoke-password"
                type="password"
                autoComplete="current-password"
                value={reauthPassword}
                onChange={(e) => setReauthPassword(e.target.value)}
                disabled={busy}
                required
              />
            </div>

            {mfaEnabled && (
              <div className="space-y-2">
                {reauthUseRecovery ? (
                  <div className="space-y-1.5">
                    <Label htmlFor="bulk-revoke-recovery">Recovery code</Label>
                    <Input
                      id="bulk-revoke-recovery"
                      type="text"
                      placeholder="XXXX-XXXX-XXXX-XXXX"
                      value={reauthRecovery}
                      onChange={(e) => setReauthRecovery(e.target.value)}
                      disabled={busy}
                      className="font-mono uppercase"
                      required
                    />
                  </div>
                ) : (
                  <div className="space-y-1.5">
                    <Label htmlFor="bulk-revoke-otp">6-digit authenticator code</Label>
                    <Input
                      id="bulk-revoke-otp"
                      type="text"
                      inputMode="numeric"
                      maxLength={6}
                      placeholder="000000"
                      value={reauthOtp}
                      onChange={(e) => setReauthOtp(e.target.value.replace(/\D/g, "").slice(0, 6))}
                      disabled={busy}
                      className="font-mono tracking-[0.25em]"
                      required
                    />
                  </div>
                )}
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  disabled={busy}
                  onClick={() => setReauthUseRecovery((prev) => !prev)}
                >
                  {reauthUseRecovery ? "Use authenticator code" : "Use recovery code instead"}
                </Button>
              </div>
            )}

            <DialogFooter>
              <Button type="button" variant="outline" disabled={busy} onClick={resetBulkDialog}>
                Cancel
              </Button>
              <Button type="submit" variant="destructive" disabled={busy}>
                {busy && <Loader2 className="h-4 w-4 animate-spin" />}
                {bulkMode === "all" ? "Sign out everywhere" : "Sign out other devices"}
              </Button>
            </DialogFooter>
          </form>
        </DialogContent>
      </Dialog>
    </section>
  );
}
