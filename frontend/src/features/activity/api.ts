import { apiClient } from "@/api/client";
import type { ActivityEventType, ActivityPage, PersonalActivitySummary } from "./types";

export const ACTIVITY_QUERY_KEY = ["activity"] as const;

export async function fetchMyActivity(params: {
  page: number;
  size: number;
  type?: ActivityEventType | "";
}): Promise<ActivityPage> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
  };
  if (params.type) {
    query.type = params.type;
  }
  const res = await apiClient.get<ActivityPage>("/api/v1/activity", { params: query });
  return res.data;
}

export async function fetchMyActivitySummary(): Promise<PersonalActivitySummary> {
  const res = await apiClient.get<PersonalActivitySummary>("/api/v1/activity/summary");
  return res.data;
}
