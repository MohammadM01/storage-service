import { useState } from "react";
import { useQueryClient } from "@tanstack/react-query";
import {
  Check,
  Copy,
  Download,
  Eye,
  EyeOff,
  FileText,
  Link2,
  Loader2,
  Lock,
  QrCode,
  ShieldAlert,
  Users,
} from "lucide-react";
import { toast } from "sonner";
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
import { ShareWithPeopleTab } from "@/features/collaboration/ShareWithPeopleTab";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { toApiClientError } from "@/lib/errors";
import { formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import { createShareLink, SHARES_QUERY_KEY } from "./api";
import { ShareQrDialog } from "./ShareQrDialog";
import {
  ACCESS_MODE_LABELS,
  EXPIRY_PRESET_LABELS,
  type CreateShareResult,
  type ShareAccessMode,
  type ShareExpiryPreset,
} from "./types";

const DOWNLOAD_LIMIT_PRESETS: { value: string; label: string }[] = [
  { value: "unlimited", label: "Unlimited" },
  { value: "1", label: "1 (One-time)" },
  { value: "5", label: "5" },
  { value: "10", label: "10" },
  { value: "25", label: "25" },
  { value: "custom", label: "Custom" },
];

const ACCESS_OPTIONS: {
  value: ShareAccessMode;
  title: string;
  desc: string;
  icon: typeof Eye;
}[] = [
  {
    value: "PREVIEW_AND_DOWNLOAD",
    title: "View & download",
    desc: "Preview in browser or download",
    icon: FileText,
  },
  {
    value: "PREVIEW_ONLY",
    title: "View only",
    desc: "Inline preview, no download button",
    icon: Eye,
  },
  {
    value: "DOWNLOAD_ONLY",
    title: "Download only",
    desc: "Direct download, no preview",
    icon: Download,
  },
];

export interface ShareTarget {
  fileId?: string;
  folderId?: string;
  resourceType?: "FILE" | "FOLDER";
  displayName: string;
  versionId?: string;
  versionNumber?: number;
}

interface ShareDialogProps {
  target: ShareTarget | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

function getDefaultCustomExpiryLocal(): string {
  const d = new Date(Date.now() + 2 * 24 * 60 * 60 * 1000);
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}T${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

export function ShareDialog({ target, open, onOpenChange }: ShareDialogProps) {
  const queryClient = useQueryClient();
  const isFolder = target?.resourceType === "FOLDER" || Boolean(target?.folderId && !target?.fileId);
  const resourceType = isFolder ? "FOLDER" : "FILE";
  const resourceId = isFolder ? target?.folderId ?? "" : target?.fileId ?? "";

  const [activeTab, setActiveTab] = useState<"people" | "link">("people");
  const [expiryMode, setExpiryMode] = useState<"preset" | "custom">("preset");
  const [expiresIn, setExpiresIn] = useState<ShareExpiryPreset>("24h");
  const [customExpiryLocal, setCustomExpiryLocal] = useState<string>(getDefaultCustomExpiryLocal);
  const [accessMode, setAccessMode] = useState<ShareAccessMode>("PREVIEW_AND_DOWNLOAD");
  const [limitPreset, setLimitPreset] = useState<string>("unlimited");
  const [customLimit, setCustomLimit] = useState<string>("3");
  const [passwordEnabled, setPasswordEnabled] = useState(false);
  const [password, setPassword] = useState("");
  const [confirmPassword, setConfirmPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [creating, setCreating] = useState(false);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [created, setCreated] = useState<CreateShareResult | null>(null);
  const [copied, setCopied] = useState(false);
  const [qrOpen, setQrOpen] = useState(false);

  const resetState = () => {
    setActiveTab("people");
    setCreated(null);
    setErrorMessage(null);
    setCopied(false);
    setQrOpen(false);
    setExpiryMode("preset");
    setExpiresIn("24h");
    setCustomExpiryLocal(getDefaultCustomExpiryLocal());
    setAccessMode("PREVIEW_AND_DOWNLOAD");
    setLimitPreset("unlimited");
    setCustomLimit("3");
    setPasswordEnabled(false);
    setPassword("");
    setConfirmPassword("");
    setShowPassword(false);
  };

  const handleClose = (nextOpen: boolean) => {
    if (creating) return;
    if (!nextOpen) {
      resetState();
    }
    onOpenChange(nextOpen);
  };

  const handleGenerate = async () => {
    if (!target) return;
    setErrorMessage(null);

    let maxDownloads: number | null = null;
    if (limitPreset === "custom") {
      const parsed = Number.parseInt(customLimit, 10);
      if (!Number.isFinite(parsed) || parsed < 1 || parsed > 1_000_000) {
        setErrorMessage("Enter a valid download limit between 1 and 1,000,000.");
        return;
      }
      maxDownloads = parsed;
    } else if (limitPreset !== "unlimited") {
      maxDownloads = Number.parseInt(limitPreset, 10);
    }

    let expiresAtIso: string | undefined;
    if (expiryMode === "custom") {
      const parsedDate = new Date(customExpiryLocal);
      if (Number.isNaN(parsedDate.getTime()) || parsedDate.getTime() <= Date.now()) {
        setErrorMessage("Choose a custom expiration date and time in the future.");
        return;
      }
      const maxMs = Date.now() + 30 * 24 * 60 * 60 * 1000;
      if (parsedDate.getTime() > maxMs) {
        setErrorMessage("Custom expiration cannot exceed 30 days from now.");
        return;
      }
      expiresAtIso = parsedDate.toISOString();
    }

    if (passwordEnabled) {
      if (password.length < 8) {
        setErrorMessage("Share password must be at least 8 characters.");
        return;
      }
      if (password !== confirmPassword) {
        setErrorMessage("Passwords do not match.");
        return;
      }
    }

    setCreating(true);
    try {
      if (!target?.fileId) {
        setErrorMessage("Public share links are only supported for files.");
        return;
      }
      const result = await createShareLink({
        fileId: target.fileId,
        versionId: target.versionId,
        expiresIn: expiryMode === "preset" ? expiresIn : undefined,
        expiresAt: expiresAtIso,
        accessMode,
        maxDownloads,
        password: passwordEnabled ? password : undefined,
        confirmPassword: passwordEnabled ? confirmPassword : undefined,
      });
      // Immediately scrub plaintext password from component memory after creation.
      setPassword("");
      setConfirmPassword("");
      setCreated(result);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: SHARES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      ]);
    } catch (err) {
      setErrorMessage(toApiClientError(err).message);
    } finally {
      setCreating(false);
    }
  };

  const handleCopy = async () => {
    if (!created) return;
    try {
      await navigator.clipboard.writeText(created.shareUrl);
      setCopied(true);
      toast.success("Sharing link copied to clipboard");
      window.setTimeout(() => setCopied(false), 2000);
    } catch {
      toast.error("Could not copy automatically. Select and copy the link manually.");
    }
  };

  return (
    <>
      <Dialog open={open} onOpenChange={handleClose}>
        <DialogContent className="flex flex-col gap-0 overflow-hidden p-0 sm:max-w-xl max-h-[calc(100dvh-1.5rem)]">
          <DialogHeader className="shrink-0 border-b border-border/60 px-4 pt-4 pb-3 pr-12 sm:px-6 sm:pt-6 sm:pb-4">
            <DialogTitle className="flex items-center gap-2 min-w-0">
              <span className="inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                {activeTab === "people" || isFolder ? (
                  <Users className="h-4 w-4" strokeWidth={1.75} />
                ) : (
                  <Link2 className="h-4 w-4" strokeWidth={1.75} />
                )}
              </span>
              <span className="min-w-0 truncate">
              {activeTab === "people" || isFolder
                ? `Share "${target?.displayName ?? "item"}"`
                : created
                  ? "Share link created"
                  : "Create secure share link"}
              </span>
            </DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              {target ? (
                activeTab === "people" || isFolder ? (
                  <>
                    Grant private Viewer, Downloader, or Editor access to registered OBSTRIX users
                    {!isFolder && " or switch to a public link"}.
                  </>
                ) : (
                  <>
                    Share <span className="font-medium text-foreground">{target.displayName}</span>
                    {target.versionNumber !== undefined ? (
                      <>
                        {" "}
                        pinned to{" "}
                        <Badge variant="secondary" className="mx-0.5 align-middle">
                          v{target.versionNumber}
                        </Badge>
                      </>
                    ) : (
                      " pinned to its current version"
                    )}
                    .
                  </>
                )
              ) : (
                "Collaborate privately with OBSTRIX users or create an expiring link."
              )}
            </DialogDescription>
          </DialogHeader>

          <div className="min-h-0 min-w-0 flex-1 overflow-y-auto overflow-x-hidden px-4 py-3 sm:px-6 sm:py-4 space-y-4">
          {!isFolder && (
            <div
              role="tablist"
              aria-label="Sharing mode"
              className="grid grid-cols-2 gap-1 rounded-lg border border-border bg-secondary/40 p-1"
            >
              <button
                type="button"
                role="tab"
                aria-selected={activeTab === "people"}
                onClick={() => setActiveTab("people")}
                className={cn(
                  "flex items-center justify-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer",
                  activeTab === "people"
                    ? "bg-background text-foreground shadow-subtle"
                    : "text-muted-foreground hover:text-foreground"
                )}
              >
                <Users className="h-3.5 w-3.5" />
                Share with people
              </button>
              <button
                type="button"
                role="tab"
                aria-selected={activeTab === "link"}
                onClick={() => setActiveTab("link")}
                className={cn(
                  "flex items-center justify-center gap-1.5 rounded-md px-3 py-1.5 text-xs font-medium transition-colors cursor-pointer",
                  activeTab === "link"
                    ? "bg-background text-foreground shadow-subtle"
                    : "text-muted-foreground hover:text-foreground"
                )}
              >
                <Link2 className="h-3.5 w-3.5" />
                Share via link
              </button>
            </div>
          )}

          {target && (activeTab === "people" || isFolder) ? (
            <ShareWithPeopleTab
              resourceType={resourceType}
              resourceId={resourceId}
              displayName={target.displayName}
              onClose={() => handleClose(false)}
            />
          ) : !created ? (
            <div className="space-y-4">
              {/* Access Permissions */}
              <fieldset className="space-y-2">
                <legend className="text-xs font-medium text-foreground">Permissions</legend>
                <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
                  {ACCESS_OPTIONS.map((opt) => {
                    const Icon = opt.icon;
                    const active = accessMode === opt.value;
                    return (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => setAccessMode(opt.value)}
                        className={cn(
                          "flex flex-col items-start rounded-lg border px-3 py-2.5 text-left transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                          active
                            ? "border-primary bg-primary/10"
                            : "border-border hover:bg-secondary/60"
                        )}
                      >
                        <span className="flex items-center gap-1.5 text-xs font-medium text-foreground">
                          <Icon className={cn("h-3.5 w-3.5", active ? "text-primary" : "text-muted-foreground")} />
                          {opt.title}
                        </span>
                        <span className="mt-1 text-[11px] leading-snug text-muted-foreground">
                          {opt.desc}
                        </span>
                      </button>
                    );
                  })}
                </div>
              </fieldset>

              {/* Expiration */}
              <fieldset className="space-y-2">
                <div className="flex items-center justify-between">
                  <legend className="text-xs font-medium text-foreground">Link expiration</legend>
                  <button
                    type="button"
                    onClick={() => setExpiryMode((m) => (m === "preset" ? "custom" : "preset"))}
                    className="text-[11px] font-medium text-primary hover:underline"
                  >
                    {expiryMode === "preset" ? "Set custom date" : "Use presets"}
                  </button>
                </div>
                {expiryMode === "preset" ? (
                  <div className="grid grid-cols-3 gap-2 sm:grid-cols-6">
                    {EXPIRY_PRESET_LABELS.map((opt) => (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => setExpiresIn(opt.value)}
                        className={cn(
                          "rounded-lg border px-2 py-2 text-center text-xs font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                          expiresIn === opt.value
                            ? "border-primary bg-primary/10 text-foreground"
                            : "border-border text-muted-foreground hover:bg-secondary/60 hover:text-foreground"
                        )}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>
                ) : (
                  <div className="space-y-1">
                    <input
                      type="datetime-local"
                      value={customExpiryLocal}
                      onChange={(e) => setCustomExpiryLocal(e.target.value)}
                      aria-label="Custom expiration date and time"
                      className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                    />
                    <p className="text-[11px] text-muted-foreground">
                      Maximum allowed expiration is 30 days from creation.
                    </p>
                  </div>
                )}
              </fieldset>

              {/* Download limit */}
              {accessMode !== "PREVIEW_ONLY" && (
                <fieldset className="space-y-2">
                  <legend className="text-xs font-medium text-foreground">Download limit</legend>
                  <div className="flex flex-wrap gap-1.5">
                    {DOWNLOAD_LIMIT_PRESETS.map((opt) => (
                      <button
                        key={opt.value}
                        type="button"
                        onClick={() => setLimitPreset(opt.value)}
                        className={cn(
                          "rounded-lg border px-2.5 py-1.5 text-xs font-medium transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring",
                          limitPreset === opt.value
                            ? "border-primary bg-primary/10 text-foreground"
                            : "border-border text-muted-foreground hover:bg-secondary/60 hover:text-foreground"
                        )}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>
                  {limitPreset === "custom" && (
                    <input
                      type="number"
                      min={1}
                      max={1_000_000}
                      value={customLimit}
                      onChange={(e) => setCustomLimit(e.target.value)}
                      aria-label="Custom maximum downloads"
                      placeholder="Enter max downloads (e.g. 3)"
                      className="h-9 w-48 rounded-lg border border-input bg-background px-3 text-xs font-mono text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                    />
                  )}
                </fieldset>
              )}

              {/* Optional password */}
              <div className="space-y-2.5 rounded-lg border border-border bg-secondary/30 p-3">
                <label className="flex cursor-pointer items-center justify-between gap-3">
                  <span className="flex items-center gap-2 text-xs font-medium text-foreground">
                    <Lock className="h-3.5 w-3.5 text-muted-foreground" />
                    Require password to access
                  </span>
                  <input
                    type="checkbox"
                    checked={passwordEnabled}
                    onChange={(e) => {
                      setPasswordEnabled(e.target.checked);
                      if (!e.target.checked) {
                        setPassword("");
                        setConfirmPassword("");
                      }
                    }}
                    className="h-4 w-4 rounded accent-primary"
                  />
                </label>

                {passwordEnabled && (
                  <div className="grid grid-cols-1 gap-2.5 pt-1 sm:grid-cols-2">
                    <div className="space-y-1">
                      <label htmlFor="share-password" className="text-[11px] text-muted-foreground">
                        Password (min 8 characters)
                      </label>
                      <div className="relative">
                        <input
                          id="share-password"
                          type={showPassword ? "text" : "password"}
                          value={password}
                          onChange={(e) => setPassword(e.target.value)}
                          autoComplete="new-password"
                          placeholder="Create a strong password"
                          className="h-9 w-full rounded-lg border border-input bg-background pl-3 pr-9 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                        />
                        <button
                          type="button"
                          onClick={() => setShowPassword((s) => !s)}
                          aria-label={showPassword ? "Hide password" : "Show password"}
                          className="absolute right-2 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
                        >
                          {showPassword ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}
                        </button>
                      </div>
                    </div>
                    <div className="space-y-1">
                      <label htmlFor="share-password-confirm" className="text-[11px] text-muted-foreground">
                        Confirm password
                      </label>
                      <input
                        id="share-password-confirm"
                        type={showPassword ? "text" : "password"}
                        value={confirmPassword}
                        onChange={(e) => setConfirmPassword(e.target.value)}
                        autoComplete="new-password"
                        placeholder="Re-enter password"
                        className="h-9 w-full rounded-lg border border-input bg-background px-3 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                      />
                    </div>
                  </div>
                )}
              </div>

              <p className="text-[11px] leading-relaxed text-muted-foreground">
                Links stay pinned to this exact version. Only cryptographic hashes of the token and
                optional password are stored — raw URLs are shown once and can be revoked anytime.
              </p>

              {errorMessage && (
                <div
                  role="alert"
                  className="rounded-lg border border-destructive/30 bg-destructive/10 px-3.5 py-2.5 text-xs text-destructive"
                >
                  {errorMessage}
                </div>
              )}

              <DialogFooter>
                <Button variant="outline" onClick={() => handleClose(false)} disabled={creating}>
                  Cancel
                </Button>
                <Button onClick={() => void handleGenerate()} disabled={creating}>
                  {creating && <Loader2 className="h-4 w-4 animate-spin" />}
                  {creating ? "Generating…" : "Generate secure link"}
                </Button>
              </DialogFooter>
            </div>
          ) : (
            <div className="space-y-4">
              <div className="flex items-start gap-2.5 rounded-lg border border-amber-500/30 bg-amber-500/10 px-3.5 py-2.5 text-xs leading-relaxed text-amber-800 dark:text-amber-200">
                <ShieldAlert className="mt-0.5 h-4 w-4 shrink-0" strokeWidth={1.75} />
                <span>
                  Copy this link or save its QR code now. OBSTRIX stores only its SHA-256 hash and
                  cannot show this URL again after you close this dialog.
                </span>
              </div>

              <div className="flex flex-wrap gap-1.5">
                <Badge variant="secondary">{ACCESS_MODE_LABELS[created.accessMode]}</Badge>
                {created.passwordProtected && (
                  <Badge variant="outline" className="gap-1">
                    <Lock className="h-3 w-3" />
                    Password protected
                  </Badge>
                )}
                <Badge variant="outline">
                  {created.maxDownloads === null
                    ? "Unlimited downloads"
                    : `${created.maxDownloads} download${created.maxDownloads === 1 ? "" : "s"} max`}
                </Badge>
              </div>

              <div className="space-y-1.5">
                <div className="flex items-center justify-between text-xs text-muted-foreground">
                  <span>Share link (v{created.versionNumber})</span>
                  <span>Expires {formatDateTime(created.expiresAt)}</span>
                </div>
                <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
                  <input
                    type="text"
                    readOnly
                    value={created.shareUrl}
                    aria-label="Generated sharing link"
                    onFocus={(e) => e.currentTarget.select()}
                    className="h-9 min-w-0 flex-1 rounded-lg border border-input bg-secondary/40 px-3 font-mono text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  />
                  <Button type="button" variant="outline" size="sm" className="min-h-9 sm:min-h-0 shrink-0" onClick={() => void handleCopy()}>
                    {copied ? (
                      <>
                        <Check className="h-3.5 w-3.5 text-primary" />
                        Copied
                      </>
                    ) : (
                      <>
                        <Copy className="h-3.5 w-3.5" />
                        Copy
                      </>
                    )}
                  </Button>
                </div>
              </div>

              <DialogFooter className="flex-col-reverse gap-2 sm:flex-row sm:justify-between">
                <Button type="button" variant="outline" size="sm" onClick={() => setQrOpen(true)}>
                  <QrCode className="h-3.5 w-3.5" />
                  Show QR code
                </Button>
                <Button onClick={() => handleClose(false)}>Done</Button>
              </DialogFooter>
            </div>
          )}
          </div>
        </DialogContent>
      </Dialog>

      {created && (
        <ShareQrDialog
          open={qrOpen}
          onOpenChange={setQrOpen}
          shareUrl={created.shareUrl}
          fileName={created.displayName}
          passwordProtected={created.passwordProtected}
        />
      )}
    </>
  );
}
