import { apiClient } from "@/api/client";
import type { QuotaSummary } from "./types";

export const QUOTA_QUERY_KEY = ["quota"] as const;

export async function fetchQuota(): Promise<QuotaSummary> {
  const res = await apiClient.get<QuotaSummary>("/api/v1/quota");
  return res.data;
}
