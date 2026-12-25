import { apiClient } from "@/api/client";
import type {
  BatchShareResult,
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
