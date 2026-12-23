import { apiClient } from "@/api/client";
import type { CreateSharePayload, CreateShareResult, ShareLinkPage } from "./types";

export const SHARES_QUERY_KEY = ["shares"] as const;

export async function createShareLink(payload: CreateSharePayload): Promise<CreateShareResult> {
  const res = await apiClient.post<CreateShareResult>("/api/v1/shares", payload);
  return res.data;
}

export async function listShareLinks(params: { page: number; size: number }): Promise<ShareLinkPage> {
  const res = await apiClient.get<ShareLinkPage>("/api/v1/shares", { params });
  return res.data;
}

export async function revokeShareLink(shareLinkId: string): Promise<void> {
  await apiClient.delete(`/api/v1/shares/${shareLinkId}`);
}
