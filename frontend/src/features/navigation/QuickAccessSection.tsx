import { Link, useNavigate } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronDown,
  ChevronRight,
  Clock,
  Pin,
  Sparkles,
  Star,
} from "lucide-react";
import { toast } from "sonner";
import { Button } from "@/components/ui/button";
import { Skeleton } from "@/components/ui/skeleton";
import { FileTypeIcon, FolderIconSvg } from "@/features/files/FileTypeIcon";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { toApiClientError } from "@/lib/errors";
import { formatRelativeDate } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  fetchQuickAccess,
  NAVIGATION_QUERY_KEY,
  QUICK_ACCESS_QUERY_KEY,
  updateNavigationPreferences,
} from "./api";

export function QuickAccessSection() {
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { openPreview } = useFilePreview();

  const { data, isLoading } = useQuery({
    queryKey: QUICK_ACCESS_QUERY_KEY,
    queryFn: fetchQuickAccess,
    staleTime: 30_000,
    refetchOnWindowFocus: false,
  });

  if (isLoading) {
    return (
      <section className="rounded-xl border border-border bg-card p-4 space-y-3" aria-label="Quick Access">
        <Skeleton className="h-5 w-32" />
        <div className="grid grid-cols-1 gap-2 sm:grid-cols-2 lg:grid-cols-3">
          <Skeleton className="h-14 rounded-lg" />
          <Skeleton className="h-14 rounded-lg" />
          <Skeleton className="h-14 rounded-lg" />
        </div>
      </section>
    );
  }

  if (!data || !data.preferences.quickAccessVisible) {
    return null;
  }

  const collapsed = data.preferences.quickAccessCollapsed;
  const recentIds = new Set(data.recentFiles.map((r) => r.fileId));
  // Avoid excessive duplication: show recently modified files not already listed in Recent.
  const modifiedUnique = data.recentlyModifiedFiles.filter((m) => !recentIds.has(m.fileId)).slice(0, 4);
  const hasContent =
    data.pinnedFolders.length > 0 || data.recentFiles.length > 0 || modifiedUnique.length > 0;

  // Hide Quick Access completely when the workspace is brand-new so My Files stays airy & uncluttered.
  if (!hasContent) {
    return null;
  }

  const toggleCollapse = async () => {
    try {
      await updateNavigationPreferences({ quickAccessCollapsed: !collapsed });
      await queryClient.invalidateQueries({ queryKey: NAVIGATION_QUERY_KEY });
    } catch (err) {
      toast.error(toApiClientError(err).message);
    }
  };

  return (
    <section
      aria-label="Quick Access"
      className="rounded-2xl border border-border bg-card overflow-hidden shadow-card"
    >
      <div className="flex items-center justify-between gap-2 px-4 py-2.5 border-b border-border/70 bg-muted/30">
        <button
          type="button"
          onClick={() => void toggleCollapse()}
          aria-expanded={!collapsed}
          className="inline-flex items-center gap-2 font-display text-[11.5px] font-semibold uppercase tracking-[0.09em] text-foreground hover:text-brand-turquoise-deep transition-colors cursor-pointer"
        >
          {collapsed ? <ChevronRight className="h-3.5 w-3.5" /> : <ChevronDown className="h-3.5 w-3.5" />}
          <Sparkles className="h-3.5 w-3.5 text-brand-turquoise-deep" />
          <span>Quick Access</span>
        </button>
        <div className="flex items-center gap-3 text-[11.5px]">
          <Link to="/starred" className="text-muted-foreground hover:text-brand-turquoise-deep hover:underline">
            Starred
          </Link>
          <Link to="/recent" className="text-muted-foreground hover:text-brand-turquoise-deep hover:underline">
            Recent
          </Link>
        </div>
      </div>

      {!collapsed && (
        <div className="p-4 space-y-4">
          {data.pinnedFolders.length > 0 && (
                <div className="space-y-2">
                  <div className="flex items-center justify-between">
                    <h3 className="inline-flex items-center gap-1.5 text-[11px] font-medium text-muted-foreground">
                      <Pin className="h-3 w-3" />
                      Pinned folders
                    </h3>
                  </div>
                  <div className="grid grid-cols-1 gap-2.5 sm:grid-cols-2 lg:grid-cols-4">
                    {data.pinnedFolders.slice(0, 4).map((folder) => (
                      <button
                        key={folder.folderId}
                        type="button"
                        onClick={() => navigate(`/folders/${folder.folderId}`)}
                        className="flex items-center gap-2.5 rounded-xl border border-border bg-background/70 px-3 py-2.5 text-left hover:border-brand-turquoise/60 hover:bg-accent/40 transition-colors cursor-pointer"
                      >
                        <FolderIconSvg className="h-6 w-7" />
                        <div className="min-w-0 flex-1">
                          <p className="truncate text-[12.5px] font-medium text-foreground">{folder.displayName}</p>
                          <p className="truncate text-[10.5px] text-muted-foreground">{folder.locationLabel}</p>
                        </div>
                        {folder.starred && <Star className="h-3 w-3 shrink-0 fill-amber-400 text-amber-400" />}
                      </button>
                    ))}
                  </div>
                </div>
              )}

              {(data.recentFiles.length > 0 || modifiedUnique.length > 0) && (
                <div className="grid grid-cols-1 gap-4 lg:grid-cols-2">
                  {data.recentFiles.length > 0 && (
                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <h3 className="inline-flex items-center gap-1.5 text-[11px] font-medium text-muted-foreground">
                          <Clock className="h-3 w-3" />
                          Recently accessed
                        </h3>
                        <Link to="/recent" className="text-[11px] text-primary hover:underline">
                          View all
                        </Link>
                      </div>
                      <ul className="space-y-1.5">
                        {data.recentFiles.slice(0, 4).map((f) => (
                          <li key={f.fileId}>
                            <button
                              type="button"
                              onClick={() =>
                                openPreview([
                                  {
                                    id: f.fileId,
                                    displayName: f.displayName,
                                    contentType: f.contentType,
                                    sizeBytes: f.sizeBytes,
                                    updatedAt: f.timestamp,
                                    source: "cloud",
                                  },
                                ])
                              }
                              className="flex w-full items-center gap-2.5 rounded-lg border border-border bg-background/60 px-3 py-1.5 text-left hover:border-primary/50 hover:bg-muted/30 transition-colors cursor-pointer"
                            >
                              <FileTypeIcon filename={f.displayName} contentType={f.contentType} />
                              <div className="min-w-0 flex-1">
                                <p className="truncate text-xs font-medium text-foreground">{f.displayName}</p>
                                <p className="truncate text-[10px] text-muted-foreground">
                                  {f.locationLabel} · {formatRelativeDate(f.timestamp)}
                                </p>
                              </div>
                              <Star
                                className={cn(
                                  "h-3 w-3 shrink-0",
                                  f.starred ? "fill-amber-400 text-amber-400" : "hidden"
                                )}
                              />
                            </button>
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}

                  {modifiedUnique.length > 0 && (
                    <div className="space-y-2">
                      <div className="flex items-center justify-between">
                        <h3 className="text-[11px] font-medium text-muted-foreground">Recently modified</h3>
                        <Button
                          type="button"
                          variant="link"
                          size="sm"
                          className="h-auto p-0 text-[11px]"
                          onClick={() => navigate("/")}
                        >
                          My Files
                        </Button>
                      </div>
                      <ul className="space-y-1.5">
                        {modifiedUnique.map((f) => (
                          <li key={f.fileId}>
                            <button
                              type="button"
                              onClick={() =>
                                openPreview([
                                  {
                                    id: f.fileId,
                                    displayName: f.displayName,
                                    contentType: f.contentType,
                                    sizeBytes: f.sizeBytes,
                                    updatedAt: f.timestamp,
                                    source: "cloud",
                                  },
                                ])
                              }
                              className="flex w-full items-center gap-2.5 rounded-lg border border-border bg-background/60 px-3 py-1.5 text-left hover:border-primary/50 hover:bg-muted/30 transition-colors cursor-pointer"
                            >
                              <FileTypeIcon filename={f.displayName} contentType={f.contentType} />
                              <div className="min-w-0 flex-1">
                                <p className="truncate text-xs font-medium text-foreground">{f.displayName}</p>
                                <p className="truncate text-[10px] text-muted-foreground">
                                  {f.locationLabel} · {formatRelativeDate(f.timestamp)}
                                </p>
                              </div>
                              {f.starred && <Star className="h-3 w-3 shrink-0 fill-amber-400 text-amber-400" />}
                            </button>
                          </li>
                        ))}
                      </ul>
                    </div>
                  )}
                </div>
              )}
        </div>
      )}
    </section>
  );
}
