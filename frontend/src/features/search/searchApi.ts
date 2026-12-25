import { apiClient } from "@/api/client";
import type {
  SearchAccessScope,
  SearchFilters,
  SearchResponse,
  SearchSortDirection,
  SearchSortField,
  SearchSuggestResponse,
} from "./types";

export interface SearchApiParams {
  query: string;
  filters?: SearchFilters;
  accessScope?: SearchAccessScope;
  sort?: SearchSortField;
  direction?: SearchSortDirection;
  page?: number;
  size?: number;
  signal?: AbortSignal;
}

export function getBrowserTimezone(): string {
  try {
    return Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
  } catch {
    return "UTC";
  }
}

export async function searchWorkspace(params: SearchApiParams): Promise<SearchResponse> {
  const filters: SearchFilters = {
    ...(params.filters ?? {}),
    timezone: params.filters?.timezone || getBrowserTimezone(),
  };
  const res = await apiClient.post<SearchResponse>(
    "/api/v1/search",
    {
      query: params.query,
      filters,
      sort: params.sort,
      direction: params.direction,
      page: params.page ?? 1,
      size: params.size ?? 24,
      accessScope: params.accessScope ?? "MY_FILES",
    },
    { signal: params.signal }
  );
  return res.data;
}

export async function suggestWorkspace(params: {
  query: string;
  currentFolderId?: string | null;
  limit?: number;
  signal?: AbortSignal;
}): Promise<SearchSuggestResponse> {
  const res = await apiClient.post<SearchSuggestResponse>(
    "/api/v1/search/suggest",
    {
      query: params.query,
      currentFolderId: params.currentFolderId ?? null,
      limit: params.limit ?? 8,
    },
    { signal: params.signal }
  );
  return res.data;
}
