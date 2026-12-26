import { apiClient } from "@/api/client";
import { storageClient } from "@/api/storageClient";
import type { FileUploadResponse } from "@/features/files/types";
import { fetchTransferConfig, type MultipartSession, type PresignedPartResponse } from "@/features/uploads/multipartApi";
import { computeBlobSha256Fast, computeFileSha256 } from "@/features/uploads/hashFile";
import {
  isConstrainedUploadDevice,
  MAX_PARALLEL_PARTS,
  MAX_PARALLEL_PARTS_MOBILE,
  selectOptimalPartSizeBytes,
} from "@/lib/constants";
import { encodeUploadFilename, generateIdempotencyKey } from "@/lib/format";
import type {
  BatchShareResult,
  CollaborativeFileRenameResult,
  CollaborativeFolderResult,
  Collaborator,
  PrivateResourceType,
  PrivateSharePermission,
  ResourceCollaborators,
  RevokeShareResult,
  SharedDownloadResponse,
  SharedFileDetail,
  SharedFolderContents,
  SharedWithMePage,
} from "./types";

export const PRIVATE_SHARES_KEY = (userId: string) => ["resource-shares", userId] as const;
export const SHARED_WITH_ME_KEY = (userId: string) => ["shared-with-me", userId] as const;

export async function grantPrivateAccess(payload: {
  resourceType: PrivateResourceType;
  resourceId: string;
  emails: string[];
  permission: PrivateSharePermission;
  message?: string;
}): Promise<BatchShareResult> {
  const res = await apiClient.post<BatchShareResult>("/api/v1/private-shares", payload);
  return res.data;
}

export async function listResourceCollaborators(
  resourceType: PrivateResourceType,
  resourceId: string
): Promise<ResourceCollaborators> {
  const res = await apiClient.get<ResourceCollaborators>(
    `/api/v1/private-shares/resource/${resourceType}/${resourceId}`
  );
  return res.data;
}

export async function updatePrivateSharePermission(
  shareId: string,
  permission: PrivateSharePermission
): Promise<Collaborator> {
  const res = await apiClient.patch<Collaborator>(`/api/v1/private-shares/${shareId}`, {
    permission,
  });
  return res.data;
}

export async function revokePrivateShare(shareId: string): Promise<RevokeShareResult> {
  const res = await apiClient.delete<RevokeShareResult>(`/api/v1/private-shares/${shareId}`);
  return res.data;
}

export async function fetchSharedWithMe(params: {
  q?: string;
  type?: string;
  sort?: string;
  page?: number;
  size?: number;
}): Promise<SharedWithMePage> {
  const qs = new URLSearchParams();
  if (params.q && params.q.trim()) qs.set("q", params.q.trim());
  if (params.type && params.type !== "ALL") qs.set("type", params.type);
  if (params.sort) qs.set("sort", params.sort);
  if (params.page) qs.set("page", String(params.page));
  if (params.size) qs.set("size", String(params.size));
  const res = await apiClient.get<SharedWithMePage>(`/api/v1/shared-with-me?${qs.toString()}`);
  return res.data;
}

export async function fetchSharedFolderContents(
  folderId: string,
  params: { q?: string; sort?: string; page?: number; size?: number }
): Promise<SharedFolderContents> {
  const qs = new URLSearchParams();
  if (params.q && params.q.trim()) qs.set("q", params.q.trim());
  if (params.sort) qs.set("sort", params.sort);
  if (params.page) qs.set("page", String(params.page));
  if (params.size) qs.set("size", String(params.size));
  const res = await apiClient.get<SharedFolderContents>(
    `/api/v1/shared-with-me/folders/${folderId}?${qs.toString()}`
  );
  return res.data;
}

export async function fetchSharedFileDetail(fileId: string): Promise<SharedFileDetail> {
  const res = await apiClient.get<SharedFileDetail>(`/api/v1/shared-with-me/files/${fileId}`);
  return res.data;
}

export async function authorizeSharedDownload(fileId: string): Promise<SharedDownloadResponse> {
  const res = await apiClient.post<SharedDownloadResponse>(
    `/api/v1/shared-with-me/files/${fileId}/download`
  );
  return res.data;
}

export async function triggerSharedFileDownload(fileId: string, displayName: string): Promise<void> {
  const info = await authorizeSharedDownload(fileId);
  if (info.mode === "DIRECT") {
    const a = document.createElement("a");
    a.href = info.downloadUrl;
    a.download = displayName;
    a.rel = "noopener noreferrer";
    document.body.appendChild(a);
    a.click();
    a.remove();
    return;
  }
  const res = await apiClient.get<Blob>(info.downloadUrl, { responseType: "blob" });
  const blobUrl = URL.createObjectURL(res.data);
  const a = document.createElement("a");
  a.href = blobUrl;
  a.download = displayName;
  document.body.appendChild(a);
  a.click();
  a.remove();
  window.setTimeout(() => URL.revokeObjectURL(blobUrl), 1500);
}

