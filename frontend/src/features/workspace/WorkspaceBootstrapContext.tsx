import { createContext, useContext, type ReactNode } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ADMIN_QUERY_KEY } from "@/features/admin/api";
import { useAuth } from "@/features/auth/AuthContext";
import { PINNED_QUERY_KEY } from "@/features/navigation/api";
import { NOTIFICATIONS_QUERY_KEY } from "@/features/notifications/api";
import { QUOTA_QUERY_KEY } from "@/features/quota/api";
import {
  fetchWorkspaceBootstrap,
  WORKSPACE_BOOTSTRAP_KEY,
  type WorkspaceBootstrapResponse,
} from "./bootstrapApi";

interface WorkspaceBootstrapState {
  data: WorkspaceBootstrapResponse | undefined;
  /** True once bootstrap has either seeded caches or failed (allowing individual fallbacks). */
  settled: boolean;
  isError: boolean;
  isLoading: boolean;
}

const WorkspaceBootstrapContext = createContext<WorkspaceBootstrapState>({
  data: undefined,
  settled: false,
  isError: false,
  isLoading: false,
});

/**
 * Fires ONE composite GET /api/v1/workspace/bootstrap call per authenticated session mount,
 * seeding the individual TanStack Query caches (quota, pinned folders, unread notifications,
 * upload transfer config, and admin pending count) so child widgets never duplicate startup calls.
 */
export function WorkspaceBootstrapProvider({ children }: { children: ReactNode }) {
  const { user } = useAuth();
  const queryClient = useQueryClient();
  const canUseStorage = Boolean(
    user?.userId && user?.emailVerified && user?.approvalStatus === "APPROVED"
  );

  const query = useQuery({
    queryKey: [...WORKSPACE_BOOTSTRAP_KEY, user?.userId ?? "anon"],
    queryFn: async () => {
      const data = await fetchWorkspaceBootstrap();
      queryClient.setQueryData(QUOTA_QUERY_KEY, data.quota);
      queryClient.setQueryData(PINNED_QUERY_KEY, data.pinnedFolders);
      queryClient.setQueryData([...NOTIFICATIONS_QUERY_KEY, "unread-count"], data.unreadNotifications);
      queryClient.setQueryData(["uploads", "config"], data.transferConfig);
      if (user?.role === "ADMIN") {
        queryClient.setQueryData([...ADMIN_QUERY_KEY, "pending-count"], {
          pendingCount: data.pendingApprovals,
        });
      }
      return data;
    },
    enabled: canUseStorage,
    staleTime: 60_000,
    refetchOnWindowFocus: false,
  });

  const settled = !canUseStorage || query.isSuccess || query.isError;

  return (
    <WorkspaceBootstrapContext.Provider
      value={{
        data: query.data,
        settled,
        isError: query.isError,
        isLoading: canUseStorage && query.isLoading,
      }}
    >
      {children}
    </WorkspaceBootstrapContext.Provider>
  );
}

// eslint-disable-next-line react-refresh/only-export-components
export function useWorkspaceBootstrap() {
  return useContext(WorkspaceBootstrapContext);
}
