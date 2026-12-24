import { apiClient } from "@/api/client";
import type { PinnedFolder } from "@/features/navigation/api";
import type { QuotaSummary } from "@/features/quota/types";
import type { TransferConfig } from "@/features/uploads/multipartApi";

export const WORKSPACE_BOOTSTRAP_KEY = ["workspace", "bootstrap"] as const;

export interface WorkspaceBootstrapResponse {
  quota: QuotaSummary;
  unreadNotifications: number;
  pendingApprovals: number;
  transferConfig: TransferConfig;
  pinnedFolders: PinnedFolder[];
}

export async function fetchWorkspaceBootstrap(): Promise<WorkspaceBootstrapResponse> {
  const res = await apiClient.get<WorkspaceBootstrapResponse>("/api/v1/workspace/bootstrap", {
    headers: { "Cache-Control": "no-store" },
  });
  return res.data;
}
