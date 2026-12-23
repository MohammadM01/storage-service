export type ActivityEventType =
  | "UPLOAD_ATTEMPT"
  | "UPLOAD_SUCCEEDED"
  | "UPLOAD_FAILED"
  | "DOWNLOAD_REQUESTED"
  | "DOWNLOAD_STREAM_COMPLETED"
  | "DOWNLOAD_FAILED"
  | "FILE_SOFT_DELETED"
  | "FILE_RENAMED"
  | "FILE_RESTORED"
  | "FILE_PERMANENTLY_DELETED"
  | "VERSION_UPLOADED"
  | "VERSION_DOWNLOADED"
  | "VERSION_RESTORED"
  | "VERSION_PRUNED"
  | "SHARE_LINK_CREATED"
  | "SHARE_LINK_REVOKED"
  | "SHARE_PUBLIC_DOWNLOAD_REQUESTED"
  | "SHARE_PUBLIC_DOWNLOAD_COMPLETED"
  | "SHARE_PUBLIC_DOWNLOAD_FAILED"
  | "MULTIPART_UPLOAD_INITIATED"
  | "MULTIPART_UPLOAD_PAUSED"
  | "MULTIPART_UPLOAD_RESUMED"
  | "MULTIPART_UPLOAD_COMPLETED"
  | "MULTIPART_UPLOAD_FAILED"
  | "MULTIPART_UPLOAD_CANCELLED"
  | "MULTIPART_UPLOAD_EXPIRED"
  | "DOWNLOAD_URL_ISSUED"
  | "DIRECT_PART_URL_ISSUED"
  | "DIRECT_PART_CONFIRMED";

export interface ActivityItem {
  eventId: string;
  fileId: string | null;
  displayName: string | null;
  eventType: ActivityEventType;
  bytesTransferred: number | null;
  durationMs: number | null;
  errorCode: string | null;
  occurredAt: string;
}

export interface ActivityPage {
  items: ActivityItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface PersonalActivitySummary {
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
  collectionStartedAt: string | null;
}
