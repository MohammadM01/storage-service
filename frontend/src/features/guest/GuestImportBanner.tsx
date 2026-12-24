import { useEffect, useRef, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { CheckCircle2, CloudUpload, HardDrive, Loader2, Trash2, X } from "lucide-react";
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
import { useAuth } from "@/features/auth/AuthContext";
import { ensureFolderBatch, FOLDERS_QUERY_KEY } from "@/features/files/foldersApi";
import { fetchQuota, QUOTA_QUERY_KEY } from "@/features/quota/api";
import { useUploads } from "@/features/uploads/UploadContext";
import { formatBytes } from "@/lib/format";
import {
  clearGuestWorkspace,
  formatGuestBytes,
  getGuestBlob,
  getGuestSnapshot,
  guestListImportedIds,
  guestMarkFileImported,
  type GuestFile,
  type GuestFolder,
} from "./guestDb";

const DISMISS_KEY = "obstrix-guest-import-dismissed";

function buildRelativeFolderPath(folderId: string | null, folderMap: Map<string, GuestFolder>): string {
  const parts: string[] = [];
  let curr = folderId;
  const seen = new Set<string>();
  while (curr) {
    if (seen.has(curr)) break;
    seen.add(curr);
    const f = folderMap.get(curr);
    if (!f) break;
    parts.unshift(f.displayName);
    curr = f.parentFolderId;
  }
  return parts.join("/");
}

/**
 * Nonintrusive post-approval prompt allowing an authenticated user to explicitly import
 * browser-local demo files into their private cloud account via the standard upload pipeline.
 * - Never auto-uploads on login/registration.
 * - Marks individual guest files imported ONLY after confirmed cloud upload completion.
 * - Preserves local originals until user explicitly clears them.
 */
export function GuestImportBanner() {
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const { enqueueFiles, items: uploadItems } = useUploads();

  const canImport = Boolean(
    user?.userId && user?.emailVerified && user?.approvalStatus === "APPROVED"
  );

  const [dismissed, setDismissed] = useState(
    () => Boolean(user?.userId && sessionStorage.getItem(`${DISMISS_KEY}:${user.userId}`) === "1")
  );
  const [dialogOpen, setDialogOpen] = useState(false);
  const [importing, setImporting] = useState(false);
  const [clearConfirmOpen, setClearConfirmOpen] = useState(false);
  const [candidates, setCandidates] = useState<GuestFile[]>([]);
  const [folders, setFolders] = useState<GuestFolder[]>([]);
  const [importedSet, setImportedSet] = useState<Set<string>>(new Set());
  const [progressMsg, setProgressMsg] = useState<string | null>(null);

  // Maps queued filename+size to pending guestFileId so we mark imported ONLY after confirmed completion!
  const pendingCompletionsRef = useRef<Map<string, string[]>>(new Map());

  const { data: quota } = useQuery({
    queryKey: QUOTA_QUERY_KEY,
    queryFn: fetchQuota,
    enabled: dialogOpen && canImport,
  });

  useEffect(() => {
    if (!canImport || !user?.userId || dismissed) return;
    let active = true;
    Promise.all([getGuestSnapshot(), guestListImportedIds(user.userId)])
      .then(([snap, imported]) => {
        if (!active) return;
        setCandidates(snap.files.filter((f) => f.state === "ACTIVE"));
        setFolders(snap.folders.filter((f) => f.state === "ACTIVE"));
        setImportedSet(imported);
      })
      .catch(() => {
        // IndexedDB unavailable: silently hide banner.
      });
    return () => {
      active = false;
    };
  }, [canImport, user?.userId, dismissed]);

  // Watch UploadContext items and mark guest files imported strictly upon confirmed cloud completion.
  useEffect(() => {
    if (!user?.userId || pendingCompletionsRef.current.size === 0) return;
    const completed = uploadItems.filter((it) => it.status === "completed");
    if (completed.length === 0) return;
    const newlyMarked: string[] = [];
    for (const item of completed) {
      const k = `${item.file.name}:${item.file.size}`;
      const queue = pendingCompletionsRef.current.get(k);
      if (queue && queue.length > 0) {
        const guestId = queue.shift()!;
        if (queue.length === 0) pendingCompletionsRef.current.delete(k);
        newlyMarked.push(guestId);
      }
    }
    if (newlyMarked.length > 0) {
      const uid = user.userId;
      void Promise.all(newlyMarked.map((gid) => guestMarkFileImported(uid, gid))).then(async () => {
        setImportedSet(await guestListImportedIds(uid));
      });
    }
  }, [uploadItems, user?.userId]);

  if (!canImport || dismissed || candidates.length === 0) return null;

  const pendingFiles = candidates.filter((f) => !importedSet.has(f.fileId));
  const pendingBytes = pendingFiles.reduce((sum, f) => sum + f.sizeBytes, 0);
  const notEnoughQuota = quota !== undefined && pendingBytes > quota.availableBytes;

  const handleDismiss = () => {
    setDismissed(true);
    if (user?.userId) {
      sessionStorage.setItem(`${DISMISS_KEY}:${user.userId}`, "1");
    }
  };

  const handleImport = async () => {
    if (!user?.userId || pendingFiles.length === 0) return;
    setImporting(true);
    setProgressMsg("Preparing folders in your cloud workspace…");
    try {
      const folderMap = new Map(folders.map((f) => [f.folderId, f]));
      const uniquePaths = Array.from(
        new Set(
          pendingFiles
            .map((f) => buildRelativeFolderPath(f.folderId, folderMap))
            .filter((p) => p.length > 0)
        )
      );

      const pathToFolderId = new Map<string, string>();
      if (uniquePaths.length > 0) {
        const res = await ensureFolderBatch({
          batchId: crypto.randomUUID(),
          parentFolderId: null,
          paths: uniquePaths,
          conflictPolicy: "MERGE",
        });
        for (const m of res.mappings) {
          if (m.folderId) pathToFolderId.set(m.relativePath, m.folderId);
        }
      }

      const byDest = new Map<string, File[]>();
      let queuedCount = 0;
      for (const gf of pendingFiles) {
        const blob = await getGuestBlob(gf.fileId);
        if (!blob) continue;
        const relPath = buildRelativeFolderPath(gf.folderId, folderMap);
        const destId = relPath ? pathToFolderId.get(relPath) ?? null : null;
        const bucketKey = destId ?? "__ROOT__";
        const parsedModified = Date.parse(gf.updatedAt);
        const fileObj = new File([blob], gf.displayName, {
          type: gf.contentType,
          lastModified: Number.isFinite(parsedModified) ? parsedModified : 0,
        });
        byDest.set(bucketKey, [...(byDest.get(bucketKey) ?? []), fileObj]);

        const trackKey = `${gf.displayName}:${gf.sizeBytes}`;
        pendingCompletionsRef.current.set(trackKey, [
          ...(pendingCompletionsRef.current.get(trackKey) ?? []),
          gf.fileId,
        ]);
        queuedCount++;
      }

      for (const [bucketKey, fileList] of byDest.entries()) {
        const targetFolderId = bucketKey === "__ROOT__" ? null : bucketKey;
        enqueueFiles(fileList, "KEEP_BOTH", targetFolderId);
      }

      await queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY });
      toast.success(
        `Queued ${queuedCount} demo file${queuedCount === 1 ? "" : "s"} through OBSTRIX's secure upload pipeline. Each file will be marked imported once verified and scanned.`
      );
      setDialogOpen(false);
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Could not import demo files.");
    } finally {
      setImporting(false);
      setProgressMsg(null);
    }
  };

  const handleClearLocal = async () => {
    try {
      await clearGuestWorkspace();
      setCandidates([]);
      setFolders([]);
      setClearConfirmOpen(false);
      setDialogOpen(false);
      toast.success("Browser-local demo workspace cleared.");
    } catch {
      toast.error("Could not clear browser-local demo workspace.");
    }
  };

  return (
    <>
      <div className="mb-4 flex flex-wrap items-center justify-between gap-3 rounded-xl border border-brand-turquoise/30 bg-brand-turquoise/10 px-4 py-2.5 text-xs">
        <div className="flex min-w-0 items-center gap-2.5">
          <HardDrive className="h-4 w-4 shrink-0 text-brand-turquoise-deep" />
          <span className="text-foreground">
            You have <strong>{candidates.length}</strong> file{candidates.length === 1 ? "" : "s"} saved
            in this browser ({formatGuestBytes(candidates.reduce((s, f) => s + f.sizeBytes, 0))}).
            Would you like to import them into your cloud workspace?
          </span>
        </div>
        <div className="flex shrink-0 items-center gap-2">
          <Button type="button" size="sm" className="h-7 px-3 text-xs" onClick={() => setDialogOpen(true)}>
            <CloudUpload className="mr-1.5 h-3.5 w-3.5" />
            Review &amp; Import
          </Button>
          <Button
            type="button"
            variant="ghost"
            size="icon-sm"
            aria-label="Dismiss demo import banner"
            onClick={handleDismiss}
            className="h-7 w-7"
          >
            <X className="h-3.5 w-3.5" />
          </Button>
        </div>
      </div>

      <Dialog open={dialogOpen} onOpenChange={(o) => !importing && setDialogOpen(o)}>
        <DialogContent className="sm:max-w-lg">
          <DialogHeader>
            <DialogTitle>Import browser-local demo files</DialogTitle>
            <DialogDescription>
              Files will be uploaded into{" "}
              <strong className="text-foreground">{user?.email}</strong> using OBSTRIX&apos;s
              standard validation, SHA-256 verification, and malware scanning pipeline.
            </DialogDescription>
          </DialogHeader>

          <div className="space-y-3 py-2 text-xs">
            <div className="space-y-1.5 rounded-xl border border-border bg-secondary/40 p-3.5">
              <div className="flex justify-between">
                <span className="text-muted-foreground">Pending demo files</span>
                <span className="font-mono font-medium tabular-nums">
                  {pendingFiles.length} file{pendingFiles.length === 1 ? "" : "s"} ({formatGuestBytes(pendingBytes)})
                </span>
              </div>
              {candidates.length - pendingFiles.length > 0 && (
                <div className="flex justify-between text-emerald-600 dark:text-emerald-400">
                  <span className="inline-flex items-center gap-1">
                    <CheckCircle2 className="h-3.5 w-3.5" /> Imported earlier
                  </span>
                  <span className="font-mono tabular-nums">
                    {candidates.length - pendingFiles.length}
                  </span>
                </div>
              )}
              <div className="flex justify-between">
                <span className="text-muted-foreground">Available cloud quota</span>
                <span className="font-mono tabular-nums">
                  {quota ? formatBytes(quota.availableBytes) : "Checking…"}
                </span>
              </div>
            </div>

            {notEnoughQuota && (
              <p className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-destructive">
                Your available cloud storage is lower than the selected demo files. Free up space or contact an administrator.
              </p>
            )}

            <p className="text-[11px] text-muted-foreground">
              Your local demo copies remain intact on this device until you explicitly choose to clear them.
            </p>
            {progressMsg && (
              <p className="inline-flex items-center gap-1.5 text-brand-turquoise-deep">
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                {progressMsg}
              </p>
            )}
          </div>

          <DialogFooter className="flex-wrap gap-2">
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="mr-auto text-destructive hover:text-destructive"
              disabled={importing}
              onClick={() => setClearConfirmOpen(true)}
            >
              <Trash2 className="mr-1 h-3.5 w-3.5" />
              Clear demo files
            </Button>
            <Button type="button" variant="outline" disabled={importing} onClick={() => setDialogOpen(false)}>
              Cancel
            </Button>
            <Button
              type="button"
              disabled={importing || pendingFiles.length === 0 || notEnoughQuota}
              onClick={() => void handleImport()}
            >
              {importing && <Loader2 className="mr-1.5 h-3.5 w-3.5 animate-spin" />}
              Import {pendingFiles.length} file{pendingFiles.length === 1 ? "" : "s"}
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      <Dialog open={clearConfirmOpen} onOpenChange={setClearConfirmOpen}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>Clear browser-local demo files?</DialogTitle>
            <DialogDescription>
              This permanently removes demo files stored in this browser. Cloud files already uploaded will not be affected.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setClearConfirmOpen(false)}>Cancel</Button>
            <Button variant="destructive" onClick={() => void handleClearLocal()}>Clear demo workspace</Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
