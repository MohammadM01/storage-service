import { useRef, useState, type ChangeEvent } from "react";
import {
  AlertCircle,
  CheckCircle2,
  ChevronDown,
  ChevronUp,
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
    resumableSessions,
    drawerOpen,
    setDrawerOpen,
    pauseUpload,
    resumeUpload,
    resumeServerSession,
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

  const reselectInputRef = useRef<HTMLInputElement>(null);
  const reselectTargetRef = useRef<ResumableSessionSummary | null>(null);

  // Stay accessible whenever there are active queue items, resumable sessions, or bulk ops.
  const hasAny = items.length > 0 || resumableSessions.length > 0 || operations.length > 0;
  if (!hasAny) return null;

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
  const attentionCount = items.filter((it) =>
    ["paused", "failed"].includes(it.status)
  ).length;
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
      await cancelServerSession(cancelConfirmId);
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
              activeOpCount > 0 || (items.length === 0 && resumableSessions.length === 0)
                ? "operations"
                : items.length === 0 && resumableSessions.length > 0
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
        className="fixed bottom-4 right-4 z-40 w-[calc(100%-2rem)] max-w-md overflow-hidden rounded-xl border border-border bg-card shadow-panel"
      >
        <div className="flex items-center justify-between gap-2 border-b border-border bg-secondary/40 px-4 py-2.5">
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
            {items.length === 0 ? (
              <li className="px-4 py-6 text-center text-xs text-muted-foreground">
                No active transfers in this tab.
              </li>
            ) : (
              items.map((item) => {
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
                        <div className="flex items-center gap-1.5">
                          <p className="truncate text-xs font-medium text-foreground">
                            {item.resultDisplayName ?? item.targetDisplayName ?? item.file.name}
                          </p>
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
                          {(item.status === "uploading" ||
                            item.status === "paused" ||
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
                        {item.mode === "MULTIPART" && item.status === "paused" && (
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
                        value={item.status === "confirming" || item.status === "verifying" ? 100 : item.progress}
                        className="h-1.5"
                        indicatorClassName={
                          item.status === "verifying" || item.status === "confirming"
                            ? "bg-primary/60 animate-pulse"
                            : item.status === "paused" || item.status === "reconnecting"
                              ? "bg-amber-500"
                              : "bg-primary"
                        }
                        label={`Upload progress for ${item.file.name}`}
                      />
                    )}
                  </li>
                );
              })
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
                const canReselect = s.sessionState === "UPLOADING";
                return (
                  <li key={s.uploadId} className="px-4 py-3 space-y-2">
                    <div className="flex items-start justify-between gap-2">
                      <div className="min-w-0 flex-1">
                        <p className="truncate text-xs font-medium text-foreground">{s.filename}</p>
                        <p className="mt-0.5 text-[11px] font-mono text-muted-foreground tabular-nums">
                          {formatBytes(s.verifiedBytes)} / {formatBytes(s.expectedSizeBytes)} ·{" "}
                          {s.completedParts}/{s.totalParts} parts · expires {formatRelativeDate(s.expiresAt)}
                        </p>
                      </div>
                      <Badge
                        variant={s.sessionState === "PENDING_VERIFICATION" ? "secondary" : "warning"}
                        className="text-[10px] py-0 shrink-0"
                      >
                        {s.sessionState === "PENDING_VERIFICATION" ? "Verifying" : s.sessionState}
                      </Badge>
                    </div>

                    <Progress value={pct} className="h-1.5" label={`Saved progress for ${s.filename}`} />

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
