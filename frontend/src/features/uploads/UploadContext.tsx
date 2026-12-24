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
import { FOLDERS_QUERY_KEY } from "@/features/files/foldersApi";
import type { FileUploadResponse } from "@/features/files/types";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import {
  DEFAULT_MULTIPART_PART_SIZE_BYTES,
  MAX_CONCURRENT_UPLOADS,
  MAX_PARALLEL_PARTS,
  MAX_SIMPLE_UPLOAD_BYTES,
} from "@/lib/constants";
import { toApiClientError } from "@/lib/errors";
import { encodeUploadFilename, generateIdempotencyKey } from "@/lib/format";
import { computeFileSha256 } from "./hashFile";
import {
  cancelMultipartSession,
  completeMultipartSession,
  confirmMultipartPart,
  fetchTransferConfig,
  getMultipartSession,
  initiateMultipartUpload,
  listResumableSessions,
  pauseMultipartSession,
  presignMultipartPart,
  removeLocalResumableRef,
  RESUMABLE_UPLOADS_QUERY_KEY,
  resumeMultipartSession,
  saveLocalResumableRef,
  uploadMultipartPart,
  verifyMultipartSession,
  type MultipartSession,
  type ResumableSessionSummary,
} from "./multipartApi";
import type { DuplicatePolicy, UploadQueueItem } from "./types";
import { validateUploadFile } from "./validation";

const MAX_AUTO_RETRIES = 3;
const RETRY_BASE_MS = 1_500;
const RETRY_CAP_MS = 15_000;
const VERIFY_POLL_INTERVAL_MS = 2_000;

interface UploadContextValue {
  items: UploadQueueItem[];
  resumableSessions: ResumableSessionSummary[];
  drawerOpen: boolean;
  setDrawerOpen: (open: boolean) => void;
  enqueueFiles: (files: File[], duplicatePolicy: DuplicatePolicy, destinationFolderId?: string | null) => void;
  enqueueNewVersion: (
    file: File,
    targetFileId: string,
    targetDisplayName: string,
    ifMatch?: string
  ) => void;
  pauseUpload: (id: string) => void;
  resumeUpload: (id: string) => void;
  resumeServerSession: (session: ResumableSessionSummary, file: File) => Promise<boolean>;
  cancelServerSession: (uploadId: string) => Promise<void>;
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
  const [drawerOpen, setDrawerOpen] = useState(false);

  const itemsRef = useRef<UploadQueueItem[]>([]);
  const controllersRef = useRef<Map<string, AbortController>>(new Map());
  const pausedIdsRef = useRef<Set<string>>(new Set());
  const activeIdsRef = useRef<Set<string>>(new Set());

  useEffect(() => {
    itemsRef.current = items;
  }, [items]);

  const transferConfigQuery = useQuery({
    queryKey: ["uploads", "config"],
    queryFn: fetchTransferConfig,
    enabled: canUseStorage,
    staleTime: 60_000,
  });
  const directUploadsEnabledRef = useRef(false);
  const directOnlyTransfersRef = useRef(false);
  useEffect(() => {
    directUploadsEnabledRef.current = Boolean(transferConfigQuery.data?.directUploadsEnabled);
    directOnlyTransfersRef.current = Boolean(transferConfigQuery.data?.directOnlyTransfers);
  }, [transferConfigQuery.data?.directOnlyTransfers, transferConfigQuery.data?.directUploadsEnabled]);

  const resumableQuery = useQuery({
    queryKey: RESUMABLE_UPLOADS_QUERY_KEY,
    queryFn: listResumableSessions,
    enabled: canUseStorage,
    staleTime: 10_000,
    refetchInterval: (q) => {
      const list = q.state.data;
      if (list && list.some((s) => s.sessionState === "PENDING_VERIFICATION" || s.sessionState === "COMPLETING")) {
        return 3_000;
      }
      return 30_000;
    },
  });

  const updateItem = useCallback((id: string, patch: Partial<UploadQueueItem>) => {
    setItems((prev) => prev.map((it) => (it.id === id ? { ...it, ...patch } : it)));
  }, []);

