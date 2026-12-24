import { apiClient } from "@/api/client";
import type {
  AdminAuditLogPage,
  AdminOverview,
  AdminRangePreset,
  AdminStorageAnalytics,
  AdminTransferAnalytics,
  AdminUserPage,
  ApprovalStatusFilter,
  BulkApproveResult,
  QuotaUpdateResult,
  SystemHealth,
  UserActionResult,
} from "./types";

export const ADMIN_QUERY_KEY = ["admin"] as const;

export interface RangeQuery {
  range?: AdminRangePreset;
  from?: string;
  to?: string;
}

function toRangeParams(q: RangeQuery): Record<string, string> {
  if (q.from && q.to) {
    return { from: q.from, to: q.to };
  }
  return { range: q.range ?? "7d" };
}

export async function fetchAdminOverview(q: RangeQuery): Promise<AdminOverview> {
  const res = await apiClient.get<AdminOverview>("/api/v1/admin/overview", {
    params: toRangeParams(q),
  });
  return res.data;
}

export async function fetchAdminPendingCount(): Promise<{ pendingCount: number }> {
  const res = await apiClient.get<{ pendingCount: number }>("/api/v1/admin/pending-count");
  return res.data;
}

export async function fetchAdminUsers(params: {
  q?: string;
  status?: ApprovalStatusFilter;
  page: number;
  size: number;
}): Promise<AdminUserPage> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
  };
  if (params.q && params.q.trim().length > 0) {
    query.q = params.q.trim();
  }
  if (params.status && params.status !== "ALL") {
    query.status = params.status;
  }
  const res = await apiClient.get<AdminUserPage>("/api/v1/admin/users", { params: query });
  return res.data;
}

export async function approveAdminUser(
  userId: string,
  reason?: string,
  maxQuotaBytes?: number
): Promise<UserActionResult> {
  const res = await apiClient.post<UserActionResult>(`/api/v1/admin/users/${userId}/approve`, {
    reason: reason?.trim() || undefined,
    maxQuotaBytes: maxQuotaBytes ?? undefined,
  });
  return res.data;
}

export async function rejectAdminUser(userId: string, reason?: string): Promise<UserActionResult> {
  const res = await apiClient.post<UserActionResult>(`/api/v1/admin/users/${userId}/reject`, {
    reason: reason?.trim() || undefined,
  });
  return res.data;
}

export async function suspendAdminUser(userId: string, reason?: string): Promise<UserActionResult> {
  const res = await apiClient.post<UserActionResult>(`/api/v1/admin/users/${userId}/suspend`, {
    reason: reason?.trim() || undefined,
  });
  return res.data;
}

export async function reactivateAdminUser(userId: string, reason?: string): Promise<UserActionResult> {
  const res = await apiClient.post<UserActionResult>(`/api/v1/admin/users/${userId}/reactivate`, {
    reason: reason?.trim() || undefined,
  });
  return res.data;
}

export async function updateAdminUserQuota(
  userId: string,
  maxQuotaBytes: number,
  reason?: string
): Promise<QuotaUpdateResult> {
  const res = await apiClient.patch<QuotaUpdateResult>(`/api/v1/admin/users/${userId}/quota`, {
    maxQuotaBytes,
    reason: reason?.trim() || undefined,
  });
  return res.data;
}

export async function bulkApproveAdminUsers(
  userIds: string[],
  reason?: string
): Promise<BulkApproveResult> {
  const res = await apiClient.post<BulkApproveResult>("/api/v1/admin/users/bulk-approve", {
    userIds,
    reason: reason?.trim() || undefined,
  });
  return res.data;
}

export async function fetchAdminAuditLogs(params: {
  actionType?: string;
  page: number;
  size: number;
}): Promise<AdminAuditLogPage> {
  const query: Record<string, string | number> = {
    page: params.page,
    size: params.size,
  };
  if (params.actionType && params.actionType !== "ALL") {
    query.actionType = params.actionType;
  }
  const res = await apiClient.get<AdminAuditLogPage>("/api/v1/admin/audit-logs", { params: query });
  return res.data;
}

export async function fetchAdminStorage(): Promise<AdminStorageAnalytics> {
  const res = await apiClient.get<AdminStorageAnalytics>("/api/v1/admin/storage");
  return res.data;
}

export async function fetchAdminTransfers(
  q: RangeQuery & { limit?: number }
): Promise<AdminTransferAnalytics> {
  const params: Record<string, string | number> = {
    ...toRangeParams(q),
    limit: q.limit ?? 30,
  };
  const res = await apiClient.get<AdminTransferAnalytics>("/api/v1/admin/transfers", { params });
  return res.data;
}

export async function fetchAdminHealth(): Promise<SystemHealth> {
  const res = await apiClient.get<SystemHealth>("/api/v1/admin/health");
  return res.data;
}
