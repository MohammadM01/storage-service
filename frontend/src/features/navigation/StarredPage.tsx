import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Eye,
  FolderOpen,
  Search,
  Star,
  X,
} from "lucide-react";
import { toast } from "sonner";
import { EmptyState } from "@/components/EmptyState";
import { Button } from "@/components/ui/button";
import { Input } from "@/components/ui/input";
import { Skeleton } from "@/components/ui/skeleton";
import { downloadFileContent } from "@/features/files/api";
import { FOLDERS_QUERY_KEY } from "@/features/files/foldersApi";
import { FileTypeIcon, FolderIconSvg } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  bulkSetStar,
  folderLocationPath,
  listStarred,
  NAVIGATION_QUERY_KEY,
  STARRED_QUERY_KEY,
  unstarItem,
  type NavItemType,
  type StarredItem,
} from "./api";

const PAGE_SIZE = 20;

export function StarredPage() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { openPreview } = useFilePreview();

  const [typeFilter, setTypeFilter] = useState<"ALL" | NavItemType>("ALL");
  const [searchInput, setSearchInput] = useState("");
  const [debouncedQ, setDebouncedQ] = useState("");
  const [sort, setSort] = useState("starredAt,desc");
  const [page, setPage] = useState(1);
  const [selected, setSelected] = useState<Set<string>>(() => new Set());
  const [busyBulk, setBusyBulk] = useState(false);

  useEffect(() => {
    const t = window.setTimeout(() => {
      setDebouncedQ(searchInput.trim());
      setPage(1);
    }, 250);
    return () => window.clearTimeout(t);
  }, [searchInput]);

  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: [...STARRED_QUERY_KEY, { typeFilter, q: debouncedQ, sort, page }],
    queryFn: () => listStarred({ type: typeFilter, q: debouncedQ, sort, page, size: PAGE_SIZE }),
    placeholderData: (prev) => prev,
    refetchOnWindowFocus: true,
  });

  const invalidateAll = async () => {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY }),
      queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
    ]);
  };

  const itemKey = (it: StarredItem) => `${it.itemType}:${it.itemId}`;

  const handleUnstar = async (item: StarredItem) => {
    const qKey = [...STARRED_QUERY_KEY, { typeFilter, q: debouncedQ, sort, page }];
    const prev = queryClient.getQueryData(qKey);
    // Optimistic removal with rollback on error
    queryClient.setQueryData(qKey, (old: typeof data) =>
      old
        ? {
            ...old,
            items: old.items.filter((x) => !(x.itemType === item.itemType && x.itemId === item.itemId)),
            totalItems: Math.max(0, old.totalItems - 1),
          }
        : old
    );
    try {
      await unstarItem(item.itemType, item.itemId);
      setSelected((s) => {
        const next = new Set(s);
        next.delete(itemKey(item));
        return next;
      });
      toast.success(`Removed "${item.displayName}" from Starred`);
      await invalidateAll();
    } catch (err) {
      queryClient.setQueryData(qKey, prev);
      toast.error(toApiClientError(err).message);
    }
  };

  const handleBulkUnstar = async () => {
    const items = (data?.items ?? [])
      .filter((it) => selected.has(itemKey(it)))
      .map((it) => ({ itemType: it.itemType, itemId: it.itemId }));
    if (items.length === 0) return;
    setBusyBulk(true);
    try {
      const res = await bulkSetStar("UNSTAR", items);
      setSelected(new Set());
      toast.success(`Removed ${res.updatedCount} item${res.updatedCount === 1 ? "" : "s"} from Starred`);
      await invalidateAll();
    } catch (err) {
      toast.error(toApiClientError(err).message);
    } finally {
      setBusyBulk(false);
    }
  };

  const openStarredPreview = (target: StarredItem) => {
    const filesOnly = (data?.items ?? []).filter((it) => it.itemType === "FILE");
    const previewItems = filesOnly.map((f) => ({
      id: f.itemId,
      displayName: f.displayName,
      contentType: f.contentType ?? "application/octet-stream",
      sizeBytes: f.sizeBytes ?? 0,
      source: "cloud" as const,
    }));
    const idx = filesOnly.findIndex((f) => f.itemId === target.itemId);
    openPreview(previewItems, Math.max(0, idx));
  };

  const handleDownload = async (item: StarredItem) => {
    try {
      await downloadFileContent(item.itemId, item.displayName);
      void queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  const items = data?.items ?? [];
  const allSelected = items.length > 0 && items.every((it) => selected.has(itemKey(it)));

  return (
    <div className="space-y-5">
      <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
        <div>
          <h1 className="font-display text-2xl font-semibold tracking-tight text-foreground">Starred</h1>
          <p className="mt-1 text-sm text-muted-foreground">
            Your personally starred files and folders. Stars never grant access to other users.
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <div className="inline-flex rounded-lg border border-border bg-card p-0.5 text-xs">
            {(["ALL", "FOLDER", "FILE"] as const).map((t) => (
              <button
                key={t}
                type="button"
                onClick={() => {
                  setTypeFilter(t);
                  setPage(1);
                }}
                className={cn(
                  "rounded-md px-2.5 py-1 font-medium transition-colors cursor-pointer",
                  typeFilter === t ? "bg-secondary text-foreground" : "text-muted-foreground hover:text-foreground"
                )}
              >
                {t === "ALL" ? "All" : t === "FOLDER" ? "Folders" : "Files"}
              </button>
            ))}
          </div>
          <select
            aria-label="Sort starred items"
            value={sort}
            onChange={(e) => {
              setSort(e.target.value);
              setPage(1);
            }}
            className="h-8 rounded-lg border border-input bg-card px-2.5 text-xs text-foreground"
          >
            <option value="starredAt,desc">Recently starred</option>
            <option value="starredAt,asc">Oldest starred</option>
            <option value="name,asc">Name (A–Z)</option>
            <option value="name,desc">Name (Z–A)</option>
            <option value="updatedAt,desc">Last modified</option>
          </select>
        </div>
      </div>

      <div className="flex flex-col gap-2 sm:flex-row sm:items-center sm:justify-between">
        <div className="relative w-full max-w-sm">
          <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          <Input
            value={searchInput}
            onChange={(e) => setSearchInput(e.target.value)}
            placeholder="Search starred items…"
            aria-label="Search starred items"
            className="pl-9 pr-8 h-9"
          />
          {searchInput && (
            <button
              type="button"
              onClick={() => setSearchInput("")}
              aria-label="Clear search"
              className="absolute right-2.5 top-1/2 -translate-y-1/2 text-muted-foreground hover:text-foreground cursor-pointer"
            >
              <X className="h-3.5 w-3.5" />
            </button>
          )}
        </div>

        {selected.size > 0 && (
          <div className="flex items-center gap-2 rounded-lg border border-border bg-secondary/50 px-3 py-1.5 text-xs">
            <span className="font-medium text-foreground">{selected.size} selected</span>
            <Button
              type="button"
              variant="outline"
              size="sm"
              className="h-7 px-2.5 text-xs"
              disabled={busyBulk}
              onClick={() => void handleBulkUnstar()}
            >
              <Star className="h-3.5 w-3.5" />
              Unstar selected
            </Button>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-7 px-2 text-xs"
              onClick={() => setSelected(new Set())}
            >
              Clear
            </Button>
          </div>
        )}
      </div>

      {isLoading ? (
        <div className="space-y-2 rounded-xl border border-border bg-card p-4">
          {Array.from({ length: 5 }).map((_, i) => (
            <Skeleton key={i} className="h-12 w-full rounded-lg" />
          ))}
        </div>
      ) : isError ? (
        <div className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center text-sm text-destructive">
          <p>Could not load starred items.</p>
          <Button variant="outline" size="sm" className="mt-3" onClick={() => void refetch()}>
            Retry
          </Button>
        </div>
      ) : items.length === 0 ? (
        <EmptyState
          variant="starred"
          title="No starred items yet"
          description="Star important files or folders in My Files so you can jump back to them instantly."
          action={
            <Button variant="outline" size="sm" onClick={() => navigate("/")}>
              Browse My Files
            </Button>
          }
        />
      ) : (
        <div className="overflow-x-auto rounded-2xl border border-border bg-card shadow-card">
          <table className="w-full text-left text-sm">
            <thead>
              <tr className="border-b border-border bg-muted/30 text-xs font-medium text-muted-foreground">
                <th className="w-10 px-4 py-3">
                  <input
                    type="checkbox"
                    aria-label="Select all starred items"
                    checked={allSelected}
                    onChange={(e) =>
                      setSelected(e.target.checked ? new Set(items.map(itemKey)) : new Set())
                    }
                    className="h-3.5 w-3.5 rounded border-input accent-primary cursor-pointer"
                  />
                </th>
                <th className="px-2 py-3">Name</th>
                <th className="hidden md:table-cell px-4 py-3">Location</th>
                <th className="hidden sm:table-cell px-4 py-3">Size</th>
                <th className="hidden lg:table-cell px-4 py-3">Starred</th>
                <th className="px-4 py-3 text-right">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border">
              {items.map((item) => {
                const key = itemKey(item);
                const checked = selected.has(key);
                return (
                  <tr key={key} className="hover:bg-muted/25 transition-colors">
                    <td className="px-4 py-3">
                      <input
                        type="checkbox"
                        aria-label={`Select ${item.displayName}`}
                        checked={checked}
                        onChange={(e) => {
                          setSelected((prev) => {
                            const next = new Set(prev);
                            if (e.target.checked) next.add(key);
                            else next.delete(key);
                            return next;
                          });
                        }}
                        className="h-3.5 w-3.5 rounded border-input accent-primary cursor-pointer"
                      />
                    </td>
                    <td className="px-2 py-3">
                      <div className="flex items-center gap-3 min-w-0">
                        {item.itemType === "FOLDER" ? (
                          <button
                            type="button"
                            onClick={() => navigate(`/folders/${item.itemId}`)}
                            className="flex items-center gap-3 min-w-0 text-left hover:text-primary cursor-pointer"
                          >
                            <FolderIconSvg className="h-6 w-7" />
                            <span className="truncate font-medium text-foreground">{item.displayName}</span>
                          </button>
                        ) : (
                          <>
                            <FileTypeIcon filename={item.displayName} contentType={item.contentType ?? undefined} />
                            <span className="truncate font-medium text-foreground">{item.displayName}</span>
                          </>
                        )}
                      </div>
                    </td>
                    <td className="hidden md:table-cell px-4 py-3 text-xs text-muted-foreground">
                      <button
                        type="button"
                        onClick={() => navigate(folderLocationPath(item.parentFolderId))}
                        className="inline-flex items-center gap-1 hover:text-foreground hover:underline cursor-pointer"
                      >
                        <FolderOpen className="h-3.5 w-3.5" />
                        <span className="truncate max-w-[200px]">{item.locationLabel}</span>
                      </button>
                    </td>
                    <td className="hidden sm:table-cell px-4 py-3 font-mono text-xs text-muted-foreground tabular-nums">
                      {item.sizeBytes !== null ? formatBytes(item.sizeBytes) : "—"}
                    </td>
                    <td className="hidden lg:table-cell px-4 py-3 text-xs text-muted-foreground">
                      {formatRelativeDate(item.starredAt)}
                    </td>
                    <td className="px-4 py-3">
                      <div className="flex items-center justify-end gap-1">
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-sm"
                          aria-label={`Open location for ${item.displayName}`}
                          title="Open location"
                          onClick={() => navigate(folderLocationPath(item.parentFolderId))}
                        >
                          <FolderOpen className="h-4 w-4 text-muted-foreground" />
                        </Button>
                        {item.itemType === "FILE" && (
                          <>
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              aria-label={`Preview ${item.displayName}`}
                              title="Preview"
                              onClick={() => openStarredPreview(item)}
                            >
                              <Eye className="h-4 w-4 text-muted-foreground" />
                            </Button>
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              aria-label={`Download ${item.displayName}`}
                              title="Download"
                              onClick={() => void handleDownload(item)}
                            >
                            <Download className="h-4 w-4 text-muted-foreground" />
                            </Button>
                          </>
                        )}
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-sm"
                          aria-label={`Unstar ${item.displayName}`}
                          title="Remove star"
                          onClick={() => void handleUnstar(item)}
                        >
                          <Star className="h-4 w-4 fill-amber-400 text-amber-400" />
                        </Button>
                      </div>
                    </td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      )}

      {data && data.totalPages > 1 && (
        <div className="flex items-center justify-between text-xs text-muted-foreground">
          <span>
            Page {data.page} of {data.totalPages} · {data.totalItems} items
          </span>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-4 w-4" />
              Previous
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page >= data.totalPages}
              onClick={() => setPage((p) => p + 1)}
            >
              Next
              <ChevronRight className="h-4 w-4" />
            </Button>
          </div>
        </div>
      )}
    </div>
  );
}
