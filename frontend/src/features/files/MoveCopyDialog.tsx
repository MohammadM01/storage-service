import { useState, type FormEvent } from "react";
import { useInfiniteQuery, useQuery, useQueryClient } from "@tanstack/react-query";
import {
  AlertTriangle,
  ChevronDown,
  ChevronRight,
  Folder,
  FolderPlus,
  HardDrive,
  Loader2,
} from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { fetchQuota, QUOTA_QUERY_KEY } from "@/features/quota/api";
import { toApiClientError } from "@/lib/errors";
import { formatBytes } from "@/lib/format";
import { cn } from "@/lib/utils";
import { createFolder, FOLDERS_QUERY_KEY, type FolderDetails } from "./foldersApi";
import { listChildFoldersPage, type ConflictPolicy, type OperationTarget } from "./operationsApi";

export interface MoveCopyDialogProps {
  open: boolean;
  mode: "move" | "copy";
  items: OperationTarget[];
  itemSummaryLabel: string;
  currentFolderId: string | null;
  busy: boolean;
  onOpenChange: (open: boolean) => void;
  onConfirm: (destinationFolderId: string | null, conflictPolicy: ConflictPolicy) => Promise<void>;
}

const TREE_KEY = ["folders", "tree"] as const;
const TREE_PAGE_SIZE = 50;

