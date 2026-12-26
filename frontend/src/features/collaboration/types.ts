export type PrivateResourceType = "FILE" | "FOLDER";
export type PrivateSharePermission = "VIEWER" | "DOWNLOADER" | "EDITOR";

export interface BreadcrumbSegment {
  folderId: string;
  displayName: string;
  depth: number;
}

export interface RecipientOutcome {
  email: string;
  status: "PROCESSED" | "SELF_NOT_ALLOWED" | "INVALID_EMAIL";
  message: string;
}

export interface BatchShareResult {
  resourceType: PrivateResourceType;
  resourceId: string;
  permission: PrivateSharePermission;
  acceptedCount: number;
  results: RecipientOutcome[];
}

export interface Collaborator {
  shareId: string;
  recipientUserId: string;
  email: string;
  permission: PrivateSharePermission;
  message: string | null;
  source: "DIRECT" | "INHERITED" | "DIRECT_AND_INHERITED";
  inheritedPermission: PrivateSharePermission | null;
  revision: number;
  sharedAt: string;
  updatedAt: string;
}

export interface ResourceCollaborators {
  resourceType: PrivateResourceType;
  resourceId: string;
  displayName: string;
  ownerEmail: string;
  collaborators: Collaborator[];
  hasInheritedFolderShares: boolean;
}

export interface RevokeShareResult {
  shareId: string;
  revoked: boolean;
  stillHasInheritedAccess: boolean;
  inheritedPermission: PrivateSharePermission | null;
}

export interface SharedWithMeItem {
  shareId: string;
  itemType: PrivateResourceType;
  resourceId: string;
  displayName: string;
  contentType: string;
  sizeBytes: number | null;
  permission: PrivateSharePermission;
  ownerEmail: string;
  message: string | null;
  sharedAt: string;
  updatedAt: string;
}

export interface SharedWithMePage {
  items: SharedWithMeItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface SharedFolderEntry {
  entryType: PrivateResourceType;
  id: string;
  displayName: string;
  contentType: string;
  sizeBytes: number | null;
  permission: PrivateSharePermission;
  hasDirectGrant: boolean;
  directShareId: string | null;
  updatedAt: string;
  contributorEmail?: string | null;
  lockVersion?: number;
  isAuthorizedRoot?: boolean;
}

export interface SharedFolderContents {
  folderId: string;
  displayName: string;
  ownerEmail: string;
  effectivePermission: PrivateSharePermission;
  accessSource: "OWNER" | "DIRECT" | "INHERITED" | "DIRECT_AND_INHERITED";
  directShareId: string | null;
  hasInheritedAccess: boolean;
  inheritedPermission: PrivateSharePermission | null;
  breadcrumbs: BreadcrumbSegment[];
  items: SharedFolderEntry[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  canRenameCurrentFolder?: boolean;
}

export interface SharedFileDetail {
  fileId: string;
  displayName: string;
  contentType: string;
  sizeBytes: number;
  sha256: string;
  ownerEmail: string;
  effectivePermission: PrivateSharePermission;
  accessSource: "OWNER" | "DIRECT" | "INHERITED" | "DIRECT_AND_INHERITED";
  directShareId: string | null;
  hasInheritedAccess: boolean;
  inheritedPermission: PrivateSharePermission | null;
  parentFolderId: string | null;
  breadcrumbs: BreadcrumbSegment[];
  updatedAt: string;
  lockVersion?: number;
  contributorEmail?: string | null;
}

export interface CollaborativeFolderResult {
  folderId: string;
  parentFolderId: string | null;
  displayName: string;
  lockVersion: number;
  createdAt: string;
  updatedAt: string;
}

export interface CollaborativeFileRenameResult {
  fileId: string;
  displayName: string;
  lockVersion: number;
  updatedAt: string;
}

export interface SharedDownloadResponse {
  mode: "DIRECT" | "PROXY";
  downloadUrl: string;
  expiresAt: string | null;
  displayName: string;
  contentType: string;
  sizeBytes: number;
}