export async function leaveSharedResource(shareId: string): Promise<RevokeShareResult> {
  const res = await apiClient.delete<RevokeShareResult>(
    `/api/v1/shared-with-me/${shareId}/leave`
  );
  return res.data;
}

// --- Phase 20.2 Collaborative Editor API ---

export async function createSharedSubfolder(
  parentFolderId: string,
  name: string
): Promise<CollaborativeFolderResult> {
  const res = await apiClient.post<CollaborativeFolderResult>(
    `/api/v1/shared-with-me/folders/${parentFolderId}/subfolders`,
    { name }
  );
  return res.data;
}

export async function renameSharedSubfolder(
  folderId: string,
  name: string,
  lockVersion?: number
): Promise<CollaborativeFolderResult> {
  const headers: Record<string, string> = {};
  if (typeof lockVersion === "number") {
    headers["If-Match"] = `"v${lockVersion}"`;
  }
  const res = await apiClient.patch<CollaborativeFolderResult>(
    `/api/v1/shared-with-me/folders/${folderId}/rename`,
    { name },
    { headers }
  );
  return res.data;
}

export async function renameSharedFile(
  fileId: string,
  name: string,
  lockVersion?: number
): Promise<CollaborativeFileRenameResult> {
  const headers: Record<string, string> = {};
  if (typeof lockVersion === "number") {
    headers["If-Match"] = `"v${lockVersion}"`;
  }
  const res = await apiClient.patch<CollaborativeFileRenameResult>(
    `/api/v1/shared-with-me/files/${fileId}/rename`,
    { name },
    { headers }
  );
  return res.data;
}

export interface SharedFolderBatchResult {
  batchId: string | null;
  mappings: Array<{
    relativePath: string;
    folderId: string | null;
    displayName: string;
    created: boolean;
    merged: boolean;
    skipped: boolean;
  }>;
  skippedPaths: string[];
  createdFolderIds: string[];
}

export async function ensureSharedFolderBatch(
  parentFolderId: string,
  payload: {
    batchId?: string;
    paths: string[];
    conflictPolicy?: "MERGE" | "KEEP_BOTH" | "SKIP";
    checkConflictsOnly?: boolean;
  }
): Promise<SharedFolderBatchResult> {
  const res = await apiClient.post<SharedFolderBatchResult>(
    `/api/v1/shared-with-me/folders/${parentFolderId}/ensure-batch`,
    payload
  );
  return res.data;
}

/**
 * Uploads a file into an authorized shared folder or as a new version of an authorized shared file.
 * Automatically switches to collaborative direct multipart when DIRECT_ONLY_TRANSFERS is enabled.
 */
