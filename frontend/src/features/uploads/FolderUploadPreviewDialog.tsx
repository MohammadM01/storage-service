import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  AlertTriangle,
  ChevronDown,
  ChevronRight,
  Folder,
  FolderOpen,
  HardDrive,
  Info,
  Loader2,
  X,
} from "lucide-react";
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
import { ensureFolderBatch, type FolderUploadConflictPolicy } from "@/features/files/foldersApi";
import { MoveCopyDialog } from "@/features/files/MoveCopyDialog";
import { Link } from "react-router-dom";
import { fetchQuota, QUOTA_QUERY_KEY } from "@/features/quota/api";
import { useUploads } from "@/features/uploads/UploadContext";
import { formatBytes } from "@/lib/format";
import { cn } from "@/lib/utils";
import type { DirectoryDiscoveryResult, DiscoveryProgress } from "./folderDiscovery";
import type { DuplicatePolicy } from "./types";

export interface FolderUploadConfirmPlan {
  discovery: DirectoryDiscoveryResult;
  destinationFolderId: string | null;
  destinationLabel: string;
  folderConflictPolicy: FolderUploadConflictPolicy;
  fileConflictPolicy: DuplicatePolicy;
  excludeUnsupported: boolean;
}

interface FolderUploadPreviewDialogProps {
  open: boolean;
  scanning: boolean;
  scanProgress: DiscoveryProgress | null;
  discovery: DirectoryDiscoveryResult | null;
  initialDestinationFolderId: string | null;
  initialDestinationLabel: string;
  submitting: boolean;
  onCancelScan: () => void;
  onOpenChange: (open: boolean) => void;
  onConfirm: (plan: FolderUploadConfirmPlan) => Promise<void>;
}

const PREVIEW_NODE_LIMIT = 100;

