import { lazy, Suspense, useCallback, useEffect, useRef, useState } from "react";
import {
  AlertCircle,
  ChevronLeft,
  ChevronRight,
  Download,
  Info,
  Loader2,
  Maximize,
  Minimize,
  X,
} from "lucide-react";
import { useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { downloadFileContent, downloadVersionContent } from "@/features/files/api";
import { FileTypeIcon } from "@/features/files/FileTypeIcon";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import {
  fetchBoundedOfficeBlob,
  fetchBoundedText,
  resolveBinaryPreviewUrl,
} from "./previewApi";
import { detectPreviewFormat } from "./previewUtils";
import type { PreviewItem, ResolvedPreviewUrl } from "./types";
import { UnsupportedPreview } from "./UnsupportedPreview";

const ImagePreview = lazy(() =>
  import("./ImagePreview").then((m) => ({ default: m.ImagePreview }))
);
const PdfPreview = lazy(() =>
  import("./PdfPreview").then((m) => ({ default: m.PdfPreview }))
);
const VideoPreview = lazy(() =>
  import("./VideoPreview").then((m) => ({ default: m.VideoPreview }))
);
const TextPreview = lazy(() =>
  import("./TextPreview").then((m) => ({ default: m.TextPreview }))
);
const CsvPreview = lazy(() =>
  import("./CsvPreview").then((m) => ({ default: m.CsvPreview }))
);
const DocxPreview = lazy(() =>
  import("./DocxPreview").then((m) => ({ default: m.DocxPreview }))
);
const XlsxPreview = lazy(() =>
  import("./XlsxPreview").then((m) => ({ default: m.XlsxPreview }))
);

interface FilePreviewDialogProps {
  items: PreviewItem[];
  currentIndex: number;
  recordAccess: boolean;
  onIndexChange: (nextIndex: number) => void;
  onClose: () => void;
}

export function FilePreviewDialog({
  items,
  currentIndex,
  recordAccess,
  onIndexChange,
  onClose,
}: FilePreviewDialogProps) {
  const queryClient = useQueryClient();
  const item = items[currentIndex];
  const overlayRef = useRef<HTMLDivElement>(null);
  const closeBtnRef = useRef<HTMLButtonElement>(null);
  const renewalCountRef = useRef(0);

  const [showInfo, setShowInfo] = useState(false);
  const [isFullscreen, setIsFullscreen] = useState(false);
  const [loading, setLoading] = useState(true);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);

  const [binarySource, setBinarySource] = useState<ResolvedPreviewUrl | null>(null);
  const [textData, setTextData] = useState<{ text: string; truncated: boolean } | null>(null);
  const [officeBlob, setOfficeBlob] = useState<Blob | null>(null);

  const format = detectPreviewFormat(item.contentType, item.displayName);
  const hasPrev = currentIndex > 0;
  const hasNext = currentIndex < items.length - 1;

  const cleanupResources = useCallback((prevBinary: ResolvedPreviewUrl | null) => {
    prevBinary?.revoke?.();
  }, []);

  // Load preview resource for current item with AbortController cancellation & blob URL cleanup.
  const loadItem = useCallback(
    async (renewal: boolean, signal: AbortSignal) => {
      if (!renewal) {
        setLoading(true);
        setErrorMessage(null);
        setTextData(null);
        setOfficeBlob(null);
      }

      if (format === "unsupported") {
        setBinarySource((prev) => {
          cleanupResources(prev);
          return null;
        });
        setLoading(false);
        return;
      }

      try {
        if (format === "image" || format === "pdf" || format === "video") {
          const resolved = await resolveBinaryPreviewUrl(item, {
            recordAccess,
            renewal,
            signal,
          });
          if (signal.aborted) {
            resolved.revoke?.();
            return;
          }
          setBinarySource((prev) => {
            cleanupResources(prev);
            return resolved;
          });
        } else if (format === "text" || format === "csv") {
          const data = await fetchBoundedText(item, undefined, { recordAccess, signal });
          if (signal.aborted) return;
          setBinarySource((prev) => {
            cleanupResources(prev);
            return null;
          });
          setTextData(data);
        } else if (format === "docx" || format === "xlsx") {
          const blob = await fetchBoundedOfficeBlob(item, { recordAccess, signal });
          if (signal.aborted) return;
          setBinarySource((prev) => {
            cleanupResources(prev);
            return null;
          });
          setOfficeBlob(blob);
        }
        setErrorMessage(null);
      } catch (err) {
        if (signal.aborted) return;
        const apiErr = toApiClientError(err);
        if (apiErr.errorCode === "MALWARE_QUARANTINED" || apiErr.status === 423) {
          setErrorMessage("This file is still quarantined pending malware scanning.");
        } else if (item.source === "shared" && (apiErr.status === 404 || apiErr.status === 403)) {
          // Immediately clear preview state, invalidate stale shared/search caches, and close dialog.
          setBinarySource((prev) => {
            cleanupResources(prev);
            return null;
          });
          setTextData(null);
          setOfficeBlob(null);
          void queryClient.invalidateQueries({ queryKey: ["shared-with-me"] });
          void queryClient.invalidateQueries({ queryKey: ["search"] });
          toast.error("Access to this shared file is no longer available.");
          onClose();
          return;
        } else if (apiErr.status === 404) {
          setErrorMessage("This file is unavailable or has been deleted.");
        } else if (apiErr.status === 403) {
          setErrorMessage("You do not have permission to preview this file.");
        } else {
          setErrorMessage(apiErr.message || "Could not load preview.");
        }
      } finally {
        if (!signal.aborted) setLoading(false);
      }
    },
    [item, format, recordAccess, cleanupResources, queryClient, onClose]
  );

  useEffect(() => {
    renewalCountRef.current = 0;
    const ac = new AbortController();
    const timer = window.setTimeout(() => {
      void loadItem(false, ac.signal);
    }, 0);
    return () => {
      window.clearTimeout(timer);
      ac.abort();
    };
  }, [loadItem]);

  // Revoke any active blob URL on dialog unmount.
  const binaryRef = useRef<ResolvedPreviewUrl | null>(null);
  useEffect(() => {
    binaryRef.current = binarySource;
  }, [binarySource]);
  useEffect(() => {
    return () => {
      binaryRef.current?.revoke?.();
    };
  }, []);

  // Lock background scroll & move focus into close button on open.
  useEffect(() => {
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
    closeBtnRef.current?.focus();
    return () => {
      document.body.style.overflow = prevOverflow;
    };
  }, []);

  // Keyboard navigation + focus trapping inside overlay.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      const isEditing =
        target &&
        (target.tagName === "INPUT" ||
          target.tagName === "TEXTAREA" ||
          target.isContentEditable);

      if (e.key === "Escape") {
        e.preventDefault();
        if (document.fullscreenElement) {
          void document.exitFullscreen().catch(() => {});
        } else {
          onClose();
        }
        return;
      }
      if (isEditing) return;

      if (format === "video" && !errorMessage) {
        if (e.shiftKey && e.key === "ArrowLeft" && hasPrev) {
          e.preventDefault();
          onIndexChange(currentIndex - 1);
        } else if (e.shiftKey && e.key === "ArrowRight" && hasNext) {
          e.preventDefault();
          onIndexChange(currentIndex + 1);
        }
      } else if (e.key === "ArrowLeft" && hasPrev) {
        e.preventDefault();
        onIndexChange(currentIndex - 1);
      } else if (e.key === "ArrowRight" && hasNext) {
        e.preventDefault();
        onIndexChange(currentIndex + 1);
      } else if (e.key === "Tab" && overlayRef.current) {
        const focusables = overlayRef.current.querySelectorAll<HTMLElement>(
          'button:not([disabled]), [href], input:not([disabled]), video[controls], [tabindex]:not([tabindex="-1"])'
        );
        if (focusables.length === 0) return;
        const first = focusables[0];
        const last = focusables[focusables.length - 1];
        if (e.shiftKey && document.activeElement === first) {
          e.preventDefault();
          last.focus();
        } else if (!e.shiftKey && document.activeElement === last) {
          e.preventDefault();
          first.focus();
        }
      }
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [currentIndex, hasPrev, hasNext, onIndexChange, onClose, format, errorMessage]);

  useEffect(() => {
    const onFsChange = () => setIsFullscreen(Boolean(document.fullscreenElement));
    document.addEventListener("fullscreenchange", onFsChange);
    return () => document.removeEventListener("fullscreenchange", onFsChange);
  }, []);

  const handleRenewUrl = useCallback((): boolean => {
    if (item.source === "guest" || binarySource?.mode !== "presigned") return false;
    if (renewalCountRef.current >= 2) {
      setErrorMessage("Preview link expired. Close and reopen the file to reauthorize.");
      return false;
    }
    renewalCountRef.current += 1;
    const ac = new AbortController();
    void loadItem(true, ac.signal);
    return true;
  }, [item.source, binarySource?.mode, loadItem]);

  const handleDownload = async () => {
    try {
      if (item.onDownload) {
        await item.onDownload();
        return;
      }
      if (item.source === "guest") {
        const blob = await item.getBlob?.();
        if (!blob) throw new Error("Local demo file unavailable.");
        const url = URL.createObjectURL(blob);
        const a = document.createElement("a");
        a.href = url;
        a.download = item.displayName;
        document.body.appendChild(a);
        a.click();
        a.remove();
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
        return;
      }
      if (item.versionId) {
        await downloadVersionContent(item.id, item.versionId, item.displayName);
      } else {
        await downloadFileContent(item.id, item.displayName);
      }
      toast.success(`Downloaded ${item.displayName}`);
    } catch (err) {
      const apiErr = toApiClientError(err);
      if (item.source === "shared" && (apiErr.status === 403 || apiErr.status === 404)) {
        void queryClient.invalidateQueries({ queryKey: ["shared-with-me"] });
        void queryClient.invalidateQueries({ queryKey: ["search"] });
        toast.error(apiErr.message);
        onClose();
        return;
      }
      toast.error(apiErr.message);
    }
  };

  const toggleFullscreen = async () => {
    if (!overlayRef.current) return;
    try {
      if (document.fullscreenElement) await document.exitFullscreen();
      else await overlayRef.current.requestFullscreen();
    } catch {
      // Fullscreen API unavailable in current context.
    }
  };

  const previewFallback = (
    <div className="flex h-full w-full items-center justify-center p-8">
      <Skeleton className="h-[65vh] w-full max-w-3xl rounded-xl bg-zinc-800/80" />
    </div>
  );

  return (
    <div
      ref={overlayRef}
      role="dialog"
      aria-modal="true"
      aria-label={`Preview ${item.displayName}`}
      className="fixed inset-0 z-50 flex flex-col bg-zinc-950/95 text-zinc-100 backdrop-blur-sm transition-opacity duration-150 motion-reduce:transition-none"
    >
      {/* Top toolbar */}
      <header className="flex h-14 shrink-0 items-center justify-between gap-3 border-b border-zinc-800/90 bg-zinc-900/90 px-3 sm:px-5">
        <div className="flex min-w-0 items-center gap-3">
          <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
          <div className="min-w-0">
            <div className="flex items-center gap-2">
              <h2 className="truncate text-sm font-semibold text-zinc-50">{item.displayName}</h2>
              {item.source === "guest" ? (
                <Badge className="hidden shrink-0 border-amber-500/30 bg-amber-500/15 text-[10px] text-amber-300 sm:inline-flex">
                  Local Demo
                </Badge>
              ) : item.versionNumber ? (
                <Badge variant="outline" className="hidden shrink-0 border-zinc-700 font-mono text-[10px] text-zinc-300 sm:inline-flex">
                  v{item.versionNumber}
                </Badge>
              ) : null}
            </div>
            <p className="truncate font-mono text-[11px] text-zinc-400 tabular-nums">
              {formatBytes(item.sizeBytes)}
              {items.length > 1 ? ` · ${currentIndex + 1} of ${items.length}` : ""}
            </p>
          </div>
        </div>

        <div className="flex shrink-0 items-center gap-1">
          {item.canDownload !== false && (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={() => void handleDownload()}
              className="h-8 rounded-md px-2.5 text-xs text-zinc-200 hover:bg-zinc-800 hover:text-white"
            >
              <Download className="h-4 w-4 sm:mr-1.5" />
              <span className="hidden sm:inline">Download</span>
            </Button>
          )}
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label="Toggle file info"
            onClick={() => setShowInfo((v) => !v)}
            className={`h-8 w-8 rounded-md hover:bg-zinc-800 hover:text-white ${
              showInfo ? "bg-zinc-800 text-[#3FC1C9]" : "text-zinc-300"
            }`}
          >
            <Info className="h-4 w-4" />
          </Button>
          {typeof document !== "undefined" && document.fullscreenEnabled && (
            <Button
              type="button"
              variant="ghost"
              size="icon"
              aria-label={isFullscreen ? "Exit fullscreen" : "Enter fullscreen"}
              onClick={() => void toggleFullscreen()}
              className="hidden h-8 w-8 rounded-md text-zinc-300 hover:bg-zinc-800 hover:text-white sm:inline-flex"
            >
              {isFullscreen ? <Minimize className="h-4 w-4" /> : <Maximize className="h-4 w-4" />}
            </Button>
          )}
          <div className="mx-1 h-4 w-px bg-zinc-700" />
          <Button
            ref={closeBtnRef}
            type="button"
            variant="ghost"
            size="icon"
            aria-label="Close preview"
            onClick={onClose}
            className="h-8 w-8 rounded-md text-zinc-300 hover:bg-zinc-800 hover:text-white"
          >
            <X className="h-4 w-4" />
          </Button>
        </div>
      </header>

      {/* Main viewport + optional info side panel */}
      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        {hasPrev && (
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label="Previous file"
            onClick={() => onIndexChange(currentIndex - 1)}
            className="absolute left-2 top-1/2 z-30 h-10 w-10 -translate-y-1/2 rounded-full border border-zinc-700/70 bg-zinc-900/80 text-zinc-200 shadow-lg backdrop-blur hover:bg-zinc-800 hover:text-white sm:left-4"
          >
            <ChevronLeft className="h-5 w-5" />
          </Button>
        )}

        <main className="relative flex min-w-0 flex-1 items-center justify-center overflow-hidden">
          {loading ? (
            <div className="flex h-full w-full flex-col items-center justify-center gap-3 p-8">
              <Loader2 className="h-7 w-7 animate-spin text-[#3FC1C9]" />
              <p className="text-xs text-zinc-400">Preparing secure preview…</p>
            </div>
          ) : errorMessage ? (
            <div className="max-w-md rounded-2xl border border-zinc-800 bg-zinc-900 p-6 text-center text-zinc-200">
              <AlertCircle className="mx-auto mb-3 h-10 w-10 text-rose-400" />
              <h3 className="text-sm font-semibold">Preview unavailable</h3>
              <p className="mt-1.5 text-xs leading-relaxed text-zinc-400">{errorMessage}</p>
              <Button
                type="button"
                size="sm"
                className="mt-5 bg-[#3FC1C9] text-zinc-950 hover:bg-[#56d2da]"
                onClick={() => void handleDownload()}
              >
                <Download className="mr-1.5 h-3.5 w-3.5" />
                Download instead
              </Button>
            </div>
          ) : format === "image" && binarySource ? (
            <Suspense fallback={previewFallback}>
              <ImagePreview
                key={binarySource.url}
                url={binarySource.url}
                filename={item.displayName}
                onError={handleRenewUrl}
              />
            </Suspense>
          ) : format === "pdf" && binarySource ? (
            <Suspense fallback={previewFallback}>
              <PdfPreview
                key={binarySource.url}
                url={binarySource.url}
                withCredentials={binarySource.mode === "proxied"}
                onAuthExpired={handleRenewUrl}
              />
            </Suspense>
          ) : format === "video" && binarySource ? (
            <Suspense fallback={previewFallback}>
              <VideoPreview
                key={`${item.id}-${item.versionId ?? ""}`}
                url={binarySource.url}
                onAuthExpired={handleRenewUrl}
                onToggleFullscreen={() => void toggleFullscreen()}
              />
            </Suspense>
          ) : format === "text" && textData ? (
            <Suspense fallback={previewFallback}>
              <TextPreview key={`${item.id}-${item.versionId ?? ""}`} text={textData.text} truncated={textData.truncated} />
            </Suspense>
          ) : format === "csv" && textData ? (
            <Suspense fallback={previewFallback}>
              <CsvPreview key={`${item.id}-${item.versionId ?? ""}`} text={textData.text} byteTruncated={textData.truncated} />
            </Suspense>
          ) : format === "docx" && officeBlob ? (
            <Suspense fallback={previewFallback}>
              <DocxPreview key={`${item.id}-${item.versionId ?? ""}`} blob={officeBlob} />
            </Suspense>
          ) : format === "xlsx" && officeBlob ? (
            <Suspense fallback={previewFallback}>
              <XlsxPreview key={`${item.id}-${item.versionId ?? ""}`} blob={officeBlob} />
            </Suspense>
          ) : (
            <UnsupportedPreview
              filename={item.displayName}
              contentType={item.contentType}
              sizeBytes={item.sizeBytes}
              onDownload={() => void handleDownload()}
            />
          )}
        </main>

        {hasNext && (
          <Button
            type="button"
            variant="ghost"
            size="icon"
            aria-label="Next file"
            onClick={() => onIndexChange(currentIndex + 1)}
            className="absolute right-2 top-1/2 z-30 h-10 w-10 -translate-y-1/2 rounded-full border border-zinc-700/70 bg-zinc-900/80 text-zinc-200 shadow-lg backdrop-blur hover:bg-zinc-800 hover:text-white sm:right-4"
          >
            <ChevronRight className="h-5 w-5" />
          </Button>
        )}

        {showInfo && (
          <>
            <aside className="hidden w-72 shrink-0 border-l border-zinc-800 bg-zinc-900/95 p-5 text-xs text-zinc-300 md:block overflow-y-auto">
              <h3 className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
                File information
              </h3>
              <dl className="mt-4 space-y-3">
                <div>
                  <dt className="text-zinc-500">Name</dt>
                  <dd className="mt-0.5 break-all font-medium text-zinc-100">{item.displayName}</dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Type</dt>
                  <dd className="mt-0.5 break-all font-mono text-[11px] text-zinc-200">{item.contentType}</dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Size</dt>
                  <dd className="mt-0.5 font-mono text-zinc-200 tabular-nums">
                    {formatBytes(item.sizeBytes)} ({item.sizeBytes.toLocaleString()} bytes)
                  </dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Storage</dt>
                  <dd className="mt-0.5 text-zinc-200">
                    {item.source === "guest" ? "Browser-local (IndexedDB)" : "OBSTRIX private cloud"}
                  </dd>
                </div>
                {item.updatedAt && (
                  <div>
                    <dt className="text-zinc-500">Modified</dt>
                    <dd className="mt-0.5 text-zinc-200">{formatDateTime(item.updatedAt)}</dd>
                  </div>
                )}
                {item.sha256 && (
                  <div>
                    <dt className="text-zinc-500">SHA-256</dt>
                    <dd className="mt-0.5 break-all font-mono text-[10px] leading-relaxed text-zinc-400">
                      {item.sha256}
                    </dd>
                  </div>
                )}
              </dl>
            </aside>

            {/* Mobile info bottom sheet */}
            <aside className="md:hidden fixed inset-x-0 bottom-0 z-40 max-h-[60dvh] overflow-y-auto rounded-t-2xl border-t border-zinc-700 bg-zinc-900 p-4 pb-[max(1rem,env(safe-area-inset-bottom))] text-xs text-zinc-300 shadow-2xl">
              <div className="mb-3 flex items-center justify-between gap-2">
                <h3 className="text-xs font-semibold uppercase tracking-wider text-zinc-400">
                  File information
                </h3>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-sm"
                  aria-label="Close file info"
                  onClick={() => setShowInfo(false)}
                  className="text-zinc-300 hover:bg-zinc-800 hover:text-white"
                >
                  <X className="h-4 w-4" />
                </Button>
              </div>
              <dl className="space-y-2.5">
                <div>
                  <dt className="text-zinc-500">Name</dt>
                  <dd className="mt-0.5 break-all font-medium text-zinc-100">{item.displayName}</dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Type</dt>
                  <dd className="mt-0.5 break-all font-mono text-[11px] text-zinc-200">{item.contentType}</dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Size</dt>
                  <dd className="mt-0.5 font-mono text-zinc-200 tabular-nums">
                    {formatBytes(item.sizeBytes)} ({item.sizeBytes.toLocaleString()} bytes)
                  </dd>
                </div>
                <div>
                  <dt className="text-zinc-500">Storage</dt>
                  <dd className="mt-0.5 text-zinc-200">
                    {item.source === "guest" ? "Browser-local (IndexedDB)" : "OBSTRIX private cloud"}
                  </dd>
                </div>
                {item.updatedAt && (
                  <div>
                    <dt className="text-zinc-500">Modified</dt>
                    <dd className="mt-0.5 text-zinc-200">{formatDateTime(item.updatedAt)}</dd>
                  </div>
                )}
                {item.sha256 && (
                  <div>
                    <dt className="text-zinc-500">SHA-256</dt>
                    <dd className="mt-0.5 break-all font-mono text-[10px] leading-relaxed text-zinc-400">
                      {item.sha256}
                    </dd>
                  </div>
                )}
              </dl>
            </aside>
          </>
        )}
      </div>
    </div>
  );
}
