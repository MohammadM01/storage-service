import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useRef,
  useState,
  type ReactNode,
} from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { toast } from "sonner";
import axios from "axios";
import { apiClient } from "@/api/client";
import { storageClient } from "@/api/storageClient";
import { ACTIVITY_QUERY_KEY } from "@/features/activity/api";
import { ADMIN_QUERY_KEY } from "@/features/admin/api";
import { useAuth } from "@/features/auth/AuthContext";
import { FILES_QUERY_KEY, VERSION_HISTORY_QUERY_KEY } from "@/features/files/api";
import {
  cleanupEmptyFolders,
  ensureFolderBatch,
  FOLDERS_QUERY_KEY,
} from "@/features/files/foldersApi";
import type { FileUploadResponse } from "@/features/files/types";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import { useWorkspaceBootstrap } from "@/features/workspace/WorkspaceBootstrapContext";
import {
  isConstrainedUploadDevice,
  MAX_CONCURRENT_UPLOADS,
  MAX_PARALLEL_PARTS,
  MAX_PARALLEL_PARTS_MOBILE,
  MAX_SIMPLE_UPLOAD_BYTES,
  selectOptimalPartSizeBytes,
} from "@/lib/constants";
import { toApiClientError } from "@/lib/errors";
import { encodeUploadFilename, generateIdempotencyKey } from "@/lib/format";
import { computeBlobSha256Fast, computeFileSha256 } from "./hashFile";
import { runAdaptiveMultipartPool } from "./multipartWorkerPool";
import {
  cancelMultipartSession,
  completeMultipartSession,
  confirmMultipartPart,
  confirmMultipartPartsBatch,
  fetchTransferConfig,
  getMultipartSession,
  initiateMultipartUpload,
  listResumableSessions,
  pauseMultipartSession,
  presignMultipartPart,
  presignMultipartPartsBatch,
  removeLocalResumableRef,
  RESUMABLE_UPLOADS_QUERY_KEY,
  resumeMultipartSession,
  saveLocalResumableRef,
  uploadMultipartPart,
  verifyMultipartSession,
  type BatchConfirmItemInput,
  type MultipartSession,
  type PresignedPartResponse,
  type ResumableSessionSummary,
} from "./multipartApi";
import type { FolderUploadConfirmPlan } from "./FolderUploadPreviewDialog";
import type { DuplicatePolicy, SharedUploadTarget, UploadGroup, UploadQueueItem } from "./types";
import { validateUploadFile } from "./validation";

const MAX_AUTO_RETRIES = 3;
const RETRY_BASE_MS = 1_500;
const RETRY_CAP_MS = 15_000;
const VERIFY_POLL_INTERVAL_MS = 2_000;
const STORAGE_CAP_PAUSED_MESSAGE =
  "Upload received. Verification is temporarily paused due to a storage provider limit. We'll retry automatically.";

function isPausedForStorageCap(sessionState: string, errorCode: string | null | undefined): boolean {
  return (
    (sessionState === "PENDING_VERIFICATION" || sessionState === "PENDING_SCAN") &&
    errorCode === "STORAGE_CAP_EXCEEDED"
  );
}
const ENSURE_BATCH_CHUNK_SIZE = 200;
const PRESIGN_BATCH_SIZE = 32;
const CONFIRM_BATCH_SIZE = 4;
const PROGRESS_EMIT_INTERVAL_MS = 100;
const STALL_TIMEOUT_MS = 90_000;
const STALL_CHECK_INTERVAL_MS = 5_000;
const UPLOAD_GROUPS_STORAGE_PREFIX = "obstrix-upload-groups:";

function globalMultipartPartBudget(): number {
  return isConstrainedUploadDevice() ? 4 : 6;
}

function uploadGroupsStorageKey(userId: string): string {
  return `${UPLOAD_GROUPS_STORAGE_PREFIX}${userId}`;
}

function loadPersistedGroups(userId: string | null): UploadGroup[] {
  if (!userId || typeof window === "undefined") return [];
  try {
    const raw = window.sessionStorage.getItem(uploadGroupsStorageKey(userId));
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed
      .filter((g): g is UploadGroup => Boolean(g && typeof g === "object" && typeof g.groupId === "string"))
      .map((g) => ({
        groupId: g.groupId,
        batchId: typeof g.batchId === "string" ? g.batchId : undefined,
        rootName: typeof g.rootName === "string" ? g.rootName : "Folder upload",
        destinationFolderId: typeof g.destinationFolderId === "string" ? g.destinationFolderId : null,
        destinationLabel: typeof g.destinationLabel === "string" ? g.destinationLabel : "Root",
        folderConflictPolicy: g.folderConflictPolicy ?? "MERGE",
        fileConflictPolicy: g.fileConflictPolicy ?? "KEEP_BOTH",
        createdFolderIds: Array.isArray(g.createdFolderIds) ? g.createdFolderIds.slice(0, 2000) : [],
        totalFiles: Number.isFinite(g.totalFiles) ? g.totalFiles : 0,
        totalBytes: Number.isFinite(g.totalBytes) ? g.totalBytes : 0,
        skippedCount: Number.isFinite(g.skippedCount) ? g.skippedCount : 0,
        emptyFoldersCount: Number.isFinite(g.emptyFoldersCount) ? g.emptyFoldersCount : 0,
        paused: Boolean(g.paused),
        cancelled: Boolean(g.cancelled),
        createdAt: typeof g.createdAt === "string" ? g.createdAt : new Date().toISOString(),
        // After a browser refresh, in-memory File handles are gone; surface explicit reselection recovery.
        needsReselection: !g.cancelled && (g.totalFiles > 0 || Boolean(g.needsReselection)),
      }));
  } catch {
    return [];
  }
}

function persistGroups(userId: string | null, groups: UploadGroup[], items: UploadQueueItem[]): void {
  if (!userId || typeof window === "undefined") return;
  try {
    const key = uploadGroupsStorageKey(userId);
    // Persist ONLY unfinished, non-cancelled groups (never warn "Reselect folder" after completion!).
    const unfinished = groups.filter((g) => {
      if (g.cancelled) return false;
      const gItems = items.filter((it) => it.groupId === g.groupId);
      if (gItems.length === 0) {
        return Boolean(g.needsReselection);
      }
      return gItems.some((it) =>
        ["queued", "hashing", "uploading", "paused", "reconnecting", "confirming", "verifying", "scanning", "failed"].includes(it.status)
      );
    });
    if (unfinished.length === 0) {
      window.sessionStorage.removeItem(key);
      return;
    }
    // Persist strictly non-sensitive group metadata (zero URLs, tokens, or file contents).
    const safe = unfinished.slice(0, 20).map((g) => ({
      groupId: g.groupId,
      batchId: g.batchId,
      rootName: g.rootName,
      destinationFolderId: g.destinationFolderId,
      destinationLabel: g.destinationLabel,
      folderConflictPolicy: g.folderConflictPolicy,
      fileConflictPolicy: g.fileConflictPolicy,
      createdFolderIds: g.createdFolderIds.slice(0, 2000),
      totalFiles: g.totalFiles,
      totalBytes: g.totalBytes,
      skippedCount: g.skippedCount,
      emptyFoldersCount: g.emptyFoldersCount,
      paused: g.paused,
      cancelled: g.cancelled,
      createdAt: g.createdAt,
      needsReselection: g.needsReselection,
    }));
    window.sessionStorage.setItem(key, JSON.stringify(safe));
  } catch {
    // Storage quota or privacy mode: non-fatal.
  }
}

interface UploadContextValue {
  items: UploadQueueItem[];
  groups: UploadGroup[];
  resumableSessions: ResumableSessionSummary[];
  drawerOpen: boolean;
  setDrawerOpen: (open: boolean) => void;
  uploadsAvailable: boolean;
  uploadUnavailableReason: string | null;
  enqueueFiles: (files: File[], duplicatePolicy: DuplicatePolicy, destinationFolderId?: string | null) => void;
  enqueueSharedFiles: (files: File[], sharedTarget: SharedUploadTarget) => void;
  enqueueSharedNewVersion: (
    file: File,
    targetFileId: string,
    targetDisplayName: string,
    ifMatch: string | undefined,
    sharedTarget: SharedUploadTarget
  ) => void;
  enqueueFolderUpload: (plan: FolderUploadConfirmPlan) => Promise<void>;
  enqueueNewVersion: (
    file: File,
    targetFileId: string,
    targetDisplayName: string,
    ifMatch?: string
  ) => void;
  pauseUpload: (id: string) => void;
  resumeUpload: (id: string) => void;
  pauseGroup: (groupId: string) => void;
  resumeGroup: (groupId: string) => void;
  cancelGroup: (groupId: string) => Promise<void>;
  retryGroupFailed: (groupId: string) => void;
  dismissGroup: (groupId: string) => void;
  resumeServerSession: (session: ResumableSessionSummary, file: File) => Promise<boolean>;
  resumeServerProcessing: (session: ResumableSessionSummary) => Promise<void>;
  cancelServerSession: (uploadId: string, shared?: boolean) => Promise<void>;
  cancelUpload: (id: string) => void;
  retryUpload: (id: string) => void;
  removeItem: (id: string) => void;
  clearCompleted: () => void;
  refreshResumable: () => void;
  hasActiveUploads: boolean;
}

const UploadContext = createContext<UploadContextValue | null>(null);

function sleep(ms: number, signal?: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal?.aborted) {
      reject(new DOMException("Aborted", "AbortError"));
      return;
    }
    const timer = window.setTimeout(() => {
      signal?.removeEventListener("abort", onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      window.clearTimeout(timer);
      reject(new DOMException("Aborted", "AbortError"));
    };
    signal?.addEventListener("abort", onAbort, { once: true });
  });
}

