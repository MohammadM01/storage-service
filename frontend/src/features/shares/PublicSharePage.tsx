import { useEffect, useMemo, useRef, useState } from "react";
import { Link, useParams } from "react-router-dom";
import {
  AlertCircle,
  Clock,
  Download,
  Eye,
  EyeOff,
  FileQuestion,
  Loader2,
  Lock,
  Moon,
  ShieldCheck,
  Sun,
} from "lucide-react";
import { toast } from "sonner";
import { useTheme } from "@/components/ThemeProvider";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { CsvPreview } from "@/features/preview/CsvPreview";
import { DocxPreview } from "@/features/preview/DocxPreview";
import { ImagePreview } from "@/features/preview/ImagePreview";
import { PdfPreview } from "@/features/preview/PdfPreview";
import {
  detectPreviewFormat,
  MAX_CSV_PREVIEW_BYTES,
  MAX_TEXT_PREVIEW_BYTES,
} from "@/features/preview/previewUtils";
import { TextPreview } from "@/features/preview/TextPreview";
import { VideoPreview } from "@/features/preview/VideoPreview";
import { XlsxPreview } from "@/features/preview/XlsxPreview";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import {
  authorizePublicDownload,
  getPublicShareMeta,
  getPublicSharePreviewUrl,
  unlockPublicShare,
} from "./api";
import { ACCESS_MODE_LABELS, type PublicShareMeta } from "./types";

/**
 * Public, branded, non-indexed sharing page (/s/:token).
 *
 * Security invariants:
 * - Never auto-downloads files on page load.
 * - Never displays filenames, sizes, or metadata before password unlock completes.
 * - Sets robots meta to noindex, nofollow and uses zero third-party resources.
 * - Reuses existing sandboxed preview components for safe inline inspection.
 */
