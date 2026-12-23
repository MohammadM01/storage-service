export type ShareExpiryOption = "1h" | "24h" | "7d";

export type ShareLinkStatus = "ACTIVE" | "EXPIRED" | "REVOKED";

export interface CreateSharePayload {
  fileId: string;
  versionId?: string;
  expiresIn: ShareExpiryOption;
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
}

export interface ShareLinkItem {
  shareLinkId: string;
  fileId: string;
  displayName: string;
  versionId: string;
  versionNumber: number;
  versionState: string;
  status: ShareLinkStatus;
  createdAt: string;
  expiresAt: string;
  revokedAt: string | null;
  versionPublicDownloads: number;
}

export interface ShareLinkPage {
  items: ShareLinkItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}
