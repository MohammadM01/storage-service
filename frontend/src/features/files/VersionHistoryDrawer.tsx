import { useRef, useState, type ChangeEvent } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  Copy,
  Download,
  Eye,
  History,
  Link2,
  Loader2,
  RotateCcw,
  UploadCloud,
} from "lucide-react";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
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
import { Sheet, SheetContent, SheetDescription, SheetTitle } from "@/components/ui/sheet";
import { Skeleton } from "@/components/ui/skeleton";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { ADMIN_QUERY_KEY } from "@/features/admin/api";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import type { ShareTarget } from "@/features/shares/ShareDialog";
import { useUploads } from "@/features/uploads/UploadContext";
import { ACCEPT_ATTRIBUTE } from "@/lib/constants";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime, formatRelativeDate } from "@/lib/format";
import {
  downloadVersionContent,
  fetchVersionHistory,
  FILES_QUERY_KEY,
  restoreFileVersion,
  VERSION_HISTORY_QUERY_KEY,
} from "./api";
import type { FileListItem, VersionItem } from "./types";

interface VersionHistoryDrawerProps {
  file: FileListItem | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onRequestShare: (target: ShareTarget) => void;
}

export function VersionHistoryDrawer({
  file,
  open,
  onOpenChange,
  onRequestShare,
}: VersionHistoryDrawerProps) {
  const queryClient = useQueryClient();
  const { openPreview } = useFilePreview();
  const { enqueueNewVersion } = useUploads();
  const fileInputRef = useRef<HTMLInputElement>(null);

  const [restoreTarget, setRestoreTarget] = useState<VersionItem | null>(null);
  const [restoring, setRestoring] = useState(false);

  const { data, isLoading, isError, error, refetch } = useQuery({
    queryKey: [...VERSION_HISTORY_QUERY_KEY, file?.fileId],
    queryFn: () => fetchVersionHistory(file!.fileId),
    enabled: open && Boolean(file?.fileId),
  });

  const handleCopySha = async (sha256: string) => {
    try {
      await navigator.clipboard.writeText(sha256);
      toast.success("SHA-256 checksum copied");
    } catch {
      toast.error("Could not copy SHA-256 checksum");
    }
  };

  const handleDownloadVersion = async (version: VersionItem) => {
    if (!file) return;
    const label = `${file.displayName} (v${version.versionNumber})`;
    const toastId = toast.loading(`Preparing ${label}…`);
    try {
      const saved = await downloadVersionContent(file.fileId, version.versionId, file.displayName);
      toast.success(`Downloaded ${saved} (v${version.versionNumber})`, { id: toastId });
    } catch (err) {
      toast.error(toApiClientError(err).message, { id: toastId });
    } finally {
      void queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY });
    }
  };

  const handleNewVersionPick = (e: ChangeEvent<HTMLInputElement>) => {
    const picked = e.target.files?.[0];
    e.target.value = "";
    if (!picked || !file) return;
    const lockVersion = data?.lockVersion ?? file.lockVersion;
    enqueueNewVersion(picked, file.fileId, file.displayName, `"v${lockVersion}"`);
  };

  const handleConfirmRestore = async () => {
    if (!file || !restoreTarget) return;
    setRestoring(true);
    try {
      const lockVersion = data?.lockVersion ?? file.lockVersion;
      const updated = await restoreFileVersion(
        file.fileId,
        restoreTarget.versionId,
        `"v${lockVersion}"`
      );
      toast.success(`Restored v${restoreTarget.versionNumber} as new current version v${updated.versionNumber}`);
      setRestoreTarget(null);
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: VERSION_HISTORY_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ["files", "detail"] }),
        queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
        queryClient.invalidateQueries({ queryKey: ADMIN_QUERY_KEY }),
      ]);
    } catch (err) {
      const apiErr = toApiClientError(err);
      toast.error(apiErr.message);
      if (apiErr.status === 412 || apiErr.status === 404 || apiErr.status === 409) {
        await Promise.all([
          queryClient.invalidateQueries({ queryKey: VERSION_HISTORY_QUERY_KEY }),
          queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
        ]);
      }
    } finally {
      setRestoring(false);
    }
  };

  return (
    <>
      <Sheet open={open} onOpenChange={onOpenChange}>
        <SheetContent side="right" className="p-0 sm:max-w-lg">
          <div className="border-b border-border px-6 py-5 pr-12">
            <div className="flex items-start gap-3">
              <span className="inline-flex h-9 w-9 shrink-0 items-center justify-center rounded-lg bg-primary/10 text-primary">
                <History className="h-4 w-4" strokeWidth={1.75} />
              </span>
              <div className="min-w-0">
                <SheetTitle className="truncate text-base font-semibold text-foreground">
                  Version history
                </SheetTitle>
                <SheetDescription className="truncate text-xs text-muted-foreground mt-0.5">
                  {file?.displayName ?? "File versions"}
                </SheetDescription>
              </div>
            </div>
          </div>

          <div className="flex-1 overflow-y-auto px-6 py-5 space-y-4">
            <div className="flex items-center justify-between gap-3 rounded-lg border border-border bg-secondary/40 px-3.5 py-2.5 text-xs text-muted-foreground">
              <span>
                Up to{" "}
                <span className="font-medium text-foreground">
                  {data?.maxRetainedVersions ?? 5} retained versions
                </span>
                . Oldest version is pruned only after a replacement succeeds.
              </span>
              <Button
                type="button"
                variant="outline"
                size="sm"
                className="shrink-0 h-7 px-2.5 text-xs"
                onClick={() => fileInputRef.current?.click()}
                disabled={!file}
              >
                <UploadCloud className="h-3.5 w-3.5" strokeWidth={1.75} />
                Upload new
              </Button>
              <input
                ref={fileInputRef}
                type="file"
                accept={ACCEPT_ATTRIBUTE}
                onChange={handleNewVersionPick}
                className="hidden"
              />
            </div>

            {isLoading && (
              <div className="space-y-3">
                {Array.from({ length: 3 }).map((_, i) => (
                  <Skeleton key={i} className="h-24 w-full rounded-xl" />
                ))}
              </div>
            )}

            {isError && (
              <div className="rounded-lg border border-destructive/30 bg-destructive/10 p-4 text-sm text-destructive">
                <p>{toApiClientError(error).message}</p>
                <Button variant="outline" size="sm" className="mt-3" onClick={() => void refetch()}>
                  Retry
                </Button>
              </div>
            )}

            {data && data.versions.length > 0 && (
              <ol className="space-y-2.5">
                {data.versions.map((ver) => (
                  <li
                    key={ver.versionId}
                    className={`rounded-xl border p-3.5 space-y-2.5 ${
                      ver.isCurrent
                        ? "border-primary/40 bg-accent/30"
                        : "border-border bg-background/60"
                    }`}
                  >
                    <div className="flex items-start justify-between gap-2">
                      <div className="flex items-center gap-2 flex-wrap">
                        <span className="font-mono text-sm font-semibold text-foreground">
                          v{ver.versionNumber}
                        </span>
                        {ver.isCurrent ? (
                          <Badge variant="success">Current</Badge>
                        ) : (
                          <Badge variant="secondary">
                            {ver.versionState.charAt(0).toUpperCase() + ver.versionState.slice(1).toLowerCase()}
                          </Badge>
                        )}
                      </div>
                      <span
                        className="text-[11px] text-muted-foreground whitespace-nowrap"
                        title={formatDateTime(ver.createdAt)}
                      >
                        {formatRelativeDate(ver.createdAt)}
                      </span>
                    </div>

                    <div className="flex items-center justify-between gap-3 text-xs text-muted-foreground">
                      <span className="font-mono tabular-nums">{formatBytes(ver.sizeBytes)}</span>
                      <button
                        type="button"
                        onClick={() => void handleCopySha(ver.sha256)}
                        className="inline-flex items-center gap-1 font-mono text-[11px] text-muted-foreground hover:text-foreground cursor-pointer"
                        title={ver.sha256}
                      >
                        <span>{ver.sha256.slice(0, 12)}…</span>
                        <Copy className="h-3 w-3" />
                      </button>
                    </div>

                    <div className="flex flex-wrap items-center gap-1.5 pt-0.5">
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-7 px-2.5 text-xs"
                        onClick={() =>
                          file &&
                          openPreview([
                            {
                              id: file.fileId,
                              displayName: file.displayName,
                              contentType: file.contentType,
                              sizeBytes: ver.sizeBytes,
                              updatedAt: ver.createdAt,
                              sha256: ver.sha256,
                              versionId: ver.versionId,
                              versionNumber: ver.versionNumber,
                              source: "cloud",
                            },
                          ])
                        }
                      >
                        <Eye className="h-3 w-3" strokeWidth={1.75} />
                        Preview
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-7 px-2.5 text-xs"
                        onClick={() => void handleDownloadVersion(ver)}
                      >
                        <Download className="h-3 w-3" strokeWidth={1.75} />
                        Download
                      </Button>
                      <Button
                        type="button"
                        variant="outline"
                        size="sm"
                        className="h-7 px-2.5 text-xs"
                        onClick={() =>
                          file &&
                          onRequestShare({
                            fileId: file.fileId,
                            displayName: file.displayName,
                            versionId: ver.versionId,
                            versionNumber: ver.versionNumber,
                          })
                        }
                      >
                        <Link2 className="h-3 w-3" strokeWidth={1.75} />
                        Share v{ver.versionNumber}
                      </Button>
                      {!ver.isCurrent && (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-7 px-2.5 text-xs"
                          onClick={() => setRestoreTarget(ver)}
                        >
                          <RotateCcw className="h-3 w-3" strokeWidth={1.75} />
                          Restore
                        </Button>
                      )}
                    </div>
                  </li>
                ))}
              </ol>
            )}
          </div>
        </SheetContent>
      </Sheet>

      <Dialog
        open={Boolean(restoreTarget)}
        onOpenChange={(next) => (!restoring && !next ? setRestoreTarget(null) : undefined)}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Restore version v{restoreTarget?.versionNumber}?</DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              This copies <span className="font-medium text-foreground">v{restoreTarget?.versionNumber}</span>{" "}
              into a new immutable current version without mutating history. Storage quota for the copy
              is reserved upfront.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setRestoreTarget(null)} disabled={restoring}>
              Cancel
            </Button>
            <Button onClick={() => void handleConfirmRestore()} disabled={restoring}>
              {restoring && <Loader2 className="h-4 w-4 animate-spin" />}
              {restoring ? "Restoring…" : "Restore as new version"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