export function PublicSharePage() {
  const { token = "" } = useParams<{ token: string }>();
  const { theme, toggleTheme } = useTheme();

  const [meta, setMeta] = useState<PublicShareMeta | null>(null);
  const [loading, setLoading] = useState(true);
  const [unavailableReason, setUnavailableReason] = useState<string | null>(null);

  const [password, setPassword] = useState("");
  const [showPassword, setShowPassword] = useState(false);
  const [unlocking, setUnlocking] = useState(false);
  const [unlockError, setUnlockError] = useState<string | null>(null);

  const [downloading, setDownloading] = useState(false);
  const [directCaveat, setDirectCaveat] = useState<string | null>(null);
  const activeDownloadKeyRef = useRef<string | null>(null);

  // Text/CSV/Office preview payload state
  const [previewText, setPreviewText] = useState<string | null>(null);
  const [previewTruncated, setPreviewTruncated] = useState(false);
  const [previewBlob, setPreviewBlob] = useState<Blob | null>(null);
  const [previewError, setPreviewError] = useState<string | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);

  // Ensure search engines never index public share pages.
  useEffect(() => {
    const robots = document.createElement("meta");
    robots.name = "robots";
    robots.content = "noindex, nofollow";
    document.head.appendChild(robots);

    const referrer = document.createElement("meta");
    referrer.name = "referrer";
    referrer.content = "no-referrer";
    document.head.appendChild(referrer);

    return () => {
      robots.remove();
      referrer.remove();
    };
  }, []);

  useEffect(() => {
    if (!token) return;
    let cancelled = false;
    getPublicShareMeta(token, true)
      .then((res) => {
        if (!cancelled) {
          setMeta(res);
          setUnavailableReason(null);
          setLoading(false);
        }
      })
      .catch((err) => {
        if (!cancelled) {
          const apiErr = toApiClientError(err);
          setUnavailableReason(
            apiErr.message || "This sharing link is invalid, expired, or has been revoked."
          );
          setLoading(false);
        }
      });
    return () => {
      cancelled = true;
    };
  }, [token]);

  const effectiveLoading = Boolean(token) && loading;
  const effectiveUnavailable = !token
    ? "This sharing link is invalid or incomplete."
    : unavailableReason;

  const previewFormat = useMemo(() => {
    if (!meta || meta.locked || !meta.canPreview || !meta.previewSupported) {
      return "unsupported";
    }
    return detectPreviewFormat(meta.contentType ?? undefined, meta.displayName ?? "");
  }, [meta]);

  const previewUrl = useMemo(() => getPublicSharePreviewUrl(token), [token]);

  // Fetch bounded bytes strictly for text/CSV/DOCX/XLSX previews once unlocked & preview allowed.
  useEffect(() => {
    if (!meta || meta.locked || !meta.canPreview) return;
    if (!["text", "csv", "docx", "xlsx"].includes(previewFormat)) return;

    let cancelled = false;
    const controller = new AbortController();

    const headers: Record<string, string> = {};
    if (previewFormat === "text") {
      headers.Range = `bytes=0-${MAX_TEXT_PREVIEW_BYTES - 1}`;
    } else if (previewFormat === "csv") {
      headers.Range = `bytes=0-${MAX_CSV_PREVIEW_BYTES - 1}`;
    }

    Promise.resolve()
      .then(() => {
        if (!cancelled) {
          setPreviewText(null);
          setPreviewTruncated(false);
          setPreviewBlob(null);
          setPreviewError(null);
          setPreviewLoading(true);
        }
        return fetch(previewUrl, {
          method: "GET",
          credentials: "include",
          headers,
          signal: controller.signal,
        });
      })
      .then(async (res) => {
        if (res.status === 401) {
          if (!cancelled) {
            setMeta((prev) => (prev ? { ...prev, locked: true } : prev));
          }
          return;
        }
        if (!res.ok && res.status !== 206) {
          throw new Error("Could not load preview for this file.");
        }
        if (previewFormat === "text" || previewFormat === "csv") {
          const text = await res.text();
          const maxBytes = previewFormat === "text" ? MAX_TEXT_PREVIEW_BYTES : MAX_CSV_PREVIEW_BYTES;
          if (!cancelled) {
            setPreviewText(text);
            setPreviewTruncated(meta.sizeBytes > maxBytes);
          }
        } else {
          const blob = await res.blob();
          if (!cancelled) {
            setPreviewBlob(blob);
          }
        }
      })
      .catch((err) => {
        if (!cancelled && err?.name !== "AbortError") {
          setPreviewError(err?.message || "Preview could not be loaded.");
        }
      })
      .finally(() => {
        if (!cancelled) setPreviewLoading(false);
      });

    return () => {
      cancelled = true;
      controller.abort();
    };
  }, [meta, previewFormat, previewUrl]);

  const handleUnlock = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!password) {
      setUnlockError("Enter the share password.");
      return;
    }
    setUnlocking(true);
    setUnlockError(null);
    try {
      const unlocked = await unlockPublicShare(token, password);
      setPassword("");
      setMeta(unlocked);
    } catch (err) {
      const apiErr = toApiClientError(err);
      if (apiErr.status === 410) {
        setUnavailableReason(apiErr.message);
        setMeta(null);
      } else {
        setUnlockError(apiErr.message || "Incorrect password. Please try again.");
      }
    } finally {
      setUnlocking(false);
    }
  };

  const handleDownload = async () => {
    if (!meta || meta.locked || !meta.canDownload) return;
    setDownloading(true);
    // Reuse a per-click idempotency key only if retrying an aborted network request.
    if (!activeDownloadKeyRef.current) {
      activeDownloadKeyRef.current =
        typeof crypto !== "undefined" && crypto.randomUUID
          ? crypto.randomUUID()
          : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
    }
    try {
      const resp = await authorizePublicDownload(token, activeDownloadKeyRef.current);
      activeDownloadKeyRef.current = null;
      if (resp.directTransferCaveat) {
        setDirectCaveat(resp.directTransferCaveat);
      }
      setMeta((prev) =>
        prev
          ? {
              ...prev,
              downloadsConsumed: resp.downloadsConsumed,
              remainingDownloads: resp.remainingDownloads,
              downloadExhausted: resp.maxDownloads !== null && resp.downloadsConsumed >= resp.maxDownloads,
            }
          : prev
      );
      const anchor = document.createElement("a");
      anchor.href = resp.downloadUrl;
      anchor.download = resp.displayName;
      anchor.rel = "noopener noreferrer";
      document.body.appendChild(anchor);
      anchor.click();
      anchor.remove();
      toast.success("Download started");
    } catch (err) {
      const apiErr = toApiClientError(err);
      if (apiErr.status === 401) {
        setMeta((prev) => (prev ? { ...prev, locked: true } : prev));
        toast.error("Session expired. Enter the password again.");
      } else if (apiErr.status === 410) {
        activeDownloadKeyRef.current = null;
        if (apiErr.errorCode === "SHARE_DOWNLOAD_LIMIT_REACHED") {
          setMeta((prev) =>
            prev ? { ...prev, downloadExhausted: true, remainingDownloads: 0 } : prev
          );
        } else {
          setUnavailableReason(apiErr.message);
          setMeta(null);
        }
        toast.error(apiErr.message);
      } else {
        toast.error(apiErr.message);
      }
    } finally {
      setDownloading(false);
    }
  };

  return (
    <div className="flex min-h-screen flex-col bg-background text-foreground">
      {/* Minimal branded header */}
      <header className="sticky top-0 z-20 flex h-14 items-center justify-between border-b border-border bg-background/85 px-4 backdrop-blur sm:px-6">
        <Link to="/" className="flex items-center gap-2 text-sm font-semibold tracking-tight">
          <span className="inline-flex h-7 w-7 items-center justify-center rounded-lg bg-primary text-primary-foreground text-xs font-bold">
            O
          </span>
          <span>OBSTRIX</span>
          <span className="hidden text-xs font-normal text-muted-foreground sm:inline">
            Shared File
          </span>
        </Link>

        <div className="flex items-center gap-2">
          <Button
            type="button"
            variant="ghost"
            size="icon"
            onClick={toggleTheme}
            aria-label={theme === "dark" ? "Switch to light mode" : "Switch to dark mode"}
            className="h-8 w-8"
          >
            {theme === "dark" ? <Sun className="h-4 w-4" /> : <Moon className="h-4 w-4" />}
          </Button>
          <Button asChild variant="outline" size="sm" className="h-8 text-xs">
            <Link to="/demo">Try OBSTRIX</Link>
          </Button>
        </div>
      </header>

      <main className="mx-auto flex w-full max-w-5xl flex-1 flex-col justify-center px-4 py-8 sm:px-6">
        {effectiveLoading && (
          <div className="flex flex-col items-center justify-center gap-3 py-16 text-muted-foreground">
            <Loader2 className="h-7 w-7 animate-spin text-primary" />
            <p className="text-sm">Checking sharing link…</p>
          </div>
        )}

        {!effectiveLoading && effectiveUnavailable && (
          <div className="mx-auto w-full max-w-md rounded-2xl border border-border bg-card p-8 text-center shadow-sm">
            <div className="mx-auto mb-4 flex h-12 w-12 items-center justify-center rounded-xl bg-destructive/10 text-destructive">
              <AlertCircle className="h-6 w-6" />
            </div>
            <h1 className="text-lg font-semibold tracking-tight">Link unavailable</h1>
            <p className="mt-2 text-sm leading-relaxed text-muted-foreground">{effectiveUnavailable}</p>
            <div className="mt-6 flex flex-col gap-2 sm:flex-row sm:justify-center">
              <Button asChild variant="outline" size="sm">
                <Link to="/login">Sign in to OBSTRIX</Link>
              </Button>
              <Button asChild size="sm">
                <Link to="/demo">Explore Demo</Link>
              </Button>
            </div>
          </div>
        )}

        {!effectiveLoading && !effectiveUnavailable && meta?.locked && (
          <div className="mx-auto w-full max-w-md rounded-2xl border border-border bg-card p-7 shadow-sm sm:p-8">
            <div className="mx-auto mb-4 flex h-12 w-12 items-center justify-center rounded-xl bg-primary/10 text-primary">
              <Lock className="h-6 w-6" />
            </div>
            <h1 className="text-center text-lg font-semibold tracking-tight">Protected file</h1>
            <p className="mt-1.5 text-center text-sm text-muted-foreground">
              Enter the password to view this shared file. File details stay hidden until unlocked.
            </p>

            <form onSubmit={(e) => void handleUnlock(e)} className="mt-6 space-y-4">
              <div className="space-y-1.5">
                <label htmlFor="public-share-password" className="text-xs font-medium text-foreground">
                  Share password
                </label>
                <div className="relative">
                  <input
                    id="public-share-password"
                    type={showPassword ? "text" : "password"}
                    value={password}
                    onChange={(e) => setPassword(e.target.value)}
                    autoFocus
                    autoComplete="current-password"
                    placeholder="Enter password"
                    className="h-10 w-full rounded-lg border border-input bg-background pl-3 pr-10 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
                  />
                  <button
                    type="button"
                    onClick={() => setShowPassword((s) => !s)}
                    aria-label={showPassword ? "Hide password" : "Show password"}
                    className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground"
                  >
                    {showPassword ? <EyeOff className="h-4 w-4" /> : <Eye className="h-4 w-4" />}
                  </button>
                </div>
              </div>

              {unlockError && (
                <div
                  role="alert"
                  className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive"
                >
                  {unlockError}
                </div>
              )}

              <Button type="submit" className="w-full" disabled={unlocking}>
                {unlocking && <Loader2 className="h-4 w-4 animate-spin" />}
                {unlocking ? "Verifying…" : "Unlock file"}
              </Button>
            </form>
          </div>
        )}

        {!effectiveLoading && !effectiveUnavailable && meta && !meta.locked && (
          <div className="flex flex-col gap-4">
            {/* File header bar */}
            <div className="flex flex-col gap-4 rounded-2xl border border-border bg-card p-5 shadow-sm sm:flex-row sm:items-center sm:justify-between">
              <div className="min-w-0 space-y-1.5">
                <h1 className="truncate text-lg font-semibold tracking-tight" title={meta.displayName ?? ""}>
                  {meta.displayName}
                </h1>
                <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
                  <span className="font-mono tabular-nums">{formatBytes(meta.sizeBytes)}</span>
                  {meta.versionNumber !== null && (
                    <Badge variant="outline" className="font-mono text-[10px]">
                      v{meta.versionNumber}
                    </Badge>
                  )}
                  {meta.accessMode && <Badge variant="secondary">{ACCESS_MODE_LABELS[meta.accessMode]}</Badge>}
                  {meta.expiresAt && (
                    <span className="inline-flex items-center gap-1">
                      <Clock className="h-3 w-3" />
                      Expires {formatDateTime(meta.expiresAt)}
                    </span>
                  )}
                  {meta.maxDownloads !== null && (
                    <span className="font-mono tabular-nums">
                      {meta.remainingDownloads ?? 0} of {meta.maxDownloads} download
                      {meta.maxDownloads === 1 ? "" : "s"} remaining
                    </span>
                  )}
                </div>
              </div>

              <div className="flex shrink-0 items-center gap-2">
                {meta.canDownload ? (
                  <Button
                    type="button"
                    onClick={() => void handleDownload()}
                    disabled={downloading || meta.downloadExhausted}
                  >
                    {downloading ? (
                      <Loader2 className="h-4 w-4 animate-spin" />
                    ) : (
                      <Download className="h-4 w-4" />
                    )}
                    {meta.downloadExhausted
                      ? "Download limit reached"
                      : downloading
                        ? "Preparing…"
                        : "Download"}
                  </Button>
                ) : (
                  <Badge variant="outline" className="gap-1 px-3 py-1.5 text-xs">
                    <Eye className="h-3.5 w-3.5" />
                    View-only access
                  </Badge>
                )}
              </div>
            </div>

            {directCaveat && (
              <div className="flex items-start gap-2 rounded-xl border border-border bg-secondary/40 px-4 py-2.5 text-xs text-muted-foreground">
                <ShieldCheck className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" />
                <span>{directCaveat}</span>
              </div>
            )}

            {/* Preview area */}
            {meta.canPreview && previewFormat !== "unsupported" ? (
              <div className="overflow-hidden rounded-2xl border border-zinc-800 bg-zinc-950 min-h-[420px] max-h-[72vh] flex flex-col">
                {previewLoading ? (
                  <div className="flex flex-1 items-center justify-center py-20 text-zinc-400">
                    <Loader2 className="h-6 w-6 animate-spin text-[#3FC1C9]" />
                  </div>
                ) : previewError ? (
                  <div className="flex flex-1 flex-col items-center justify-center gap-2 p-8 text-center text-zinc-300">
                    <AlertCircle className="h-6 w-6 text-amber-400" />
                    <p className="text-sm">{previewError}</p>
                  </div>
                ) : previewFormat === "image" ? (
                  <div className="flex-1 min-h-[420px]">
                    <ImagePreview
                      url={previewUrl}
                      filename={meta.displayName ?? "image"}
                      onError={() => setPreviewError("Could not display image preview.")}
                    />
                  </div>
                ) : previewFormat === "pdf" ? (
                  <div className="flex-1 min-h-[520px]">
                    <PdfPreview
                      url={previewUrl}
                      withCredentials
                      onAuthExpired={() => {
                        setMeta((prev) => (prev ? { ...prev, locked: true } : prev));
                        return false;
                      }}
                    />
                  </div>
                ) : previewFormat === "video" ? (
                  <div className="flex-1 min-h-[380px]">
                    <VideoPreview
                      url={previewUrl}
                      onAuthExpired={() => {
                        setMeta((prev) => (prev ? { ...prev, locked: true } : prev));
                        return false;
                      }}
                    />
                  </div>
                ) : previewFormat === "text" && previewText !== null ? (
                  <div className="flex-1 overflow-auto min-h-[360px]">
                    <TextPreview text={previewText} truncated={previewTruncated} />
                  </div>
                ) : previewFormat === "csv" && previewText !== null ? (
                  <div className="flex-1 overflow-auto min-h-[360px]">
                    <CsvPreview text={previewText} byteTruncated={previewTruncated} />
                  </div>
                ) : previewFormat === "docx" && previewBlob !== null ? (
                  <div className="flex-1 overflow-auto min-h-[360px]">
                    <DocxPreview blob={previewBlob} />
                  </div>
                ) : previewFormat === "xlsx" && previewBlob !== null ? (
                  <div className="flex-1 overflow-auto min-h-[360px]">
                    <XlsxPreview blob={previewBlob} />
                  </div>
                ) : null}
              </div>
            ) : (
              <div className="rounded-2xl border border-border bg-card p-10 text-center">
                <div className="mx-auto mb-3 flex h-12 w-12 items-center justify-center rounded-xl bg-secondary text-muted-foreground">
                  <FileQuestion className="h-6 w-6" />
                </div>
                <p className="text-sm font-medium text-foreground">
                  {!meta.canPreview
                    ? "Preview is disabled for this link"
                    : "Inline preview is not available for this file type"}
                </p>
                <p className="mt-1 text-xs text-muted-foreground">
                  {meta.canDownload
                    ? "Use the Download button above to save this file safely to your device."
                    : "Contact the file owner if you need download access."}
                </p>
              </div>
            )}
          </div>
        )}
      </main>

      <footer className="border-t border-border py-4 text-center text-[11px] text-muted-foreground">
        Shared securely via OBSTRIX · Links are scanned, access-controlled, and revocable.
      </footer>
    </div>
  );
}
