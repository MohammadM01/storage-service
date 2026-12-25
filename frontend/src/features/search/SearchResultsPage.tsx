import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertCircle,
  ArrowUpDown,
  ChevronLeft,
  ChevronRight,
  Download,
  Eye,
  Folder,
  FolderOpen,
  Grid,
  List,
  Search,
  SlidersHorizontal,
  Star,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { useAuth } from "@/features/auth/AuthContext";
import { triggerSharedFileDownload } from "@/features/collaboration/api";
import { downloadFileContent } from "@/features/files/api";
import { FileTypeIcon } from "@/features/files/FileTypeIcon";
import { starItem, unstarItem } from "@/features/navigation/api";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import { searchWorkspace } from "./searchApi";
import { recordSearchQuery } from "./searchHistory";
import {
  extractHighlightTerms,
  formatBreadcrumbPath,
  highlightSearchMatch,
  SEARCH_SYNTAX_EXAMPLES,
} from "./searchSyntax";
import {
  FILE_TYPE_LABELS,
  type SearchAccessScope,
  type SearchFileTypeCategory,
  type SearchFilters,
  type SearchNavigationState,
  type SearchResultItem,
  type SearchScopeFilter,
  type SearchSortDirection,
  type SearchSortField,
} from "./types";

const PAGE_SIZE = 24;
const DEBOUNCE_MS = 300;

function isoDateDaysAgo(days: number): string {
  const d = new Date();
  d.setDate(d.getDate() - days);
  return d.toISOString().slice(0, 10);
}

const SIZE_PRESETS: Array<{ label: string; min: number | null; max: number | null }> = [
  { label: "Any size", min: null, max: null },
  { label: "Below 1 MB", min: null, max: 1_000_000 - 1 },
  { label: "1–10 MB", min: 1_000_000, max: 10_000_000 },
  { label: "10–100 MB", min: 10_000_000, max: 100_000_000 },
  { label: "100 MB–1 GB", min: 100_000_000, max: 1_000_000_000 },
  { label: "Above 1 GB", min: 1_000_000_000, max: null },
];

