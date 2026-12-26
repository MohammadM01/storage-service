import { apiClient } from "@/api/client";
import type { DuplicatePolicy } from "./types";

export const RESUMABLE_UPLOADS_QUERY_KEY = ["uploads", "resumable"] as const;

export interface MultipartPartSummary {
  partNumber: number;
  sizeBytes: number;
  verificationState: string;
  updatedAt: string;
}

export interface MultipartSession {
  uploadId: string;
  sessionState: string;
  filename: string;
  expectedSizeBytes: number;
  partSizeBytes: number;
  totalParts: number;
  verifiedBytes: number;
  networkBytesTransferred: number;
  duplicatePolicy: DuplicatePolicy;
  targetFileId: string | null;
  targetVersionId: string | null;
  expectedSha256: string;
  completedPartNumbers: number[];
  missingPartNumbers: number[];
  parts: MultipartPartSummary[];
  lastActivityAt: string;
  expiresAt: string;
  createdAt: string;
  errorCode: string | null;
  resultVersionNumber: number | null;
}

export interface ResumableSessionSummary {
  uploadId: string;
  sessionState: string;
  filename: string;
  expectedSizeBytes: number;
  partSizeBytes: number;
  totalParts: number;
  verifiedBytes: number;
  completedParts: number;
  expectedSha256: string;
  duplicatePolicy: DuplicatePolicy;
  targetFileId: string | null;
  lastActivityAt: string;
  expiresAt: string;
  errorCode: string | null;
  shared?: boolean;
}

export interface PartUploadResponse {
  idempotentReplay: boolean;
  uploadId: string;
  partNumber: number;
  sizeBytes: number;
  verificationState: string;
  verifiedBytes: number;
  completedParts: number;
  totalParts: number;
}

export interface LocalResumableRef {
  uploadId: string;
  filename: string;
  expectedSizeBytes: number;
  expectedSha256: string;
  partSizeBytes: number;
  totalParts: number;
  expiresAt: string;
}

const STORAGE_PREFIX = "obstrix-resumable-";

export function loadLocalResumableRefs(userId: string): LocalResumableRef[] {
  try {
    const raw = window.localStorage.getItem(`${STORAGE_PREFIX}${userId}`);
    if (!raw) return [];
    const parsed = JSON.parse(raw) as unknown;
    return Array.isArray(parsed) ? (parsed as LocalResumableRef[]) : [];
  } catch {
    return [];
  }
}

export function saveLocalResumableRef(userId: string, ref: LocalResumableRef): void {
  try {
    const current = loadLocalResumableRefs(userId).filter((r) => r.uploadId !== ref.uploadId);
    window.localStorage.setItem(`${STORAGE_PREFIX}${userId}`, JSON.stringify([ref, ...current].slice(0, 20)));
  } catch {
    // ignore storage errors
  }
}

export function removeLocalResumableRef(userId: string, uploadId: string): void {
  try {
    const next = loadLocalResumableRefs(userId).filter((r) => r.uploadId !== uploadId);
    window.localStorage.setItem(`${STORAGE_PREFIX}${userId}`, JSON.stringify(next));
  } catch {
    // ignore storage errors
  }
}

function mpBase(shared?: boolean): string {
  return shared ? "/api/v1/shared-with-me/uploads/multipart" : "/api/v1/uploads/multipart";
}

export async function initiateMultipartUpload(params: {
  filename: string;
  expectedSizeBytes: number;
  expectedSha256: string;
  contentType?: string;
  duplicatePolicy: DuplicatePolicy;
  targetFileId?: string;
  folderId?: string | null;
  ifMatch?: string;
  idempotencyKey: string;
  partSizeBytes?: number;
  shared?: boolean;
}): Promise<MultipartSession> {
  const headers: Record<string, string> = {
    "Idempotency-Key": params.idempotencyKey,
  };
  if (params.ifMatch) headers["If-Match"] = params.ifMatch;
  const res = await apiClient.post<MultipartSession>(
    mpBase(params.shared),
    {
      filename: params.filename,
      expectedSizeBytes: params.expectedSizeBytes,
      expectedSha256: params.expectedSha256,
      contentType: params.contentType,
      duplicatePolicy: params.duplicatePolicy,
      targetFileId: params.targetFileId,
      folderId: params.folderId ?? undefined,
      partSizeBytes: params.partSizeBytes,
    },
    { headers }
  );
  return res.data;
}

export async function listResumableSessions(): Promise<ResumableSessionSummary[]> {
  const [personal, shared] = await Promise.all([
    apiClient.get<ResumableSessionSummary[]>("/api/v1/uploads/multipart").then((r) =>
      r.data.map((s) => ({ ...s, shared: false }))
    ),
    apiClient
      .get<ResumableSessionSummary[]>("/api/v1/shared-with-me/uploads/multipart")
      .then((r) => r.data.map((s) => ({ ...s, shared: true })))
      .catch(() => [] as ResumableSessionSummary[]),
  ]);
  return [...personal, ...shared].sort((a, b) =>
    b.lastActivityAt.localeCompare(a.lastActivityAt)
  );
}

export async function getMultipartSession(uploadId: string, shared?: boolean): Promise<MultipartSession> {
  const res = await apiClient.get<MultipartSession>(`${mpBase(shared)}/${uploadId}`);
  return res.data;
}

