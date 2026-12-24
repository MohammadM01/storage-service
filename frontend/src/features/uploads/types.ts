export type DuplicatePolicy = "KEEP_BOTH" | "NEW_VERSION" | "CANCEL";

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
  | "canceled";

export interface UploadQueueItem {
  id: string;
  file: File;
  mode: "SIMPLE" | "MULTIPART";
  duplicatePolicy: DuplicatePolicy;
  destinationFolderId?: string | null;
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
