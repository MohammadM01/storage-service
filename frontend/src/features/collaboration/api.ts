import { apiClient } from "@/api/client";
import { storageClient } from "@/api/storageClient";
import type { FileUploadResponse } from "@/features/files/types";
import { fetchTransferConfig, type MultipartSession, type PresignedPartResponse } from "@/features/uploads/multipartApi";
import { computeFileSha256 } from "@/features/uploads/hashFile";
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

async function computeBlobSha256Hex(blob: Blob): Promise<string> {
  const buf = await blob.arrayBuffer();
  const digest = await crypto.subtle.digest("SHA-256", buf);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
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

  // Collaborative direct multipart flow (cloud-hybrid / B2 direct-only mode).
  onProgress?.(5, "Computing checksum…");
  const expectedSha256 = await computeFileSha256(file, {});
  const initHeaders: Record<string, string> = { "Idempotency-Key": idempotencyKey };
  if (ifMatch) initHeaders["If-Match"] = ifMatch;

  onProgress?.(15, "Starting shared upload…");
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
    },
    { headers: initHeaders }
  );
  const session = initRes.data;
  const { uploadId, partSizeBytes, totalParts } = session;

  for (let partNumber = 1; partNumber <= totalParts; partNumber++) {
    const start = (partNumber - 1) * partSizeBytes;
    const end = Math.min(start + partSizeBytes, file.size);
    const slice = file.slice(start, end);
    const partSha = await computeBlobSha256Hex(slice);

    const signRes = await apiClient.post<PresignedPartResponse>(
      `/api/v1/shared-with-me/uploads/multipart/${uploadId}/parts/${partNumber}/presign`,
      { expectedPartSizeBytes: slice.size, partSha256: partSha }
    );
    const putRes = await storageClient.put(signRes.data.uploadUrl, slice, {
      headers: signRes.data.requiredHeaders,
    });
    const etag = typeof putRes.headers?.etag === "string" ? putRes.headers.etag : undefined;
    await apiClient.post(
      `/api/v1/shared-with-me/uploads/multipart/${uploadId}/parts/${partNumber}/confirm`,
      { partSha256: partSha, etag }
    );
    onProgress?.(Math.min(90, 15 + Math.round((partNumber / totalParts) * 70)), "Uploading to shared folder…");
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
