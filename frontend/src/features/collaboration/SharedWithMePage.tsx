import { useState } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Eye,
  FolderOpen,
  Grid3X3,
  Info,
  List,
  Loader2,
  LogOut,
  Search,
  Users,
} from "lucide-react";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Skeleton } from "@/components/ui/skeleton";
import { useAuth } from "@/features/auth/AuthContext";
import { FileTypeIcon, FolderIconSvg } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import type { PreviewItem } from "@/features/preview/types";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  fetchSharedFolderContents,
  fetchSharedWithMe,
  leaveSharedResource,
  SHARED_WITH_ME_KEY,
  triggerSharedFileDownload,
} from "./api";
import type { PrivateSharePermission } from "./types";

interface InfoTarget {
  name: string;
  itemType: "FILE" | "FOLDER";
  ownerEmail: string;
  permission: PrivateSharePermission;
  sizeBytes: number | null;
  updatedAt: string;
  sharedAt?: string;
  message?: string | null;
}

export function SharedWithMePage() {
  const { folderId } = useParams<{ folderId?: string }>();
  const navigate = useNavigate();
  const { user } = useAuth();
  const userId = user?.userId ?? "anon";
  const queryClient = useQueryClient();
  const { openPreview, closePreview } = useFilePreview();

  const [viewMode, setViewMode] = useState<"list" | "grid">("list");
  const [searchText, setSearchText] = useState("");
  const [typeFilter, setTypeFilter] = useState("ALL");
  const [sort, setSort] = useState(folderId ? "name_asc" : "shared_desc");
  const [page, setPage] = useState(1);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [infoTarget, setInfoTarget] = useState<InfoTarget | null>(null);

  const rootQuery = useQuery({
    queryKey: [...SHARED_WITH_ME_KEY(userId), "root", { searchText, typeFilter, sort, page }],
    queryFn: () =>
      fetchSharedWithMe({ q: searchText, type: typeFilter, sort, page, size: 24 }),
    enabled: !folderId,
    refetchOnWindowFocus: true,
    staleTime: 15_000,
    retry: (count, err) => {
      const status = toApiClientError(err).status;
      if (status === 403 || status === 404) return false;
      return count < 1;
    },
  });

  const folderQuery = useQuery({
    queryKey: [...SHARED_WITH_ME_KEY(userId), "folder", folderId, { searchText, sort, page }],
    queryFn: () =>
      fetchSharedFolderContents(folderId!, { q: searchText, sort, page, size: 50 }),
    enabled: Boolean(folderId),
    refetchOnWindowFocus: true,
    staleTime: 15_000,
    retry: (count, err) => {
      const status = toApiClientError(err).status;
      if (status === 403 || status === 404) return false;
      return count < 1;
    },
  });

  const handleAccessLost = (err: unknown) => {
    const apiErr = toApiClientError(err);
    if (apiErr.status === 403 || apiErr.status === 404) {
      closePreview();
      void queryClient.invalidateQueries({ queryKey: SHARED_WITH_ME_KEY(userId) });
    }
    toast.error(apiErr.message);
  };

  const handlePreviewFile = (
    fileId: string,
    displayName: string,
    contentType: string,
    sizeBytes: number,
    permission: PrivateSharePermission,
    updatedAt?: string
  ) => {
    const canDownload = permission === "DOWNLOADER";
    const previewItem: PreviewItem = {
      id: fileId,
      displayName,
      contentType,
      sizeBytes,
      updatedAt,
      source: "shared",
      canDownload,
      onDownload: canDownload
        ? async () => {
            await triggerSharedFileDownload(fileId, displayName);
            toast.success(`Downloaded ${displayName}`);
          }
        : undefined,
    };
    openPreview([previewItem], 0, { recordAccess: false });
  };

  const handleDownload = async (fileId: string, displayName: string) => {
    setBusyId(fileId);
    try {
      await triggerSharedFileDownload(fileId, displayName);
      toast.success(`Downloaded ${displayName}`);
    } catch (err) {
      handleAccessLost(err);
    } finally {
      setBusyId(null);
    }
  };

  const handleLeave = async (shareId: string, name: string) => {
    setBusyId(shareId);
    try {
      const res = await leaveSharedResource(shareId);
      if (res.stillHasInheritedAccess) {
        toast.info(
          `Left direct share for "${name}", though you still have inherited ${res.inheritedPermission ?? "VIEWER"} access from a parent folder.`
        );
      } else {
        toast.success(`Left "${name}"`);
      }
      await queryClient.invalidateQueries({ queryKey: SHARED_WITH_ME_KEY(userId) });
      if (folderId) {
        navigate("/shared-with-me");
      }
    } catch (err) {
      handleAccessLost(err);
    } finally {
      setBusyId(null);
    }
  };

  const isLoading = folderId ? folderQuery.isLoading : rootQuery.isLoading;
  const isError = folderId ? folderQuery.isError : rootQuery.isError;
  const errorObj = folderId ? folderQuery.error : rootQuery.error;
  const totalPages = folderId
    ? folderQuery.data?.totalPages ?? 0
    : rootQuery.data?.totalPages ?? 0;

  return (
    <div className="mx-auto w-full max-w-6xl space-y-5">
      {/* Header & Breadcrumbs */}
      <div className="flex flex-col gap-3 sm:flex-row sm:items-center sm:justify-between">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-1.5 text-sm">
            <Link
              to="/shared-with-me"
              onClick={() => setPage(1)}
              className={cn(
                "flex items-center gap-1.5 font-semibold transition-colors",
                folderId ? "text-muted-foreground hover:text-foreground" : "text-foreground text-xl"
              )}
            >
              <Users className={cn(folderId ? "h-4 w-4" : "h-5 w-5 text-brand-turquoise")} />
              Shared with me
            </Link>
            {folderId &&
              folderQuery.data?.breadcrumbs.map((bc, idx, arr) => (
                <span key={bc.folderId} className="flex items-center gap-1.5">
                  <ChevronRight className="h-4 w-4 text-muted-foreground" />
                  {idx === arr.length - 1 ? (
                    <span className="font-semibold text-foreground">{bc.displayName}</span>
                  ) : (
                    <Link
                      to={`/shared-with-me/folders/${bc.folderId}`}
                      className="text-muted-foreground hover:text-foreground"
                    >
                      {bc.displayName}
                    </Link>
                  )}
                </span>
              ))}
          </div>
          {folderId && folderQuery.data ? (
            <div className="flex flex-wrap items-center gap-2 text-xs text-muted-foreground">
              <span>Shared by {folderQuery.data.ownerEmail}</span>
              <Badge variant="outline" className="text-[10px]">
                {folderQuery.data.effectivePermission === "DOWNLOADER" ? "Downloader" : "Viewer"}
              </Badge>
              {folderQuery.data.directShareId && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-6 px-2 text-[11px] text-muted-foreground hover:text-destructive"
                  disabled={busyId === folderQuery.data.directShareId}
                  onClick={() =>
                    void handleLeave(folderQuery.data!.directShareId!, folderQuery.data!.displayName)
                  }
                >
                  <LogOut className="mr-1 h-3 w-3" />
                  Leave
                </Button>
              )}
            </div>
          ) : (
            <p className="text-xs text-muted-foreground">
              Files and folders shared privately with your OBSTRIX account. Zero storage quota used.
            </p>
          )}
        </div>

        <div className="flex items-center gap-1 rounded-lg border border-border bg-card p-0.5 self-start">
          <Button
            type="button"
            variant={viewMode === "list" ? "secondary" : "ghost"}
            size="icon-sm"
            aria-label="List view"
            onClick={() => setViewMode("list")}
            className="h-7 w-7"
          >
            <List className="h-4 w-4" />
          </Button>
          <Button
            type="button"
            variant={viewMode === "grid" ? "secondary" : "ghost"}
            size="icon-sm"
            aria-label="Grid view"
            onClick={() => setViewMode("grid")}
            className="h-7 w-7"
          >
            <Grid3X3 className="h-4 w-4" />
          </Button>
        </div>
      </div>

      {/* Controls */}
      <div className="flex flex-col gap-2 sm:flex-row sm:items-center">
        <div className="relative flex-1">
          <Search className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-muted-foreground" />
          <input
            type="search"
            value={searchText}
            onChange={(e) => {
              setSearchText(e.target.value);
              setPage(1);
            }}
            placeholder={folderId ? "Filter this folder…" : "Search shared items…"}
            aria-label="Filter shared items"
            className="h-9 w-full rounded-lg border border-input bg-card pl-9 pr-3 text-xs text-foreground placeholder:text-muted-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          />
        </div>
        {!folderId && (
          <select
            aria-label="Filter by type"
            value={typeFilter}
            onChange={(e) => {
              setTypeFilter(e.target.value);
              setPage(1);
            }}
            className="h-9 rounded-lg border border-input bg-card px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          >
            <option value="ALL">All types</option>
            <option value="FOLDERS">Folders</option>
            <option value="FILES">Files</option>
            <option value="IMAGES">Images</option>
            <option value="PDF">PDF</option>
            <option value="VIDEOS">Videos</option>
            <option value="DOCUMENTS">Documents</option>
          </select>
        )}
        <select
          aria-label="Sort shared items"
          value={sort}
          onChange={(e) => {
            setSort(e.target.value);
            setPage(1);
          }}
          className="h-9 rounded-lg border border-input bg-card px-2.5 text-xs text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
        >
          {!folderId && <option value="shared_desc">Recently shared</option>}
          {!folderId && <option value="shared_asc">Oldest shared</option>}
          <option value="name_asc">Name (A–Z)</option>
          <option value="name_desc">Name (Z–A)</option>
          <option value="updated_desc">Last modified</option>
          <option value="size_desc">Largest first</option>
        </select>
      </div>

      {/* Content */}
      {isLoading ? (
        <div className="space-y-2">
          <Skeleton className="h-12 w-full rounded-xl" />
          <Skeleton className="h-12 w-full rounded-xl" />
          <Skeleton className="h-12 w-full rounded-xl" />
        </div>
      ) : isError ? (
        <div
          role="alert"
          className="rounded-xl border border-destructive/30 bg-destructive/10 p-6 text-center text-sm text-destructive"
        >
          {toApiClientError(errorObj).message}
          {folderId && (
            <div className="mt-3">
              <Button variant="outline" size="sm" onClick={() => navigate("/shared-with-me")}>
                Back to Shared with me
              </Button>
            </div>
          )}
        </div>
      ) : !folderId && rootQuery.data && rootQuery.data.items.length === 0 ? (
        <div className="flex flex-col items-center justify-center rounded-2xl border border-dashed border-border bg-card/50 px-6 py-16 text-center">
          <span className="mb-3 inline-flex h-12 w-12 items-center justify-center rounded-2xl bg-secondary text-muted-foreground">
            <Users className="h-6 w-6" strokeWidth={1.5} />
          </span>
          <p className="text-sm font-medium text-foreground">
            Files shared with you will appear here.
          </p>
          <p className="mt-1 max-w-sm text-xs text-muted-foreground">
            When another OBSTRIX user grants you Viewer or Downloader access, it will appear right
            here without using your storage quota.
          </p>
        </div>
      ) : folderId && folderQuery.data && folderQuery.data.items.length === 0 ? (
        <div className="flex flex-col items-center justify-center rounded-2xl border border-dashed border-border bg-card/50 px-6 py-14 text-center">
          <FolderOpen className="mb-2 h-8 w-8 text-muted-foreground" strokeWidth={1.5} />
          <p className="text-sm font-medium text-foreground">This shared folder is empty.</p>
        </div>
      ) : viewMode === "list" ? (
        <div className="overflow-x-auto rounded-2xl border border-border bg-card">
          <table className="w-full text-left text-xs">
            <thead className="border-b border-border bg-secondary/35 text-[11px] uppercase tracking-wider text-muted-foreground">
              <tr>
                <th className="px-4 py-3 font-medium">Name</th>
                {!folderId && <th className="hidden px-3 py-3 font-medium sm:table-cell">Owner</th>}
                <th className="px-3 py-3 font-medium">Access</th>
                <th className="hidden px-3 py-3 font-medium md:table-cell">Size</th>
                <th className="hidden px-3 py-3 font-medium lg:table-cell">
                  {folderId ? "Modified" : "Shared"}
                </th>
                <th className="px-4 py-3 text-right font-medium">Actions</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-border/70">
              {!folderId
                ? rootQuery.data!.items.map((item) => (
                    <tr
                      key={item.shareId}
                      className="transition-colors hover:bg-secondary/35"
                    >
                      <td className="px-4 py-3">
                        <button
                          type="button"
                          onClick={() =>
                            item.itemType === "FOLDER"
                              ? navigate(`/shared-with-me/folders/${item.resourceId}`)
                              : handlePreviewFile(
                                  item.resourceId,
                                  item.displayName,
                                  item.contentType,
                                  item.sizeBytes ?? 0,
                                  item.permission,
                                  item.updatedAt
                                )
                          }
                          className="flex items-center gap-2.5 text-left font-medium text-foreground hover:text-primary cursor-pointer"
                        >
                          {item.itemType === "FOLDER" ? (
                            <FolderIconSvg className="h-5 w-5 shrink-0" />
                          ) : (
                            <FileTypeIcon
                              filename={item.displayName}
                              contentType={item.contentType}
                            />
                          )}
                          <span className="truncate max-w-[240px] sm:max-w-[320px]">
                            {item.displayName}
                          </span>
                        </button>
                      </td>
                      <td className="hidden px-3 py-3 text-muted-foreground sm:table-cell">
                        <span className="truncate block max-w-[180px]">{item.ownerEmail}</span>
                      </td>
                      <td className="px-3 py-3">
                        <Badge
                          variant={item.permission === "DOWNLOADER" ? "secondary" : "outline"}
                          className="text-[10px]"
                        >
                          {item.permission === "DOWNLOADER" ? "Downloader" : "Viewer"}
                        </Badge>
                      </td>
                      <td className="hidden px-3 py-3 font-mono text-muted-foreground tabular-nums md:table-cell">
                        {item.sizeBytes !== null ? formatBytes(item.sizeBytes) : "—"}
                      </td>
                      <td className="hidden px-3 py-3 text-muted-foreground lg:table-cell">
                        {formatDateTime(item.sharedAt)}
                      </td>
                      <td className="px-4 py-3 text-right">
                        <div className="inline-flex items-center gap-1">
                          {item.itemType === "FILE" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              aria-label={`Preview ${item.displayName}`}
                              onClick={() =>
                                handlePreviewFile(
                                  item.resourceId,
                                  item.displayName,
                                  item.contentType,
                                  item.sizeBytes ?? 0,
                                  item.permission,
                                  item.updatedAt
                                )
                              }
                            >
                              <Eye className="h-3.5 w-3.5" />
                            </Button>
                          )}
                          {item.itemType === "FILE" && item.permission === "DOWNLOADER" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              disabled={busyId === item.resourceId}
                              aria-label={`Download ${item.displayName}`}
                              onClick={() =>
                                void handleDownload(item.resourceId, item.displayName)
                              }
                            >
                              {busyId === item.resourceId ? (
                                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                              ) : (
                                <Download className="h-3.5 w-3.5" />
                              )}
                            </Button>
                          )}
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            aria-label={`Details for ${item.displayName}`}
                            onClick={() =>
                              setInfoTarget({
                                name: item.displayName,
                                itemType: item.itemType,
                                ownerEmail: item.ownerEmail,
                                permission: item.permission,
                                sizeBytes: item.sizeBytes,
                                updatedAt: item.updatedAt,
                                sharedAt: item.sharedAt,
                                message: item.message,
                              })
                            }
                          >
                            <Info className="h-3.5 w-3.5" />
                          </Button>
                          <Button
                            type="button"
                            variant="ghost"
                            size="icon-sm"
                            disabled={busyId === item.shareId}
                            aria-label={`Leave ${item.displayName}`}
                            title="Leave share"
                            onClick={() => void handleLeave(item.shareId, item.displayName)}
                            className="text-muted-foreground hover:text-destructive"
                          >
                            <LogOut className="h-3.5 w-3.5" />
                          </Button>
                        </div>
                      </td>
                    </tr>
                  ))
                : folderQuery.data!.items.map((entry) => (
                    <tr key={entry.id} className="transition-colors hover:bg-secondary/35">
                      <td className="px-4 py-3">
                        <button
                          type="button"
                          onClick={() =>
                            entry.entryType === "FOLDER"
                              ? navigate(`/shared-with-me/folders/${entry.id}`)
                              : handlePreviewFile(
                                  entry.id,
                                  entry.displayName,
                                  entry.contentType,
                                  entry.sizeBytes ?? 0,
                                  entry.permission,
                                  entry.updatedAt
                                )
                          }
                          className="flex items-center gap-2.5 text-left font-medium text-foreground hover:text-primary cursor-pointer"
                        >
                          {entry.entryType === "FOLDER" ? (
                            <FolderIconSvg className="h-5 w-5 shrink-0" />
                          ) : (
                            <FileTypeIcon
                              filename={entry.displayName}
                              contentType={entry.contentType}
                            />
                          )}
                          <span className="truncate max-w-[260px] sm:max-w-[360px]">
                            {entry.displayName}
                          </span>
                        </button>
                      </td>
                      <td className="px-3 py-3">
                        <Badge
                          variant={entry.permission === "DOWNLOADER" ? "secondary" : "outline"}
                          className="text-[10px]"
                        >
                          {entry.permission === "DOWNLOADER" ? "Downloader" : "Viewer"}
                        </Badge>
                      </td>
                      <td className="hidden px-3 py-3 font-mono text-muted-foreground tabular-nums md:table-cell">
                        {entry.sizeBytes !== null ? formatBytes(entry.sizeBytes) : "—"}
                      </td>
                      <td className="hidden px-3 py-3 text-muted-foreground lg:table-cell">
                        {formatDateTime(entry.updatedAt)}
                      </td>
                      <td className="px-4 py-3 text-right">
                        <div className="inline-flex items-center gap-1">
                          {entry.entryType === "FILE" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              aria-label={`Preview ${entry.displayName}`}
                              onClick={() =>
                                handlePreviewFile(
                                  entry.id,
                                  entry.displayName,
                                  entry.contentType,
                                  entry.sizeBytes ?? 0,
                                  entry.permission,
                                  entry.updatedAt
                                )
                              }
                            >
                              <Eye className="h-3.5 w-3.5" />
                            </Button>
                          )}
                          {entry.entryType === "FILE" && entry.permission === "DOWNLOADER" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              disabled={busyId === entry.id}
                              aria-label={`Download ${entry.displayName}`}
                              onClick={() => void handleDownload(entry.id, entry.displayName)}
                            >
                              <Download className="h-3.5 w-3.5" />
                            </Button>
                          )}
                          {entry.directShareId && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              disabled={busyId === entry.directShareId}
                              aria-label={`Leave ${entry.displayName}`}
                              onClick={() =>
                                void handleLeave(entry.directShareId!, entry.displayName)
                              }
                              className="text-muted-foreground hover:text-destructive"
                            >
                              <LogOut className="h-3.5 w-3.5" />
                            </Button>
                          )}
                        </div>
                      </td>
                    </tr>
                  ))}
            </tbody>
          </table>
        </div>
      ) : (
        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2 md:grid-cols-3 lg:grid-cols-4">
          {!folderId
            ? rootQuery.data!.items.map((item) => (
                <div
                  key={item.shareId}
                  className="flex flex-col justify-between rounded-xl border border-border bg-card p-3.5 transition-colors hover:bg-secondary/35"
                >
                  <button
                    type="button"
                    onClick={() =>
                      item.itemType === "FOLDER"
                        ? navigate(`/shared-with-me/folders/${item.resourceId}`)
                        : handlePreviewFile(
                            item.resourceId,
                            item.displayName,
                            item.contentType,
                            item.sizeBytes ?? 0,
                            item.permission,
                            item.updatedAt
                          )
                    }
                    className="flex flex-col items-start gap-2.5 text-left cursor-pointer"
                  >
                    {item.itemType === "FOLDER" ? (
                      <FolderIconSvg className="h-9 w-9" />
                    ) : (
                      <FileTypeIcon filename={item.displayName} contentType={item.contentType} />
                    )}
                    <div className="w-full min-w-0">
                      <p className="truncate text-sm font-medium text-foreground">
                        {item.displayName}
                      </p>
                      <p className="truncate text-[11px] text-muted-foreground">
                        {item.ownerEmail}
                      </p>
                    </div>
                  </button>
                  <div className="mt-3 flex items-center justify-between border-t border-border/60 pt-2">
                    <Badge
                      variant={item.permission === "DOWNLOADER" ? "secondary" : "outline"}
                      className="text-[10px]"
                    >
                      {item.permission === "DOWNLOADER" ? "Downloader" : "Viewer"}
                    </Badge>
                    <div className="flex items-center gap-0.5">
                      {item.itemType === "FILE" && item.permission === "DOWNLOADER" && (
                        <Button
                          type="button"
                          variant="ghost"
                          size="icon-sm"
                          aria-label={`Download ${item.displayName}`}
                          onClick={() => void handleDownload(item.resourceId, item.displayName)}
                        >
                          <Download className="h-3.5 w-3.5" />
                        </Button>
                      )}
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Leave ${item.displayName}`}
                        onClick={() => void handleLeave(item.shareId, item.displayName)}
                        className="text-muted-foreground hover:text-destructive"
                      >
                        <LogOut className="h-3.5 w-3.5" />
                      </Button>
                    </div>
                  </div>
                </div>
              ))
            : folderQuery.data!.items.map((entry) => (
                <div
                  key={entry.id}
                  className="flex flex-col justify-between rounded-xl border border-border bg-card p-3.5 transition-colors hover:bg-secondary/35"
                >
                  <button
                    type="button"
                    onClick={() =>
                      entry.entryType === "FOLDER"
                        ? navigate(`/shared-with-me/folders/${entry.id}`)
                        : handlePreviewFile(
                            entry.id,
                            entry.displayName,
                            entry.contentType,
                            entry.sizeBytes ?? 0,
                            entry.permission,
                            entry.updatedAt
                          )
                    }
                    className="flex flex-col items-start gap-2.5 text-left cursor-pointer"
                  >
                    {entry.entryType === "FOLDER" ? (
                      <FolderIconSvg className="h-9 w-9" />
                    ) : (
                      <FileTypeIcon filename={entry.displayName} contentType={entry.contentType} />
                    )}
                    <p className="w-full truncate text-sm font-medium text-foreground">
                      {entry.displayName}
                    </p>
                  </button>
                  <div className="mt-3 flex items-center justify-between border-t border-border/60 pt-2">
                    <Badge
                      variant={entry.permission === "DOWNLOADER" ? "secondary" : "outline"}
                      className="text-[10px]"
                    >
                      {entry.permission === "DOWNLOADER" ? "Downloader" : "Viewer"}
                    </Badge>
                    {entry.entryType === "FILE" && entry.permission === "DOWNLOADER" && (
                      <Button
                        type="button"
                        variant="ghost"
                        size="icon-sm"
                        aria-label={`Download ${entry.displayName}`}
                        onClick={() => void handleDownload(entry.id, entry.displayName)}
                      >
                        <Download className="h-3.5 w-3.5" />
                      </Button>
                    )}
                  </div>
                </div>
              ))}
        </div>
      )}

      {/* Pagination */}
      {totalPages > 1 && (
        <div className="flex items-center justify-between pt-1 text-xs text-muted-foreground">
          <span>
            Page {page} of {totalPages}
          </span>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page <= 1}
              onClick={() => setPage((p) => Math.max(1, p - 1))}
            >
              <ChevronLeft className="h-3.5 w-3.5" />
              Prev
            </Button>
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={page >= totalPages}
              onClick={() => setPage((p) => Math.min(totalPages, p + 1))}
            >
              Next
              <ChevronRight className="h-3.5 w-3.5" />
            </Button>
          </div>
        </div>
      )}

      {/* Access Details Dialog */}
      <Dialog open={Boolean(infoTarget)} onOpenChange={(o) => !o && setInfoTarget(null)}>
        <DialogContent className="sm:max-w-md">
          <DialogHeader>
            <DialogTitle>{infoTarget?.name}</DialogTitle>
            <DialogDescription>Private share access details</DialogDescription>
          </DialogHeader>
          {infoTarget && (
            <dl className="space-y-2.5 text-xs">
              <div className="flex justify-between gap-2">
                <dt className="text-muted-foreground">Owner</dt>
                <dd className="font-medium text-foreground">{infoTarget.ownerEmail}</dd>
              </div>
              <div className="flex justify-between gap-2">
                <dt className="text-muted-foreground">Permission</dt>
                <dd className="font-medium text-foreground">
                  {infoTarget.permission === "DOWNLOADER"
                    ? "Downloader (view, preview & download)"
                    : "Viewer (view & preview only)"}
                </dd>
              </div>
              {infoTarget.sizeBytes !== null && (
                <div className="flex justify-between gap-2">
                  <dt className="text-muted-foreground">Size</dt>
                  <dd className="font-mono text-foreground">{formatBytes(infoTarget.sizeBytes)}</dd>
                </div>
              )}
              {infoTarget.sharedAt && (
                <div className="flex justify-between gap-2">
                  <dt className="text-muted-foreground">Shared on</dt>
                  <dd className="text-foreground">{formatDateTime(infoTarget.sharedAt)}</dd>
                </div>
              )}
              <div className="flex justify-between gap-2">
                <dt className="text-muted-foreground">Last modified</dt>
                <dd className="text-foreground">{formatDateTime(infoTarget.updatedAt)}</dd>
              </div>
              {infoTarget.message && (
                <div className="rounded-lg border border-border bg-secondary/40 p-2.5">
                  <dt className="mb-1 text-[11px] font-medium text-muted-foreground">Note</dt>
                  <dd className="text-foreground">{infoTarget.message}</dd>
                </div>
              )}
              <p className="text-[11px] text-muted-foreground">
                Note: Browser-rendered previews cannot be guaranteed impossible to copy.
              </p>
            </dl>
          )}
          <DialogFooter>
            <Button variant="outline" size="sm" onClick={() => setInfoTarget(null)}>
              Close
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