export function SearchResultsPage() {
  const { user } = useAuth();
  const location = useLocation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { openPreview } = useFilePreview();

  const initialState = (location.state as SearchNavigationState | null) ?? {};
  const accountKey = user?.userId ?? "anon";

  const [inputQuery, setInputQuery] = useState(initialState.query ?? "");
  const [committedQuery, setCommittedQuery] = useState(initialState.query ?? "");
  const [filters, setFilters] = useState<SearchFilters>(
    initialState.filters ?? { includeSubfolders: true }
  );
  const [sort, setSort] = useState<SearchSortField>(
    initialState.sort ?? (initialState.query ? "RELEVANCE" : "MODIFIED")
  );
  const [direction, setDirection] = useState<SearchSortDirection>(
    initialState.direction ?? (sort === "NAME" ? "ASC" : "DESC")
  );
  const [page, setPage] = useState(1);
  const [accessScope, setAccessScope] = useState<SearchAccessScope>("MY_FILES");
  const [viewMode, setViewMode] = useState<"list" | "grid">("list");
  const [showFilters, setShowFilters] = useState(false);

  // Sync navigation state when user searches again from Ctrl+K while already on /search.
  const prevStateRef = useRef(location.state);
  useEffect(() => {
    if (location.state && location.state !== prevStateRef.current) {
      prevStateRef.current = location.state;
      const st = location.state as SearchNavigationState;
      const t = window.setTimeout(() => {
        const q = st.query ?? "";
        setInputQuery(q);
        setCommittedQuery(q);
        if (st.filters) setFilters(st.filters);
        if (st.sort) setSort(st.sort);
        if (st.direction) setDirection(st.direction);
        setPage(1);
      }, 0);
      return () => window.clearTimeout(t);
    }
  }, [location.state]);

  // Debounce input -> committedQuery (never puts raw queries in URL!).
  useEffect(() => {
    const t = window.setTimeout(() => {
      if (inputQuery !== committedQuery) {
        setCommittedQuery(inputQuery);
        setPage(1);
        if (inputQuery.trim()) {
          recordSearchQuery(accountKey, inputQuery.trim());
        }
      }
    }, DEBOUNCE_MS);
    return () => window.clearTimeout(t);
  }, [inputQuery, committedQuery, accountKey]);

  const queryKey = useMemo(
    () => ["search", accountKey, accessScope, committedQuery, filters, sort, direction, page] as const,
    [accountKey, accessScope, committedQuery, filters, sort, direction, page]
  );

  const searchQuery = useQuery({
    queryKey,
    queryFn: ({ signal }) =>
      searchWorkspace({
        query: committedQuery,
        filters,
        accessScope,
        sort,
        direction,
        page,
        size: PAGE_SIZE,
        signal,
      }),
    staleTime: 15_000,
    refetchOnWindowFocus: accessScope !== "MY_FILES",
    placeholderData: (prev) => (accessScope === "MY_FILES" ? prev : undefined),
  });

  const highlightTerms = useMemo(() => extractHighlightTerms(committedQuery), [committedQuery]);

  const items = useMemo(() => searchQuery.data?.items ?? [], [searchQuery.data?.items]);
  const totalItems = searchQuery.data?.totalItems ?? 0;
  const totalPages = searchQuery.data?.totalPages ?? 0;

  // Build active filter chips.
  const chips = useMemo(() => {
    const out: Array<{ key: string; label: string; clear: () => void }> = [];
    if (filters.fileType && filters.fileType !== "ALL") {
      out.push({
        key: "type",
        label: `Type: ${filters.fileType}`,
        clear: () => setFilters((f) => ({ ...f, fileType: "ALL" })),
      });
    }
    if (filters.scope && filters.scope !== "ALL") {
      out.push({
        key: "scope",
        label: filters.scope === "FILES" ? "Files only" : "Folders only",
        clear: () => setFilters((f) => ({ ...f, scope: "ALL" })),
      });
    }
    if (filters.starredOnly) {
      out.push({
        key: "starred",
        label: "Starred only",
        clear: () => setFilters((f) => ({ ...f, starredOnly: false })),
      });
    }
    if (filters.recentOnly) {
      out.push({
        key: "recent",
        label: "Recently accessed",
        clear: () => setFilters((f) => ({ ...f, recentOnly: false })),
      });
    }
    if (filters.minSizeBytes != null || filters.maxSizeBytes != null) {
      const label =
        filters.minSizeBytes != null && filters.maxSizeBytes != null
          ? `${formatBytes(filters.minSizeBytes)} – ${formatBytes(filters.maxSizeBytes)}`
          : filters.minSizeBytes != null
            ? `>= ${formatBytes(filters.minSizeBytes)}`
            : `<= ${formatBytes(filters.maxSizeBytes!)}`;
      out.push({
        key: "size",
        label: `Size: ${label}`,
        clear: () => setFilters((f) => ({ ...f, minSizeBytes: null, maxSizeBytes: null })),
      });
    }
    if (filters.modifiedFrom || filters.modifiedTo) {
      out.push({
        key: "date",
        label: `Date: ${filters.modifiedFrom ?? "any"} → ${filters.modifiedTo ?? "today"}`,
        clear: () => setFilters((f) => ({ ...f, modifiedFrom: null, modifiedTo: null })),
      });
    }
    if (filters.folderId) {
      out.push({
        key: "folder",
        label: filters.includeSubfolders ? "Selected folder + subfolders" : "Selected folder only",
        clear: () => setFilters((f) => ({ ...f, folderId: null, includeSubfolders: true })),
      });
    }
    return out;
  }, [filters]);

  const clearAllFilters = () => {
    setFilters({ includeSubfolders: true });
    setPage(1);
  };

  const handleOpenPreview = useCallback(
    (target: SearchResultItem) => {
      if (target.itemType === "FOLDER") {
        navigate(target.shared ? `/shared-with-me/folders/${target.id}` : `/folders/${target.id}`);
        return;
      }
      if (target.shared) {
        const canDownload = target.permission === "DOWNLOADER";
        openPreview(
          [
            {
              id: target.id,
              displayName: target.displayName,
              contentType: target.contentType,
              sizeBytes: target.sizeBytes ?? 0,
              updatedAt: target.updatedAt ?? undefined,
              source: "shared",
              canDownload,
              onDownload: canDownload
                ? async () => {
                    await triggerSharedFileDownload(target.id, target.displayName);
                    toast.success(`Downloaded ${target.displayName}`);
                  }
                : undefined,
            },
          ],
          0,
          { recordAccess: false }
        );
        return;
      }
      const files = items.filter((i) => i.itemType === "FILE" && !i.shared);
      const idx = files.findIndex((f) => f.id === target.id);
      openPreview(
        files.map((f) => ({
          id: f.id,
          displayName: f.displayName,
          contentType: f.contentType,
          sizeBytes: f.sizeBytes ?? 0,
          updatedAt: f.updatedAt ?? undefined,
          sha256: f.sha256 ?? undefined,
          versionId: f.versionId ?? undefined,
          versionNumber: f.versionNumber ?? undefined,
          source: "cloud" as const,
        })),
        Math.max(0, idx)
      );
    },
    [items, navigate, openPreview]
  );

  const handleOpenLocation = (item: SearchResultItem) => {
    if (item.shared) {
      navigate(
        item.parentFolderId
          ? `/shared-with-me/folders/${item.parentFolderId}`
          : "/shared-with-me"
      );
      return;
    }
    const targetFolder = item.itemType === "FOLDER" ? item.parentFolderId : item.parentFolderId;
    navigate(targetFolder ? `/folders/${targetFolder}` : "/");
  };

  const handleToggleStar = async (item: SearchResultItem) => {
    if (item.shared) {
      toast.info("Starring shared items is not available yet.");
      return;
    }
    try {
      if (item.starred) await unstarItem(item.itemType, item.id);
      else await starItem(item.itemType, item.id);
      toast.success(item.starred ? "Removed star" : "Added to Starred");
      await queryClient.invalidateQueries({ queryKey: ["search"] });
      await queryClient.invalidateQueries({ queryKey: ["starred"] });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const handleDownload = async (item: SearchResultItem) => {
    if (item.itemType !== "FILE") return;
    if (item.shared) {
      if (item.permission !== "DOWNLOADER") {
        toast.error("Your access level is view-only. Downloading is not permitted.");
        return;
      }
      try {
        await triggerSharedFileDownload(item.id, item.displayName);
        toast.success(`Downloaded ${item.displayName}`);
      } catch (err) {
        const apiErr = toApiClientError(err);
        if (apiErr.status === 403 || apiErr.status === 404) {
          void queryClient.invalidateQueries({ queryKey: ["search"] });
          void queryClient.invalidateQueries({ queryKey: ["shared-with-me"] });
        }
        toast.error(apiErr.message);
      }
      return;
    }
    try {
      await downloadFileContent(item.id, item.displayName);
      toast.success(`Downloaded ${item.displayName}`);
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  return (
    <div className="space-y-5">
      {/* Header & search input */}
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div>
          <h1 className="text-xl font-semibold tracking-tight text-foreground">Search</h1>
          <p className="text-xs text-muted-foreground">
            Global search across your active files and nested folders. Queries stay out of URLs.
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <div
            role="group"
            aria-label="Search access scope"
            className="inline-flex rounded-lg border border-border bg-card p-0.5 text-xs"
          >
            {(
              [
                { value: "MY_FILES", label: "My Files" },
                { value: "SHARED_WITH_ME", label: "Shared with me" },
                { value: "ALL_ACCESSIBLE", label: "All accessible" },
              ] as const
            ).map((opt) => (
              <button
                key={opt.value}
                type="button"
                onClick={() => {
                  setAccessScope(opt.value);
                  setPage(1);
                }}
                className={cn(
                  "cursor-pointer rounded-md px-2.5 py-1 font-medium transition-colors",
                  accessScope === opt.value
                    ? "bg-muted text-foreground"
                    : "text-muted-foreground hover:text-foreground"
                )}
              >
                {opt.label}
              </button>
            ))}
          </div>
          <Button
            type="button"
            variant={showFilters ? "secondary" : "outline"}
            size="sm"
            onClick={() => setShowFilters((v) => !v)}
            className="gap-1.5"
          >
            <SlidersHorizontal className="h-3.5 w-3.5" />
            Filters
            {chips.length > 0 && (
              <Badge variant="secondary" className="ml-0.5 h-4 px-1.5 font-mono text-[10px]">
                {chips.length}
              </Badge>
            )}
          </Button>
          <div className="inline-flex rounded-lg border border-border bg-card p-0.5">
            <button
              type="button"
              onClick={() => setViewMode("list")}
              aria-label="List view"
              className={cn(
                "cursor-pointer rounded-md p-1.5",
                viewMode === "list" ? "bg-muted text-foreground" : "text-muted-foreground"
              )}
            >
              <List className="h-3.5 w-3.5" />
            </button>
            <button
              type="button"
              onClick={() => setViewMode("grid")}
              aria-label="Grid view"
              className={cn(
                "cursor-pointer rounded-md p-1.5",
                viewMode === "grid" ? "bg-muted text-foreground" : "text-muted-foreground"
              )}
            >
              <Grid className="h-3.5 w-3.5" />
            </button>
          </div>
        </div>
      </div>

      <div className="relative">
        <Search className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
        <input
          type="text"
          value={inputQuery}
          onChange={(e) => setInputQuery(e.target.value)}
          maxLength={256}
          placeholder='Search names, extensions, or syntax like type:pdf size:>10MB "project report"'
          aria-label="Search workspace"
          className="h-11 w-full rounded-xl border border-border bg-card pl-10 pr-10 text-sm text-foreground shadow-subtle placeholder:text-muted-foreground focus:border-ring focus:outline-none focus:ring-2 focus:ring-ring/20 dark:bg-zinc-900"
        />
        {inputQuery && (
          <button
            type="button"
            onClick={() => {
              setInputQuery("");
              setCommittedQuery("");
              setPage(1);
            }}
            aria-label="Clear search"
            className="absolute right-3 top-1/2 -translate-y-1/2 cursor-pointer rounded p-1 text-muted-foreground hover:text-foreground"
          >
            <X className="h-4 w-4" />
          </button>
        )}
      </div>

      {/* Collapsible Advanced Filters */}
      {showFilters && (
        <section className="grid gap-4 rounded-2xl border border-border bg-card p-4 sm:grid-cols-2 lg:grid-cols-4 dark:bg-zinc-900/70">
          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              File type
            </label>
            <select
              value={filters.fileType ?? "ALL"}
              onChange={(e) => {
                setFilters((f) => ({ ...f, fileType: e.target.value as SearchFileTypeCategory }));
                setPage(1);
              }}
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            >
              {FILE_TYPE_LABELS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </select>
          </div>

          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              Scope
            </label>
            <select
              value={filters.scope ?? "ALL"}
              onChange={(e) => {
                setFilters((f) => ({ ...f, scope: e.target.value as SearchScopeFilter }));
                setPage(1);
              }}
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            >
              <option value="ALL">Files & folders</option>
              <option value="FILES">Files only</option>
              <option value="FOLDERS">Folders only</option>
            </select>
          </div>

          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              Size preset
            </label>
            <select
              onChange={(e) => {
                const preset = SIZE_PRESETS[Number(e.target.value)];
                setFilters((f) => ({ ...f, minSizeBytes: preset.min, maxSizeBytes: preset.max }));
                setPage(1);
              }}
              defaultValue="0"
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            >
              {SIZE_PRESETS.map((p, idx) => (
                <option key={p.label} value={idx}>
                  {p.label}
                </option>
              ))}
            </select>
          </div>

          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              Date modified
            </label>
            <select
              onChange={(e) => {
                const v = e.target.value;
                if (v === "any") setFilters((f) => ({ ...f, modifiedFrom: null, modifiedTo: null }));
                else if (v === "today") setFilters((f) => ({ ...f, modifiedFrom: isoDateDaysAgo(0), modifiedTo: isoDateDaysAgo(0) }));
                else if (v === "yesterday") setFilters((f) => ({ ...f, modifiedFrom: isoDateDaysAgo(1), modifiedTo: isoDateDaysAgo(1) }));
                else setFilters((f) => ({ ...f, modifiedFrom: isoDateDaysAgo(Number(v)), modifiedTo: null }));
                setPage(1);
              }}
              defaultValue="any"
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            >
              <option value="any">Any time</option>
              <option value="today">Today</option>
              <option value="yesterday">Yesterday</option>
              <option value="7">Last 7 days</option>
              <option value="30">Last 30 days</option>
              <option value="90">Last 90 days</option>
            </select>
          </div>

          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              Custom date from
            </label>
            <input
              type="date"
              value={filters.modifiedFrom ?? ""}
              onChange={(e) => {
                setFilters((f) => ({ ...f, modifiedFrom: e.target.value || null }));
                setPage(1);
              }}
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            />
          </div>

          <div className="space-y-1.5">
            <label className="text-[11px] font-medium uppercase tracking-wider text-muted-foreground">
              Custom date to
            </label>
            <input
              type="date"
              value={filters.modifiedTo ?? ""}
              onChange={(e) => {
                setFilters((f) => ({ ...f, modifiedTo: e.target.value || null }));
                setPage(1);
              }}
              className="h-9 w-full rounded-lg border border-border bg-background px-2.5 text-xs text-foreground"
            />
          </div>

          <div className="flex flex-wrap items-end gap-3 sm:col-span-2">
            <label className="inline-flex cursor-pointer items-center gap-2 rounded-lg border border-border bg-background px-3 py-2 text-xs">
              <input
                type="checkbox"
                checked={Boolean(filters.starredOnly)}
                onChange={(e) => {
                  setFilters((f) => ({ ...f, starredOnly: e.target.checked }));
                  setPage(1);
                }}
              />
              Starred only
            </label>
            <label className="inline-flex cursor-pointer items-center gap-2 rounded-lg border border-border bg-background px-3 py-2 text-xs">
              <input
                type="checkbox"
                checked={Boolean(filters.recentOnly)}
                onChange={(e) => {
                  setFilters((f) => ({ ...f, recentOnly: e.target.checked }));
                  setPage(1);
                }}
              />
              Recently accessed
            </label>
            {filters.folderId && (
              <label className="inline-flex cursor-pointer items-center gap-2 rounded-lg border border-border bg-background px-3 py-2 text-xs">
                <input
                  type="checkbox"
                  checked={filters.includeSubfolders !== false}
                  onChange={(e) => {
                    setFilters((f) => ({ ...f, includeSubfolders: e.target.checked }));
                    setPage(1);
                  }}
                />
                Include subfolders
              </label>
            )}
          </div>
        </section>
      )}

      {/* Active filter chips + Sort */}
      <div className="flex flex-wrap items-center justify-between gap-2">
        <div className="flex flex-wrap items-center gap-1.5">
          {chips.map((chip) => (
            <Badge
              key={chip.key}
              variant="secondary"
              className="gap-1.5 rounded-full py-1 pl-2.5 pr-1.5 text-xs font-normal"
            >
              {chip.label}
              <button
                type="button"
                onClick={() => {
                  chip.clear();
                  setPage(1);
                }}
                aria-label={`Remove ${chip.label}`}
                className="cursor-pointer rounded-full p-0.5 hover:bg-background"
              >
                <X className="h-3 w-3" />
              </button>
            </Badge>
          ))}
          {chips.length > 0 && (
            <button
              type="button"
              onClick={clearAllFilters}
              className="cursor-pointer px-2 text-xs text-muted-foreground hover:text-foreground"
            >
              Clear all
            </button>
          )}
        </div>

        <div className="flex items-center gap-2 text-xs text-muted-foreground">
          {searchQuery.data && (
            <span className="font-mono text-[11px] tabular-nums">
              {totalItems.toLocaleString()} result{totalItems === 1 ? "" : "s"} · {searchQuery.data.tookMs} ms
            </span>
          )}
          <select
            aria-label="Sort search results"
            value={sort}
            onChange={(e) => {
              const next = e.target.value as SearchSortField;
              setSort(next);
              setDirection(next === "NAME" ? "ASC" : "DESC");
              setPage(1);
            }}
            className="h-8 rounded-lg border border-border bg-card px-2 text-xs text-foreground"
          >
            <option value="RELEVANCE">Relevance</option>
            <option value="MODIFIED">Date modified</option>
            <option value="NAME">Name</option>
            <option value="SIZE">Size</option>
          </select>
          {sort !== "RELEVANCE" && (
            <Button
              type="button"
              variant="outline"
              size="icon"
              className="h-8 w-8"
              aria-label="Toggle sort direction"
              onClick={() => {
                setDirection((d) => (d === "ASC" ? "DESC" : "ASC"));
                setPage(1);
              }}
            >
              <ArrowUpDown className="h-3.5 w-3.5" />
            </Button>
          )}
        </div>
      </div>

      {/* States */}
      {searchQuery.isError ? (
        <div
          role="alert"
          className="flex flex-col items-center justify-center rounded-2xl border border-destructive/30 bg-destructive/5 px-6 py-10 text-center"
        >
          <AlertCircle className="mb-2 h-8 w-8 text-destructive" />
          <p className="text-sm font-medium text-foreground">Search query failed</p>
          <p className="mt-1 max-w-md text-xs text-muted-foreground">
            {toApiClientError(searchQuery.error).message}
          </p>
          <Button type="button" variant="outline" size="sm" className="mt-4" onClick={() => void searchQuery.refetch()}>
            Retry
          </Button>
        </div>
      ) : searchQuery.isLoading ? (
        <div className="space-y-2">
          {Array.from({ length: 6 }).map((_, i) => (
            <Skeleton key={i} className="h-14 w-full rounded-xl" />
          ))}
        </div>
      ) : items.length === 0 ? (
        <div className="rounded-2xl border border-border bg-card px-6 py-14 text-center">
          <Search className="mx-auto mb-3 h-8 w-8 text-muted-foreground/60" />
          <h2 className="text-sm font-semibold text-foreground">No results found</h2>
          <p className="mx-auto mt-1 max-w-md text-xs text-muted-foreground">
            Try removing a filter, checking spelling, or using syntax like{" "}
            {SEARCH_SYNTAX_EXAMPLES.slice(0, 3).map((s) => s.token).join(", ")}.
          </p>
        </div>
      ) : viewMode === "list" ? (
        <div className="overflow-hidden rounded-2xl border border-border bg-card">
          <div className="divide-y divide-border">
            {items.map((item) => (
              <div
                key={`${item.itemType}-${item.id}`}
                className="group flex flex-wrap items-center justify-between gap-3 px-4 py-3 transition-colors hover:bg-muted/40 sm:flex-nowrap"
              >
                <button
                  type="button"
                  onClick={() => handleOpenPreview(item)}
                  className="flex min-w-0 flex-1 cursor-pointer items-center gap-3 text-left"
                >
                  {item.itemType === "FOLDER" ? (
                    <Folder className="h-5 w-5 shrink-0 text-amber-500" />
                  ) : (
                    <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                  )}
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <span className="truncate text-sm font-medium text-foreground">
                        {highlightSearchMatch(item.displayName, highlightTerms)}
                      </span>
                      {item.shared && (
                        <Badge variant="outline" className="h-4 px-1.5 text-[9px] text-brand-turquoise border-brand-turquoise/40">
                          Shared · {item.permission === "DOWNLOADER" ? "Downloader" : "Viewer"}
                        </Badge>
                      )}
                      {item.matchKind === "FUZZY" && (
                        <Badge variant="outline" className="h-4 px-1 text-[9px] text-muted-foreground">
                          Similar
                        </Badge>
                      )}
                    </div>
                    <p className="truncate text-xs text-muted-foreground">
                      {formatBreadcrumbPath(item.breadcrumbs)}
                    </p>
                  </div>
                </button>

                <div className="flex shrink-0 items-center gap-3 text-xs text-muted-foreground">
                  <span className="hidden font-mono tabular-nums sm:inline">
                    {item.sizeBytes !== null ? formatBytes(item.sizeBytes) : "—"}
                  </span>
                  <span className="hidden w-24 text-right md:inline">
                    {item.updatedAt ? formatRelativeDate(item.updatedAt) : "—"}
                  </span>
                  <div className="flex items-center gap-0.5">
                    {!item.shared && (
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon"
                        className="h-8 w-8"
                        aria-label={item.starred ? "Remove star" : "Star item"}
                        onClick={() => void handleToggleStar(item)}
                      >
                        <Star className={cn("h-4 w-4", item.starred && "fill-amber-400 text-amber-400")} />
                      </Button>
                    )}
                    <Button
                      type="button"
                      variant="ghost"
                      size="icon"
                      className="h-8 w-8"
                      aria-label="Open location"
                      onClick={() => handleOpenLocation(item)}
                    >
                      <FolderOpen className="h-4 w-4" />
                    </Button>
                    {item.itemType === "FILE" && (
                      <>
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon"
                          className="h-8 w-8"
                          aria-label="Preview file"
                          onClick={() => handleOpenPreview(item)}
                        >
                          <Eye className="h-4 w-4" />
                        </Button>
                        {(!item.shared || item.permission === "DOWNLOADER") && (
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon"
                            className="h-8 w-8"
                            aria-label="Download file"
                            onClick={() => void handleDownload(item)}
                          >
                            <Download className="h-4 w-4" />
                          </Button>
                        )}
                      </>
                    )}
                  </div>
                </div>
              </div>
            ))}
          </div>
        </div>
      ) : (
        <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3 xl:grid-cols-4">
          {items.map((item) => (
            <div
              key={`${item.itemType}-${item.id}`}
              className="flex flex-col justify-between rounded-2xl border border-border bg-card p-4 transition-colors hover:border-border-strong"
            >
              <button
                type="button"
                onClick={() => handleOpenPreview(item)}
                className="flex cursor-pointer flex-col items-start gap-2 text-left"
              >
                {item.itemType === "FOLDER" ? (
                  <Folder className="h-6 w-6 text-amber-500" />
                ) : (
                  <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                )}
                <p className="line-clamp-2 w-full break-all text-sm font-medium text-foreground">
                  {highlightSearchMatch(item.displayName, highlightTerms)}
                </p>
                <p className="w-full truncate text-[11px] text-muted-foreground">
                  {formatBreadcrumbPath(item.breadcrumbs)}
                </p>
              </button>
              <div className="mt-3 flex items-center justify-between border-t border-border/70 pt-2.5 text-[11px] text-muted-foreground">
                <span className="font-mono tabular-nums">
                  {item.sizeBytes !== null ? formatBytes(item.sizeBytes) : "Folder"}
                </span>
                <div className="flex items-center gap-0.5">
                  <button
                    type="button"
                    aria-label="Open location"
                    onClick={() => handleOpenLocation(item)}
                    className="cursor-pointer rounded p-1 hover:bg-muted hover:text-foreground"
                  >
                    <FolderOpen className="h-3.5 w-3.5" />
                  </button>
                  <button
                    type="button"
                    aria-label={item.starred ? "Remove star" : "Star item"}
                    onClick={() => void handleToggleStar(item)}
                    className="cursor-pointer rounded p-1 hover:bg-muted"
                  >
                    <Star className={cn("h-3.5 w-3.5", item.starred && "fill-amber-400 text-amber-400")} />
                  </button>
                </div>
              </div>
            </div>
          ))}
        </div>
      )}

      {/* Pagination */}
      {totalPages > 1 && (
        <div className="flex items-center justify-between border-t border-border pt-3 text-xs text-muted-foreground">
          <span className="font-mono tabular-nums">
            Page {page} of {totalPages}
          </span>
          <div className="flex items-center gap-2">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="mr-1 h-3.5 w-3.5" />
              Previous
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page >= totalPages}
              onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
            >
              Next
              <ChevronRight className="ml-1 h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}