  const invalidateAfterChange = useCallback(async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: FILES_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: VERSION_HISTORY_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ["files", "detail"] }),
      queryClient.invalidateQueries({ queryKey: QUOTA_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ACTIVITY_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: RESUMABLE_UPLOADS_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: ADMIN_QUERY_KEY }),
    ]);
  }, [queryClient]);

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

      const endpoint = item.targetFileId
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
            const pct = total > 0 ? Math.min(100, Math.round((loaded / total) * 100)) : 0;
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
            progress: 100,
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
    [invalidateAfterChange, updateItem]
  );

  // --- Multipart upload (> 100 MiB up to 1 GiB, or resumed session) ---
  const runMultipartUpload = useCallback(
    async (item: UploadQueueItem, controller: AbortController) => {
      const signal = controller.signal;
      let sessionId = item.serverUploadId;
      let expectedSha = item.expectedSha256;

      try {
        // 1. Compute full-file SHA-256 in a Web Worker using bounded 4 MiB File.slice() chunks.
        if (!expectedSha) {
          updateItem(item.id, {
            status: "hashing",
            progress: 0,
            speedBytesPerSec: null,
            etaSeconds: null,
            errorMessage: undefined,
            errorCode: undefined,
          });
          expectedSha = await computeFileSha256(item.file, {
            signal,
            onProgress: (done, total) => {
              const pct = total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0;
              updateItem(item.id, { progress: pct, uploadedBytes: 0 });
            },
          });
          updateItem(item.id, { expectedSha256: expectedSha, progress: 0 });
        }

        // 2. Initiate or reconcile existing multipart session on backend.
        let session: MultipartSession;
        if (!sessionId) {
          session = await initiateMultipartUpload({
            filename: item.targetDisplayName ?? item.file.name,
            expectedSizeBytes: item.file.size,
            expectedSha256: expectedSha,
            contentType: item.file.type || undefined,
            duplicatePolicy: item.duplicatePolicy,
            targetFileId: item.targetFileId,
            folderId: item.destinationFolderId ?? undefined,
            ifMatch: item.ifMatch,
            idempotencyKey: item.idempotencyKey,
            partSizeBytes: DEFAULT_MULTIPART_PART_SIZE_BYTES,
          });
          sessionId = session.uploadId;
          if (userId) {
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
          session = await resumeMultipartSession(sessionId);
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

        // Authoritative acknowledged bytes from backend manifest.
        let confirmedBytes = session.verifiedBytes;
        let completedPartsCount = session.completedPartNumbers.length;
        const inFlightProgress = new Map<number, number>();
        let emaSpeed: number | null = null;
        let lastSpeedTs = performance.now();
        let lastObservedTotal = confirmedBytes;

        const emitProgress = (statusOverride?: UploadQueueItem["status"]) => {
          let activeSum = 0;
          for (const v of inFlightProgress.values()) activeSum += v;
          const totalLoaded = Math.min(totalBytes, confirmedBytes + activeSum);
          const now = performance.now();
          const dtSec = (now - lastSpeedTs) / 1000;
          if (dtSec >= 0.3 && totalLoaded > lastObservedTotal) {
            const inst = (totalLoaded - lastObservedTotal) / dtSec;
            emaSpeed = emaSpeed === null ? inst : emaSpeed * 0.65 + inst * 0.35;
            lastSpeedTs = now;
            lastObservedTotal = totalLoaded;
          }
          const remaining = Math.max(0, totalBytes - totalLoaded);
          const eta = emaSpeed && emaSpeed > 0 ? Math.ceil(remaining / emaSpeed) : null;
          const pct = totalBytes > 0 ? Math.min(99, Math.round((confirmedBytes / totalBytes) * 100)) : 0;
          updateItem(item.id, {
            serverUploadId: session.uploadId,
            partSizeBytes: partSize,
            totalParts,
            completedParts: completedPartsCount,
            uploadedBytes: confirmedBytes,
            progress: pct,
            speedBytesPerSec: emaSpeed,
            etaSeconds: eta,
            status: statusOverride ?? "uploading",
          });
        };

        emitProgress("uploading");

        // 3. Upload missing parts with bounded concurrency (MAX_PARALLEL_PARTS) & retry w/ jitter.
        let cursor = 0;
        let fatalError: unknown = null;

        const workerLoop = async () => {
          while (!fatalError && !signal.aborted && !pausedIdsRef.current.has(item.id)) {
            const idx = cursor++;
            if (idx >= missingQueue.length) break;
            const partNo = missingQueue[idx];
            const { start, end } = partByteRange(totalBytes, partSize, partNo);
            const chunk = item.file.slice(start, end);
            const partSha = await computeFileSha256(chunk, { signal });

            let attempt = 0;
            let uploaded = false;
            let useProxied = !directUploadsEnabledRef.current;
            let refreshedExpiredUrl = false;
            while (!uploaded && !signal.aborted && !pausedIdsRef.current.has(item.id)) {
              attempt++;
              try {
                if (!useProxied) {
                  // Direct browser -> object storage flow (signed URL stays strictly in local memory).
                  const signed = await presignMultipartPart({
                    uploadId: session.uploadId,
                    partNumber: partNo,
                    expectedPartSizeBytes: chunk.size,
                    partSha256Hex: partSha,
                    signal,
                  });
                  let storageResp;
                  try {
                    storageResp = await storageClient.put(signed.uploadUrl, chunk, {
                      headers: signed.requiredHeaders,
                      signal,
                      onUploadProgress: (evt) => {
                        const loaded = Math.min(evt.loaded, evt.total ?? chunk.size);
                        inFlightProgress.set(partNo, loaded);
                        emitProgress("uploading");
                      },
                    });
                  } catch (storageErr) {
                    inFlightProgress.delete(partNo);
                    if (signal.aborted || pausedIdsRef.current.has(item.id)) {
                      return;
                    }
                    const sStatus = axios.isAxiosError(storageErr) ? storageErr.response?.status : undefined;
                    // Refresh expired signing permission ONCE (never infinite loop).
                    if (sStatus === 403 && !refreshedExpiredUrl) {
                      refreshedExpiredUrl = true;
                      emitProgress("reconnecting");
                      continue;
                    }
                    // On network/CORS failure (no HTTP status), fall back cleanly to proxied mode only when allowed.
                    if (!sStatus) {
                      if (directOnlyTransfersRef.current) {
                        throw new Error(
                          "Direct upload to storage failed. Check storage connectivity or CORS configuration and retry.",
                          { cause: storageErr }
                        );
                      }
                      useProxied = true;
                      directUploadsEnabledRef.current = false;
                      emitProgress("reconnecting");
                      continue;
                    }
                    throw storageErr;
                  }
                  const rawEtag = storageResp.headers?.["etag"] as string | undefined;
                  const confirmed = await confirmMultipartPart({
                    uploadId: session.uploadId,
                    partNumber: partNo,
                    etag: rawEtag,
                    partSha256Hex: partSha,
                    signal,
                  });
                  inFlightProgress.delete(partNo);
                  confirmedBytes = confirmed.verifiedBytes;
                  completedPartsCount = confirmed.completedParts;
                  uploaded = true;
                  emitProgress("uploading");
                } else {
                  const res = await uploadMultipartPart({
                    uploadId: session.uploadId,
                    partNumber: partNo,
                    chunk,
                    partSha256Hex: partSha,
                    contentType: item.file.type || undefined,
                    signal,
                    onProgress: (loaded) => {
                      inFlightProgress.set(partNo, loaded);
                      emitProgress("uploading");
                    },
                  });
                  inFlightProgress.delete(partNo);
                  confirmedBytes = res.verifiedBytes;
                  completedPartsCount = res.completedParts;
                  uploaded = true;
                  emitProgress("uploading");
                }
              } catch (err) {
                inFlightProgress.delete(partNo);
                if (signal.aborted || pausedIdsRef.current.has(item.id)) {
                  return;
                }
                const apiErr = toApiClientError(err);
                if (apiErr.errorCode === "DIRECT_TRANSFER_DISABLED" && !useProxied) {
                  if (directOnlyTransfersRef.current) {
                    fatalError = err;
                    return;
                  }
                  useProxied = true;
                  continue;
                }
                if (apiErr.isRetryable && attempt <= MAX_AUTO_RETRIES) {
                  // Respect server Retry-After on 429; avoid retry storms when wait > 60s.
                  if (apiErr.status === 429 && apiErr.retryAfterSeconds && apiErr.retryAfterSeconds > 60) {
                    throw apiErr;
                  }
                  emitProgress("reconnecting");
                  const waitMs =
                    apiErr.status === 429 && apiErr.retryAfterSeconds
                      ? Math.max(1_000, apiErr.retryAfterSeconds * 1_000)
                      : backoffDelayMs(attempt);
                  await sleep(waitMs, signal);
                  continue;
                }
                fatalError = err;
                return;
              }
            }
          }
        };

        if (missingQueue.length > 0 && session.sessionState === "UPLOADING") {
          const lanes = Math.min(MAX_PARALLEL_PARTS, missingQueue.length);
          await Promise.all(Array.from({ length: lanes }, () => workerLoop()));
        }

        if (pausedIdsRef.current.has(item.id)) {
          updateItem(item.id, {
            status: "paused",
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          return;
        }
        if (signal.aborted) {
          throw new DOMException("Aborted", "AbortError");
        }
        if (fatalError) {
          throw fatalError;
        }

        // 4. Complete assembly on backend (202 Accepted -> PENDING_VERIFICATION).
        let finalSession: MultipartSession;
        if (session.sessionState === "PENDING_VERIFICATION" || session.sessionState === "COMPLETING") {
          finalSession = session;
        } else {
          updateItem(item.id, {
            status: "verifying",
            progress: 100,
            uploadedBytes: totalBytes,
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          const comp = await completeMultipartSession(session.uploadId);
          finalSession = comp.session;
        }

        // 5. Poll backend until full-file SHA-256 verification and malware scan finish (never claim success early!).
        while (
          finalSession.sessionState === "PENDING_VERIFICATION" ||
          finalSession.sessionState === "COMPLETING" ||
          finalSession.sessionState === "PENDING_SCAN"
        ) {
          updateItem(item.id, {
            status: finalSession.sessionState === "PENDING_SCAN" ? "scanning" : "verifying",
            progress: 100,
            speedBytesPerSec: null,
            etaSeconds: null,
          });
          await sleep(VERIFY_POLL_INTERVAL_MS, signal);
          // In scale-to-zero direct-only cloud mode, actively drive bounded durable verification via POST.
          finalSession =
            directOnlyTransfersRef.current && finalSession.sessionState !== "PENDING_SCAN"
              ? await verifyMultipartSession(session.uploadId)
              : await getMultipartSession(session.uploadId);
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
    [invalidateAfterChange, queryClient, updateItem, userId]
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

  // Pump queued uploads up to MAX_CONCURRENT_UPLOADS (3).
  useEffect(() => {
    const slotsAvailable = MAX_CONCURRENT_UPLOADS - activeIdsRef.current.size;
    if (slotsAvailable <= 0) return;

    const queued = items.filter((it) => it.status === "queued" && !activeIdsRef.current.has(it.id));
    for (const next of queued.slice(0, slotsAvailable)) {
      void startItem(next);
    }
  }, [items, startItem]);

  const enqueueFiles = useCallback(
    (files: File[], duplicatePolicy: DuplicatePolicy, destinationFolderId?: string | null) => {
      if (files.length === 0) return;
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
    []
  );

  const enqueueNewVersion = useCallback(
    (file: File, targetFileId: string, targetDisplayName: string, ifMatch?: string) => {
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
    []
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
        void pauseMultipartSession(target.serverUploadId).catch(() => {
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
    async (uploadId: string) => {
      try {
        await cancelMultipartSession(uploadId);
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
        void cancelServerSession(target.serverUploadId);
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

  const hasActiveUploads = items.some((it) =>
    ["queued", "hashing", "uploading", "reconnecting", "confirming", "verifying"].includes(it.status)
  );

  return (
    <UploadContext.Provider
      value={{
        items,
        resumableSessions: resumableQuery.data ?? [],
        drawerOpen,
        setDrawerOpen,
        enqueueFiles,
        enqueueNewVersion,
        pauseUpload,
        resumeUpload,
        resumeServerSession,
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
