import type { QueryClient } from "@tanstack/react-query";
import { listDirectoryContents, FOLDERS_QUERY_KEY } from "@/features/files/foldersApi";
import { listRecent, listStarred, RECENT_QUERY_KEY, STARRED_QUERY_KEY } from "@/features/navigation/api";

const prefetchedRoutes = new Set<string>();
const pendingTimers = new Map<string, number>();

/**
 * Respects user data-saver and very slow connections before triggering speculative prefetch.
 */
function canPrefetch(): boolean {
  if (typeof navigator === "undefined") return false;
  const nav = navigator as Navigator & {
    connection?: { saveData?: boolean; effectiveType?: string };
  };
  if (nav.connection?.saveData) return false;
  const type = nav.connection?.effectiveType;
  if (type === "slow-2g" || type === "2g") return false;
  return true;
}

const routeLoaders: Record<string, () => Promise<unknown>> = {
  "/": () => import("@/features/files/FilesPage"),
  "/recent": () => import("@/features/navigation/RecentPage"),
  "/starred": () => import("@/features/navigation/StarredPage"),
  "/shares": () => import("@/features/shares/SharesPage"),
  "/activity": () => import("@/features/activity/ActivityPage"),
  "/trash": () => import("@/features/files/TrashPage"),
  "/notifications": () => import("@/features/notifications/NotificationsPage"),
  "/settings/security": () => import("@/features/auth/SecuritySettingsPage"),
  "/admin": () => import("@/features/admin/AdminOverviewPage"),
};

/**
 * Debounced hover-intent prefetch (100ms) for route chunks and read-only metadata.
 * NEVER prefetches file contents, presigned URLs, or triggers recent-file access side effects.
 */
export function scheduleRoutePrefetch(route: string, queryClient: QueryClient): void {
  if (!canPrefetch()) return;
  if (pendingTimers.has(route)) return;

  const timer = window.setTimeout(() => {
    pendingTimers.delete(route);
    if (!prefetchedRoutes.has(route)) {
      const loader = routeLoaders[route];
      if (loader) {
        prefetchedRoutes.add(route);
        void loader().catch(() => {
          prefetchedRoutes.delete(route);
        });
      }
    }

    if (route === "/starred") {
      void queryClient.prefetchQuery({
        queryKey: [...STARRED_QUERY_KEY, { typeFilter: "ALL", q: "", sort: "starredAt,desc", page: 1 }],
        queryFn: () => listStarred({ type: "ALL", q: "", sort: "starredAt,desc", page: 1, size: 20 }),
        staleTime: 60_000,
      });
    } else if (route === "/recent") {
      void queryClient.prefetchQuery({
        queryKey: [...RECENT_QUERY_KEY, { page: 1 }],
        queryFn: () => listRecent({ page: 1, size: 30 }),
        staleTime: 60_000,
      });
    }
  }, 100);

  pendingTimers.set(route, timer);
}

export function cancelRoutePrefetch(route: string): void {
  const timer = pendingTimers.get(route);
  if (timer !== undefined) {
    window.clearTimeout(timer);
    pendingTimers.delete(route);
  }
}

export function scheduleFolderPrefetch(folderId: string, queryClient: QueryClient): void {
  if (!canPrefetch()) return;
  const key = `folder:${folderId}`;
  if (pendingTimers.has(key)) return;

  const timer = window.setTimeout(() => {
    pendingTimers.delete(key);
    void queryClient.prefetchQuery({
      queryKey: [...FOLDERS_QUERY_KEY, "contents", folderId, { page: 1, size: 20, sort: "updatedAt,desc", q: "" }],
      queryFn: () => listDirectoryContents({ folderId, page: 1, size: 20, sort: "updatedAt,desc", q: "" }),
      staleTime: 60_000,
    });
  }, 120);

  pendingTimers.set(key, timer);
}

export function cancelFolderPrefetch(folderId: string): void {
  const key = `folder:${folderId}`;
  const timer = pendingTimers.get(key);
  if (timer !== undefined) {
    window.clearTimeout(timer);
    pendingTimers.delete(key);
  }
}

export function resetPrefetchCache(): void {
  for (const timer of pendingTimers.values()) {
    window.clearTimeout(timer);
  }
  pendingTimers.clear();
  prefetchedRoutes.clear();
}
