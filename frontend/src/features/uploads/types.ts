export type DuplicatePolicy = "KEEP_BOTH" | "NEW_VERSION" | "CANCEL";
export type FolderConflictPolicy = "MERGE" | "KEEP_BOTH" | "SKIP";

export type UploadItemStatus =
  | "queued"
  | "hashing"
  | "uploading"
  | "paused"
  | "reconnecting"
  | "confirming"
  | "verifying"
  | "scanning"
  | "completed"
  | "failed"
  | "canceled"
  | "skipped";

export interface SharedUploadTarget {
  folderId?: string;
  targetFileId?: string;
  folderName?: string;
  ownerEmail?: string;
}

export interface UploadQueueItem {
  id: string;
  file: File;
  groupId?: string;
  relativePath?: string;
  mode: "SIMPLE" | "MULTIPART";
  duplicatePolicy: DuplicatePolicy;
  destinationFolderId?: string | null;
  sharedTarget?: SharedUploadTarget;
  targetFileId?: string;
  targetDisplayName?: string;
  ifMatch?: string;
  idempotencyKey: string;
  serverUploadId?: string;
  expectedSha256?: string;
  partSizeBytes?: number;
  totalParts?: number;
  completedParts?: number;
  status: UploadItemStatus;
  progress: number;
  uploadedBytes: number;
  /** Genuine measured bytes/sec (null when unavailable/paused). */
  speedBytesPerSec: number | null;
  /** Genuine estimated remaining seconds based on measured speed (null when unavailable). */
  etaSeconds: number | null;
  errorMessage?: string;
  errorCode?: string;
  retryable: boolean;
  replayed?: boolean;
  resultFileId?: string;
  resultDisplayName?: string;
}

export interface UploadGroup {
  groupId: string;
  /** Authoritative backend upload batch ID for provenance-safe cleanup & multi-batch consistency. */
  batchId?: string;
  rootName: string;
  destinationFolderId: string | null;
  destinationLabel: string;
  folderConflictPolicy: FolderConflictPolicy;
  fileConflictPolicy: DuplicatePolicy;
  createdFolderIds: string[];
  totalFiles: number;
  totalBytes: number;
  skippedCount: number;
  emptyFoldersCount: number;
  paused: boolean;
  cancelled: boolean;
  createdAt: string;
  /** Non-sensitive recovery indicator (no URLs, tokens, or file contents). */
  needsReselection?: boolean;
}
