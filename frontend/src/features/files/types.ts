export interface FileListItem {
  fileId: string;
  displayName: string;
  sizeBytes: number;
  contentType: string;
  versionCount: number;
  lockVersion: number;
  updatedAt: string;
}

export interface FilePage {
  items: FileListItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface FileMetadata {
  fileId: string;
  displayName: string;
  fileState: string;
  versionId: string;
  versionNumber: number;
  versionCount: number;
  sizeBytes: number;
  contentType: string;
  sha256: string;
  lockVersion: number;
  createdAt: string;
  updatedAt: string;
}

export interface FileUploadResponse {
  fileId: string;
  displayName: string;
  versionId: string;
  versionNumber: number;
  sizeBytes: number;
  contentType: string;
  sha256: string;
  lockVersion: number;
  createdAt: string;
  updatedAt: string;
}

export interface FileMetadataWithEtag {
  metadata: FileMetadata;
  etag?: string;
}

export interface TrashItem {
  fileId: string;
  displayName: string;
  sizeBytes: number;
  contentType: string;
  versionCount: number;
  deletedAt: string;
  purgeAfter: string;
  remainingSeconds: number;
  expired: boolean;
  lockVersion: number;
}

export interface TrashPage {
  items: TrashItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface PermanentDeleteResponse {
  fileId: string;
  fileState: string;
  cleanupJobsEnqueued: number;
}

export interface VersionItem {
  versionId: string;
  versionNumber: number;
  versionState: string;
  sizeBytes: number;
  contentType: string;
  sha256: string;
  isCurrent: boolean;
  createdAt: string;
}

export interface VersionHistory {
  fileId: string;
  displayName: string;
  lockVersion: number;
  maxRetainedVersions: number;
  versions: VersionItem[];
}