export async function uploadCollaborativeFile(params: {
  file: File;
  folderId?: string;
  targetFileId?: string;
  targetDisplayName?: string;
  ifMatch?: string;
  onProgress?: (pct: number, phase: string) => void;
}): Promise<{ fileId: string; displayName: string }> {
  const { file, folderId, targetFileId, targetDisplayName, ifMatch, onProgress } = params;
  const displayName = targetDisplayName ?? file.name;
  const idempotencyKey = generateIdempotencyKey();

  let directOnly = false;
  try {
    const cfg = await fetchTransferConfig();
    directOnly = Boolean(cfg.directOnlyTransfers);
  } catch {
    // Keep proxy mode fallback when transfer config probe fails transiently.
  }

  if (!directOnly) {
    onProgress?.(5, "Uploading to shared folder…");
    const headers: Record<string, string> = {
      "Content-Type": "application/octet-stream",
      "X-Expected-File-Size": String(file.size),
      "X-Upload-Filename": encodeUploadFilename(displayName),
      "Idempotency-Key": idempotencyKey,
    };
    if (file.type && file.type.trim().length > 0) {
      headers["X-Content-Type"] = file.type;
    }
    if (!targetFileId) {
      headers["X-Duplicate-Policy"] = "KEEP_BOTH";
    } else if (ifMatch) {
      headers["If-Match"] = ifMatch;
    }
    const url = targetFileId
      ? `/api/v1/shared-with-me/files/${targetFileId}/versions`
      : `/api/v1/shared-with-me/folders/${folderId}/files`;
    const res = await apiClient.post<FileUploadResponse>(url, file, {
      headers,
      onUploadProgress: (ev) => {
        const total = ev.total ?? file.size;
        if (total > 0) {
          onProgress?.(Math.min(99, Math.round((ev.loaded / total) * 100)), "Uploading to shared folder…");
        }
      },
    });
    onProgress?.(100, "Done");
    return { fileId: res.data.fileId, displayName: res.data.displayName };
  }

  // Collaborative direct multipart flow (cloud-hybrid / B2 direct-only mode):
  // optimized with fast Web Crypto SHA-256, adaptive chunk sizing, batch presign, parallel PUT, and batch confirm.
  onProgress?.(5, "Computing checksum…");
  const expectedSha256 =
    file.size <= 64 * 1024 * 1024
      ? await computeBlobSha256Fast(file)
      : await computeFileSha256(file, {});
  const initHeaders: Record<string, string> = { "Idempotency-Key": idempotencyKey };
  if (ifMatch) initHeaders["If-Match"] = ifMatch;
  const constrained = isConstrainedUploadDevice();
  const plannedPartSize = selectOptimalPartSizeBytes(file.size, constrained);

  onProgress?.(12, "Starting shared upload…");
  const initRes = await apiClient.post<MultipartSession>(
    "/api/v1/shared-with-me/uploads/multipart",
    {
      folderId: targetFileId ? undefined : folderId,
      targetFileId: targetFileId ?? undefined,
      filename: displayName,
      expectedSizeBytes: file.size,
      expectedSha256,
      contentType: file.type || undefined,
      duplicatePolicy: targetFileId ? "NEW_VERSION" : "KEEP_BOTH",
      partSizeBytes: plannedPartSize,
    },
    { headers: initHeaders }
  );
  const session = initRes.data;
  const { uploadId, partSizeBytes, totalParts } = session;

  const partSpecs = await Promise.all(
    Array.from({ length: totalParts }, async (_, idx) => {
      const partNumber = idx + 1;
      const start = idx * partSizeBytes;
      const end = Math.min(start + partSizeBytes, file.size);
      const slice = file.slice(start, end);
      const partSha = totalParts === 1 ? expectedSha256 : await computeBlobSha256Fast(slice);
      return { partNumber, slice, partSha };
    })
  );

  // Batch-presign all parts (slices of 32).
  const signedByPart = new Map<number, PresignedPartResponse>();
  for (let i = 0; i < partSpecs.length; i += 32) {
    const chunkSpecs = partSpecs.slice(i, i + 32);
    const signRes = await apiClient.post<{ uploadId: string; parts: PresignedPartResponse[] }>(
      `/api/v1/shared-with-me/uploads/multipart/${uploadId}/parts/presign-batch`,
      {
        parts: chunkSpecs.map((p) => ({
          partNumber: p.partNumber,
          expectedPartSizeBytes: p.slice.size,
          partSha256: p.partSha,
        })),
      }
    );
    for (const s of signRes.data.parts) signedByPart.set(s.partNumber, s);
  }

  // Parallel PUT lanes (4 desktop / 2 mobile).
  const lanes = Math.min(constrained ? MAX_PARALLEL_PARTS_MOBILE : MAX_PARALLEL_PARTS, totalParts);
  const confirmItems: Array<{ partNumber: number; etag?: string; partSha256: string }> = [];
  let cursor = 0;
  let completed = 0;
  await Promise.all(
    Array.from({ length: lanes }, async () => {
      while (true) {
        const idx = cursor++;
        if (idx >= partSpecs.length) break;
        const p = partSpecs[idx];
        const signed = signedByPart.get(p.partNumber);
        if (!signed) throw new Error(`Missing presigned URL for part ${p.partNumber}`);
        const putRes = await storageClient.put(signed.uploadUrl, p.slice, {
          headers: signed.requiredHeaders,
        });
        const etag = typeof putRes.headers?.etag === "string" ? putRes.headers.etag : undefined;
        confirmItems.push({ partNumber: p.partNumber, etag, partSha256: p.partSha });
        completed++;
        onProgress?.(Math.min(90, 15 + Math.round((completed / totalParts) * 75)), "Uploading to shared folder…");
      }
    })
  );

  // Batch-confirm all uploaded parts with ONE authoritative B2 ListParts call per 32 parts.
  for (let i = 0; i < confirmItems.length; i += 32) {
    await apiClient.post(
      `/api/v1/shared-with-me/uploads/multipart/${uploadId}/parts/confirm-batch`,
      { parts: confirmItems.slice(i, i + 32) }
    );
  }

  onProgress?.(92, "Verifying & scanning…");
  const completeRes = await apiClient.post<MultipartSession>(
    `/api/v1/shared-with-me/uploads/multipart/${uploadId}/complete`
  );
  let finalSession = completeRes.data;
  const MAX_VERIFY_POLLS = 60;
  for (
    let poll = 0;
    poll < MAX_VERIFY_POLLS &&
    (finalSession.sessionState === "PENDING_VERIFICATION" ||
      finalSession.sessionState === "COMPLETING" ||
      finalSession.sessionState === "PENDING_SCAN");
    poll++
  ) {
    if (poll > 0) {
      await new Promise((resolve) => setTimeout(resolve, 2_000));
    }
    onProgress?.(
      95,
      finalSession.sessionState === "PENDING_SCAN" ? "Scanning for malware…" : "Verifying checksum…"
    );
    const verifyRes = await apiClient.post<MultipartSession>(
      `/api/v1/shared-with-me/uploads/multipart/${uploadId}/verify`
    );
    finalSession = verifyRes.data;
  }
  if (finalSession.sessionState !== "COMPLETED") {
    throw new Error(
      finalSession.errorCode ??
        `Collaborative upload did not finish (status: ${finalSession.sessionState}).`
    );
  }
  onProgress?.(100, "Done");
  return {
    fileId: finalSession.targetFileId ?? "",
    displayName: finalSession.filename,
  };
}
