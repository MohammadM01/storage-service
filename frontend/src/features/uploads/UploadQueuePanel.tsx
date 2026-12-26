import { useRef, useState, type ChangeEvent } from "react";
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  ChevronRight,
  ChevronUp,
  Folder,
  Loader2,
  Pause,
  Play,
  RotateCcw,
  Trash2,
  Upload,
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
import { Progress } from "@/components/ui/progress";
import { ACCEPT_ATTRIBUTE } from "@/lib/constants";
import { formatBytes, formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import { useOperationProgress } from "@/features/files/OperationProgressContext";
import { isOperationActive, type BulkOperationState, type OperationResult } from "@/features/files/operationsApi";
import type { ResumableSessionSummary } from "./multipartApi";
import type { UploadItemStatus } from "./types";
import { useUploads } from "./UploadContext";

function formatEta(seconds: number | null): string | null {
  if (seconds === null || !Number.isFinite(seconds) || seconds <= 0) return null;
  if (seconds < 60) return `${seconds}s left`;
  const m = Math.floor(seconds / 60);
  const s = seconds % 60;
  return `${m}m ${s}s left`;
}

function statusBadge(status: UploadItemStatus): { label: string; variant: "success" | "destructive" | "secondary" | "warning" | "outline" } {
  switch (status) {
    case "hashing":
      return { label: "Checksumming", variant: "secondary" };
    case "uploading":
      return { label: "Uploading", variant: "secondary" };
    case "paused":
      return { label: "Paused", variant: "warning" };
    case "reconnecting":
      return { label: "Reconnecting", variant: "warning" };
    case "confirming":
      return { label: "Confirming", variant: "secondary" };
    case "verifying":
      return { label: "Verifying", variant: "secondary" };
    case "scanning":
      return { label: "Scanning", variant: "warning" };
    case "completed":
      return { label: "Completed", variant: "success" };
    case "failed":
      return { label: "Failed", variant: "destructive" };
    case "canceled":
      return { label: "Cancelled", variant: "outline" };
    case "skipped":
      return { label: "Skipped", variant: "outline" };
    default:
      return { label: "Queued", variant: "secondary" };
  }
}

function opStatusBadge(state: BulkOperationState): {
  label: string;
  variant: "success" | "destructive" | "secondary" | "warning" | "outline";
} {
  switch (state) {
    case "QUEUED":
      return { label: "Queued", variant: "secondary" };
    case "RUNNING":
      return { label: "Running", variant: "secondary" };
    case "CANCELLING":
      return { label: "Cancelling", variant: "warning" };
    case "CANCELLED":
      return { label: "Cancelled", variant: "outline" };
    case "COMPLETED":
      return { label: "Completed", variant: "success" };
    case "PARTIALLY_COMPLETED":
      return { label: "Partial", variant: "warning" };
    case "FAILED":
      return { label: "Failed", variant: "destructive" };
  }
}

function opTypeLabel(op: OperationResult): string {
  switch (op.operationType) {
    case "MOVE":
      return "Move";
    case "COPY":
      return "Copy";
    case "DELETE":
      return "Delete";
    case "RESTORE":
      return "Restore";
  }
}

export function UploadQueuePanel() {
  const {
    items,
    groups,
    resumableSessions,
    drawerOpen,
    setDrawerOpen,
    pauseUpload,
    resumeUpload,
    pauseGroup,
    resumeGroup,
    cancelGroup,
    retryGroupFailed,
    dismissGroup,
    resumeServerSession,
    resumeServerProcessing,
    cancelServerSession,
    cancelUpload,
    retryUpload,
    removeItem,
    clearCompleted,
  } = useUploads();
  const {
    operations,
    activeCount: activeOpCount,
    drawerRequested: opsDrawerRequested,
    clearDrawerRequest: clearOpsDrawerRequest,
    cancel: cancelBulkOp,
    retry: retryBulkOp,
    dismiss: dismissBulkOp,
  } = useOperationProgress();

  const [minimized, setMinimized] = useState(false);
  const [tab, setTab] = useState<"active" | "resumable" | "operations">("active");
  const [cancelConfirmId, setCancelConfirmId] = useState<string | null>(null);
  const [cancelingRemote, setCancelingRemote] = useState(false);
  const [expandedGroups, setExpandedGroups] = useState<Set<string>>(() => new Set());

  const reselectInputRef = useRef<HTMLInputElement>(null);
  const reselectTargetRef = useRef<ResumableSessionSummary | null>(null);

  // Stay accessible whenever there are active queue items, groups, resumable sessions, or bulk ops.
  const hasAny = items.length > 0 || groups.length > 0 || resumableSessions.length > 0 || operations.length > 0;
  if (!hasAny) return null;

  const standaloneItems = items.filter((it) => !it.groupId);
  const toggleGroupExpand = (gid: string) => {
    setExpandedGroups((prev) => {
      const next = new Set(prev);
      if (next.has(gid)) next.delete(gid);
      else next.add(gid);
      return next;
    });
  };

  // Derived visibility & active tab (zero setState during render or effects).
  const isDrawerVisible = drawerOpen || opsDrawerRequested;
  const activeTab: "active" | "resumable" | "operations" = opsDrawerRequested ? "operations" : tab;
  const selectTab = (next: "active" | "resumable" | "operations") => {
    setTab(next);
    if (opsDrawerRequested) clearOpsDrawerRequest();
  };
  const activeCount = items.filter((it) =>
    ["queued", "hashing", "uploading", "reconnecting", "confirming", "verifying", "scanning"].includes(it.status)
  ).length;
  const attentionCount =
    items.filter((it) => ["paused", "failed"].includes(it.status)).length +
    groups.filter((g) => Boolean(g.needsReselection) && !g.cancelled).length;
  const completedCount = items.filter((it) => it.status === "completed").length;

  const handleTriggerReselect = (session: ResumableSessionSummary) => {
    reselectTargetRef.current = session;
    reselectInputRef.current?.click();
  };

  const handleReselectPicked = (e: ChangeEvent<HTMLInputElement>) => {
    const picked = e.target.files?.[0];
    const target = reselectTargetRef.current;
    e.target.value = "";
    reselectTargetRef.current = null;
    if (!picked || !target) return;
    void resumeServerSession(target, picked).then((resumed) => {
      if (resumed) {
        setTab("active");
      }
    });
  };

  const handleConfirmCancelRemote = async () => {
    if (!cancelConfirmId) return;
    setCancelingRemote(true);
    try {
      const matchedItem = items.find((it) => it.serverUploadId === cancelConfirmId);
      const matchedRemote = resumableSessions.find((s) => s.uploadId === cancelConfirmId);
      const isShared = Boolean(matchedItem?.sharedTarget || matchedRemote?.shared);
      await cancelServerSession(cancelConfirmId, isShared);
      setCancelConfirmId(null);
    } finally {
      setCancelingRemote(false);
    }
  };

  if (!isDrawerVisible) {
    if (activeCount === 0 && attentionCount === 0 && resumableSessions.length === 0 && activeOpCount === 0 && operations.length === 0) {
      return null;
    }
    return (
      <>
        <button
          type="button"
          onClick={() => {
            setDrawerOpen(true);
            selectTab(
              activeOpCount > 0 || (items.length === 0 && groups.length === 0 && resumableSessions.length === 0)
                ? "operations"
                : items.length === 0 && groups.length === 0 && resumableSessions.length > 0
                  ? "resumable"
                  : "active"
            );
          }}
          className="fixed bottom-4 right-4 z-40 inline-flex items-center gap-2 rounded-full border border-border bg-card px-4 py-2 text-xs font-medium text-foreground shadow-lg hover:border-primary/50 cursor-pointer"
        >
          {activeCount > 0 || activeOpCount > 0 ? (
            <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />
          ) : (
            <Upload className="h-3.5 w-3.5 text-primary" />
          )}
          <span>
            {activeOpCount > 0
              ? `${activeOpCount} operation${activeOpCount === 1 ? "" : "s"} running`
              : activeCount > 0
                ? `${activeCount} uploading`
                : attentionCount > 0
                  ? `${attentionCount} need attention`
                  : resumableSessions.length > 0
                    ? `${resumableSessions.length} resumable`
                    : `${operations.length} operation${operations.length === 1 ? "" : "s"}`}
          </span>
        </button>
        <input
          ref={reselectInputRef}
          type="file"
          accept={ACCEPT_ATTRIBUTE}
          onChange={handleReselectPicked}
          className="hidden"
        />
      </>
    );
  }

  return (
    <>
      <aside
        aria-label="Upload manager"
        className="fixed bottom-3 right-3 sm:bottom-4 sm:right-4 z-40 w-[calc(100%-1.5rem)] sm:w-[calc(100%-2rem)] max-w-md max-h-[calc(100dvh-5rem)] flex flex-col overflow-hidden rounded-xl border border-border bg-card shadow-panel"
      >
        <div className="flex shrink-0 items-center justify-between gap-2 border-b border-border bg-secondary/40 px-3 sm:px-4 py-2.5">
          <div className="flex items-center gap-1 rounded-lg bg-background/70 p-0.5">
            <button
              type="button"
              onClick={() => selectTab("active")}
              className={cn(
                "rounded-md px-2 py-1 text-[11px] font-medium transition-colors cursor-pointer",
                activeTab === "active" ? "bg-secondary text-foreground" : "text-muted-foreground hover:text-foreground"
              )}
            >
              Active ({items.length})
            </button>
            <button
              type="button"
              onClick={() => selectTab("resumable")}
              className={cn(
                "rounded-md px-2 py-1 text-[11px] font-medium transition-colors cursor-pointer",
                activeTab === "resumable" ? "bg-secondary text-foreground" : "text-muted-foreground hover:text-foreground"
              )}
            >
              Resumable ({resumableSessions.length})
            </button>
            <button
              type="button"
              onClick={() => selectTab("operations")}
              className={cn(
                "rounded-md px-2 py-1 text-[11px] font-medium transition-colors cursor-pointer",
                activeTab === "operations" ? "bg-secondary text-foreground" : "text-muted-foreground hover:text-foreground"
              )}
            >
              Ops ({activeOpCount > 0 ? `${activeOpCount} active` : operations.length})
            </button>
          </div>
          <div className="flex items-center gap-1">
            {activeTab === "active" && completedCount > 0 && !minimized && (
              <button
                type="button"
                onClick={clearCompleted}
                className="rounded px-1.5 py-0.5 text-[11px] font-medium text-muted-foreground hover:bg-secondary hover:text-foreground cursor-pointer"
              >
                Clear done
              </button>
            )}
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="h-6 w-6"
              onClick={() => setMinimized((m) => !m)}
              aria-label={minimized ? "Expand upload manager" : "Minimize upload manager"}
            >
              {minimized ? <ChevronUp className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="icon-sm"
              className="h-6 w-6"
              onClick={() => {
                setDrawerOpen(false);
                if (opsDrawerRequested) clearOpsDrawerRequest();
              }}
              aria-label="Hide upload manager"
            >
              <X className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>

        {!minimized && activeTab === "active" && (
          <ul className="max-h-80 divide-y divide-border overflow-y-auto">
            {groups.length === 0 && standaloneItems.length === 0 ? (
              <li className="px-4 py-6 text-center text-xs text-muted-foreground">
                No active transfers in this tab.
              </li>
            ) : (
              <>
                {groups.map((grp) => {
                  const gItems = items.filter((it) => it.groupId === grp.groupId);
                  const completed = gItems.filter((it) => it.status === "completed").length;
                  const failed = gItems.filter((it) => it.status === "failed").length;
                  const canceled = gItems.filter((it) => it.status === "canceled").length;
                  const skipped = grp.skippedCount + gItems.filter((it) => it.status === "skipped").length;
                  const verifying = gItems.filter((it) => it.status === "verifying").length;
                  const scanning = gItems.filter((it) => it.status === "scanning").length;
                  const pausedCap = gItems.filter(
                    (it) => it.status === "paused" && it.errorCode === "STORAGE_CAP_EXCEEDED"
                  ).length;
                  const uploading = gItems.filter((it) =>
                    ["hashing", "uploading", "reconnecting", "confirming"].includes(it.status)
                  ).length;
                  const pending = gItems.filter((it) => it.status === "queued").length;
                  const totalBytes = gItems.reduce((acc, it) => acc + Math.max(0, it.file.size), 0);
                  const uploadedBytes = gItems.reduce(
                    (acc, it) =>
                      it.status === "completed"
                        ? acc + Math.max(0, it.file.size)
                        : acc + Math.min(Math.max(0, it.uploadedBytes), Math.max(0, it.file.size)),
                    0
                  );
                  const hasPendingSecurity = verifying > 0 || scanning > 0 || pausedCap > 0;
                  const rawPct = totalBytes > 0 ? Math.round((uploadedBytes / totalBytes) * 100) : (completed > 0 || grp.emptyFoldersCount > 0 ? 100 : 0);
                  // Never report 100% completed while verification or required malware scanning remains pending!
                  const pct = hasPendingSecurity ? Math.min(99, rawPct) : Math.min(100, rawPct);
                  const activeSpeed = gItems.reduce((acc, it) => acc + (it.speedBytesPerSec ?? 0), 0);
                  const remainingBytes = Math.max(0, totalBytes - uploadedBytes);
                  const eta = activeSpeed > 0 ? formatEta(Math.ceil(remainingBytes / activeSpeed)) : null;
                  const groupActive = pending > 0 || uploading > 0 || verifying > 0 || scanning > 0;
                  const isExpanded = expandedGroups.has(grp.groupId);
                  const retryableFailed = gItems.filter((it) => it.status === "failed" && it.retryable).length;

                  const displayTotalFiles =
                    grp.needsReselection && gItems.length === 0 ? grp.totalFiles : gItems.length;
                  const displayTotalBytes =
                    grp.needsReselection && gItems.length === 0 ? grp.totalBytes : totalBytes;

                  return (
                    <li key={`grp-${grp.groupId}`} className="bg-muted/15 px-4 py-3 space-y-2">
                      <div className="flex items-start justify-between gap-2">
                        <button
                          type="button"
                          onClick={() => toggleGroupExpand(grp.groupId)}
                          className="flex min-w-0 flex-1 items-start gap-2 text-left cursor-pointer"
                          aria-expanded={isExpanded}
                        >
                          {isExpanded ? (
                            <ChevronDown className="mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                          ) : (
                            <ChevronRight className="mt-0.5 h-3.5 w-3.5 shrink-0 text-muted-foreground" />
                          )}
                          <div className="min-w-0 flex-1 space-y-0.5">
                            <div className="flex items-center gap-1.5">
                              <Folder className="h-3.5 w-3.5 shrink-0 text-primary" />
                              <p className="truncate text-xs font-medium text-foreground">{grp.rootName}</p>
                              <Badge
                                variant={
                                  grp.cancelled
                                    ? "outline"
                                    : grp.needsReselection && gItems.length === 0
                                      ? "warning"
                                      : pausedCap > 0 && !groupActive
                                        ? "warning"
                                        : failed > 0 && !groupActive
                                          ? "destructive"
                                          : scanning > 0
                                            ? "warning"
                                            : groupActive
                                              ? "secondary"
                                              : "success"
                                }
                                className="text-[10px] py-0 shrink-0"
                              >
                                {grp.cancelled
                                  ? "Cancelled"
                                  : grp.needsReselection && gItems.length === 0
                                    ? "Reselect folder"
                                    : grp.paused
                                      ? "Paused"
                                      : scanning > 0
                                        ? "Scanning"
                                        : verifying > 0
                                          ? "Verifying"
                                          : pausedCap > 0 && !groupActive
                                            ? "Paused (provider limit)"
                                            : groupActive
                                              ? `${pct}%`
                                              : failed > 0
                                                ? `${failed} failed`
                                                : "Completed"}
                              </Badge>
                            </div>
                            <p className="text-[11px] text-muted-foreground truncate">
                              to {grp.destinationLabel} ·{" "}
                              {grp.needsReselection && gItems.length === 0
                                ? `${displayTotalFiles} file${displayTotalFiles === 1 ? "" : "s"} awaiting reselection`
                                : `${completed}/${displayTotalFiles} files`}
                              {displayTotalBytes > 0
                                ? grp.needsReselection && gItems.length === 0
                                  ? ` · ${formatBytes(displayTotalBytes)}`
                                  : ` · ${formatBytes(uploadedBytes)} / ${formatBytes(displayTotalBytes)}`
                                : ""}
                              {activeSpeed > 0 ? ` · ${formatBytes(Math.round(activeSpeed))}/s` : ""}
                              {eta ? ` · ${eta}` : ""}
                            </p>
                            <p className="text-[10px] font-mono text-muted-foreground tabular-nums">
                              {[
                                pending > 0 ? `${pending} queued` : "",
                                uploading > 0 ? `${uploading} uploading` : "",
                                verifying > 0 ? `${verifying} verifying` : "",
                                scanning > 0 ? `${scanning} scanning` : "",
                                pausedCap > 0 ? `${pausedCap} paused` : "",
                                failed > 0 ? `${failed} failed` : "",
                                skipped > 0 ? `${skipped} skipped` : "",
                                canceled > 0 ? `${canceled} cancelled` : "",
                              ].filter(Boolean).join(" · ")}
                            </p>
                          </div>
                        </button>
                        <div className="flex shrink-0 items-center gap-0.5">
                          {groupActive && !grp.paused && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6"
                              onClick={() => pauseGroup(grp.groupId)}
                              aria-label={`Pause folder upload ${grp.rootName}`}
                              title="Pause group"
                            >
                              <Pause className="h-3 w-3" />
                            </Button>
                          )}
                          {grp.paused && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6"
                              onClick={() => resumeGroup(grp.groupId)}
                              aria-label={`Resume folder upload ${grp.rootName}`}
                              title="Resume group"
                            >
                              <Play className="h-3 w-3" />
                            </Button>
                          )}
                          {retryableFailed > 0 && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6 text-primary"
                              onClick={() => retryGroupFailed(grp.groupId)}
                              aria-label={`Retry failed files in ${grp.rootName}`}
                              title="Retry failed files only"
                            >
                              <RotateCcw className="h-3 w-3" />
                            </Button>
                          )}
                          {groupActive || grp.paused ? (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6 text-destructive"
                              onClick={() => void cancelGroup(grp.groupId)}
                              aria-label={`Cancel folder upload ${grp.rootName}`}
                              title="Cancel group"
                            >
                              <X className="h-3.5 w-3.5" />
                            </Button>
                          ) : (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6"
                              onClick={() => dismissGroup(grp.groupId)}
                              aria-label={`Dismiss folder upload ${grp.rootName}`}
                              title="Dismiss group"
                            >
                              <X className="h-3.5 w-3.5" />
                            </Button>
                          )}
                        </div>
                      </div>
                      <Progress
                        value={pct}
                        className="h-1.5"
                        indicatorClassName={
                          scanning > 0 || verifying > 0
                            ? "bg-amber-500 animate-pulse"
                            : grp.cancelled
                              ? "bg-muted-foreground"
                              : grp.needsReselection && gItems.length === 0
                                ? "bg-amber-500"
                                : failed > 0 && !groupActive
                                  ? "bg-destructive"
                                  : "bg-primary"
                        }
                        label={`Progress for folder ${grp.rootName}`}
                      />
                      {grp.needsReselection && gItems.length === 0 && !grp.cancelled && (
                        <p className="rounded-md border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[11px] leading-snug text-foreground">
                          Page refreshed before finishing. Reselect this folder (with{" "}
                          <span className="font-medium">Merge</span>) or resume saved chunks in the{" "}
                          <button
                            type="button"
                            onClick={() => selectTab("resumable")}
                            className="underline font-medium cursor-pointer"
                          >
                            Resumable
                          </button>{" "}
                          tab — completed files will not be duplicated.
                        </p>
                      )}
                      {isExpanded && gItems.length > 0 && (
                        <ul className="mt-1.5 max-h-40 divide-y divide-border/60 overflow-y-auto rounded-md border border-border bg-card px-2 py-1 text-[11px]">
                          {gItems.slice(0, 60).map((it) => {
                            const b = statusBadge(it.status);
                            return (
                              <li key={it.id} className="py-1 space-y-1">
                                <div className="flex items-center justify-between gap-2">
                                  <span className="min-w-0 flex-1 truncate font-mono text-[10px] text-foreground">
                                    {it.relativePath ?? it.file.name}
                                  </span>
                                  <Badge variant={b.variant} className="text-[9px] py-0 shrink-0">
                                    {b.label}
                                  </Badge>
                                  {(it.status === "failed" || it.status === "canceled") && it.retryable && (
                                    <button
                                      type="button"
                                      aria-label={`Retry ${it.file.name}`}
                                      title="Retry file"
                                      onClick={() => retryUpload(it.id)}
                                      className="text-primary hover:text-primary/80 cursor-pointer"
                                    >
                                      <RotateCcw className="h-3 w-3" />
                                    </button>
                                  )}
                                  {(it.status === "queued" || it.status === "uploading") && (
                                    <button
                                      type="button"
                                      aria-label={`Cancel ${it.file.name}`}
                                      onClick={() => cancelUpload(it.id)}
                                      className="text-muted-foreground hover:text-destructive cursor-pointer"
                                    >
                                      <X className="h-3 w-3" />
                                    </button>
                                  )}
                                </div>
                                {(it.status === "failed" || it.status === "canceled" || it.status === "skipped") &&
                                  (it.errorMessage || it.errorCode) && (
                                    <p className="text-[10px] leading-snug text-destructive break-words">
                                      {it.errorMessage ?? `Failed (${it.errorCode})`}
                                      {it.errorCode && !it.errorMessage?.includes(it.errorCode)
                                        ? ` [${it.errorCode}]`
                                        : ""}
                                    </p>
                                  )}
                                {it.status === "paused" && it.errorMessage && (
                                  <p className="text-[10px] leading-snug text-amber-600 dark:text-amber-400 break-words">
                                    {it.errorMessage}
                                  </p>
                                )}
                              </li>
                            );
                          })}
                          {gItems.length > 60 && (
                            <li className="py-1 text-center text-[10px] text-muted-foreground">
                              …and {gItems.length - 60} more files
                            </li>
                          )}
                        </ul>
                      )}
                    </li>
                  );
                })}
                {standaloneItems.map((item) => {
                const badge = statusBadge(item.status);
                const eta = formatEta(item.etaSeconds);
                const speed =
                  item.speedBytesPerSec && item.speedBytesPerSec > 0
                    ? `${formatBytes(Math.round(item.speedBytesPerSec))}/s`
                    : null;
                const isRunning = [
                  "hashing",
                  "uploading",
                  "reconnecting",
                  "confirming",
                  "verifying",
                  "scanning",
                ].includes(item.status);

                return (
                  <li key={item.id} className="px-4 py-3 space-y-2">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <p className="truncate text-xs font-medium text-foreground">
                            {item.resultDisplayName ?? item.targetDisplayName ?? item.file.name}
                          </p>
                          {item.sharedTarget && (
                            <Badge variant="outline" className="text-[10px] py-0 shrink-0 border-primary/40 text-primary">
                              Shared{item.sharedTarget.folderName ? ` · ${item.sharedTarget.folderName}` : ""}
                            </Badge>
                          )}
                          <Badge variant={badge.variant} className="text-[10px] py-0 shrink-0">
                            {badge.label}
                          </Badge>
                        </div>
                        <p className="text-[11px] font-mono text-muted-foreground tabular-nums">
                          {item.status === "hashing" &&
                            `Computing SHA-256… ${item.progress}%`}
                          {item.status === "verifying" &&
                            "Assembled · Verifying full-file SHA-256 on server…"}
                          {item.status === "scanning" &&
                            "Quarantined · Security scan in progress before activation…"}
                          {item.status === "confirming" &&
                            "Transfer complete · Finalizing on server…"}
                          {item.status === "completed" &&
                            `${formatBytes(item.file.size)} · ${item.replayed ? "Already saved" : "Verified & saved"}`}
                          {(item.status === "failed" || item.status === "canceled") &&
                            (item.errorMessage ?? "Upload stopped")}
                          {item.status === "paused" && item.errorCode === "STORAGE_CAP_EXCEEDED" &&
                            (item.errorMessage ?? "Upload received. Verification is temporarily paused due to a storage provider limit. We'll retry automatically.")}
                          {(item.status === "uploading" ||
                            (item.status === "paused" && item.errorCode !== "STORAGE_CAP_EXCEEDED") ||
                            item.status === "reconnecting" ||
                            item.status === "queued") && (
                            <>
                              {formatBytes(item.uploadedBytes)} / {formatBytes(item.file.size)}
                              {item.mode === "MULTIPART" && item.totalParts
                                ? ` · ${item.completedParts ?? 0}/${item.totalParts} parts`
                                : ""}
                              {speed ? <> · <span className="whitespace-nowrap">{speed}</span></> : ""}
                              {eta ? <> · <span className="whitespace-nowrap">{eta}</span></> : ""}
                            </>
                          )}
                        </p>
                      </div>

                      <div className="flex shrink-0 items-center gap-0.5">
                        {isRunning && <Loader2 className="h-3.5 w-3.5 animate-spin text-primary mr-1" />}
                        {item.status === "completed" && <CheckCircle2 className="h-4 w-4 text-primary mr-1" />}
                        {(item.status === "failed" || item.status === "canceled") && (
                          <AlertCircle className="h-4 w-4 text-destructive mr-1" />
                        )}

                        {item.mode === "MULTIPART" && item.status === "uploading" && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-6 w-6"
                            onClick={() => pauseUpload(item.id)}
                            aria-label={`Pause ${item.file.name}`}
                            title="Pause"
                          >
                            <Pause className="h-3.5 w-3.5" />
                          </Button>
                        )}
                        {item.mode === "MULTIPART" &&
                          item.status === "paused" &&
                          item.errorCode !== "STORAGE_CAP_EXCEEDED" && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-6 w-6"
                            onClick={() => resumeUpload(item.id)}
                            aria-label={`Resume ${item.file.name}`}
                            title="Resume"
                          >
                            <Play className="h-3.5 w-3.5" />
                          </Button>
                        )}
                        {(item.status === "failed" || item.status === "canceled") && item.retryable && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-6 w-6"
                            onClick={() => retryUpload(item.id)}
                            aria-label={`Retry ${item.file.name}`}
                            title="Retry upload"
                          >
                            <RotateCcw className="h-3.5 w-3.5" />
                          </Button>
                        )}

                        {isRunning || item.status === "queued" || item.status === "paused" ? (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-6 w-6 text-destructive hover:text-destructive"
                            onClick={() =>
                              item.mode === "MULTIPART" && item.serverUploadId
                                ? setCancelConfirmId(item.serverUploadId)
                                : cancelUpload(item.id)
                            }
                            aria-label={`Cancel ${item.file.name}`}
                            title="Cancel upload"
                          >
                            <X className="h-3.5 w-3.5" />
                          </Button>
                        ) : (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            className="h-6 w-6"
                            onClick={() => removeItem(item.id)}
                            aria-label={`Dismiss ${item.file.name}`}
                            title="Dismiss"
                          >
                            <X className="h-3.5 w-3.5" />
                          </Button>
                        )}
                      </div>
                    </div>

                    {(isRunning || item.status === "paused") && (
                      <Progress
                        value={
                          item.status === "confirming" ||
                          item.status === "verifying" ||
                          item.status === "scanning"
                            ? Math.min(99, item.progress || 99)
                            : item.progress
                        }
                        className="h-1.5"
                        indicatorClassName={
                          item.status === "verifying" ||
                          item.status === "confirming" ||
                          item.status === "scanning"
                            ? "bg-amber-500 animate-pulse"
                            : item.status === "paused" || item.status === "reconnecting"
                              ? "bg-amber-500"
                              : "bg-primary"
                        }
                        label={`Upload progress for ${item.file.name}`}
                      />
                    )}
                  </li>
                );
              })}
              </>
            )}
          </ul>
        )}

        {!minimized && activeTab === "resumable" && (
          <ul className="max-h-80 divide-y divide-border overflow-y-auto">
            {resumableSessions.length === 0 ? (
              <li className="px-4 py-6 text-center text-xs text-muted-foreground">
                No pending resumable uploads.
              </li>
            ) : (
              resumableSessions.map((s) => {
                const pct =
                  s.expectedSizeBytes > 0
                    ? Math.round((s.verifiedBytes / s.expectedSizeBytes) * 100)
                    : 0;
                const isCapPaused =
                  (s.sessionState === "PENDING_VERIFICATION" || s.sessionState === "PENDING_SCAN") &&
                  s.errorCode === "STORAGE_CAP_EXCEEDED";
                const isServerProcessing =
                  !isCapPaused &&
                  (s.sessionState === "PENDING_VERIFICATION" ||
                    s.sessionState === "COMPLETING" ||
                    s.sessionState === "PENDING_SCAN");
                const canReselect = s.sessionState === "UPLOADING";
                return (
                  <li key={s.uploadId} className="px-4 py-3 space-y-2">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1">
                        <div className="flex items-center gap-1.5">
                          <p className="truncate text-xs font-medium text-foreground">{s.filename}</p>
                          {s.shared && (
                            <Badge variant="outline" className="text-[10px] py-0 shrink-0 border-primary/40 text-primary">
                              Shared
                            </Badge>
                          )}
                        </div>
                        <p className="mt-0.5 text-[11px] font-mono text-muted-foreground tabular-nums">
                          {formatBytes(s.verifiedBytes)} / {formatBytes(s.expectedSizeBytes)} ·{" "}
                          {s.completedParts}/{s.totalParts} parts · expires {formatRelativeDate(s.expiresAt)}
                        </p>
                      </div>
                      <Badge
                        variant={isCapPaused ? "warning" : isServerProcessing ? "secondary" : "warning"}
                        className="text-[10px] py-0 shrink-0"
                      >
                        {isCapPaused
                          ? "Paused (provider limit)"
                          : s.sessionState === "PENDING_SCAN"
                            ? "Scanning"
                            : isServerProcessing
                              ? "Verifying"
                              : s.sessionState}
                      </Badge>
                    </div>

                    <Progress
                      value={isCapPaused || isServerProcessing ? 99 : pct}
                      className="h-1.5"
                      indicatorClassName={isCapPaused ? "bg-amber-500" : undefined}
                      label={`Saved progress for ${s.filename}`}
                    />

                    {isCapPaused && (
                      <p className="rounded-md border border-amber-500/30 bg-amber-500/10 px-2.5 py-1.5 text-[11px] leading-snug text-foreground">
                        Upload received. Verification is temporarily paused due to a storage provider limit. We&apos;ll retry automatically.
                      </p>
                    )}

                    <div className="flex items-center gap-2 pt-0.5">
                      {canReselect && (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-7 px-2.5 text-xs"
                          onClick={() => handleTriggerReselect(s)}
                        >
                          <Upload className="h-3 w-3" />
                          Reselect file to resume
                        </Button>
                      )}
                      {isServerProcessing && (
                        <Button
                          type="button"
                          variant="outline"
                          size="sm"
                          className="h-7 px-2.5 text-xs"
                          onClick={() => {
                            setTab("active");
                            void resumeServerProcessing(s);
                          }}
                        >
                          <RotateCcw className="h-3 w-3" />
                          Resume {s.sessionState === "PENDING_SCAN" ? "scan" : "verification"}
                        </Button>
                      )}
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        className="h-7 px-2 text-xs text-destructive hover:bg-destructive/10 hover:text-destructive"
                        onClick={() => setCancelConfirmId(s.uploadId)}
                      >
                        <Trash2 className="h-3 w-3" />
                        Cancel
                      </Button>
                    </div>
                  </li>
                );
              })
            )}
          </ul>
        )}
        {!minimized && activeTab === "operations" && (
          <ul className="max-h-80 divide-y divide-border overflow-y-auto" aria-label="Bulk operations progress">
            {operations.length === 0 ? (
              <li className="px-4 py-6 text-center text-xs text-muted-foreground">
                No recent file operations.
              </li>
            ) : (
              operations.map((op) => {
                const badge = opStatusBadge(op.operationState);
                const active = isOperationActive(op);
                const done = op.completedItems + op.skippedItems + op.failedItems + op.cancelledItems;
                const pct = op.totalItems > 0 ? Math.min(100, Math.round((done / op.totalItems) * 100)) : 0;
                const canCancel = op.operationState === "QUEUED" || op.operationState === "RUNNING";
                const canRetry =
                  (op.operationState === "FAILED" || op.operationState === "PARTIALLY_COMPLETED") &&
                  op.failedItems > 0;
                return (
                  <li key={op.operationId} className="px-4 py-3 space-y-2">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1 space-y-1">
                        <div className="flex items-center gap-1.5">
                          <p className="truncate text-xs font-medium text-foreground">
                            {opTypeLabel(op)} ({op.totalItems} item{op.totalItems === 1 ? "" : "s"})
                          </p>
                          <Badge variant={badge.variant} className="text-[10px] py-0 shrink-0">
                            {badge.label}
                          </Badge>
                        </div>
                        <p className="text-[11px] font-mono text-muted-foreground tabular-nums">
                          {op.completedItems}/{op.totalItems} completed
                          {op.totalItems > 0 ? ` · ${pct}%` : ""}
                          {op.skippedItems > 0 ? ` · ${op.skippedItems} skipped` : ""}
                          {op.failedItems > 0 ? ` · ${op.failedItems} failed` : ""}
                          {op.cancelledItems > 0 ? ` · ${op.cancelledItems} cancelled` : ""}
                        </p>
                        {op.errorSummary && (
                          <p className="text-[11px] text-destructive">{op.errorSummary}</p>
                        )}
                      </div>
                      <div className="flex shrink-0 items-center gap-1">
                        {active && <Loader2 className="h-3.5 w-3.5 animate-spin text-primary" />}
                        {canRetry && (
                          <Button
                            type="button"
                            variant="outline"
                            size="sm"
                            className="h-6.5 px-2 text-[11px] gap-1"
                            onClick={() => void retryBulkOp(op.operationId)}
                            aria-label={`Retry failed items for operation ${op.operationId}`}
                          >
                            <RotateCcw className="h-3 w-3" />
                            Retry
                          </Button>
                        )}
                        {canCancel ? (
                          <Button
                            type="button"
                            variant="ghost"
                            size="sm"
                            className="h-6.5 px-2 text-[11px] text-destructive hover:bg-destructive/10 hover:text-destructive"
                            onClick={() => void cancelBulkOp(op.operationId)}
                            aria-label={`Cancel ${opTypeLabel(op)} operation`}
                          >
                            Cancel
                          </Button>
                        ) : (
                          !active && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              className="h-6 w-6"
                              onClick={() => dismissBulkOp(op.operationId)}
                              aria-label="Dismiss operation"
                              title="Dismiss"
                            >
                              <X className="h-3.5 w-3.5" />
                            </Button>
                          )
                        )}
                      </div>
                    </div>
                    {op.totalItems > 0 && (
                      <Progress
                        value={pct}
                        className="h-1.5"
                        indicatorClassName={
                          op.operationState === "FAILED"
                            ? "bg-destructive"
                            : op.operationState === "CANCELLING" || op.operationState === "PARTIALLY_COMPLETED"
                              ? "bg-amber-500"
                              : "bg-primary"
                        }
                        label={`${opTypeLabel(op)} operation progress`}
                      />
                    )}
                  </li>
                );
              })
            )}
          </ul>
        )}
      </aside>

      <input
        ref={reselectInputRef}
        type="file"
        accept={ACCEPT_ATTRIBUTE}
        onChange={handleReselectPicked}
        className="hidden"
      />

      <Dialog
        open={Boolean(cancelConfirmId)}
        onOpenChange={(next) => (!cancelingRemote && !next ? setCancelConfirmId(null) : undefined)}
      >
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>Cancel multipart upload?</DialogTitle>
            <DialogDescription className="pt-1 leading-relaxed">
              Uploaded chunks will be aborted and removed from storage. Reserved quota is released
              automatically once cleanup is confirmed.
            </DialogDescription>
          </DialogHeader>
          <DialogFooter>
            <Button variant="outline" onClick={() => setCancelConfirmId(null)} disabled={cancelingRemote}>
              Keep uploading
            </Button>
            <Button
              variant="destructive"
              onClick={() => void handleConfirmCancelRemote()}
              disabled={cancelingRemote}
            >
              {cancelingRemote && <Loader2 className="h-4 w-4 animate-spin" />}
              Cancel upload
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </>
  );
}
