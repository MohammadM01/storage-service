import { apiClient } from "@/api/client";
import type { SortOptionValue } from "@/lib/constants";
import { parseBlobApiError, toApiClientError } from "@/lib/errors";
import { parseContentDispositionFilename } from "@/lib/format";
import type {
  FileMetadata,
  FileMetadataWithEtag,
  FilePage,
  PermanentDeleteResponse,
  TrashPage,
  VersionHistory,
} from "./types";

export const FILES_QUERY_KEY = ["files"] as const;
export const TRASH_QUERY_KEY = ["trash"] as const;
export const VERSION_HISTORY_QUERY_KEY = ["files", "versions"] as const;

export interface ListFilesParams {
  page: number;
  size: number;
  sort: SortOptionValue;
  q?: string;
}

export async function listFiles(params: ListFilesParams): Promise<FilePage> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
    sort: params.sort,
  };
  if (params.q && params.q.trim().length > 0) {
    query.q = params.q.trim();
  }
  const res = await apiClient.get<FilePage>("/api/v1/files", { params: query });
  return res.data;
}

export async function fetchFileMetadata(
  fileId: string,
  options?: { recordAccess?: boolean }
): Promise<FileMetadataWithEtag> {
  const res = await apiClient.get<FileMetadata>(`/api/v1/files/${fileId}`, {
    params: options?.recordAccess ? { recordAccess: true } : undefined,
  });
  const rawEtag = res.headers["etag"];
  return {
    metadata: res.data,
    etag: typeof rawEtag === "string" && rawEtag.trim().length > 0 ? rawEtag.trim() : undefined,
  };
}

export async function renameFile(
  fileId: string,
  displayName: string,
  ifMatch?: string
): Promise<FileMetadata> {
  const headers: Record<string, string> = {};
  if (ifMatch) headers["If-Match"] = ifMatch;
  const res = await apiClient.patch<FileMetadata>(
    `/api/v1/files/${fileId}`,
    { displayName },
    { headers }
  );
  return res.data;
}

export async function fetchSafeImagePreview(fileId: string): Promise<string> {
  const res = await apiClient.get<Blob>(`/api/v1/files/${fileId}/content`, {
    responseType: "blob",
    headers: { Accept: "image/*" },
  });
  return window.URL.createObjectURL(res.data);
}

export async function downloadFileContent(fileId: string, fallbackName: string): Promise<string> {
  try {
    // Prefer short-lived pre-signed GET so large files stream straight from storage to disk.
    const signedRes = await apiClient.post<{ downloadUrl: string; filename: string }>(
      `/api/v1/files/${fileId}/download-url`
    );
    const link = document.createElement("a");
    link.href = signedRes.data.downloadUrl;
    link.download = signedRes.data.filename || fallbackName;
    link.rel = "noopener noreferrer";
    document.body.appendChild(link);
    link.click();
    link.remove();
    return signedRes.data.filename || fallbackName;
  } catch (err) {
    const apiErr = toApiClientError(err);
    if (apiErr.errorCode !== "DIRECT_TRANSFER_DISABLED") {
      throw apiErr;
    }
  }
  return downloadFileProxied(fileId, fallbackName);
}

async function downloadFileProxied(fileId: string, fallbackName: string): Promise<string> {
  try {
    const res = await apiClient.get<Blob>(`/api/v1/files/${fileId}/content`, {
      responseType: "blob",
      headers: { Accept: "*/*" },
    });
    const filename = parseContentDispositionFilename(
      res.headers["content-disposition"] as string | undefined,
      fallbackName
    );
    const url = window.URL.createObjectURL(res.data);
    try {
      const link = document.createElement("a");
      link.href = url;
      link.download = filename;
      link.rel = "noopener";
      document.body.appendChild(link);
      link.click();
      link.remove();
    } finally {
      window.setTimeout(() => window.URL.revokeObjectURL(url), 1000);
    }
    return filename;
  } catch (err) {
    throw await parseBlobApiError(err);
  }
}

export async function softDeleteFile(fileId: string, ifMatch?: string): Promise<void> {
  const headers: Record<string, string> = {};
  if (ifMatch) headers["If-Match"] = ifMatch;
  await apiClient.delete(`/api/v1/files/${fileId}`, { headers });
}

export async function listTrash(params: { page: number; size: number }): Promise<TrashPage> {
  const res = await apiClient.get<TrashPage>("/api/v1/trash", { params });
  return res.data;
}

export async function restoreTrashFile(fileId: string, ifMatch?: string): Promise<FileMetadata> {
  const headers: Record<string, string> = {};
  if (ifMatch) headers["If-Match"] = ifMatch;
  const res = await apiClient.post<FileMetadata>(`/api/v1/trash/${fileId}/restore`, null, { headers });
  return res.data;
}

export async function permanentlyDeleteTrashFile(
  fileId: string,
  ifMatch?: string
): Promise<PermanentDeleteResponse> {
  const headers: Record<string, string> = {};
  if (ifMatch) headers["If-Match"] = ifMatch;
  const res = await apiClient.delete<PermanentDeleteResponse>(`/api/v1/trash/${fileId}`, { headers });
  return res.data;
}

export async function fetchVersionHistory(fileId: string): Promise<VersionHistory> {
  const res = await apiClient.get<VersionHistory>(`/api/v1/files/${fileId}/versions`);
  return res.data;
}

export async function downloadVersionContent(
  fileId: string,
  versionId: string,
  fallbackName: string
): Promise<string> {
  try {
    const signedRes = await apiClient.post<{ downloadUrl: string; filename: string }>(
      `/api/v1/files/${fileId}/download-url`,
      { versionId }
    );
    const link = document.createElement("a");
    link.href = signedRes.data.downloadUrl;
    link.download = signedRes.data.filename || fallbackName;
    link.rel = "noopener noreferrer";
    document.body.appendChild(link);
    link.click();
    link.remove();
    return signedRes.data.filename || fallbackName;
  } catch (err) {
    const apiErr = toApiClientError(err);
    if (apiErr.errorCode !== "DIRECT_TRANSFER_DISABLED") {
      throw apiErr;
    }
  }
  try {
    const res = await apiClient.get<Blob>(`/api/v1/files/${fileId}/versions/${versionId}/content`, {
      responseType: "blob",
      headers: { Accept: "*/*" },
    });
    const filename = parseContentDispositionFilename(
      res.headers["content-disposition"] as string | undefined,
      fallbackName
    );
    const url = window.URL.createObjectURL(res.data);
    try {
      const link = document.createElement("a");
      link.href = url;
      link.download = filename;
      link.rel = "noopener";
      document.body.appendChild(link);
      link.click();
      link.remove();
    } finally {
      window.setTimeout(() => window.URL.revokeObjectURL(url), 1000);
    }
    return filename;
  } catch (err) {
    throw await parseBlobApiError(err);
  }
}

export async function restoreFileVersion(
  fileId: string,
  versionId: string,
  ifMatch?: string
): Promise<FileMetadata> {
  const headers: Record<string, string> = {};
  if (ifMatch) headers["If-Match"] = ifMatch;
  const res = await apiClient.post<FileMetadata>(
    `/api/v1/files/${fileId}/versions/${versionId}/restore`,
    null,
    { headers }
  );
  return res.data;
}
