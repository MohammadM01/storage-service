export type ShareExpiryPreset = "1h" | "6h" | "24h" | "3d" | "7d" | "30d";

export type ShareExpiryOption = ShareExpiryPreset;

export type ShareAccessMode = "PREVIEW_AND_DOWNLOAD" | "PREVIEW_ONLY" | "DOWNLOAD_ONLY";

export type ShareLinkStatus = "ACTIVE" | "EXPIRED" | "EXHAUSTED" | "REVOKED";

export type ShareStatusFilter = "ALL" | ShareLinkStatus;

export type ShareSortOption =
  | "NEWEST"
  | "OLDEST"
  | "EXPIRING_SOON"
  | "MOST_DOWNLOADED"
  | "MOST_VIEWED"
  | "NAME_ASC";

export interface CreateSharePayload {
  fileId: string;
  versionId?: string;
  expiresIn?: ShareExpiryPreset;
  expiresAt?: string;
  accessMode?: ShareAccessMode;
  maxDownloads?: number | null;
  password?: string;
  confirmPassword?: string;
}

export interface UpdateSharePayload {
  expiresIn?: ShareExpiryPreset;
  expiresAt?: string;
  accessMode?: ShareAccessMode;
  updateMaxDownloads?: boolean;
  maxDownloads?: number | null;
  newPassword?: string;
  confirmPassword?: string;
  removePassword?: boolean;
}

export interface CreateShareResult {
  shareLinkId: string;
  fileId: string;
  displayName: string;
  versionId: string;
  versionNumber: number;
  shareUrl: string;
  createdAt: string;
  expiresAt: string;
  accessMode: ShareAccessMode;
  passwordProtected: boolean;
  maxDownloads: number | null;
  downloadsConsumed: number;
  remainingDownloads: number | null;
  policyRevision: number;
}

export interface ShareLinkItem {
  shareLinkId: string;
  fileId: string;
  displayName: string;
  contentType: string;
  sizeBytes: number;
  versionId: string;
  versionNumber: number;
  versionState: string;
  status: ShareLinkStatus;
  accessMode: ShareAccessMode;
  passwordProtected: boolean;
  maxDownloads: number | null;
  downloadsConsumed: number;
  remainingDownloads: number | null;
  viewCount: number;
  createdAt: string;
  expiresAt: string;
  revokedAt: string | null;
  lastAccessedAt: string | null;
  versionPublicDownloads: number;
  policyRevision: number;
}

export interface ShareStatusCounts {
  all: number;
  active: number;
  expired: number;
  exhausted: number;
  revoked: number;
}

export interface ShareLinkPage {
  items: ShareLinkItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  counts: ShareStatusCounts;
}

export interface PublicShareMeta {
  locked: boolean;
  passwordProtected: boolean;
  displayName: string | null;
  contentType: string | null;
  sizeBytes: number;
  versionNumber: number | null;
  accessMode: ShareAccessMode | null;
  canPreview: boolean;
  canDownload: boolean;
  previewSupported: boolean;
  downloadExhausted: boolean;
  maxDownloads: number | null;
  downloadsConsumed: number | null;
  remainingDownloads: number | null;
  expiresAt: string | null;
  grantExpiresAt: string | null;
}

export interface PublicDownloadResponse {
  mode: "DIRECT" | "PROXY";
  downloadUrl: string;
  expiresAt: string;
  displayName: string;
  contentType: string;
  sizeBytes: number;
  maxDownloads: number | null;
  downloadsConsumed: number;
  remainingDownloads: number | null;
  alreadyRedeemed: boolean;
  directTransferCaveat: string | null;
}

export const ACCESS_MODE_LABELS: Record<ShareAccessMode, string> = {
  PREVIEW_AND_DOWNLOAD: "View & download",
  PREVIEW_ONLY: "View only",
  DOWNLOAD_ONLY: "Download only",
};

export const EXPIRY_PRESET_LABELS: { value: ShareExpiryPreset; label: string; hint: string }[] = [
  { value: "1h", label: "1 hour", hint: "Short-lived" },
  { value: "6h", label: "6 hours", hint: "Same day" },
  { value: "24h", label: "24 hours", hint: "Recommended" },
  { value: "3d", label: "3 days", hint: "Weekend" },
  { value: "7d", label: "7 days", hint: "Standard" },
  { value: "30d", label: "30 days", hint: "Maximum" },
];