export function MoveCopyDialog({
  open,
  mode,
  items,
  itemSummaryLabel,
  currentFolderId,
  busy,
  onOpenChange,
  onConfirm,
}: MoveCopyDialogProps) {
  const queryClient = useQueryClient();
  const [selectedFolderId, setSelectedFolderId] = useState<string | null>(currentFolderId);
  const [selectedPath, setSelectedPath] = useState<string[]>(["My Files"]);
  const [expanded, setExpanded] = useState<Set<string>>(() => new Set());
  const [conflictPolicy, setConflictPolicy] = useState<ConflictPolicy>("KEEP_BOTH");
  const [replaceConfirmed, setReplaceConfirmed] = useState(false);

  const [creatingFolder, setCreatingFolder] = useState(false);
  const [newFolderName, setNewFolderName] = useState("");
  const [createBusy, setCreateBusy] = useState(false);
  const [createError, setCreateError] = useState<string | null>(null);

  const [prevOpen, setPrevOpen] = useState(open);
  if (open !== prevOpen) {
    setPrevOpen(open);
    if (open) {
      setSelectedFolderId(null);
      setSelectedPath(["My Files"]);
      setExpanded(new Set());
      setConflictPolicy("KEEP_BOTH");
      setReplaceConfirmed(false);
      setCreatingFolder(false);
      setNewFolderName("");
      setCreateError(null);
    }
  }

  const blockedFolderIds = new Set(
    items.filter((i) => i.entryType === "FOLDER").map((i) => i.id)
  );
  const hasFilesOnly = items.length > 0 && items.every((i) => i.entryType === "FILE");

  const quotaQuery = useQuery({
    queryKey: QUOTA_QUERY_KEY,
    queryFn: fetchQuota,
    enabled: open && mode === "copy",
    staleTime: 10_000,
  });

  const rootTreeQuery = useInfiniteQuery({
    queryKey: [...TREE_KEY, null],
    queryFn: ({ pageParam }) => listChildFoldersPage(null, pageParam, TREE_PAGE_SIZE),
    initialPageParam: 1,
    getNextPageParam: (lastPage) => (lastPage.hasMore ? lastPage.page + 1 : undefined),
    enabled: open,
    staleTime: 5_000,
  });

  const rootFolders = rootTreeQuery.data?.pages.flatMap((p) => p.items) ?? [];
  const rootTotal = rootTreeQuery.data?.pages[0]?.totalItems ?? 0;
  const rootRemaining = Math.max(0, rootTotal - rootFolders.length);

  const toggleExpand = (folderId: string) => {
    setExpanded((prev) => {
      const next = new Set(prev);
      if (next.has(folderId)) next.delete(folderId);
      else next.add(folderId);
      return next;
    });
  };

  const handleSelect = (folderId: string | null, pathLabels: string[]) => {
    setSelectedFolderId(folderId);
    setSelectedPath(pathLabels);
  };

  const handleCreateInlineFolder = async (e: FormEvent) => {
    e.preventDefault();
    const trimmed = newFolderName.trim();
    if (!trimmed) return;
    setCreateBusy(true);
    setCreateError(null);
    try {
      const created = await createFolder({
        name: trimmed,
        parentFolderId: selectedFolderId,
      });
      await Promise.all([
        queryClient.invalidateQueries({ queryKey: TREE_KEY }),
        queryClient.invalidateQueries({ queryKey: FOLDERS_QUERY_KEY }),
      ]);
      if (selectedFolderId) {
        setExpanded((prev) => new Set(prev).add(selectedFolderId));
      }
      setSelectedFolderId(created.folderId);
      setSelectedPath((prev) => [...prev, created.displayName]);
      setNewFolderName("");
      setCreatingFolder(false);
    } catch (err) {
      setCreateError(toApiClientError(err).message);
    } finally {
      setCreateBusy(false);
    }
  };

  const canConfirm =
    !busy &&
    items.length > 0 &&
    (conflictPolicy !== "REPLACE" || (hasFilesOnly && replaceConfirmed));

  return (
    <Dialog open={open} onOpenChange={(next) => (!busy ? onOpenChange(next) : undefined)}>
      <DialogContent className="flex flex-col gap-0 overflow-hidden p-0 sm:max-w-lg max-h-[calc(100dvh-1.5rem)]">
        <DialogHeader className="shrink-0 border-b border-border/60 px-4 pt-4 pb-3 pr-12 sm:px-6 sm:pt-6 sm:pb-4">
          <DialogTitle className="flex items-center gap-2 min-w-0">
            <Folder className="h-4.5 w-4.5 shrink-0 text-primary" strokeWidth={1.75} />
            <span className="truncate">{mode === "move" ? "Move items" : "Copy items"}</span>
          </DialogTitle>
          <DialogDescription className="break-words">
            Choose a destination folder for <span className="font-medium text-foreground">{itemSummaryLabel}</span>.
          </DialogDescription>
        </DialogHeader>

        <div className="min-h-0 min-w-0 flex-1 overflow-y-auto overflow-x-hidden px-4 py-3 sm:px-6 sm:py-4 space-y-3">
          {/* Selected path preview */}
          <div className="flex min-w-0 items-center justify-between gap-2 rounded-lg border border-border bg-muted/40 px-3 py-1.5 text-xs">
            <div className="min-w-0 flex-1 truncate text-muted-foreground">
              Destination:{" "}
              <span className="font-medium text-foreground">{selectedPath.join(" / ")}</span>
            </div>
            <Button
              type="button"
              variant="ghost"
              size="sm"
              className="h-8 sm:h-7 shrink-0 gap-1 px-2 text-xs"
              disabled={busy || createBusy}
              onClick={() => {
                setCreateError(null);
                setCreatingFolder((v) => !v);
              }}
            >
              <FolderPlus className="h-3.5 w-3.5" />
              New folder
            </Button>
          </div>

          {/* Inline new folder form */}
          {creatingFolder && (
            <form onSubmit={(e) => void handleCreateInlineFolder(e)} className="space-y-1.5 rounded-lg border border-border bg-card p-2.5">
              <div className="flex flex-wrap sm:flex-nowrap items-center gap-2">
                <Input
                  value={newFolderName}
                  onChange={(e) => setNewFolderName(e.target.value)}
                  placeholder="New folder name"
                  maxLength={255}
                  disabled={createBusy}
                  autoFocus
                  className="h-9 sm:h-8 min-w-0 flex-1 basis-full sm:basis-auto text-xs"
                  aria-label="New folder name in destination"
                />
                <Button type="submit" size="sm" className="h-9 sm:h-8 flex-1 sm:flex-none text-xs" disabled={createBusy || !newFolderName.trim()}>
                  {createBusy && <Loader2 className="h-3 w-3 animate-spin" />}
                  Create
                </Button>
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-9 sm:h-8 flex-1 sm:flex-none text-xs"
                  disabled={createBusy}
                  onClick={() => {
                    setCreatingFolder(false);
                    setCreateError(null);
                  }}
                >
                  Cancel
                </Button>
              </div>
              {createError && (
                <p role="alert" className="text-[11px] text-destructive">
                  {createError}
                </p>
              )}
            </form>
          )}

          {/* Paginated lazy-loaded folder tree */}
          <div
            role="tree"
            aria-label="Destination folder tree"
            className="max-h-60 overflow-y-auto rounded-lg border border-border bg-card p-1.5 text-sm"
          >
            <button
              type="button"
              role="treeitem"
              aria-selected={selectedFolderId === null}
              onClick={() => handleSelect(null, ["My Files"])}
              className={cn(
                "flex w-full items-center gap-2 rounded-md px-2.5 py-1.5 text-left text-xs font-medium transition-colors cursor-pointer",
                selectedFolderId === null
                  ? "bg-primary/15 text-primary"
                  : "text-foreground hover:bg-secondary/60"
              )}
            >
              <Folder className="h-4 w-4 shrink-0" strokeWidth={1.75} />
              <span className="truncate">My Files</span>
              {currentFolderId === null && (
                <span className="ml-auto text-[10px] text-muted-foreground">Current</span>
              )}
            </button>

            {rootTreeQuery.isLoading ? (
              <div className="flex items-center gap-2 px-3 py-3 text-xs text-muted-foreground">
                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                Loading folders…
              </div>
            ) : rootTreeQuery.isError ? (
              <p className="px-3 py-2 text-xs text-destructive">
                {toApiClientError(rootTreeQuery.error).message}
              </p>
            ) : (
              <>
                {rootFolders.map((folder) => (
                  <FolderTreeNode
                    key={folder.folderId}
                    folder={folder}
                    depth={1}
                    parentPath={["My Files"]}
                    parentBlocked={false}
                    blockedFolderIds={blockedFolderIds}
                    currentFolderId={currentFolderId}
                    selectedFolderId={selectedFolderId}
                    expanded={expanded}
                    onToggleExpand={toggleExpand}
                    onSelect={handleSelect}
                    open={open}
                  />
                ))}
                {rootTreeQuery.hasNextPage && (
                  <button
                    type="button"
                    disabled={rootTreeQuery.isFetchingNextPage}
                    onClick={() => void rootTreeQuery.fetchNextPage()}
                    className="mt-1 flex w-full items-center justify-center gap-1.5 rounded-md border border-dashed border-border px-2.5 py-1.5 text-[11px] font-medium text-primary hover:bg-secondary/50 cursor-pointer disabled:opacity-60"
                  >
                    {rootTreeQuery.isFetchingNextPage && <Loader2 className="h-3 w-3 animate-spin" />}
                    Load more folders ({rootRemaining} remaining)
                  </button>
                )}
              </>
            )}
          </div>

          {/* Available storage note for copy */}
          {mode === "copy" && quotaQuery.data && (
            <div className="flex items-center gap-2 rounded-lg border border-border bg-muted/30 px-3 py-2 text-xs text-muted-foreground">
              <HardDrive className="h-3.5 w-3.5 shrink-0 text-primary" />
              <span>
                Copying creates independent files. Available storage:{" "}
                <strong className="font-mono text-foreground tabular-nums">
                  {formatBytes(quotaQuery.data.availableBytes)}
                </strong>
              </span>
            </div>
          )}

          {/* Name conflict policy */}
          <div className="space-y-2 rounded-lg border border-border bg-muted/20 p-3">
            <p className="text-xs font-medium text-foreground">If a name already exists</p>
            <div className="grid grid-cols-1 gap-1.5 sm:grid-cols-3">
              <label className={cn(
                "flex cursor-pointer items-center gap-2 rounded-md border px-2.5 py-1.5 text-xs transition-colors",
                conflictPolicy === "KEEP_BOTH" ? "border-primary bg-primary/10 text-foreground" : "border-border bg-card text-muted-foreground hover:text-foreground"
              )}>
                <input
                  type="radio"
                  name="conflict-policy"
                  value="KEEP_BOTH"
                  checked={conflictPolicy === "KEEP_BOTH"}
                  onChange={() => {
                    setConflictPolicy("KEEP_BOTH");
                    setReplaceConfirmed(false);
                  }}
                />
                Keep both
              </label>
              <label className={cn(
                "flex cursor-pointer items-center gap-2 rounded-md border px-2.5 py-1.5 text-xs transition-colors",
                conflictPolicy === "SKIP" ? "border-primary bg-primary/10 text-foreground" : "border-border bg-card text-muted-foreground hover:text-foreground"
              )}>
                <input
                  type="radio"
                  name="conflict-policy"
                  value="SKIP"
                  checked={conflictPolicy === "SKIP"}
                  onChange={() => {
                    setConflictPolicy("SKIP");
                    setReplaceConfirmed(false);
                  }}
                />
                Skip
              </label>
              <label className={cn(
                "flex items-center gap-2 rounded-md border px-2.5 py-1.5 text-xs transition-colors",
                !hasFilesOnly || mode === "move"
                  ? "cursor-not-allowed border-border/60 bg-muted/40 text-muted-foreground/60"
                  : conflictPolicy === "REPLACE"
                    ? "cursor-pointer border-warning bg-warning/10 text-foreground"
                    : "cursor-pointer border-border bg-card text-muted-foreground hover:text-foreground"
              )}>
                <input
                  type="radio"
                  name="conflict-policy"
                  value="REPLACE"
                  disabled={!hasFilesOnly || mode === "move"}
                  checked={conflictPolicy === "REPLACE"}
                  onChange={() => {
                    setConflictPolicy("REPLACE");
                    setReplaceConfirmed(false);
                  }}
                />
                Replace
              </label>
            </div>
            {conflictPolicy === "REPLACE" && mode === "copy" && hasFilesOnly && (
              <label className="mt-2 flex cursor-pointer items-start gap-2 rounded-md border border-warning/40 bg-warning/10 p-2 text-[11px] text-foreground">
                <input
                  type="checkbox"
                  checked={replaceConfirmed}
                  onChange={(e) => setReplaceConfirmed(e.target.checked)}
                  className="mt-0.5"
                />
                <span className="flex items-start gap-1.5">
                  <AlertTriangle className="mt-0.5 h-3.5 w-3.5 shrink-0 text-warning" />
                  <span>
                    I understand existing files with the same name will receive a new active version
                    (previous versions remain in version history).
                  </span>
                </span>
              </label>
            )}
          </div>
        </div>

        <DialogFooter className="shrink-0 gap-2 border-t border-border/60 bg-card px-4 py-3 sm:px-6 sm:py-4">
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>
            Cancel
          </Button>
          <Button
            type="button"
            disabled={!canConfirm}
            onClick={() => void onConfirm(selectedFolderId, conflictPolicy)}
          >
            {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
            {mode === "move" ? "Move here" : "Copy here"}
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function FolderTreeNode({
  folder,
  depth,
  parentPath,
  parentBlocked,
  blockedFolderIds,
  currentFolderId,
  selectedFolderId,
  expanded,
  onToggleExpand,
  onSelect,
  open,
}: {
  folder: FolderDetails;
  depth: number;
  parentPath: string[];
  parentBlocked: boolean;
  blockedFolderIds: Set<string>;
  currentFolderId: string | null;
  selectedFolderId: string | null;
  expanded: Set<string>;
  onToggleExpand: (id: string) => void;
  onSelect: (id: string, path: string[]) => void;
  open: boolean;
}) {
  const isBlocked = parentBlocked || blockedFolderIds.has(folder.folderId);
  const isExpanded = expanded.has(folder.folderId);
  const isSelected = selectedFolderId === folder.folderId;
  const pathHere = [...parentPath, folder.displayName];

  const childrenQuery = useInfiniteQuery({
    queryKey: [...TREE_KEY, folder.folderId],
    queryFn: ({ pageParam }) => listChildFoldersPage(folder.folderId, pageParam, TREE_PAGE_SIZE),
    initialPageParam: 1,
    getNextPageParam: (lastPage) => (lastPage.hasMore ? lastPage.page + 1 : undefined),
    enabled: open && isExpanded,
    staleTime: 5_000,
  });

  const children = childrenQuery.data?.pages.flatMap((p) => p.items) ?? [];
  const childTotal = childrenQuery.data?.pages[0]?.totalItems ?? 0;
  const childRemaining = Math.max(0, childTotal - children.length);

  return (
    <div>
      <div
        className={cn(
          "flex items-center gap-1 rounded-md pr-2 transition-colors",
          isSelected && !isBlocked ? "bg-primary/15 text-primary" : !isBlocked && "hover:bg-secondary/60",
          isBlocked && "opacity-50"
        )}
        style={{ paddingLeft: `${Math.min(depth, 8) * 14 + 4}px` }}
      >
        <button
          type="button"
          aria-label={isExpanded ? `Collapse ${folder.displayName}` : `Expand ${folder.displayName}`}
          onClick={() => onToggleExpand(folder.folderId)}
          className="flex h-6 w-5 shrink-0 items-center justify-center rounded hover:bg-secondary cursor-pointer"
        >
          {isExpanded ? (
            <ChevronDown className="h-3.5 w-3.5 text-muted-foreground" />
          ) : (
            <ChevronRight className="h-3.5 w-3.5 text-muted-foreground" />
          )}
        </button>
        <button
          type="button"
          role="treeitem"
          aria-selected={isSelected}
          aria-disabled={isBlocked}
          disabled={isBlocked}
          onClick={() => !isBlocked && onSelect(folder.folderId, pathHere)}
          className={cn(
            "flex min-w-0 flex-1 items-center gap-2 py-1.5 text-left text-xs",
            isBlocked ? "cursor-not-allowed text-muted-foreground" : "cursor-pointer"
          )}
        >
          <Folder className="h-3.5 w-3.5 shrink-0 text-primary/80" strokeWidth={1.75} />
          <span className="truncate font-medium">{folder.displayName}</span>
          {isBlocked && (
            <span className="ml-auto shrink-0 text-[10px] text-muted-foreground">Invalid</span>
          )}
          {!isBlocked && currentFolderId === folder.folderId && (
            <span className="ml-auto shrink-0 text-[10px] text-muted-foreground">Current</span>
          )}
        </button>
      </div>
      {isExpanded && (
        <div>
          {childrenQuery.isLoading && (
            <div
              className="flex items-center gap-1.5 py-1 text-[11px] text-muted-foreground"
              style={{ paddingLeft: `${Math.min(depth + 1, 9) * 14 + 24}px` }}
            >
              <Loader2 className="h-3 w-3 animate-spin" />
              Loading…
            </div>
          )}
          {children.map((child) => (
            <FolderTreeNode
              key={child.folderId}
              folder={child}
              depth={depth + 1}
              parentPath={pathHere}
              parentBlocked={isBlocked}
              blockedFolderIds={blockedFolderIds}
              currentFolderId={currentFolderId}
              selectedFolderId={selectedFolderId}
              expanded={expanded}
              onToggleExpand={onToggleExpand}
              onSelect={onSelect}
              open={open}
            />
          ))}
          {childrenQuery.hasNextPage && (
            <button
              type="button"
              disabled={childrenQuery.isFetchingNextPage}
              onClick={() => void childrenQuery.fetchNextPage()}
              style={{ marginLeft: `${Math.min(depth + 1, 9) * 14 + 20}px` }}
              className="my-0.5 flex items-center gap-1 rounded px-2 py-1 text-[11px] font-medium text-primary hover:bg-secondary/50 cursor-pointer disabled:opacity-60"
            >
              {childrenQuery.isFetchingNextPage && <Loader2 className="h-3 w-3 animate-spin" />}
              Load more ({childRemaining} remaining)
            </button>
          )}
        </div>
      )}
    </div>
  );
}
