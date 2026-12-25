import { apiClient } from "@/api/client";
import type {
  CreateSharePayload,
  CreateShareResult,
  PublicDownloadResponse,
  PublicShareMeta,
  ShareLinkItem,
  ShareLinkPage,
  ShareSortOption,
  ShareStatusFilter,
  UpdateSharePayload,
} from "./types";

export const SHARES_QUERY_KEY = ["shares"] as const;

export async function createShareLink(payload: CreateSharePayload): Promise<CreateShareResult> {
  const res = await apiClient.post<CreateShareResult>("/api/v1/shares", payload);
  return res.data;
}

export async function listShareLinks(params: {
  page: number;
  size: number;
  status?: ShareStatusFilter;
  q?: string;
  sort?: ShareSortOption;
}): Promise<ShareLinkPage> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
  };
  if (params.status && params.status !== "ALL") query.status = params.status;
  if (params.q && params.q.trim()) query.q = params.q.trim();
  if (params.sort) query.sort = params.sort;
  const res = await apiClient.get<ShareLinkPage>("/api/v1/shares", { params: query });
  return res.data;
}

export async function updateShareLink(
  shareLinkId: string,
  payload: UpdateSharePayload
): Promise<ShareLinkItem> {
  const res = await apiClient.patch<ShareLinkItem>(`/api/v1/shares/${shareLinkId}`, payload);
  return res.data;
}

export async function regenerateShareLink(shareLinkId: string): Promise<CreateShareResult> {
  const res = await apiClient.post<CreateShareResult>(`/api/v1/shares/${shareLinkId}/regenerate`);
  return res.data;
}

export async function revokeShareLink(shareLinkId: string): Promise<void> {
  await apiClient.delete(`/api/v1/shares/${shareLinkId}`);
}

export async function getPublicShareMeta(
  token: string,
  recordView = true
): Promise<PublicShareMeta> {
  const res = await apiClient.get<PublicShareMeta>(
    `/api/v1/public/shares/${encodeURIComponent(token)}/meta`,
    { params: { recordView } }
  );
  return res.data;
}

export async function unlockPublicShare(token: string, password: string): Promise<PublicShareMeta> {
  const res = await apiClient.post<PublicShareMeta>(
    `/api/v1/public/shares/${encodeURIComponent(token)}/unlock`,
    { password }
  );
  return res.data;
}

export async function authorizePublicDownload(
  token: string,
  idempotencyKey?: string
): Promise<PublicDownloadResponse> {
  const headers: Record<string, string> = {};
  if (idempotencyKey) {
    headers["Idempotency-Key"] = idempotencyKey;
  }
  const res = await apiClient.post<PublicDownloadResponse>(
    `/api/v1/public/shares/${encodeURIComponent(token)}/download`,
    {},
    { headers }
  );
  return res.data;
}

export function getPublicSharePreviewUrl(token: string): string {
  return `/api/v1/public/shares/${encodeURIComponent(token)}/preview`;
}