export async function uploadMultipartPart(params: {
  uploadId: string;
  partNumber: number;
  chunk: Blob;
  partSha256Hex: string;
  contentType?: string;
  shared?: boolean;
  signal?: AbortSignal;
  onProgress?: (loaded: number, total: number) => void;
}): Promise<PartUploadResponse> {
  const headers: Record<string, string> = {
    "Content-Type": "application/octet-stream",
    "X-Expected-Part-Size": String(params.chunk.size),
    "X-Part-SHA256": params.partSha256Hex,
  };
  if (params.contentType) headers["X-Content-Type"] = params.contentType;

  const res = await apiClient.put<PartUploadResponse>(
    `${mpBase(params.shared)}/${params.uploadId}/parts/${params.partNumber}`,
    params.chunk,
    {
      headers,
      signal: params.signal,
      onUploadProgress: (evt) => {
        const total = evt.total ?? params.chunk.size;
        params.onProgress?.(Math.min(evt.loaded, total), total);
      },
    }
  );
  return res.data;
}

export async function pauseMultipartSession(uploadId: string, shared?: boolean): Promise<void> {
  await apiClient.post(`${mpBase(shared)}/${uploadId}/pause`);
}

export async function resumeMultipartSession(uploadId: string, shared?: boolean): Promise<MultipartSession> {
  const res = await apiClient.post<MultipartSession>(`${mpBase(shared)}/${uploadId}/resume`);
  return res.data;
}

export async function completeMultipartSession(
  uploadId: string,
  shared?: boolean
): Promise<{ status: number; session: MultipartSession }> {
  const res = await apiClient.post<MultipartSession>(`${mpBase(shared)}/${uploadId}/complete`);
  return { status: res.status, session: res.data };
}

export async function verifyMultipartSession(uploadId: string, shared?: boolean): Promise<MultipartSession> {
  const res = await apiClient.post<MultipartSession>(`${mpBase(shared)}/${uploadId}/verify`);
  return res.data;
}

export async function cancelMultipartSession(uploadId: string, shared?: boolean): Promise<void> {
  await apiClient.delete(`${mpBase(shared)}/${uploadId}`);
}

export interface TransferConfig {
  directUploadsEnabled: boolean;
  directDownloadsEnabled: boolean;
  directOnlyTransfers: boolean;
  defaultPartSizeBytes: number;
  maxPartUrlTtlSeconds: number;
  maxDownloadUrlTtlSeconds: number;
  uploadsAvailable?: boolean;
  uploadUnavailableCode?: string | null;
  uploadUnavailableReason?: string | null;
}

export interface PresignedPartResponse {
  uploadId: string;
  partNumber: number;
  uploadUrl: string;
  method: string;
  requiredHeaders: Record<string, string>;
  expiresAt: string;
  expectedPartSizeBytes: number;
}

export async function fetchTransferConfig(): Promise<TransferConfig> {
  const res = await apiClient.get<TransferConfig>("/api/v1/uploads/multipart/config");
  return res.data;
}

export async function presignMultipartPart(params: {
  uploadId: string;
  partNumber: number;
  expectedPartSizeBytes: number;
  partSha256Hex: string;
  shared?: boolean;
  signal?: AbortSignal;
}): Promise<PresignedPartResponse> {
  // Signed URL returned strictly in memory to the caller — never cached or persisted.
  const res = await apiClient.post<PresignedPartResponse>(
    `${mpBase(params.shared)}/${params.uploadId}/parts/${params.partNumber}/presign`,
    {
      expectedPartSizeBytes: params.expectedPartSizeBytes,
      partSha256: params.partSha256Hex,
    },
    { signal: params.signal }
  );
  return res.data;
}

export async function confirmMultipartPart(params: {
  uploadId: string;
  partNumber: number;
  etag?: string;
  partSha256Hex: string;
  shared?: boolean;
  signal?: AbortSignal;
}): Promise<PartUploadResponse> {
  const res = await apiClient.post<PartUploadResponse>(
    `${mpBase(params.shared)}/${params.uploadId}/parts/${params.partNumber}/confirm`,
    {
      etag: params.etag,
      partSha256: params.partSha256Hex,
    },
    { signal: params.signal }
  );
  return res.data;
}

export interface BatchPresignItemInput {
  partNumber: number;
  expectedPartSizeBytes: number;
  partSha256: string;
}

export interface BatchPresignResponse {
  uploadId: string;
  parts: PresignedPartResponse[];
}

export interface BatchConfirmItemInput {
  partNumber: number;
  etag?: string;
  partSha256: string;
}

export interface BatchConfirmResponse {
  uploadId: string;
  confirmedCount: number;
  verifiedBytes: number;
  completedParts: number;
  totalParts: number;
}

export async function presignMultipartPartsBatch(params: {
  uploadId: string;
  parts: BatchPresignItemInput[];
  shared?: boolean;
  signal?: AbortSignal;
}): Promise<BatchPresignResponse> {
  const res = await apiClient.post<BatchPresignResponse>(
    `${mpBase(params.shared)}/${params.uploadId}/parts/presign-batch`,
    { parts: params.parts },
    { signal: params.signal }
  );
  return res.data;
}

export async function confirmMultipartPartsBatch(params: {
  uploadId: string;
  parts: BatchConfirmItemInput[];
  shared?: boolean;
  signal?: AbortSignal;
}): Promise<BatchConfirmResponse> {
  const res = await apiClient.post<BatchConfirmResponse>(
    `${mpBase(params.shared)}/${params.uploadId}/parts/confirm-batch`,
    { parts: params.parts },
    { signal: params.signal }
  );
  return res.data;
}
