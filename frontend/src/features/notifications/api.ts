import { apiClient } from "@/api/client";

export type SecuritySeverity = "INFO" | "LOW" | "MEDIUM" | "HIGH" | "CRITICAL";
export type IncidentStatus = "OPEN" | "INVESTIGATING" | "RESOLVED" | "FALSE_POSITIVE";

export interface NotificationItem {
  notificationId: string;
  eventType: string;
  severity: SecuritySeverity;
  title: string;
  message: string;
  actionRoute: string | null;
  read: boolean;
  readAt: string | null;
  createdAt: string;
}

export interface NotificationPage {
  items: NotificationItem[];
  unreadCount: number;
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface NotificationPreferences {
  quotaEmailEnabled: boolean;
  suspiciousActivityEmailEnabled: boolean;
  essentialSecurityAlertsMandatory: boolean;
}

export interface SecurityTrendPoint {
  date: string;
  totalEvents: number;
  highOrCritical: number;
}

export interface AdminSecuritySummary {
  eventsLast24h: number;
  failedLoginsLast24h: number;
  failedMfaLast24h: number;
  rateLimitViolationsLast24h: number;
  malwareDetectionsLast24h: number;
  openIncidents: number;
  highOrCriticalOpen: number;
  trend7d: SecurityTrendPoint[];
  trend30d: SecurityTrendPoint[];
}

export interface SecurityEventAdminItem {
  eventId: string;
  eventType: string;
  severity: SecuritySeverity;
  category: "CONFIRMED" | "SUSPICIOUS" | "ACCOUNT" | "STORAGE";
  affectedUserId: string | null;
  affectedEmail: string | null;
  deviceSummary: string | null;
  maskedIp: string | null;
  correlationId: string | null;
  description: string;
  occurrenceCount: number;
  incidentStatus: IncidentStatus;
  resolvedBy: string | null;
  resolvedAt: string | null;
  internalNotes: string | null;
  occurredAt: string;
  lastSeenAt: string;
}

export interface SecurityEventAdminPage {
  items: SecurityEventAdminItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export const NOTIFICATIONS_QUERY_KEY = ["notifications"] as const;
export const ADMIN_SECURITY_KEY = ["admin", "security"] as const;

export async function fetchUnreadCount(): Promise<number> {
  const res = await apiClient.get<{ unreadCount: number }>("/api/v1/notifications/unread-count");
  return res.data.unreadCount;
}

export async function fetchNotifications(params: {
  page?: number;
  size?: number;
  unreadOnly?: boolean;
}): Promise<NotificationPage> {
  const res = await apiClient.get<NotificationPage>("/api/v1/notifications", {
    params: { page: params.page ?? 1, size: params.size ?? 20, unreadOnly: params.unreadOnly ?? false },
  });
  return res.data;
}

export async function markNotificationRead(id: string): Promise<void> {
  await apiClient.post(`/api/v1/notifications/${encodeURIComponent(id)}/read`);
}

export async function markAllNotificationsRead(): Promise<void> {
  await apiClient.post("/api/v1/notifications/read-all");
}

export async function fetchNotificationPreferences(): Promise<NotificationPreferences> {
  const res = await apiClient.get<NotificationPreferences>("/api/v1/notifications/preferences");
  return res.data;
}

export async function updateNotificationPreferences(input: {
  quotaEmailEnabled: boolean;
  suspiciousActivityEmailEnabled: boolean;
}): Promise<NotificationPreferences> {
  const res = await apiClient.put<NotificationPreferences>("/api/v1/notifications/preferences", input);
  return res.data;
}

export async function fetchAdminSecuritySummary(): Promise<AdminSecuritySummary> {
  const res = await apiClient.get<AdminSecuritySummary>("/api/v1/admin/security/summary");
  return res.data;
}

export async function fetchAdminSecurityEvents(params: {
  severity?: string;
  eventType?: string;
  status?: string;
  q?: string;
  page?: number;
  size?: number;
}): Promise<SecurityEventAdminPage> {
  const res = await apiClient.get<SecurityEventAdminPage>("/api/v1/admin/security/events", { params });
  return res.data;
}

export async function updateSecurityIncident(
  eventId: string,
  input: { incidentStatus: IncidentStatus; internalNotes?: string }
): Promise<SecurityEventAdminItem> {
  const res = await apiClient.patch<SecurityEventAdminItem>(
    `/api/v1/admin/security/events/${encodeURIComponent(eventId)}`,
    input
  );
  return res.data;
}