export function FolderUploadPreviewDialog({
  open,
  scanning,
  scanProgress,
  discovery,
  initialDestinationFolderId,
  initialDestinationLabel,
  submitting,
  onCancelScan,
  onOpenChange,
  onConfirm,
}: FolderUploadPreviewDialogProps) {
  const { uploadsAvailable, uploadUnavailableReason } = useUploads();
  const [destFolderId, setDestFolderId] = useState<string | null>(initialDestinationFolderId);
  const [destLabel, setDestLabel] = useState<string>(initialDestinationLabel);
  const [pickerOpen, setPickerOpen] = useState(false);

  const [folderPolicy, setFolderPolicy] = useState<FolderUploadConflictPolicy>("MERGE");
  const [filePolicy, setFilePolicy] = useState<DuplicatePolicy>("KEEP_BOTH");
  const [replaceConfirmed, setReplaceConfirmed] = useState(false);
  const [excludeUnsupported, setExcludeUnsupported] = useState(true);
  const [treeExpanded, setTreeExpanded] = useState(true);

  const [prevOpen, setPrevOpen] = useState(open);
  const [prevInitDest, setPrevInitDest] = useState(initialDestinationFolderId);
  if (open !== prevOpen || initialDestinationFolderId !== prevInitDest) {
    setPrevOpen(open);
    setPrevInitDest(initialDestinationFolderId);
    if (open) {
      setDestFolderId(initialDestinationFolderId);
      setDestLabel(initialDestinationLabel);
      setFolderPolicy("MERGE");
      setFilePolicy("KEEP_BOTH");
      setReplaceConfirmed(false);
      setExcludeUnsupported(true);
      setTreeExpanded(true);
    }
  }

  const quotaQuery = useQuery({
    queryKey: QUOTA_QUERY_KEY,
    queryFn: fetchQuota,
    enabled: open && !scanning && Boolean(discovery),
    staleTime: 5_000,
  });

  // Zero side-effect preflight conflict detection (checkConflictsOnly=true).
  const preflightQuery = useQuery({
    queryKey: [
      "folder-upload-preflight",
      destFolderId,
      discovery?.rootFolderNames.join("|") ?? "",
      discovery?.files.length ?? 0,
    ],
    queryFn: () => {
      const topFolders = (discovery?.rootFolderNames ?? []).slice(0, 200);
      const rootFiles = (discovery?.files ?? [])
        .filter((f) => !f.folderRelativePath)
        .map((f) => f.file.name)
        .slice(0, 200);
      return ensureFolderBatch({
        parentFolderId: destFolderId,
        paths: topFolders,
        rootFileNames: rootFiles,
        conflictPolicy: "MERGE",
        checkConflictsOnly: true,
      });
    },
    enabled: open && !scanning && Boolean(discovery),
    staleTime: 5_000,
  });

  const previewLines = useMemo(() => {
    if (!discovery) return [];
    const lines: { key: string; label: string; kind: "folder" | "file"; depth: number; unsupported?: boolean }[] = [];
    for (const fp of discovery.folderPaths) {
      if (lines.length >= PREVIEW_NODE_LIMIT) break;
      const parts = fp.split("/");
      lines.push({
        key: `d:${fp}`,
        label: parts[parts.length - 1],
        kind: "folder",
        depth: parts.length - 1,
      });
    }
    for (const f of discovery.files) {
      if (lines.length >= PREVIEW_NODE_LIMIT) break;
      const depth = f.folderRelativePath ? f.folderRelativePath.split("/").length : 0;
      lines.push({
        key: `f:${f.fullRelativePath}`,
        label: f.file.name,
        kind: "file",
        depth,
        unsupported: !f.supported,
      });
    }
    return lines;
  }, [discovery]);

  const totalToUploadBytes = discovery ? discovery.supportedBytes : 0;
  const availableBytes = quotaQuery.data?.availableBytes ?? null;
  const estimatedRemaining = availableBytes !== null ? availableBytes - totalToUploadBytes : null;
  const insufficientStorage = estimatedRemaining !== null && estimatedRemaining < 0;

  const folderConflicts = preflightQuery.data?.existingTopLevelFolderConflicts ?? [];
  const rootFileConflicts = preflightQuery.data?.existingRootFileConflicts ?? [];
  const hasAnyConflict = folderConflicts.length > 0 || rootFileConflicts.length > 0;
  const unsupportedCount = discovery?.unsupportedFiles.length ?? 0;
  const emptyFolderCount = discovery?.emptyFolderPaths.length ?? 0;
  const supportedCount = discovery?.supportedFiles.length ?? 0;
  const canConfirm =
    uploadsAvailable &&
    Boolean(discovery) &&
    !scanning &&
    !submitting &&
    (supportedCount > 0 || emptyFolderCount > 0) &&
    (filePolicy !== "NEW_VERSION" || replaceConfirmed);

  return (
    <>
      <Dialog open={open} onOpenChange={(next) => (!submitting ? onOpenChange(next) : undefined)}>
        <DialogContent className="flex flex-col gap-0 overflow-hidden p-0 sm:max-w-xl max-h-[calc(100dvh-1.5rem)]">
          <DialogHeader className="shrink-0 border-b border-border/60 px-4 pt-4 pb-3 pr-12 sm:px-6 sm:pt-6 sm:pb-4">
            <DialogTitle className="flex items-center gap-2 min-w-0">
              <FolderOpen className="h-4.5 w-4.5 shrink-0 text-primary" strokeWidth={1.75} />
              <span className="truncate">{scanning ? "Scanning folder…" : "Confirm folder upload"}</span>
            </DialogTitle>
            <DialogDescription>
              {scanning
                ? "Enumerating directory structure locally without reading file contents."
                : "Review structure, storage estimate, and conflict rules before creating folders or uploading files."}
            </DialogDescription>
          </DialogHeader>

          <div className="min-h-0 min-w-0 flex-1 overflow-y-auto overflow-x-hidden px-4 py-3 sm:px-6 sm:py-4 space-y-3.5">
          {!uploadsAvailable && (
            <div
              role="alert"
              className="flex min-w-0 items-start gap-2.5 rounded-xl border border-warning/40 bg-warning/10 p-3 text-xs text-foreground"
            >
              <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" />
              <div className="min-w-0 space-y-1 leading-relaxed break-words">
                <p className="font-semibold">Cloud uploads are currently paused</p>
                <p className="text-muted-foreground">
                  {uploadUnavailableReason ??
                    "Malware scanning is unavailable in this deployment. No folders will be created and nothing will be uploaded or quarantined."}
                </p>
                <p className="text-muted-foreground">
                  No empty folders will be created.{" "}
                  <Link
                    to="/demo"
                    onClick={() => onOpenChange(false)}
                    className="font-medium text-brand-turquoise-deep hover:underline"
                  >
                    Try the local /demo workspace
                  </Link>
                  .
                </p>
              </div>
            </div>
          )}
          {/* Scanning progress state */}
          {scanning && (
            <div className="space-y-3 rounded-xl border border-border bg-muted/30 p-5 text-center">
              <Loader2 className="mx-auto h-6 w-6 animate-spin text-primary" />
              <div className="space-y-1">
                <p className="text-sm font-medium text-foreground tabular-nums">
                  {scanProgress
                    ? `Found ${scanProgress.scannedFolders.toLocaleString()} folders · ${scanProgress.scannedFiles.toLocaleString()} files (${formatBytes(scanProgress.totalBytes)})`
                    : "Inspecting dropped items…"}
                </p>
                {scanProgress?.currentPath && (
                  <p className="truncate text-[11px] font-mono text-muted-foreground max-w-full mx-auto">
                    {scanProgress.currentPath}
                  </p>
                )}
              </div>
              <Button type="button" variant="outline" size="sm" onClick={onCancelScan}>
                <X className="h-3.5 w-3.5" />
                Cancel scan
              </Button>
            </div>
          )}

          {/* Confirmation preview state */}
          {!scanning && discovery && (
            <div className="min-w-0 space-y-3.5">
              {/* Destination bar */}
              <div className="flex min-w-0 items-center justify-between gap-2 rounded-lg border border-border bg-muted/40 px-3 py-2 text-xs">
                <div className="min-w-0 flex-1 truncate text-muted-foreground">
                  Destination: <strong className="text-foreground">{destLabel}</strong>
                </div>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-8 sm:h-7 shrink-0 px-2.5 text-xs text-primary"
                  disabled={submitting}
                  onClick={() => setPickerOpen(true)}
                >
                  Change
                </Button>
              </div>

              {/* Metrics grid */}
              <div className="grid grid-cols-2 gap-2 sm:grid-cols-4">
                <div className="min-w-0 rounded-lg border border-border bg-card p-2.5">
                  <p className="text-[11px] text-muted-foreground">Subfolders</p>
                  <p className="text-sm font-semibold tabular-nums text-foreground">
                    {discovery.folderPaths.length.toLocaleString()}
                  </p>
                </div>
                <div className="min-w-0 rounded-lg border border-border bg-card p-2.5">
                  <p className="text-[11px] text-muted-foreground">Supported files</p>
                  <p className="text-sm font-semibold tabular-nums text-foreground">
                    {supportedCount.toLocaleString()}
                  </p>
                </div>
                <div className="min-w-0 rounded-lg border border-border bg-card p-2.5">
                  <p className="text-[11px] text-muted-foreground">Upload size</p>
                  <p className="text-sm font-semibold font-mono tabular-nums text-foreground truncate">
                    {formatBytes(totalToUploadBytes)}
                  </p>
                </div>
                <div className="min-w-0 rounded-lg border border-border bg-card p-2.5">
                  <p className="text-[11px] text-muted-foreground">Empty folders</p>
                  <p className="text-sm font-semibold tabular-nums text-foreground">
                    {emptyFolderCount.toLocaleString()}
                  </p>
                </div>
              </div>

              {/* Browser capability & empty-folder note */}
              {discovery.sourceKind === "webkitdirectory" && (
                <div className="flex min-w-0 items-start gap-2 rounded-lg border border-border bg-muted/20 px-3 py-2 text-[11px] leading-relaxed text-muted-foreground">
                  <Info className="mt-0.5 h-3.5 w-3.5 shrink-0 text-primary" />
                  <span className="min-w-0 break-words">
                    Selected via browser folder picker (<code className="font-mono">webkitdirectory</code>). Completely empty subfolders are not exposed by browsers in this mode; drag-and-drop preserves empty folders when supported.
                  </span>
                </div>
              )}

              {/* Quota estimate */}
              {availableBytes !== null && (
                <div
                  className={cn(
                    "flex min-w-0 items-start gap-2 rounded-lg border px-3 py-2 text-xs",
                    insufficientStorage
                      ? "border-destructive/40 bg-destructive/10 text-destructive"
                      : "border-border bg-muted/30 text-muted-foreground"
                  )}
                >
                  <HardDrive className="mt-0.5 h-3.5 w-3.5 shrink-0" />
                  <div className="min-w-0 space-y-0.5 break-words">
                    <p className="tabular-nums">
                      Available: <strong className="font-mono text-foreground">{formatBytes(availableBytes)}</strong> · Estimated remaining:{" "}
                      <strong className="font-mono">
                        {formatBytes(Math.max(0, estimatedRemaining ?? 0))}
                      </strong>
                    </p>
                    <p className="text-[11px] leading-relaxed">
                      {insufficientStorage
                        ? "Total size exceeds available storage. Already-completed files will be kept if quota fills up."
                        : "Storage availability is an estimate — quota is reserved atomically per file during upload."}
                    </p>
                  </div>
                </div>
              )}

              {/* Warnings: unsupported, duplicates, invalid paths, truncation */}
              {(unsupportedCount > 0 || discovery.truncatedByLimit) && (
                <div className="space-y-1.5 rounded-lg border border-warning/40 bg-warning/10 p-3 text-xs">
                  {unsupportedCount > 0 && (
                    <div className="flex items-start justify-between gap-2">
                      <span className="flex items-start gap-1.5 text-foreground">
                        <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
                        <span>
                          <strong>{unsupportedCount}</strong> file{unsupportedCount === 1 ? "" : "s"} skipped/unsupported
                          {discovery.duplicatePaths.length > 0 ? ` (${discovery.duplicatePaths.length} duplicate)` : ""}
                          {discovery.invalidPaths.length > 0 ? ` (${discovery.invalidPaths.length} invalid path)` : ""}.
                        </span>
                      </span>
                      <label className="inline-flex shrink-0 items-center gap-1.5 text-[11px] cursor-pointer">
                        <input
                          type="checkbox"
                          checked={excludeUnsupported}
                          onChange={(e) => setExcludeUnsupported(e.target.checked)}
                        />
                        Exclude
                      </label>
                    </div>
                  )}
                  {discovery.truncatedByLimit && (
                    <p className="text-[11px] text-foreground">{discovery.truncationReason}</p>
                  )}
                </div>
              )}

              {/* Preflight conflict warning */}
              {hasAnyConflict && (
                <div className="rounded-lg border border-warning/40 bg-warning/10 px-3 py-2 text-xs text-foreground">
                  <p className="font-medium flex items-center gap-1.5">
                    <AlertTriangle className="h-3.5 w-3.5 text-warning" />
                    Existing name conflicts detected in destination
                  </p>
                  <p className="mt-0.5 text-[11px] text-muted-foreground">
                    {[...folderConflicts, ...rootFileConflicts].slice(0, 5).join(", ")}
                    {folderConflicts.length + rootFileConflicts.length > 5 ? "…" : ""}
                  </p>
                </div>
              )}

              {/* Conflict resolution controls */}
              <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
                <div className="space-y-1.5 rounded-lg border border-border bg-muted/20 p-2.5">
                  <p className="text-[11px] font-medium text-foreground">If a folder exists</p>
                  <div className="flex flex-col gap-1 text-xs">
                    {(["MERGE", "KEEP_BOTH", "SKIP"] as FolderUploadConflictPolicy[]).map((p) => (
                      <label key={p} className="inline-flex items-center gap-2 cursor-pointer">
                        <input
                          type="radio"
                          name="folder-upload-policy"
                          checked={folderPolicy === p}
                          onChange={() => setFolderPolicy(p)}
                        />
                        <span>
                          {p === "MERGE"
                            ? "Merge (keep existing contents)"
                            : p === "KEEP_BOTH"
                              ? "Keep both (add suffix)"
                              : "Skip subtree"}
                        </span>
                      </label>
                    ))}
                  </div>
                </div>
                <div className="space-y-1.5 rounded-lg border border-border bg-muted/20 p-2.5">
                  <p className="text-[11px] font-medium text-foreground">If a file exists</p>
                  <div className="flex flex-col gap-1 text-xs">
                    {(["KEEP_BOTH", "CANCEL", "NEW_VERSION"] as DuplicatePolicy[]).map((p) => (
                      <label key={p} className="inline-flex items-center gap-2 cursor-pointer">
                        <input
                          type="radio"
                          name="file-upload-policy"
                          checked={filePolicy === p}
                          onChange={() => {
                            setFilePolicy(p);
                            setReplaceConfirmed(false);
                          }}
                        />
                        <span>
                          {p === "KEEP_BOTH"
                            ? "Keep both"
                            : p === "CANCEL"
                              ? "Skip duplicate"
                              : "Replace (new version)"}
                        </span>
                      </label>
                    ))}
                  </div>
                </div>
              </div>

              {filePolicy === "NEW_VERSION" && (
                <label className="flex cursor-pointer items-start gap-2 rounded-lg border border-warning/40 bg-warning/10 p-2.5 text-[11px] text-foreground">
                  <input
                    type="checkbox"
                    checked={replaceConfirmed}
                    onChange={(e) => setReplaceConfirmed(e.target.checked)}
                    className="mt-0.5"
                  />
                  <span>
                    I confirm existing files with matching names will receive a new active version (previous versions remain retained in version history).
                  </span>
                </label>
              )}

              {/* Expandable bounded directory preview */}
              <div className="min-w-0 rounded-lg border border-border bg-card overflow-hidden">
                <button
                  type="button"
                  onClick={() => setTreeExpanded((v) => !v)}
                  className="flex w-full min-w-0 items-center justify-between gap-2 px-3 py-2 text-xs font-medium text-foreground hover:bg-secondary/40 cursor-pointer"
                >
                  <span className="inline-flex shrink-0 items-center gap-1.5">
                    {treeExpanded ? <ChevronDown className="h-3.5 w-3.5" /> : <ChevronRight className="h-3.5 w-3.5" />}
                    Directory preview
                  </span>
                  <span className="min-w-0 truncate text-right text-[11px] text-muted-foreground tabular-nums">
                    {discovery.rootFolderNames.length > 0
                      ? discovery.rootFolderNames.slice(0, 3).join(", ")
                      : `${discovery.files.length} item(s)`}
                  </span>
                </button>
                {treeExpanded && (
                  <ul className="max-h-40 overflow-y-auto overflow-x-hidden border-t border-border px-2 py-1.5 text-[11px] space-y-0.5">
                    {previewLines.map((line) => (
                      <li
                        key={line.key}
                        className={cn(
                          "flex min-w-0 items-center gap-1.5 rounded px-1.5 py-0.5",
                          line.unsupported && "text-muted-foreground line-through"
                        )}
                        style={{ paddingLeft: `${Math.min(line.depth, 5) * 10 + 6}px` }}
                      >
                        {line.kind === "folder" ? (
                          <Folder className="h-3 w-3 shrink-0 text-primary/80" />
                        ) : (
                          <span className="h-1.5 w-1.5 shrink-0 rounded-full bg-muted-foreground/60" />
                        )}
                        <span className="min-w-0 flex-1 break-words leading-snug">{line.label}</span>
                        {line.unsupported && (
                          <Badge variant="outline" className="ml-auto shrink-0 text-[9px] py-0">Skipped</Badge>
                        )}
                      </li>
                    ))}
                    {discovery.folderPaths.length + discovery.files.length > PREVIEW_NODE_LIMIT && (
                      <li className="px-2 py-1 text-[10px] text-muted-foreground">
                        …and {(discovery.folderPaths.length + discovery.files.length - PREVIEW_NODE_LIMIT).toLocaleString()} more entries
                      </li>
                    )}
                  </ul>
                )}
              </div>
            </div>
          )}
          </div>

          <DialogFooter className="shrink-0 gap-2 border-t border-border/60 bg-card px-4 py-3 sm:px-6 sm:py-4">
            <Button
              type="button"
              variant="outline"
              disabled={submitting}
              onClick={() => (scanning ? onCancelScan() : onOpenChange(false))}
            >
              Cancel
            </Button>
            {!scanning && discovery && (
              <Button
                type="button"
                disabled={!canConfirm}
                onClick={() =>
                  void onConfirm({
                    discovery,
                    destinationFolderId: destFolderId,
                    destinationLabel: destLabel,
                    folderConflictPolicy: folderPolicy,
                    fileConflictPolicy: filePolicy,
                    excludeUnsupported,
                  })
                }
              >
                {submitting && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
                Upload {supportedCount.toLocaleString()} file{supportedCount === 1 ? "" : "s"}
              </Button>
            )}
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Reuse existing paginated destination picker for changing folder upload target */}
      <MoveCopyDialog
        open={pickerOpen}
        mode="move"
        items={[{ entryType: "FILE", id: "__folder_upload_dest__" }]}
        itemSummaryLabel={discovery?.rootFolderNames.join(", ") || "selected folder"}
        currentFolderId={destFolderId}
        busy={false}
        onOpenChange={setPickerOpen}
        onConfirm={async (newDestId) => {
          setDestFolderId(newDestId);
          setDestLabel(newDestId ? "Selected folder" : "My Files");
          setPickerOpen(false);
        }}
      />
    </>
  );
}

