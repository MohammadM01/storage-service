export type PreviewFormat =
  | "image"
  | "pdf"
  | "video"
  | "text"
  | "csv"
  | "docx"
  | "xlsx"
  | "unsupported";

export type PreviewSourceKind = "cloud" | "guest" | "shared";

export interface PreviewItem {
  id: string;
  displayName: string;
  contentType: string;
  sizeBytes: number;
  updatedAt?: string;
  sha256?: string;
  versionId?: string;
  versionNumber?: number;
  source: PreviewSourceKind;
  /** False hides download button for view-only shared files (backend enforces 403). */
  canDownload?: boolean;
  /** Only populated for browser-local guest demo files. */
  getBlob?: () => Promise<Blob | null>;
  /** Optional download handler override (used by guest demo, shared files & historical versions). */
  onDownload?: () => Promise<void> | void;
}

export interface PreviewOpenOptions {
  recordAccess?: boolean;
}

export interface ResolvedPreviewUrl {
  url: string;
  mode: "presigned" | "proxied" | "blob";
  expiresAt?: string;
  contentType: string;
  revoke?: () => void;
}