function backoffDelayMs(attempt: number): number {
  const exp = Math.min(RETRY_CAP_MS, RETRY_BASE_MS * 2 ** Math.max(0, attempt - 1));
  return Math.max(300, Math.round(exp * (0.5 + Math.random() * 0.5)));
}

function partByteRange(totalSize: number, partSize: number, partNumber: number): { start: number; end: number } {
  const start = (partNumber - 1) * partSize;
  const end = Math.min(start + partSize, totalSize);
  return { start, end };
}

export function UploadProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const { user } = useAuth();
  const userId = user?.userId ?? null;
  const canUseStorage = Boolean(
    userId && user?.emailVerified && user?.approvalStatus === "APPROVED"
  );

  const [items, setItems] = useState<UploadQueueItem[]>([]);
  const [groups, setGroups] = useState<UploadGroup[]>(() => loadPersistedGroups(userId));
  const [drawerOpen, setDrawerOpen] = useState(false);

  const itemsRef = useRef<UploadQueueItem[]>([]);
  const groupsRef = useRef<UploadGroup[]>([]);
  const controllersRef = useRef<Map<string, AbortController>>(new Map());
  const pausedIdsRef = useRef<Set<string>>(new Set());
  const activeIdsRef = useRef<Set<string>>(new Set());
  const activeMultipartPartsRef = useRef<number>(0);
  const multipartPartWaitersRef = useRef<Array<() => void>>([]);

  useEffect(() => {
    itemsRef.current = items;
    groupsRef.current = groups;
    persistGroups(userId, groups, items);
  }, [groups, items, userId]);

  const acquireMultipartPartSlot = useCallback(async (signal: AbortSignal): Promise<boolean> => {
    if (signal.aborted) return false;
    if (activeMultipartPartsRef.current < globalMultipartPartBudget()) {
      activeMultipartPartsRef.current += 1;
      return true;
    }
    return new Promise<boolean>((resolve) => {
      const onWake = () => {
        signal.removeEventListener("abort", onAbort);
        if (signal.aborted) {
          resolve(false);
          return;
        }
        activeMultipartPartsRef.current += 1;
        resolve(true);
      };
      const onAbort = () => {
        const idx = multipartPartWaitersRef.current.indexOf(onWake);
        if (idx >= 0) multipartPartWaitersRef.current.splice(idx, 1);
        resolve(false);
      };
      signal.addEventListener("abort", onAbort, { once: true });
      multipartPartWaitersRef.current.push(onWake);
    });
  }, []);

  const releaseMultipartPartSlot = useCallback(() => {
    activeMultipartPartsRef.current = Math.max(0, activeMultipartPartsRef.current - 1);
    const next = multipartPartWaitersRef.current.shift();
    if (next) next();
  }, []);

  const bootstrap = useWorkspaceBootstrap();
  const transferConfigQuery = useQuery({
    queryKey: ["uploads", "config"],
    queryFn: fetchTransferConfig,
    enabled: canUseStorage && bootstrap.settled,
    staleTime: 10 * 60_000,
    refetchOnWindowFocus: false,
  });
  const directUploadsEnabledRef = useRef(false);
  const directOnlyTransfersRef = useRef(false);
  const uploadsAvailable = transferConfigQuery.data?.uploadsAvailable !== false;
  const uploadUnavailableReason =
    transferConfigQuery.data?.uploadUnavailableReason ??
    "Malware scanning is unavailable in this deployment, so new cloud uploads are paused. Nothing was uploaded or quarantined.";
  const uploadsAvailableRef = useRef(true);
  const uploadUnavailableReasonRef = useRef<string | null>(null);
  useEffect(() => {
    directUploadsEnabledRef.current = Boolean(transferConfigQuery.data?.directUploadsEnabled);
    directOnlyTransfersRef.current = Boolean(transferConfigQuery.data?.directOnlyTransfers);
    uploadsAvailableRef.current = uploadsAvailable;
    uploadUnavailableReasonRef.current = uploadUnavailableReason;
  }, [
    transferConfigQuery.data?.directOnlyTransfers,
    transferConfigQuery.data?.directUploadsEnabled,
    uploadsAvailable,
    uploadUnavailableReason,
  ]);

  const ensureUploadsAvailable = useCallback((): boolean => {
    if (!uploadsAvailableRef.current) {
      toast.error(
        uploadUnavailableReasonRef.current ??
          "Malware scanning is unavailable in this deployment, so new cloud uploads are paused. Nothing was uploaded or quarantined."
      );
      return false;
    }
    return true;
  }, []);

  const resumableQuery = useQuery({
    queryKey: RESUMABLE_UPLOADS_QUERY_KEY,
    queryFn: listResumableSessions,
    enabled: canUseStorage,
    staleTime: 60_000,
    refetchOnWindowFocus: false,
    refetchIntervalInBackground: false,
    refetchInterval: (q) => {
      const list = q.state.data;
      if (list && list.some((s) => s.sessionState === "PENDING_VERIFICATION" || s.sessionState === "COMPLETING")) {
        return 3_000;
      }
      return false;
    },
  });

  const updateItem = useCallback((id: string, patch: Partial<UploadQueueItem>) => {
    setItems((prev) => prev.map((it) => (it.id === id ? { ...it, ...patch } : it)));
  }, []);

  const invalidateTimerRef = useRef<number | null>(null);
  const pendingVersionRefreshRef = useRef(false);
  const pendingMultipartRefreshRef = useRef(false);

  // Debounced, targeted invalidation so 3 concurrent completions trigger 1 clean refresh
  // instead of a 3×8 = 24-request storm against high-RTT cloud databases.
  const invalidateAfterChange = useCallback(
    async (opts?: { includeVersions?: boolean; includeResumable?: boolean; immediate?: boolean }) => {
      if (opts?.includeVersions) pendingVersionRefreshRef.current = true;
      if (opts?.includeResumable) pendingMultipartRefreshRef.current = true;

      const run = async () => {
        const doVersions = pendingVersionRefreshRef.current;
        const doResumable = pendingMultipartRefreshRef.current;
        pendingVersionRefreshRef.current = false;
        pendingMultipartRefreshRef.current = false;

        const tasks: Promise<unknown>[] = [
          queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
          queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
          queryClient.invalidateQueries({ queryKey: ["navigation"] }),
          queryClient.invalidateQueries({ queryKey: ["search"] }),
          queryClient.invalidateQueries({ queryKey: ["shared-with-me"] }),
        ];
        if (doVersions) {
          tasks.push(queryClient.invalidateQueries({ queryKey: VERSION_HISTORY_QUERY_KEY }));
          tasks.push(queryClient.invalidateQueries({ queryKey: ["files", "detail"] }));
        }
        if (doResumable) {
          tasks.push(queryClient.invalidateQueries({ queryKey: RESUMABLE_UPLOADS_QUERY_KEY }));
        }
        await Promise.all(tasks);
      };

      if (invalidateTimerRef.current !== null) {
        window.clearTimeout(invalidateTimerRef.current);
        invalidateTimerRef.current = null;
      }

      if (opts?.immediate) {
        await run();
        return;
      }

      invalidateTimerRef.current = window.setTimeout(() => {
        invalidateTimerRef.current = null;
        void run();
      }, 350);
    },
    [queryClient]
  );

  // Keep references to unused query-key imports cleanly avoided if needed
  void FILES_QUERY_KEY;
  void ACTIVITY_QUERY_KEY;
  void ADMIN_QUERY_KEY;

  // Abort any in-flight uploads on unmount (provider is keyed by userId).
  useEffect(() => {
    const controllers = controllersRef.current;
    const activeIds = activeIdsRef.current;
    const pausedIds = pausedIdsRef.current;
    return () => {
      for (const controller of controllers.values()) {
        controller.abort();
      }
      controllers.clear();
      activeIds.clear();
      pausedIds.clear();
    };
  }, []);

  // --- Simple upload (<= 100 MiB) ---
  const runSimpleUpload = useCallback(
    async (item: UploadQueueItem, controller: AbortController) => {
      updateItem(item.id, {
        status: "uploading",
        progress: 0,
        uploadedBytes: 0,
        speedBytesPerSec: null,
        etaSeconds: null,
        errorMessage: undefined,
        errorCode: undefined,
      });

      // Ensure transfer config is resolved before streaming any bytes to POST /api/v1/files,
      // preventing Tomcat ERR_CONNECTION_RESET when DIRECT_ONLY_TRANSFERS=true rejects large bodies.
      if (!directOnlyTransfersRef.current) {
        try {
          const cfg = await queryClient.ensureQueryData({
            queryKey: ["uploads", "config"],
            queryFn: fetchTransferConfig,
            staleTime: 10 * 60_000,
          });
          directUploadsEnabledRef.current = Boolean(cfg.directUploadsEnabled);
          directOnlyTransfersRef.current = Boolean(cfg.directOnlyTransfers);
        } catch {
          // Proceed and let backend response decide if config check transiently failed.
        }
      }
      if (directOnlyTransfersRef.current) {
        updateItem(item.id, {
          mode: "MULTIPART",
          status: "queued",
          progress: 0,
          uploadedBytes: 0,
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: undefined,
          errorCode: undefined,
        });
        return;
      }

      const headers: Record<string, string> = {
        "Content-Type": "application/octet-stream",
        "X-Expected-File-Size": String(item.file.size),
        "X-Upload-Filename": encodeUploadFilename(item.targetDisplayName ?? item.file.name),
        "Idempotency-Key": item.idempotencyKey,
      };
      if (!item.targetFileId) {
        headers["X-Duplicate-Policy"] = item.duplicatePolicy;
        if (item.destinationFolderId) {
          headers["X-Folder-Id"] = item.destinationFolderId;
        }
      } else if (item.ifMatch) {
        headers["If-Match"] = item.ifMatch;
      }
      if (item.file.type && item.file.type.trim().length > 0) {
        headers["X-Content-Type"] = item.file.type;
      }

      const isShared = Boolean(item.sharedTarget);
      const endpoint = isShared
        ? item.targetFileId
          ? `/api/v1/shared-with-me/files/${item.targetFileId}/versions`
          : `/api/v1/shared-with-me/folders/${item.sharedTarget!.folderId}/files`
        : item.targetFileId
          ? `/api/v1/files/${item.targetFileId}/versions`
          : "/api/v1/files";

      let lastTs = performance.now();
      let lastLoaded = 0;
      let emaSpeed: number | null = null;

      try {
        const response = await apiClient.post<FileUploadResponse>(endpoint, item.file, {
          headers,
          signal: controller.signal,
          onUploadProgress: (progressEvent) => {
            const total = progressEvent.total ?? item.file.size;
            const loaded = Math.min(progressEvent.loaded, total);
            const now = performance.now();
            const dtSec = (now - lastTs) / 1000;
            if (dtSec >= 0.2 && loaded > lastLoaded) {
              const instSpeed = (loaded - lastLoaded) / dtSec;
              emaSpeed = emaSpeed === null ? instSpeed : emaSpeed * 0.7 + instSpeed * 0.3;
              lastTs = now;
              lastLoaded = loaded;
            }
            const pct = total > 0 ? Math.min(loaded >= total ? 99 : 100, Math.round((loaded / total) * 100)) : 0;
            const remaining = Math.max(0, total - loaded);
            const eta = emaSpeed && emaSpeed > 0 ? Math.ceil(remaining / emaSpeed) : null;
            updateItem(item.id, {
              uploadedBytes: loaded,
              progress: pct,
              speedBytesPerSec: loaded >= total ? null : emaSpeed,
              etaSeconds: loaded >= total ? null : eta,
              status: loaded >= total ? "confirming" : "uploading",
            });
          },
        });

        const scanHeader = String(response.headers?.["x-scan-status"] ?? "").toUpperCase();
        const quarantined = response.status === 202 || scanHeader === "PENDING_SCAN";

        if (quarantined) {
          const targetVersionId = response.data.versionId;
          updateItem(item.id, {
            status: "scanning",
            progress: 99,
            uploadedBytes: item.file.size,
            speedBytesPerSec: null,
            etaSeconds: null,
            resultFileId: response.data.fileId,
            resultDisplayName: response.data.displayName,
          });
          // Poll real backend scan status until cleared or rejected (never claim completed early!).
          let finalScan: "CLEAN" | "REJECTED" | "UNKNOWN" = "UNKNOWN";
          let rejectCode: string | undefined;
          for (let attempt = 0; attempt < 90; attempt++) {
            await sleep(2_000, controller.signal);
            const scansResp = await apiClient.get<
              { versionId: string; scanStatus: string; scanErrorCode: string | null }[]
            >("/api/v1/uploads/scans", { signal: controller.signal });
            const match = scansResp.data.find((s) => s.versionId === targetVersionId);
            if (!match) {
              // No longer in active/rejected scan list -> check if file is now ACTIVE.
              try {
                await apiClient.get(`/api/v1/files/${response.data.fileId}`, { signal: controller.signal });
                finalScan = "CLEAN";
              } catch {
                finalScan = "REJECTED";
              }
              break;
            }
            if (match.scanStatus === "INFECTED" || match.scanStatus === "SCAN_FAILED") {
              finalScan = "REJECTED";
              rejectCode = match.scanErrorCode ?? (match.scanStatus === "INFECTED" ? "MALWARE_DETECTED" : "SCAN_FAILED");
              break;
            }
          }
          if (finalScan === "CLEAN") {
            updateItem(item.id, {
              status: "completed",
              progress: 100,
              uploadedBytes: item.file.size,
              speedBytesPerSec: null,
              etaSeconds: null,
              resultFileId: response.data.fileId,
              resultDisplayName: response.data.displayName,
            });
          } else {
            updateItem(item.id, {
              status: "failed",
              speedBytesPerSec: null,
              etaSeconds: null,
              errorCode: rejectCode ?? "SCAN_FAILED",
              errorMessage:
                rejectCode === "MALWARE_DETECTED"
                  ? "Malware detected. The upload was quarantined, rejected, and scheduled for permanent removal."
                  : "Security scan did not clear this file. It remains blocked until verified clean.",
              retryable: false,
            });
          }
          await invalidateAfterChange();
        } else {
          updateItem(item.id, {
            status: "completed",
            progress: 100,
            uploadedBytes: item.file.size,
            speedBytesPerSec: null,
            etaSeconds: null,
            replayed: response.status === 200,
            resultFileId: response.data.fileId,
            resultDisplayName: response.data.displayName,
          });
          await invalidateAfterChange();
        }
      } catch (err) {
        const apiErr = toApiClientError(err);
        if (apiErr.errorCode === "DIRECT_TRANSFER_REQUIRED") {
          // Transfer config finished loading after enqueue; retry transparently as direct multipart.
          directOnlyTransfersRef.current = true;
          directUploadsEnabledRef.current = true;
          updateItem(item.id, {
            mode: "MULTIPART",
            status: "queued",
            progress: 0,
            uploadedBytes: 0,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: undefined,
            errorCode: undefined,
          });
          return;
        } else if (apiErr.errorCode === "DUPLICATE_FILENAME" && item.duplicatePolicy === "CANCEL") {
          updateItem(item.id, {
            status: "skipped",
            progress: 100,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: "Already exists — skipped.",
            errorCode: "DUPLICATE_FILENAME",
            retryable: false,
          });
        } else if (apiErr.errorCode === "CANCELED") {
          updateItem(item.id, {
            status: "canceled",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: "Upload canceled.",
            errorCode: "CANCELED",
            retryable: true,
          });
        } else {
          const canRetry =
            apiErr.isRetryable || apiErr.isCsrfError || apiErr.errorCode === "CHECKSUM_MISMATCH";
          updateItem(item.id, {
            status: "failed",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: apiErr.message,
            errorCode: apiErr.errorCode,
            retryable: canRetry,
          });
        }
      }
    },
    [invalidateAfterChange, queryClient, updateItem]
  );

  // --- Multipart upload (> 100 MiB up to 1 GiB, or resumed session) ---
  const runMultipartUpload = useCallback(
    async (item: UploadQueueItem, controller: AbortController) => {
      const signal = controller.signal;
      let sessionId = item.serverUploadId;
      let expectedSha = item.expectedSha256;

      try {
        // 1. Compute full-file SHA-256 (hardware Web Crypto for <= 64 MiB; bounded 4 MiB worker otherwise).
        const constrained = isConstrainedUploadDevice();
        const plannedPartSize = selectOptimalPartSizeBytes(item.file.size, constrained);
        if (!expectedSha) {
          updateItem(item.id, {
            status: "hashing",
            progress: 0,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: undefined,
            errorCode: undefined,
          });
          if (item.file.size <= 64 * 1024 * 1024) {
            expectedSha = await computeBlobSha256Fast(item.file, { signal });
          } else {
            expectedSha = await computeFileSha256(item.file, {
              signal,
              onProgress: (done, total) => {
                const pct = total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0;
                updateItem(item.id, { progress: pct, uploadedBytes: 0 });
              },
            });
          }
          updateItem(item.id, { expectedSha256: expectedSha, progress: 0 });
        }

        // 2. Initiate or reconcile existing multipart session on backend.
        const isShared = Boolean(item.sharedTarget);
        let session: MultipartSession;
        if (!sessionId) {
          session = await initiateMultipartUpload({
            filename: item.targetDisplayName ?? item.file.name,
            expectedSizeBytes: item.file.size,
            expectedSha256: expectedSha,
            contentType: item.file.type || undefined,
            duplicatePolicy: item.duplicatePolicy,
            targetFileId: item.targetFileId,
            folderId: isShared ? item.sharedTarget!.folderId : item.destinationFolderId ?? undefined,
            ifMatch: item.ifMatch,
            idempotencyKey: item.idempotencyKey,
            partSizeBytes: plannedPartSize,
            shared: isShared,
          });
          sessionId = session.uploadId;
          if (userId && !isShared) {
            saveLocalResumableRef(userId, {
              uploadId: session.uploadId,
              filename: session.filename,
              expectedSizeBytes: session.expectedSizeBytes,
              expectedSha256: session.expectedSha256,
              partSizeBytes: session.partSizeBytes,
              totalParts: session.totalParts,
              expiresAt: session.expiresAt,
            });
          }
          void queryClient.invalidateQueries({ queryKey: RESUMABLE_UPLOADS_QUERY_KEY });
        } else {
          session = await resumeMultipartSession(sessionId, isShared);
        }

        if (session.sessionState === "COMPLETED") {
          if (userId) removeLocalResumableRef(userId, session.uploadId);
          updateItem(item.id, {
            status: "completed",
            serverUploadId: session.uploadId,
            progress: 100,
            uploadedBytes: session.expectedSizeBytes,
            totalParts: session.totalParts,
            completedParts: session.totalParts,
            speedBytesPerSec: null,
            etaSeconds: null,
            resultFileId: session.targetFileId ?? undefined,
            resultDisplayName: session.filename,
          });
          await invalidateAfterChange();
          return;
        }

        const totalBytes = session.expectedSizeBytes;
        const partSize = session.partSizeBytes;
        const totalParts = session.totalParts;
        const missingQueue = [...session.missingPartNumbers].sort((a, b) => a - b);

        // Authoritative acknowledged bytes from backend manifest + smooth monotonic in-flight tracking.
        let confirmedBytes = session.verifiedBytes;
        let completedPartsCount = session.completedPartNumbers.length;
        const inFlightProgress = new Map<number, number>();
        let uploadedNotYetConfirmedBytes = 0;
        let maxDisplayedBytes = confirmedBytes;
        let emaSpeed: number | null = null;
        let lastSpeedTs = performance.now();
        let lastObservedTotal = confirmedBytes;
        let lastEmitTs = 0;

        const emitProgress = (statusOverride?: UploadQueueItem["status"], force = false) => {
          const now = performance.now();
          let activeSum = 0;
          for (const v of inFlightProgress.values()) activeSum += v;
          const totalLoaded = Math.min(totalBytes, confirmedBytes + uploadedNotYetConfirmedBytes + activeSum);
          if (totalLoaded > maxDisplayedBytes) {
            maxDisplayedBytes = totalLoaded;
          }
          if (!force && !statusOverride && now - lastEmitTs < PROGRESS_EMIT_INTERVAL_MS) {
            return;
          }
          lastEmitTs = now;
          const dtSec = (now - lastSpeedTs) / 1000;
          if (dtSec >= 0.3 && maxDisplayedBytes > lastObservedTotal) {
            const inst = (maxDisplayedBytes - lastObservedTotal) / dtSec;
            emaSpeed = emaSpeed === null ? inst : emaSpeed * 0.65 + inst * 0.35;
            lastSpeedTs = now;
            lastObservedTotal = maxDisplayedBytes;
          }
          const remaining = Math.max(0, totalBytes - maxDisplayedBytes);
          const eta = emaSpeed && emaSpeed > 0 ? Math.ceil(remaining / emaSpeed) : null;
          const pct = totalBytes > 0 ? Math.min(99, Math.round((maxDisplayedBytes / totalBytes) * 100)) : 0;
          updateItem(item.id, {
            serverUploadId: session.uploadId,
            partSizeBytes: partSize,
            totalParts,
            completedParts: completedPartsCount,
            uploadedBytes: maxDisplayedBytes,
            progress: pct,
            speedBytesPerSec: emaSpeed,
            etaSeconds: eta,
            status: statusOverride ?? "uploading",
          });
        };

        emitProgress("uploading", true);

        // 3. Pipelined adaptive upload: fast SHA-256 (zero duplicate hash on 1-part files),
        //    batch-presign prefetch, adaptive parallel PUT lanes, and batched B2 ListParts confirms.
        const partShaCache = new Map<number, string>();
        const presignedCache = new Map<number, PresignedPartResponse>();
        let batchConfirmSupported = true;
        const pendingConfirms: Array<BatchConfirmItemInput & { bytes: number }> = [];
        let flushChain: Promise<void> = Promise.resolve();

        // Single-part files already have their exact SHA-256 — skip redundant re-hashing completely.
        if (totalParts === 1 && expectedSha) {
          partShaCache.set(1, expectedSha);
        }

        const getPartSha = async (partNo: number, chunk: Blob): Promise<string> => {
          const cached = partShaCache.get(partNo);
          if (cached) return cached;
          const sha = await computeBlobSha256Fast(chunk, { signal });
          partShaCache.set(partNo, sha);
          return sha;
        };

        // Prefetch signed URLs in batches of up to 32 (1 DB query, 0 remote B2 calls).
        const prefetchPresignedUrls = async (partNumbers: number[]) => {
          if (!directUploadsEnabledRef.current || partNumbers.length === 0) return;
          for (let offset = 0; offset < partNumbers.length; offset += PRESIGN_BATCH_SIZE) {
            if (signal.aborted || pausedIdsRef.current.has(item.id)) return;
            const sliceNums = partNumbers.slice(offset, offset + PRESIGN_BATCH_SIZE);
            const batchInput = await Promise.all(
              sliceNums.map(async (partNo) => {
                const { start, end } = partByteRange(totalBytes, partSize, partNo);
                const chunk = item.file.slice(start, end);
                const sha = await getPartSha(partNo, chunk);
                return { partNumber: partNo, expectedPartSizeBytes: chunk.size, partSha256: sha };
              })
            );
            try {
              const batchResp = await presignMultipartPartsBatch({
                uploadId: session.uploadId,
                parts: batchInput,
                shared: isShared,
                signal,
              });
              for (const p of batchResp.parts) {
                presignedCache.set(p.partNumber, p);
              }
            } catch (err) {
              const apiErr = toApiClientError(err);
              if (apiErr.status === 404 || apiErr.status === 405) {
                // Older backend without batch endpoint; fall back cleanly to single /presign.
                return;
              }
              if (apiErr.errorCode === "DIRECT_TRANSFER_DISABLED" && !directOnlyTransfersRef.current) {
                directUploadsEnabledRef.current = false;
                return;
              }
              // Non-fatal prefetch error: individual lanes will retry via single /presign.
              return;
            }
          }
        };

        // Flush pending part confirmations in ONE batched B2 ListParts call + ONE DB batch upsert.
        // Never drop errors or orphan in-flight promises.
        let flushFatalError: unknown = null;
        let lastProgressTs = performance.now();
        const markProgress = () => {
          lastProgressTs = performance.now();
        };

        const flushConfirms = (forceAll = false): Promise<void> => {
          const run = async () => {
            while (pendingConfirms.length > 0 && (forceAll || pendingConfirms.length >= CONFIRM_BATCH_SIZE)) {
              const batch = pendingConfirms.splice(0, PRESIGN_BATCH_SIZE);
              const batchBytes = batch.reduce((acc, b) => acc + b.bytes, 0);
              if (batchConfirmSupported) {
                try {
                  const res = await confirmMultipartPartsBatch({
                    uploadId: session.uploadId,
                    parts: batch.map(({ partNumber, etag, partSha256 }) => ({
                      partNumber,
                      etag,
                      partSha256,
                    })),
                    shared: isShared,
                    signal,
                  });
                  confirmedBytes = res.verifiedBytes;
                  completedPartsCount = res.completedParts;
                  uploadedNotYetConfirmedBytes = Math.max(0, uploadedNotYetConfirmedBytes - batchBytes);
                  markProgress();
                  emitProgress("uploading", true);
                  continue;
                } catch (err) {
                  if (signal.aborted || pausedIdsRef.current.has(item.id)) {
                    throw err;
                  }
                  const apiErr = toApiClientError(err);
                  if (apiErr.status === 404 || apiErr.status === 405) {
                    batchConfirmSupported = false;
                  } else if (!apiErr.isRetryable) {
                    throw err;
                  }
                }
              }
              // Single-part confirmation fallback.
              for (const b of batch) {
                const res = await confirmMultipartPart({
                  uploadId: session.uploadId,
                  partNumber: b.partNumber,
                  etag: b.etag,
                  partSha256Hex: b.partSha256,
                  shared: isShared,
                  signal,
                });
                confirmedBytes = res.verifiedBytes;
                completedPartsCount = res.completedParts;
                uploadedNotYetConfirmedBytes = Math.max(0, uploadedNotYetConfirmedBytes - b.bytes);
                markProgress();
                emitProgress("uploading", true);
              }
            }
          };
          flushChain = flushChain.then(run, async () => {
            // Drain remaining queue even if a prior batch failed only when caller asks to rethrow below.
            await run();
          });
          return flushChain;
        };

        // Bounded stall detector: triggers only when ZERO bytes and ZERO confirmations move for 90s.
        let stalled = false;
        const stallTimer = window.setInterval(() => {
          if (signal.aborted || pausedIdsRef.current.has(item.id)) return;
          if (performance.now() - lastProgressTs >= STALL_TIMEOUT_MS) {
            stalled = true;
            controller.abort();
          }
        }, STALL_CHECK_INTERVAL_MS);

        try {
          if (missingQueue.length > 0 && session.sessionState === "UPLOADING") {
            await prefetchPresignedUrls(missingQueue.slice(0, PRESIGN_BATCH_SIZE));
          }

          let recentErrors = 0;
          const poolResult =
            missingQueue.length > 0 && session.sessionState === "UPLOADING"
              ? await runAdaptiveMultipartPool<number>({
                  items: missingQueue,
                  initialConcurrency: constrained ? MAX_PARALLEL_PARTS_MOBILE : MAX_PARALLEL_PARTS,
                  minConcurrency: 2,
                  maxConcurrency: constrained ? 4 : 6,
                  signal,
                  isPaused: () => pausedIdsRef.current.has(item.id),
                  runItem: async (partNo, controls) => {
                    const { start, end } = partByteRange(totalBytes, partSize, partNo);
                    const chunk = item.file.slice(start, end);
                    const partSha = await getPartSha(partNo, chunk);

                    let attempt = 0;
                    let uploaded = false;
                    let useProxied = !directUploadsEnabledRef.current;
                    let refreshedExpiredUrl = false;
                    while (!uploaded && !signal.aborted && !pausedIdsRef.current.has(item.id)) {
                      attempt++;
                      const hasSlot = await acquireMultipartPartSlot(signal);
                      if (!hasSlot || signal.aborted || pausedIdsRef.current.has(item.id)) {
                        if (hasSlot) releaseMultipartPartSlot();
                        return;
                      }
                      try {
                        if (!useProxied) {
                          let signed = presignedCache.get(partNo);
                          if (!signed || refreshedExpiredUrl) {
                            signed = await presignMultipartPart({
                              uploadId: session.uploadId,
                              partNumber: partNo,
                              expectedPartSizeBytes: chunk.size,
                              partSha256Hex: partSha,
                              shared: isShared,
                              signal,
                            });
                            presignedCache.set(partNo, signed);
                          }
                          let storageResp;
                          try {
                            storageResp = await storageClient.put(signed.uploadUrl, chunk, {
                              headers: signed.requiredHeaders,
                              signal,
                              onUploadProgress: (evt) => {
                                const loaded = Math.min(evt.loaded, evt.total ?? chunk.size);
                                inFlightProgress.set(partNo, loaded);
                                markProgress();
                                emitProgress("uploading");
                              },
                            });
                          } catch (storageErr) {
                            inFlightProgress.delete(partNo);
                            presignedCache.delete(partNo);
                            if (signal.aborted || pausedIdsRef.current.has(item.id)) {
                              return;
                            }
                            const sStatus = axios.isAxiosError(storageErr) ? storageErr.response?.status : undefined;
                            if (sStatus === 403 && !refreshedExpiredUrl) {
                              refreshedExpiredUrl = true;
                              markProgress();
                              emitProgress("reconnecting", true);
                              continue;
                            }
                            if (!sStatus) {
                              recentErrors++;
                              controls.stepDown();
                              if (directOnlyTransfersRef.current) {
                                throw new Error(
                                  "Direct upload to storage failed. Check storage connectivity or CORS configuration and retry.",
                                  { cause: storageErr }
                                );
                              }
                              useProxied = true;
                              directUploadsEnabledRef.current = false;
                              markProgress();
                              emitProgress("reconnecting", true);
                              continue;
                            }
                            throw storageErr;
                          }
                          const rawEtag = storageResp.headers?.["etag"] as string | undefined;
                          inFlightProgress.delete(partNo);
                          presignedCache.delete(partNo);
                          uploadedNotYetConfirmedBytes += chunk.size;
                          pendingConfirms.push({
                            partNumber: partNo,
                            etag: rawEtag,
                            partSha256: partSha,
                            bytes: chunk.size,
                          });
                          uploaded = true;
                          markProgress();
                          if (
                            recentErrors === 0 &&
                            controls.getActiveWorkers() >= controls.getTargetConcurrency() &&
                            partNo % 8 === 0
                          ) {
                            controls.stepUp();
                          }
                          emitProgress("uploading");
                          if (pendingConfirms.length >= CONFIRM_BATCH_SIZE) {
                            void flushConfirms(false).catch((err) => {
                              if (flushFatalError === null) flushFatalError = err;
                            });
                          }
                        } else {
                          const res = await uploadMultipartPart({
                            uploadId: session.uploadId,
                            partNumber: partNo,
                            chunk,
                            partSha256Hex: partSha,
                            contentType: item.file.type || undefined,
                            shared: isShared,
                            signal,
                            onProgress: (loaded) => {
                              inFlightProgress.set(partNo, loaded);
                              markProgress();
                              emitProgress("uploading");
                            },
                          });
                          inFlightProgress.delete(partNo);
                          confirmedBytes = res.verifiedBytes;
                          completedPartsCount = res.completedParts;
                          uploaded = true;
                          markProgress();
                          emitProgress("uploading", true);
                        }
                      } catch (err) {
                        inFlightProgress.delete(partNo);
                        if (signal.aborted || pausedIdsRef.current.has(item.id)) {
                          return;
                        }
                        const apiErr = toApiClientError(err);
                        if (apiErr.errorCode === "DIRECT_TRANSFER_DISABLED" && !useProxied) {
                          if (directOnlyTransfersRef.current) {
                            throw err;
                          }
                          useProxied = true;
                          continue;
                        }
                        if (apiErr.isRetryable && attempt <= MAX_AUTO_RETRIES) {
                          recentErrors++;
                          controls.stepDown();
                          if (apiErr.status === 429 && apiErr.retryAfterSeconds && apiErr.retryAfterSeconds > 60) {
                            throw apiErr;
                          }
                          markProgress();
                          emitProgress("reconnecting", true);
                          const waitMs =
                            apiErr.status === 429 && apiErr.retryAfterSeconds
                              ? Math.max(1_000, apiErr.retryAfterSeconds * 1_000)
                              : backoffDelayMs(attempt);
                          await sleep(waitMs, signal);
                          continue;
                        }
                        throw err;
                      } finally {
                        releaseMultipartPartSlot();
                      }
                    }
                  },
                  onSettled: async ({ fatalError: poolFatal, paused, aborted }) => {
                    // Always await any in-flight confirmation request so no promises leak.
                    if (!poolFatal && !paused && !aborted && pendingConfirms.length > 0) {
                      await flushConfirms(true);
                    } else {
                      await flushChain.catch(() => {});
                    }
                    if (!paused && !aborted && flushFatalError !== null) {
                      throw flushFatalError;
                    }
                  },
                })
              : null;

          if (stalled) {
            throw new Error(
              "Upload stalled — no progress detected for 90 seconds. Confirmed chunks are saved; click retry to resume missing parts."
            );
          }
          if (poolResult?.paused || pausedIdsRef.current.has(item.id)) {
            updateItem(item.id, {
              status: "paused",
              speedBytesPerSec: null,
              etaSeconds: null,
            });
            return;
          }
          if (poolResult?.aborted || signal.aborted) {
            throw new DOMException("Aborted", "AbortError");
          }
          if (poolResult?.fatalError) {
            throw poolResult.fatalError;
          }
          if (flushFatalError !== null) {
            throw flushFatalError;
          }
        } finally {
          window.clearInterval(stallTimer);
        }

        // 4. Complete assembly on backend (202 Accepted -> PENDING_VERIFICATION).
        let finalSession: MultipartSession;
        if (
          session.sessionState === "PENDING_VERIFICATION" ||
          session.sessionState === "COMPLETING" ||
          session.sessionState === "PENDING_SCAN"
        ) {
          finalSession = session;
        } else {
          updateItem(item.id, {
            status: "verifying",
            progress: 99,
            uploadedBytes: totalBytes,
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          const comp = await completeMultipartSession(session.uploadId, isShared);
          finalSession = comp.session;
        }

        // 5. Poll backend until full-file SHA-256 verification and malware scan finish (never claim success early!).
        while (
          finalSession.sessionState === "PENDING_VERIFICATION" ||
          finalSession.sessionState === "COMPLETING" ||
          finalSession.sessionState === "PENDING_SCAN"
        ) {
          if (isPausedForStorageCap(finalSession.sessionState, finalSession.errorCode)) {
            // Stop aggressive polling when deferred until provider cap reset (00:05 UTC).
            updateItem(item.id, {
              status: "paused",
              progress: 99,
              uploadedBytes: finalSession.expectedSizeBytes,
              speedBytesPerSec: null,
              etaSeconds: null,
              errorCode: "STORAGE_CAP_EXCEEDED",
              errorMessage: STORAGE_CAP_PAUSED_MESSAGE,
              retryable: false,
            });
            await invalidateAfterChange();
            return;
          }
          updateItem(item.id, {
            status: finalSession.sessionState === "PENDING_SCAN" ? "scanning" : "verifying",
            progress: 99,
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          await sleep(VERIFY_POLL_INTERVAL_MS, signal);
          // In scale-to-zero direct-only cloud mode, actively drive bounded durable verification and scanning via POST.
          finalSession =
            directOnlyTransfersRef.current
              ? await verifyMultipartSession(session.uploadId, isShared)
              : await getMultipartSession(session.uploadId, isShared);
        }

        if (finalSession.sessionState === "COMPLETED") {
          if (userId) removeLocalResumableRef(userId, finalSession.uploadId);
          updateItem(item.id, {
            status: "completed",
            progress: 100,
            uploadedBytes: finalSession.expectedSizeBytes,
            completedParts: finalSession.totalParts,
            totalParts: finalSession.totalParts,
            speedBytesPerSec: null,
            etaSeconds: null,
            resultFileId: finalSession.targetFileId ?? undefined,
            resultDisplayName: finalSession.filename,
          });
          await invalidateAfterChange();
        } else {
          if (userId) removeLocalResumableRef(userId, finalSession.uploadId);
          updateItem(item.id, {
            status: finalSession.sessionState === "CANCELLED" ? "canceled" : "failed",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorCode: finalSession.errorCode ?? finalSession.sessionState,
            errorMessage:
              finalSession.errorCode === "CHECKSUM_MISMATCH"
                ? "Full-file SHA-256 verification failed. The uploaded object was rejected and scheduled for cleanup."
                : finalSession.errorCode === "MALWARE_DETECTED"
                  ? "Malware detected. The upload was quarantined, rejected, and scheduled for permanent removal."
                  : finalSession.errorCode === "VERIFY_GET_ACCESS_DENIED"
                    ? "Storage denied reading the uploaded file for verification (check bucket permissions or daily Backblaze B2 download bandwidth cap)."
                    : finalSession.errorCode === "STORAGE_CAP_EXCEEDED" ||
                        finalSession.errorCode === "VERIFY_GET_TRANSIENT_FAILURE"
                      ? "Storage provider temporarily blocked reading the uploaded file (daily bandwidth/transaction cap or transient outage). Retry after reset (00:00 UTC)."
                      : finalSession.errorCode
                        ? `Upload failed (${finalSession.errorCode}).`
                        : `Upload ended with status: ${finalSession.sessionState}.`,
            retryable: false,
          });
          await invalidateAfterChange();
        }
      } catch (err) {
        if (pausedIdsRef.current.has(item.id)) {
          updateItem(item.id, {
            status: "paused",
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          return;
        }
        if (err instanceof DOMException && err.name === "AbortError") {
          updateItem(item.id, {
            status: "canceled",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: "Upload canceled.",
            errorCode: "CANCELED",
            retryable: true,
          });
          return;
        }
        const apiErr = toApiClientError(err);
        if (apiErr.errorCode === "DIRECT_TRANSFER_REQUIRED") {
          // Transfer config finished loading after enqueue; retry transparently as direct multipart.
          directOnlyTransfersRef.current = true;
          directUploadsEnabledRef.current = true;
          updateItem(item.id, {
            mode: "MULTIPART",
            status: "queued",
            progress: 0,
            uploadedBytes: 0,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: undefined,
            errorCode: undefined,
          });
          return;
        } else if (apiErr.errorCode === "DUPLICATE_FILENAME" && item.duplicatePolicy === "CANCEL") {
          updateItem(item.id, {
            status: "skipped",
            progress: 100,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: "Already exists — skipped.",
            errorCode: "DUPLICATE_FILENAME",
            retryable: false,
          });
          return;
        } else if (apiErr.errorCode === "CANCELED") {
          updateItem(item.id, {
            status: "canceled",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: "Upload canceled.",
            errorCode: "CANCELED",
            retryable: true,
          });
          return;
        }
        updateItem(item.id, {
          status: "failed",
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: apiErr.message,
          errorCode: apiErr.errorCode,
          retryable: apiErr.isRetryable || Boolean(sessionId),
        });
        void queryClient.invalidateQueries({ queryKey: RESUMABLE_UPLOADS_QUERY_KEY });
      }
    },
    [acquireMultipartPartSlot, invalidateAfterChange, queryClient, releaseMultipartPartSlot, updateItem, userId]
  );

  const startItem = useCallback(
    async (item: UploadQueueItem) => {
      const controller = new AbortController();
      controllersRef.current.set(item.id, controller);
      activeIdsRef.current.add(item.id);
      pausedIdsRef.current.delete(item.id);

      try {
        if (item.mode === "MULTIPART") {
          await runMultipartUpload(item, controller);
        } else {
          await runSimpleUpload(item, controller);
        }
      } finally {
        controllersRef.current.delete(item.id);
        activeIdsRef.current.delete(item.id);
      }
    },
    [runMultipartUpload, runSimpleUpload]
  );

  // Pump queued uploads up to MAX_CONCURRENT_UPLOADS (3); global multipart part transfers are bounded at 4.
  useEffect(() => {
    const slotsAvailable = MAX_CONCURRENT_UPLOADS - activeIdsRef.current.size;
    if (slotsAvailable <= 0) return;

    const pausedGroupIds = new Set(
      groupsRef.current.filter((g) => g.paused || g.cancelled).map((g) => g.groupId)
    );
    const queued = items.filter(
      (it) =>
        it.status === "queued" &&
        !activeIdsRef.current.has(it.id) &&
        (!it.groupId || !pausedGroupIds.has(it.groupId))
    );
    for (const next of queued.slice(0, slotsAvailable)) {
      void startItem(next);
    }
  }, [items, groups, startItem]);

  const enqueueFiles = useCallback(
    (files: File[], duplicatePolicy: DuplicatePolicy, destinationFolderId?: string | null) => {
      if (files.length === 0) return;
      if (!ensureUploadsAvailable()) return;
      const newItems: UploadQueueItem[] = [];

      for (const file of files) {
        const validationError = validateUploadFile(file);
        const id = generateIdempotencyKey();
        const mode =
          directOnlyTransfersRef.current || file.size > MAX_SIMPLE_UPLOAD_BYTES ? "MULTIPART" : "SIMPLE";
        newItems.push({
          id,
          file,
          mode,
          duplicatePolicy,
          destinationFolderId: destinationFolderId ?? null,
          idempotencyKey: generateIdempotencyKey(),
          status: validationError ? "failed" : "queued",
          progress: 0,
          uploadedBytes: 0,
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: validationError ?? undefined,
          errorCode: validationError ? "CLIENT_VALIDATION" : undefined,
          retryable: !validationError,
        });
      }

      setItems((prev) => [...newItems, ...prev]);
      setDrawerOpen(true);

      const rejected = newItems.filter((it) => it.status === "failed").length;
      if (rejected > 0 && rejected < newItems.length) {
        toast.warning(`${rejected} file(s) skipped due to type or size restrictions.`);
      }
    },
    [ensureUploadsAvailable]
  );

  const enqueueSharedFiles = useCallback(
    (files: File[], sharedTarget: SharedUploadTarget) => {
      if (files.length === 0 || !sharedTarget.folderId) return;
      if (!ensureUploadsAvailable()) return;
      const newItems: UploadQueueItem[] = [];
      for (const file of files) {
        const validationError = validateUploadFile(file);
        const mode =
          directOnlyTransfersRef.current || file.size > MAX_SIMPLE_UPLOAD_BYTES ? "MULTIPART" : "SIMPLE";
        newItems.push({
          id: generateIdempotencyKey(),
          file,
          mode,
          duplicatePolicy: "KEEP_BOTH",
          destinationFolderId: sharedTarget.folderId,
          sharedTarget,
          idempotencyKey: generateIdempotencyKey(),
          status: validationError ? "failed" : "queued",
          progress: 0,
          uploadedBytes: 0,
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: validationError ?? undefined,
          errorCode: validationError ? "CLIENT_VALIDATION" : undefined,
          retryable: !validationError,
        });
      }
      setItems((prev) => [...newItems, ...prev]);
      setDrawerOpen(true);
    },
    [ensureUploadsAvailable]
  );

  const enqueueSharedNewVersion = useCallback(
    (
      file: File,
      targetFileId: string,
      targetDisplayName: string,
      ifMatch: string | undefined,
      sharedTarget: SharedUploadTarget
    ) => {
      if (!ensureUploadsAvailable()) return;
      const validationError = validateUploadFile(file);
      const mode =
        directOnlyTransfersRef.current || file.size > MAX_SIMPLE_UPLOAD_BYTES ? "MULTIPART" : "SIMPLE";
      const item: UploadQueueItem = {
        id: generateIdempotencyKey(),
        file,
        mode,
        duplicatePolicy: "NEW_VERSION",
        sharedTarget: { ...sharedTarget, targetFileId },
        targetFileId,
        targetDisplayName,
        ifMatch,
        idempotencyKey: generateIdempotencyKey(),
        status: validationError ? "failed" : "queued",
        progress: 0,
        uploadedBytes: 0,
        speedBytesPerSec: null,
        etaSeconds: null,
        errorMessage: validationError ?? undefined,
        errorCode: validationError ? "CLIENT_VALIDATION" : undefined,
        retryable: !validationError,
      };
      setItems((prev) => [item, ...prev]);
      setDrawerOpen(true);
    },
    [ensureUploadsAvailable]
  );

  const enqueueFolderUpload = useCallback(
    async (plan: FolderUploadConfirmPlan) => {
      // Check upload availability BEFORE creating any folder metadata, upload sessions, or queue rows!
      if (!ensureUploadsAvailable()) {
        return;
      }
      const {
        discovery,
        destinationFolderId,
        destinationLabel,
        folderConflictPolicy,
        fileConflictPolicy,
        excludeUnsupported,
      } = plan;
      const groupId = generateIdempotencyKey();
      const batchId = generateIdempotencyKey();
      const rootName =
        discovery.rootFolderNames.length === 1
          ? discovery.rootFolderNames[0]
          : discovery.rootFolderNames.length > 1
            ? `${discovery.rootFolderNames.length} folders`
            : "Uploaded files";

      // 1. Create folder hierarchy parent-first in bounded chunks sharing one authoritative batchId.
      const pathToFolderId = new Map<string, string>();
      const skippedPathNorms = new Set<string>();
      const createdFolderIds: string[] = [];

      const orderedPaths = [...discovery.folderPaths];
      for (let i = 0; i < orderedPaths.length; i += ENSURE_BATCH_CHUNK_SIZE) {
        const chunk = orderedPaths.slice(i, i + ENSURE_BATCH_CHUNK_SIZE);
        const batchRes = await ensureFolderBatch({
          batchId,
          parentFolderId: destinationFolderId,
          paths: chunk,
          conflictPolicy: folderConflictPolicy,
          checkConflictsOnly: false,
        });
        for (const m of batchRes.mappings) {
          const norm = m.relativePath.normalize("NFC").toLowerCase();
          if (m.skipped || !m.folderId) {
            skippedPathNorms.add(norm);
          } else {
            pathToFolderId.set(norm, m.folderId);
          }
        }
        createdFolderIds.push(...batchRes.createdFolderIds);
      }

      // 2. Build upload items mapped to server-generated folder UUIDs (destination captured at enqueue!).
      const filesToProcess = excludeUnsupported ? discovery.supportedFiles : discovery.files;
      const newItems: UploadQueueItem[] = [];
      let skippedCount = discovery.files.length - filesToProcess.length;
      let totalBytes = 0;

      for (const entry of filesToProcess) {
        const folderNorm = entry.folderRelativePath
          ? entry.folderRelativePath.normalize("NFC").toLowerCase()
          : "";
        if (folderNorm && skippedPathNorms.has(folderNorm)) {
          skippedCount++;
          continue;
        }
        const resolvedFolderId = folderNorm
          ? pathToFolderId.get(folderNorm) ?? destinationFolderId
          : destinationFolderId;
        const mode =
          directOnlyTransfersRef.current || entry.file.size > MAX_SIMPLE_UPLOAD_BYTES
            ? "MULTIPART"
            : "SIMPLE";
        totalBytes += Math.max(0, entry.file.size);
        newItems.push({
          id: generateIdempotencyKey(),
          groupId,
          relativePath: entry.fullRelativePath,
          file: entry.file,
          mode,
          duplicatePolicy: fileConflictPolicy,
          destinationFolderId: resolvedFolderId ?? null,
          idempotencyKey: generateIdempotencyKey(),
          status: entry.supported ? "queued" : "skipped",
          progress: 0,
          uploadedBytes: 0,
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: entry.supported ? undefined : entry.rejectionReason,
          errorCode: entry.supported ? undefined : "CLIENT_VALIDATION",
          retryable: entry.supported,
        });
      }

      const group: UploadGroup = {
        groupId,
        batchId,
        rootName,
        destinationFolderId: destinationFolderId ?? null,
        destinationLabel,
        folderConflictPolicy,
        fileConflictPolicy,
        createdFolderIds,
        totalFiles: newItems.length,
        totalBytes,
        skippedCount,
        emptyFoldersCount: discovery.emptyFolderPaths.length,
        paused: false,
        cancelled: false,
        createdAt: new Date().toISOString(),
        needsReselection: false,
      };

      setGroups((prev) => [group, ...prev]);
      if (newItems.length > 0) {
        setItems((prev) => [...newItems, ...prev]);
      }
      setDrawerOpen(true);
      await invalidateAfterChange();

      if (newItems.length === 0 && createdFolderIds.length > 0) {
        toast.success(`Created ${createdFolderIds.length} empty folder${createdFolderIds.length === 1 ? "" : "s"}`);
      } else {
        toast.success(
          `Uploading "${rootName}" (${newItems.length} file${newItems.length === 1 ? "" : "s"}${skippedCount > 0 ? `, ${skippedCount} skipped` : ""})`
        );
      }
    },
    [ensureUploadsAvailable, invalidateAfterChange]
  );

  const pauseGroup = useCallback(
    (groupId: string) => {
      setGroups((prev) => prev.map((g) => (g.groupId === groupId ? { ...g, paused: true } : g)));
      for (const it of itemsRef.current) {
        if (it.groupId !== groupId) continue;
        if (it.status === "queued" || (it.mode === "MULTIPART" && it.status === "uploading")) {
          pausedIdsRef.current.add(it.id);
          const ctrl = controllersRef.current.get(it.id);
          if (ctrl) ctrl.abort();
          updateItem(it.id, { status: "paused", speedBytesPerSec: null, etaSeconds: null });
        }
      }
    },
    [updateItem]
  );

  const resumeGroup = useCallback(
    (groupId: string) => {
      setGroups((prev) => prev.map((g) => (g.groupId === groupId ? { ...g, paused: false } : g)));
      for (const it of itemsRef.current) {
        if (it.groupId === groupId && it.status === "paused") {
          pausedIdsRef.current.delete(it.id);
          updateItem(it.id, { status: "queued", errorMessage: undefined, errorCode: undefined });
        }
      }
    },
    [updateItem]
  );

  const cancelGroup = useCallback(
    async (groupId: string) => {
      const grp = groupsRef.current.find((g) => g.groupId === groupId);
      setGroups((prev) => prev.map((g) => (g.groupId === groupId ? { ...g, cancelled: true, paused: false } : g)));

      const groupItems = itemsRef.current.filter((it) => it.groupId === groupId);
      for (const it of groupItems) {
        if (it.status === "completed" || it.status === "skipped") continue;
        pausedIdsRef.current.delete(it.id);
        const ctrl = controllersRef.current.get(it.id);
        if (ctrl) ctrl.abort();
        if (it.mode === "MULTIPART" && it.serverUploadId) {
          void cancelMultipartSession(it.serverUploadId).catch(() => {});
          if (userId) removeLocalResumableRef(userId, it.serverUploadId);
        }
        updateItem(it.id, {
          status: "canceled",
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: "Upload canceled.",
          errorCode: "CANCELED",
        });
      }

      // Remove ONLY directories genuinely created by this exact batchId that are still empty.
      if (grp && grp.batchId && grp.createdFolderIds.length > 0) {
        try {
          for (let i = 0; i < grp.createdFolderIds.length; i += ENSURE_BATCH_CHUNK_SIZE) {
            await cleanupEmptyFolders(
              grp.batchId,
              grp.createdFolderIds.slice(i, i + ENSURE_BATCH_CHUNK_SIZE)
            );
          }
        } catch {
          // Non-fatal: folders containing completed files or modified concurrently are preserved safely.
        }
      }
      toast.info(`Cancelled "${grp?.rootName ?? "folder upload"}" (completed files preserved)`);
      await invalidateAfterChange();
    },
    [invalidateAfterChange, updateItem, userId]
  );

  const retryGroupFailed = useCallback(
    (groupId: string) => {
      setGroups((prev) => prev.map((g) => (g.groupId === groupId ? { ...g, cancelled: false, paused: false } : g)));
      for (const it of itemsRef.current) {
        if (it.groupId === groupId && it.status === "failed" && it.retryable) {
          pausedIdsRef.current.delete(it.id);
          updateItem(it.id, {
            status: "queued",
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: undefined,
            errorCode: undefined,
          });
        }
      }
    },
    [updateItem]
  );

  const dismissGroup = useCallback((groupId: string) => {
    setGroups((prev) => prev.filter((g) => g.groupId !== groupId));
    setItems((prev) => prev.filter((it) => it.groupId !== groupId));
  }, []);

  const enqueueNewVersion = useCallback(
    (file: File, targetFileId: string, targetDisplayName: string, ifMatch?: string) => {
      if (!ensureUploadsAvailable()) return false;
      const validationError = validateUploadFile(file);
      const id = generateIdempotencyKey();
      const mode =
        directOnlyTransfersRef.current || file.size > MAX_SIMPLE_UPLOAD_BYTES ? "MULTIPART" : "SIMPLE";
      const item: UploadQueueItem = {
        id,
        file,
        mode,
        duplicatePolicy: "NEW_VERSION",
        targetFileId,
        targetDisplayName,
        ifMatch,
        idempotencyKey: generateIdempotencyKey(),
        status: validationError ? "failed" : "queued",
        progress: 0,
        uploadedBytes: 0,
        speedBytesPerSec: null,
        etaSeconds: null,
        errorMessage: validationError ?? undefined,
        errorCode: validationError ? "CLIENT_VALIDATION" : undefined,
        retryable: !validationError,
      };
      setItems((prev) => [item, ...prev]);
      setDrawerOpen(true);
      return true;
    },
    [ensureUploadsAvailable]
  );

  const pauseUpload = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((it) => it.id === id);
      if (!target || target.mode !== "MULTIPART") return;
      pausedIdsRef.current.add(id);
      const controller = controllersRef.current.get(id);
      if (controller) controller.abort();
      updateItem(id, {
        status: "paused",
        speedBytesPerSec: null,
        etaSeconds: null,
      });
      if (target.serverUploadId) {
        void pauseMultipartSession(target.serverUploadId, Boolean(target.sharedTarget)).catch(() => {
          // Observable pause hook is best-effort; backend remains UPLOADING.
        });
      }
    },
    [updateItem]
  );

  const resumeUpload = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((it) => it.id === id);
      if (!target) return;
      pausedIdsRef.current.delete(id);
      updateItem(id, {
        status: "queued",
        errorMessage: undefined,
        errorCode: undefined,
      });
    },
    [updateItem]
  );

  const resumeServerSession = useCallback(
    async (session: ResumableSessionSummary, file: File): Promise<boolean> => {
      // Strictly validate BOTH exact byte size AND full content SHA-256 before resuming!
      if (file.size !== session.expectedSizeBytes) {
        toast.error(
          `Selected file size (${file.size.toLocaleString()} bytes) does not match "${session.filename}" (${session.expectedSizeBytes.toLocaleString()} bytes).`
        );
        return false;
      }

      const toastId = toast.loading(`Verifying "${file.name}" matches upload session…`);
      let computedSha: string;
      try {
        computedSha = await computeFileSha256(file);
      } catch {
        toast.error("Could not compute SHA-256 for the selected file.", { id: toastId });
        return false;
      }

      if (computedSha !== session.expectedSha256) {
        toast.error(
          "Selected file content checksum does not match the original upload. Choose the exact original file.",
          { id: toastId }
        );
        return false;
      }

      toast.success("File verified. Resuming missing chunks…", { id: toastId });

      // Replace any stale local item for the same serverUploadId.
      const existing = itemsRef.current.find((it) => it.serverUploadId === session.uploadId);
      if (existing) {
        pausedIdsRef.current.delete(existing.id);
        setItems((prev) =>
          prev.map((it) =>
            it.id === existing.id
              ? {
                  ...it,
                  file,
                  expectedSha256: computedSha,
                  status: "queued",
                  errorMessage: undefined,
                  errorCode: undefined,
                }
              : it
          )
        );
      } else {
        const newItem: UploadQueueItem = {
          id: generateIdempotencyKey(),
          file,
          mode: "MULTIPART",
          duplicatePolicy: session.duplicatePolicy,
          sharedTarget: session.shared ? { folderName: "Shared folder" } : undefined,
          targetFileId: session.targetFileId ?? undefined,
          idempotencyKey: generateIdempotencyKey(),
          serverUploadId: session.uploadId,
          expectedSha256: computedSha,
          partSizeBytes: session.partSizeBytes,
          totalParts: session.totalParts,
          completedParts: session.completedParts,
          status: "queued",
          progress: Math.round((session.verifiedBytes / session.expectedSizeBytes) * 100),
          uploadedBytes: session.verifiedBytes,
          speedBytesPerSec: null,
          etaSeconds: null,
          retryable: true,
        };
        setItems((prev) => [newItem, ...prev]);
      }
      setDrawerOpen(true);
      return true;
    },
    []
  );

  const cancelServerSession = useCallback(
    async (uploadId: string, shared?: boolean) => {
      try {
        await cancelMultipartSession(uploadId, shared);
        if (userId) removeLocalResumableRef(userId, uploadId);
        setItems((prev) =>
          prev.map((it) =>
            it.serverUploadId === uploadId
              ? { ...it, status: "canceled", errorMessage: "Upload canceled.", speedBytesPerSec: null, etaSeconds: null }
              : it
          )
        );
        toast.success("Upload session canceled");
        await invalidateAfterChange();
      } catch (err) {
        toast.error(toApiClientError(err).message);
      }
    },
    [invalidateAfterChange, userId]
  );

  const cancelUpload = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((it) => it.id === id);
      pausedIdsRef.current.delete(id);
      const controller = controllersRef.current.get(id);
      if (controller) {
        controller.abort();
      }
      if (target?.mode === "MULTIPART" && target.serverUploadId && target.status !== "completed") {
        void cancelServerSession(target.serverUploadId, Boolean(target.sharedTarget));
        return;
      }
      if (target && (target.status === "queued" || target.status === "paused")) {
        updateItem(id, {
          status: "canceled",
          speedBytesPerSec: null,
          etaSeconds: null,
          errorMessage: "Upload canceled.",
          errorCode: "CANCELED",
          retryable: true,
        });
      }
    },
    [cancelServerSession, updateItem]
  );

  const retryUpload = useCallback(
    (id: string) => {
      const target = itemsRef.current.find((it) => it.id === id);
      if (!target || !target.retryable) return;
      pausedIdsRef.current.delete(id);
      updateItem(id, {
        status: "queued",
        speedBytesPerSec: null,
        etaSeconds: null,
        errorMessage: undefined,
        errorCode: undefined,
      });
    },
    [updateItem]
  );

  const removeItem = useCallback((id: string) => {
    const controller = controllersRef.current.get(id);
    if (controller) controller.abort();
    pausedIdsRef.current.delete(id);
    setItems((prev) => prev.filter((it) => it.id !== id));
  }, []);

  const clearCompleted = useCallback(() => {
    setItems((prev) => prev.filter((it) => it.status !== "completed"));
  }, []);

  const resumeServerProcessing = useCallback(
    async (session: ResumableSessionSummary) => {
      const existing = itemsRef.current.find((it) => it.serverUploadId === session.uploadId);
      if (existing) {
        pausedIdsRef.current.delete(existing.id);
        const capPaused = isPausedForStorageCap(session.sessionState, session.errorCode);
        setItems((prev) =>
          prev.map((it) =>
            it.id === existing.id
              ? {
                  ...it,
                  status: capPaused ? "paused" : session.sessionState === "PENDING_SCAN" ? "scanning" : "verifying",
                  progress: 99,
                  errorMessage: capPaused ? STORAGE_CAP_PAUSED_MESSAGE : undefined,
                  errorCode: capPaused ? "STORAGE_CAP_EXCEEDED" : undefined,
                }
              : it
          )
        );
      } else {
        // Server already holds all uploaded chunks; no file bytes required to poll verification/scanning.
        const capPausedInitial = isPausedForStorageCap(session.sessionState, session.errorCode);
        const placeholderFile = new File([], session.filename);
        const itemId = generateIdempotencyKey();
        const isShared = Boolean(session.shared);
        const newItem: UploadQueueItem = {
          id: itemId,
          file: placeholderFile,
          mode: "MULTIPART",
          duplicatePolicy: session.duplicatePolicy,
          sharedTarget: isShared ? { folderName: "Shared folder" } : undefined,
          targetFileId: session.targetFileId ?? undefined,
          idempotencyKey: generateIdempotencyKey(),
          serverUploadId: session.uploadId,
          expectedSha256: session.expectedSha256,
          partSizeBytes: session.partSizeBytes,
          totalParts: session.totalParts,
          completedParts: session.totalParts,
          status: capPausedInitial ? "paused" : session.sessionState === "PENDING_SCAN" ? "scanning" : "verifying",
          progress: 99,
          uploadedBytes: session.expectedSizeBytes,
          speedBytesPerSec: null,
          etaSeconds: null,
          errorCode: capPausedInitial ? "STORAGE_CAP_EXCEEDED" : undefined,
          errorMessage: capPausedInitial ? STORAGE_CAP_PAUSED_MESSAGE : undefined,
          retryable: false,
        };
        setItems((prev) => [newItem, ...prev]);
        setDrawerOpen(true);

        if (capPausedInitial) {
          return;
        }

        const controller = new AbortController();
        controllersRef.current.set(itemId, controller);
        try {
          let curState = session.sessionState;
          let latest: MultipartSession | null = null;
          const MAX_POLLS = 90;
          for (let i = 0; i < MAX_POLLS && !controller.signal.aborted; i++) {
            if (curState === "COMPLETED" || curState === "FAILED" || curState === "CANCELLED") break;
            if (i > 0) await sleep(VERIFY_POLL_INTERVAL_MS, controller.signal);
            latest = directOnlyTransfersRef.current
              ? await verifyMultipartSession(session.uploadId, isShared)
              : await getMultipartSession(session.uploadId, isShared);
            curState = latest.sessionState;
            if (isPausedForStorageCap(curState, latest.errorCode)) {
              updateItem(itemId, {
                status: "paused",
                progress: 99,
                uploadedBytes: latest.expectedSizeBytes,
                speedBytesPerSec: null,
                etaSeconds: null,
                errorCode: "STORAGE_CAP_EXCEEDED",
                errorMessage: STORAGE_CAP_PAUSED_MESSAGE,
                retryable: false,
              });
              await invalidateAfterChange();
              return;
            }
            updateItem(itemId, {
              status: curState === "PENDING_SCAN" ? "scanning" : "verifying",
              progress: 99,
            });
          }
          if (latest?.sessionState === "COMPLETED") {
            if (userId) removeLocalResumableRef(userId, latest.uploadId);
            updateItem(itemId, {
              status: "completed",
              progress: 100,
              uploadedBytes: latest.expectedSizeBytes,
              resultFileId: latest.targetFileId ?? undefined,
              resultDisplayName: latest.filename,
            });
            await invalidateAfterChange();
          } else if (latest) {
            updateItem(itemId, {
              status: latest.sessionState === "CANCELLED" ? "canceled" : "failed",
              errorCode: latest.errorCode ?? latest.sessionState,
              errorMessage: `Upload ended with status: ${latest.sessionState}.`,
              retryable: false,
            });
            await invalidateAfterChange();
          }
        } catch (err) {
          if (!(err instanceof DOMException && err.name === "AbortError")) {
            updateItem(itemId, {
              status: "failed",
              errorMessage: toApiClientError(err).message,
              retryable: false,
            });
          }
        } finally {
          controllersRef.current.delete(itemId);
        }
        return;
      }
      setDrawerOpen(true);
    },
    [invalidateAfterChange, updateItem, userId]
  );

  const hasActiveUploads = items.some((it) =>
    ["queued", "hashing", "uploading", "reconnecting", "confirming", "verifying", "scanning"].includes(it.status)
  );

  // Warn user before closing or refreshing tab while an active upload/scan is in flight.
  useEffect(() => {
    if (!hasActiveUploads || typeof window === "undefined") return;
    const onBeforeUnload = (e: BeforeUnloadEvent) => {
      e.preventDefault();
      e.returnValue = "";
    };
    window.addEventListener("beforeunload", onBeforeUnload);
    return () => window.removeEventListener("beforeunload", onBeforeUnload);
  }, [hasActiveUploads]);

  // Automatically resume server-side verification/scanning after refresh (no file bytes needed).
  const autoResumedServerIdsRef = useRef<Set<string>>(new Set());
  useEffect(() => {
    const list = resumableQuery.data ?? [];
    for (const s of list) {
      if (
        (s.sessionState === "PENDING_VERIFICATION" ||
          s.sessionState === "COMPLETING" ||
          s.sessionState === "PENDING_SCAN") &&
        !autoResumedServerIdsRef.current.has(s.uploadId) &&
        !itemsRef.current.some((it) => it.serverUploadId === s.uploadId)
      ) {
        autoResumedServerIdsRef.current.add(s.uploadId);
        void resumeServerProcessing(s);
      }
    }
  }, [resumableQuery.data, resumeServerProcessing]);

  return (
    <UploadContext.Provider
      value={{
        items,
        groups,
        resumableSessions: resumableQuery.data ?? [],
        drawerOpen,
        setDrawerOpen,
        uploadsAvailable,
        uploadUnavailableReason: uploadsAvailable ? null : uploadUnavailableReason,
        enqueueFiles,
        enqueueSharedFiles,
        enqueueSharedNewVersion,
        enqueueFolderUpload,
        enqueueNewVersion,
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
        refreshResumable: () => void resumableQuery.refetch(),
        hasActiveUploads,
      }}
    >
      {children}
    </UploadContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useUploads() {
  const ctx = useContext(UploadContext);
  if (!ctx) throw new Error("useUploads must be used within UploadProvider");
  return ctx;
}
