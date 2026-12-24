import { apiClient } from "@/api/client";

export const FOLDERS_QUERY_KEY = ["folders"] as const;

export interface BreadcrumbItem {
  folderId: string;
  displayName: string;
  depth: number;
}

export interface FolderDetails {
  folderId: string;
  parentFolderId: string | null;
  displayName: string;
  lockVersion: number;
  createdAt: string;
  updatedAt: string;
  breadcrumbs: BreadcrumbItem[];
}

export interface FolderProperties {
  folderId: string;
  displayName: string;
  parentFolderId: string | null;
  parentLocation: string;
  createdAt: string;
  updatedAt: string;
  immediateFileCount: number;
  immediateSubfolderCount: number;
  recursiveFileCount: number;
  recursiveSubfolderCount: number;
  totalActiveSizeBytes: number;
}

export interface DirectoryEntry {
  entryType: "FOLDER" | "FILE";
  id: string;
  displayName: string;
  sizeBytes: number | null;
  contentType: string | null;
  versionCount: number | null;
  lockVersion: number;
  updatedAt: string;
}

export interface DirectoryContentsPage {
  currentFolder: FolderDetails | null;
  breadcrumbs: BreadcrumbItem[];
  items: DirectoryEntry[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface FolderTrashItem {
  folderId: string;
  displayName: string;
  parentFolderId: string | null;
  deletedAt: string;
  purgeAfter: string;
  remainingSeconds: number;
  expired: boolean;
  lockVersion: number;
  affectedFiles: number;
  affectedSubfolders: number;
}

export interface FolderRestoreResult {
  folderId: string;
  parentFolderId: string | null;
  displayName: string;
  restoredToRoot: boolean;
  renamedOnConflict: boolean;
  restoredSubfolders: number;
  restoredFiles: number;
  lockVersion: number;
}

export async function listDirectoryContents(params: {
  folderId?: string | null;
  q?: string;
  sort?: string;
  page?: number;
  size?: number;
}): Promise<DirectoryContentsPage> {
  const res = await apiClient.get<DirectoryContentsPage>("/api/v1/folders/contents", {
    params: {
      folderId: params.folderId ?? undefined,
      q: params.q || undefined,
      sort: params.sort ?? "updatedAt,desc",
      page: params.page ?? 1,
      size: params.size ?? 20,
    },
  });
  return res.data;
}

export async function createFolder(input: {
  name: string;
  parentFolderId?: string | null;
}): Promise<FolderDetails> {
  const res = await apiClient.post<FolderDetails>("/api/v1/folders", {
    name: input.name,
    parentFolderId: input.parentFolderId ?? null,
  });
  return res.data;
}

export async function renameFolder(
  folderId: string,
  name: string,
  ifMatch?: string
): Promise<FolderDetails> {
  const res = await apiClient.patch<FolderDetails>(
    `/api/v1/folders/${folderId}`,
    { name },
    { headers: ifMatch ? { "If-Match": ifMatch } : undefined }
  );
  return res.data;
}

export async function fetchFolderProperties(folderId: string): Promise<FolderProperties> {
  const res = await apiClient.get<FolderProperties>(`/api/v1/folders/${folderId}/properties`);
  return res.data;
}

export async function softDeleteFolder(folderId: string, ifMatch?: string): Promise<void> {
  await apiClient.delete(`/api/v1/folders/${folderId}`, {
    headers: ifMatch ? { "If-Match": ifMatch } : undefined,
  });
}

export async function listTrashedFolders(): Promise<FolderTrashItem[]> {
  const res = await apiClient.get<FolderTrashItem[]>("/api/v1/folders/trash");
  return res.data;
}

export async function restoreFolder(
  folderId: string,
  ifMatch?: string
): Promise<FolderRestoreResult> {
  const res = await apiClient.post<FolderRestoreResult>(
    `/api/v1/folders/${folderId}/restore`,
    undefined,
    { headers: ifMatch ? { "If-Match": ifMatch } : undefined }
  );
  return res.data;
}

export async function permanentlyDeleteFolder(
  folderId: string,
  ifMatch?: string
): Promise<void> {
  await apiClient.delete(`/api/v1/folders/${folderId}/permanent`, {
    headers: ifMatch ? { "If-Match": ifMatch } : undefined,
  });
}
