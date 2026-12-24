export interface DateWindow {
  preset: string;
  fromDate: string;
  toDate: string;
  fromInstant: string;
  toInstantExclusive: string;
  timezone: string;
}

export interface UserSummary {
  totalUsers: number;
  activeUsers: number;
  disabledUsers: number;
  purgingOrPurgedUsers: number;
  adminUsers: number;
  newRegistrationsInPeriod: number;
  activeUsersInPeriod: number;
  pendingApprovalUsers: number;
  approvedUsers: number;
  rejectedUsers: number;
  suspendedUsers: number;
}

export interface PlatformBudget {
  maxPlatformBytes: number;
  accountedBytes: number;
  allocatedQuotaBytes: number;
  warningThresholdPercent: number;
}

export interface StorageSummary {
  totalActiveFiles: number;
  totalSoftDeletedFiles: number;
  totalRetainedVersions: number;
  activeBytes: number;
  historicalBytes: number;
  recycleBinBytes: number;
  pendingCleanupBytes: number;
  reservedBytes: number;
  totalLogicalUsedBytes: number;
  totalAllocatedQuotaBytes: number;
  physicalDiskCapacityAvailable: boolean;
  platformBudgetBytes: number;
  platformAccountedBytes: number;
}

export interface FileCategoryBreakdown {
  category: string;
  contentType: string;
  versionCount: number;
  totalBytes: number;
}

export interface TransferSummary {
  uploadAttempts: number;
  uploadsSucceeded: number;
  uploadsFailed: number;
  downloadRequests: number;
  downloadsCompleted: number;
  downloadsFailed: number;
  filesSoftDeleted: number;
  incomingBytes: number;
  outgoingBytes: number;
  averageUploadDurationMs: number | null;
  averageDownloadDurationMs: number | null;
  successRatePercent: number | null;
  collectionStartedAt: string | null;
}

export interface DailyCountPoint {
  date: string;
  count: number;
}

export interface DailyTransferPoint {
  date: string;
  uploadsSucceeded: number;
  uploadsFailed: number;
  downloadsCompleted: number;
  downloadsFailed: number;
  incomingBytes: number;
  outgoingBytes: number;
}

export interface RecentAdminActivityItem {
  eventId: string;
  userId: string;
  userEmail: string;
  displayName: string | null;
  eventType: string;
  bytesTransferred: number | null;
  durationMs: number | null;
  errorCode: string | null;
  occurredAt: string;
}

export interface ComponentHealth {
  status: "UP" | "DOWN" | "DEGRADED" | "DISABLED" | string;
  summary: string;
  latencyMs: number | null;
}

export interface BackgroundJobSummary {
  pendingJobs: number;
  claimedJobs: number;
  retryingJobs: number;
  failedJobs: number;
  succeededJobs: number;
}

export interface JvmMetrics {
  heapUsedBytes: number;
  heapCommittedBytes: number;
  heapMaxBytes: number;
  availableProcessors: number;
  uptimeSeconds: number;
}

export interface MalwareScanStats {
  pendingScans: number;
  scanningNow: number;
  cleanCount: number;
  infectedCount: number;
  failedScans: number;
  skippedCount: number;
  retryingJobs: number;
  lastScanCompletedAt: string | null;
}

export interface MalwareScannerHealth {
  status: "UP" | "DOWN" | "DEGRADED" | "DISABLED" | string;
  summary: string;
  latencyMs: number | null;
  engineVersion: string | null;
  signatureVersion: string | null;
  signatureDate: string | null;
  signatureAgeHours: number | null;
  signaturesFresh: boolean;
  stats: MalwareScanStats;
}

export interface SystemHealth {
  overallStatus: string;
  application: ComponentHealth;
  database: ComponentHealth;
  objectStorage: ComponentHealth;
  malwareScanner: MalwareScannerHealth;
  jobs: BackgroundJobSummary;
  jvm: JvmMetrics;
  checkedAt: string;
}

export interface AdminOverview {
  window: DateWindow;
  users: UserSummary;
  storage: StorageSummary;
  transfers: TransferSummary;
  storageByCategory: FileCategoryBreakdown[];
  dailyTransfers: DailyTransferPoint[];
  dailyRegistrations: DailyCountPoint[];
  recentActivity: RecentAdminActivityItem[];
  health: SystemHealth;
}

export type ApprovalStatusFilter =
  | "ALL"
  | "PENDING_APPROVAL"
  | "APPROVED"
  | "REJECTED"
  | "SUSPENDED"
  | "PENDING_DELETION"
  | "PURGING"
  | "PURGED";

export interface AdminUserRow {
  userId: string;
  email: string;
  accountStatus: string;
  approvalStatus: "PENDING_APPROVAL" | "APPROVED" | "REJECTED" | "SUSPENDED" | string;
  approvalUpdatedAt: string | null;
  emailVerified: boolean;
  emailVerifiedAt: string | null;
  role: string;
  createdAt: string;
  disabledAt?: string | null;
  purgeAfter?: string | null;
  purgeStartedAt?: string | null;
  purgeCompletedAt?: string | null;
  purgeAttempts?: number;
  purgeLastError?: string | null;
  activeFileCount: number;
  usedBytes: number;
  reservedBytes: number;
  maxQuotaBytes: number;
  availableBytes: number;
}

export interface AdminUserStatusCounts {
  all: number;
  pendingApproval: number;
  approved: number;
  rejected: number;
  suspended: number;
}

export interface AdminUserPage {
  items: AdminUserRow[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  counts: AdminUserStatusCounts;
  platformBudget: PlatformBudget;
}

export interface UserActionResult {
  userId: string;
  email: string;
  previousApprovalStatus: string;
  approvalStatus: string;
  changed: boolean;
  sessionsInvalidated: number;
  sharesRevoked: number;
  uploadsCancelled: number;
}

export interface BulkApproveItemFailure {
  userId: string;
  code: string;
  message: string;
}

export interface BulkApproveResult {
  requestedCount: number;
  approvedCount: number;
  skippedCount: number;
  failedItems: BulkApproveItemFailure[];
}

export interface QuotaUpdateResult {
  userId: string;
  previousQuotaBytes: number;
  newQuotaBytes: number;
  usedBytes: number;
  reservedBytes: number;
  availableBytes: number;
}

export interface AdminAuditLogItem {
  auditId: string;
  actorUserId: string;
  actorEmail: string;
  targetUserId: string;
  targetEmail: string;
  actionType: string;
  previousState: string | null;
  newState: string | null;
  previousQuotaBytes: number | null;
  newQuotaBytes: number | null;
  reason: string | null;
  createdAt: string;
}

export interface AdminAuditLogPage {
  items: AdminAuditLogItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface AdminStorageAnalytics {
  summary: StorageSummary;
  byCategory: FileCategoryBreakdown[];
}

export interface AdminTransferAnalytics {
  window: DateWindow;
  summary: TransferSummary;
  dailyTransfers: DailyTransferPoint[];
  recentTransfers: RecentAdminActivityItem[];
}

export type AdminRangePreset = "today" | "7d" | "30d";
