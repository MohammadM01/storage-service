import { apiClient } from "@/api/client";

export const NAVIGATION_QUERY_KEY = ["navigation"] as const;
export const STARRED_QUERY_KEY = ["navigation", "starred"] as const;
export const RECENT_QUERY_KEY = ["navigation", "recent"] as const;
export const PINNED_QUERY_KEY = ["navigation", "pinned"] as const;
export const QUICK_ACCESS_QUERY_KEY = ["navigation", "quick-access"] as const;
export const NAV_PREFS_QUERY_KEY = ["navigation", "prefs"] as const;

export type NavItemType = "FILE" | "FOLDER";

export interface StarredItem {
  itemType: NavItemType;
  itemId: string;
  displayName: string;
  parentFolderId: string | null;
  locationLabel: string;
  sizeBytes: number | null;
  contentType: string | null;
  versionCount: number | null;
  lockVersion: number;
  updatedAt: string;
  starredAt: string;
  pinned: boolean;
}

export interface StarredPage {
  items: StarredItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
}

export interface BulkStarResult {
  updatedCount: number;
  skippedCount: number;
}

export interface RecentFileItem {
  fileId: string;
  displayName: string;
  parentFolderId: string | null;
  locationLabel: string;
  sizeBytes: number;
  contentType: string;
  versionCount: number;
  lockVersion: number;
  updatedAt: string;
  lastAccessedAt: string;
  lastAccessSource: string;
  starred: boolean;
}

export interface RecentPage {
  items: RecentFileItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  trackingEnabled: boolean;
  retentionDays: number;
  maxItems: number;
}

export interface PinnedFolder {
  folderId: string;
  parentFolderId: string | null;
  displayName: string;
  locationLabel: string;
  sortOrder: number;
  updatedAt: string;
  pinnedAt: string;
  starred: boolean;
}

export interface NavigationPreferences {
  recentTrackingEnabled: boolean;
  quickAccessVisible: boolean;
  quickAccessCollapsed: boolean;
  maxPinnedFolders: number;
  maxRecentItems: number;
  recentRetentionDays: number;
}

export interface QuickAccessFile {
  fileId: string;
  displayName: string;
  parentFolderId: string | null;
  locationLabel: string;
  sizeBytes: number;
  contentType: string;
  timestamp: string;
  starred: boolean;
}

export interface QuickAccessData {
  preferences: NavigationPreferences;
  pinnedFolders: PinnedFolder[];
  recentFiles: QuickAccessFile[];
  recentlyModifiedFiles: QuickAccessFile[];
}

export async function listStarred(params: {
  type?: "ALL" | NavItemType;
  q?: string;
  sort?: string;
  page?: number;
  size?: number;
}): Promise<StarredPage> {
  const res = await apiClient.get<StarredPage>("/api/v1/starred", {
    params: {
      type: params.type && params.type !== "ALL" ? params.type : undefined,
      q: params.q?.trim() || undefined,
      sort: params.sort ?? "starredAt,desc",
      page: params.page ?? 1,
      size: params.size ?? 20,
    },
  });
  return res.data;
}

export async function starItem(itemType: NavItemType, itemId: string): Promise<void> {
  await apiClient.put(`/api/v1/starred/${itemType}/${itemId}`);
}

export async function unstarItem(itemType: NavItemType, itemId: string): Promise<void> {
  await apiClient.delete(`/api/v1/starred/${itemType}/${itemId}`);
}

export async function bulkSetStar(
  action: "STAR" | "UNSTAR",
  items: { itemType: NavItemType; itemId: string }[]
): Promise<BulkStarResult> {
  const res = await apiClient.post<BulkStarResult>("/api/v1/starred/bulk", { action, items });
  return res.data;
}

export async function listRecent(params: { page?: number; size?: number }): Promise<RecentPage> {
  const res = await apiClient.get<RecentPage>("/api/v1/recent", {
    params: { page: params.page ?? 1, size: params.size ?? 20 },
  });
  return res.data;
}

export async function removeRecentFile(fileId: string): Promise<void> {
  await apiClient.delete(`/api/v1/recent/${fileId}`);
}

export async function clearRecentHistory(): Promise<void> {
  await apiClient.delete("/api/v1/recent");
}

export async function fetchNavigationPreferences(): Promise<NavigationPreferences> {
  const res = await apiClient.get<NavigationPreferences>("/api/v1/preferences/navigation");
  return res.data;
}

export async function updateNavigationPreferences(patch: {
  recentTrackingEnabled?: boolean;
  quickAccessVisible?: boolean;
  quickAccessCollapsed?: boolean;
}): Promise<NavigationPreferences> {
  const res = await apiClient.patch<NavigationPreferences>("/api/v1/preferences/navigation", patch);
  return res.data;
}

export async function listPinnedFolders(): Promise<PinnedFolder[]> {
  const res = await apiClient.get<PinnedFolder[]>("/api/v1/pinned-folders");
  return res.data;
}

export async function pinFolder(folderId: string): Promise<PinnedFolder> {
  const res = await apiClient.put<PinnedFolder>(`/api/v1/pinned-folders/${folderId}`);
  return res.data;
}

export async function unpinFolder(folderId: string): Promise<void> {
  await apiClient.delete(`/api/v1/pinned-folders/${folderId}`);
}

export async function reorderPinnedFolders(folderIds: string[]): Promise<PinnedFolder[]> {
  const res = await apiClient.put<PinnedFolder[]>("/api/v1/pinned-folders/order", { folderIds });
  return res.data;
}

export async function fetchQuickAccess(): Promise<QuickAccessData> {
  const res = await apiClient.get<QuickAccessData>("/api/v1/quick-access");
  return res.data;
}

export function folderLocationPath(parentFolderId: string | null): string {
  return parentFolderId ? `/folders/${parentFolderId}` : "/";
}
