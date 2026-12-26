import { useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { Link, useNavigate, useParams } from "react-router-dom";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import {
  ChevronLeft,
  ChevronRight,
  Download,
  Eye,
  FolderOpen,
  FolderPlus,
  Grid3X3,
  Info,
  List,
  Loader2,
  LogOut,
  Pencil,
  Search,
  Upload,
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
import { useUploads } from "@/features/uploads/UploadContext";
import { ACCEPT_ATTRIBUTE } from "@/lib/constants";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { cn } from "@/lib/utils";
import {
  createSharedSubfolder,
  ensureSharedFolderBatch,
  fetchSharedFolderContents,
  fetchSharedWithMe,
  leaveSharedResource,
  renameSharedFile,
  renameSharedSubfolder,
  SHARED_WITH_ME_KEY,
  triggerSharedFileDownload,
} from "./api";
import type { PrivateSharePermission } from "./types";

function permissionLabel(perm: PrivateSharePermission): string {
  switch (perm) {
    case "EDITOR":
      return "Editor";
    case "DOWNLOADER":
      return "Downloader";
    default:
      return "Viewer";
  }
}

function canPermDownload(perm: PrivateSharePermission): boolean {
  return perm === "DOWNLOADER" || perm === "EDITOR";
}

function permissionBadgeVariant(perm: PrivateSharePermission): "default" | "secondary" | "outline" {
  if (perm === "EDITOR") return "default";
  if (perm === "DOWNLOADER") return "secondary";
  return "outline";
}

interface RenameTarget {
  type: "FILE" | "FOLDER";
  id: string;
  currentName: string;
  lockVersion?: number;
}

interface VersionUploadTarget {
  fileId: string;
  displayName: string;
  lockVersion?: number;
}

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
  const { enqueueSharedFiles, enqueueSharedNewVersion } = useUploads();

  const [viewMode, setViewMode] = useState<"list" | "grid">("list");
  const [searchText, setSearchText] = useState("");
  const [typeFilter, setTypeFilter] = useState("ALL");
  const [sort, setSort] = useState(folderId ? "name_asc" : "shared_desc");
  const [page, setPage] = useState(1);
  const [busyId, setBusyId] = useState<string | null>(null);
  const [infoTarget, setInfoTarget] = useState<InfoTarget | null>(null);

  // Phase 20.2 Editor state
  const [newFolderOpen, setNewFolderOpen] = useState(false);
  const [newFolderName, setNewFolderName] = useState("");
  const [creatingFolder, setCreatingFolder] = useState(false);
  const [renameTarget, setRenameTarget] = useState<RenameTarget | null>(null);
  const [renameValue, setRenameValue] = useState("");
  const [renaming, setRenaming] = useState(false);
  const [isDraggingOver, setIsDraggingOver] = useState(false);
  const [versionTarget, setVersionTarget] = useState<VersionUploadTarget | null>(null);
  const uploadInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);
  const versionInputRef = useRef<HTMLInputElement>(null);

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
    const canDownload = canPermDownload(permission);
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

  const canEditCurrentFolder = Boolean(folderId && folderQuery.data?.effectivePermission === "EDITOR");

  const runCollabUploads = (files: File[], targetVersion?: VersionUploadTarget) => {
    if (!folderId && !targetVersion) return;
    if (files.length === 0) return;
    const targetFolderName = folderQuery.data?.displayName ?? "Shared folder";
    const ownerEmail = folderQuery.data?.ownerEmail;
    if (targetVersion) {
      enqueueSharedNewVersion(
        files[0],
        targetVersion.fileId,
        targetVersion.displayName,
        typeof targetVersion.lockVersion === "number" ? `"v${targetVersion.lockVersion}"` : undefined,
        { folderId, folderName: targetFolderName, ownerEmail }
      );
      return;
    }
    enqueueSharedFiles(files, {
      folderId,
      folderName: targetFolderName,
      ownerEmail,
    });
  };

  const handleFolderInputPicked = async (e: ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files ?? []);
    e.target.value = "";
    if (!folderId || files.length === 0) return;
    const dirSet = new Set<string>();
    const filesByDir = new Map<string, File[]>();
    for (const f of files) {
      const rel = (f as File & { webkitRelativePath?: string }).webkitRelativePath || f.name;
      const parts = rel.split("/").filter(Boolean);
      const dirPath = parts.length > 1 ? parts.slice(0, -1).join("/") : "";
      if (dirPath) dirSet.add(dirPath);
      const bucket = filesByDir.get(dirPath) ?? [];
      bucket.push(f);
      filesByDir.set(dirPath, bucket);
    }
    try {
      const paths = Array.from(dirSet).sort();
      const mapNormToId = new Map<string, string>();
      if (paths.length > 0) {
        for (let i = 0; i < paths.length; i += 200) {
          const res = await ensureSharedFolderBatch(folderId, {
            paths: paths.slice(i, i + 200),
            conflictPolicy: "MERGE",
            checkConflictsOnly: false,
          });
          for (const m of res.mappings) {
            if (m.folderId && !m.skipped) {
              mapNormToId.set(m.relativePath.normalize("NFC").toLowerCase(), m.folderId);
            }
          }
        }
      }
      await queryClient.invalidateQueries({ queryKey: SHARED_WITH_ME_KEY(userId) });
      for (const [dirPath, groupFiles] of filesByDir.entries()) {
        const destId = dirPath
          ? mapNormToId.get(dirPath.normalize("NFC").toLowerCase()) ?? folderId
          : folderId;
        const label = dirPath ? dirPath.split("/").pop() ?? dirPath : folderQuery.data?.displayName ?? "Shared folder";
        enqueueSharedFiles(groupFiles, {
          folderId: destId,
          folderName: label,
          ownerEmail: folderQuery.data?.ownerEmail,
        });
      }
      toast.success(`Queued ${files.length} file(s) for shared folder upload`);
    } catch (err) {
      handleAccessLost(err);
    }
  };

  const handleFileInputPicked = (e: ChangeEvent<HTMLInputElement>) => {
    const files = Array.from(e.target.files ?? []);
    e.target.value = "";
    if (files.length > 0) runCollabUploads(files);
  };

  const handleVersionInputPicked = (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    const target = versionTarget;
    e.target.value = "";
    setVersionTarget(null);
    if (file && target) runCollabUploads([file], target);
  };

  const handleDropOnFolder = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setIsDraggingOver(false);
    if (!canEditCurrentFolder) return;
    const files = Array.from(e.dataTransfer.files ?? []);
    if (files.length > 0) {
      runCollabUploads(files);
    }
  };

  const handleCreateSubfolder = async () => {
    if (!folderId || !newFolderName.trim()) return;
    setCreatingFolder(true);
    try {
      const created = await createSharedSubfolder(folderId, newFolderName.trim());
      toast.success(`Created folder "${created.displayName}"`);
      setNewFolderName("");
      setNewFolderOpen(false);
      await queryClient.invalidateQueries({ queryKey: SHARED_WITH_ME_KEY(userId) });
    } catch (err) {
      handleAccessLost(err);
    } finally {
      setCreatingFolder(false);
    }
  };

  const handleRenameSubmit = async () => {
    if (!renameTarget || !renameValue.trim()) return;
    setRenaming(true);
    try {
      if (renameTarget.type === "FOLDER") {
        await renameSharedSubfolder(renameTarget.id, renameValue.trim(), renameTarget.lockVersion);
      } else {
        await renameSharedFile(renameTarget.id, renameValue.trim(), renameTarget.lockVersion);
      }
      toast.success(`Renamed to "${renameValue.trim()}"`);
      setRenameTarget(null);
      setRenameValue("");
      await queryClient.invalidateQueries({ queryKey: SHARED_WITH_ME_KEY(userId) });
    } catch (err) {
      handleAccessLost(err);
    } finally {
      setRenaming(false);
    }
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
    <div
      className={cn(
        "mx-auto w-full max-w-6xl space-y-5 rounded-2xl transition-colors",
        isDraggingOver && canEditCurrentFolder && "ring-2 ring-primary/60 bg-primary/5"
      )}
      onDragOver={(e) => {
        if (!canEditCurrentFolder) return;
        e.preventDefault();
        if (!isDraggingOver) setIsDraggingOver(true);
      }}
      onDragLeave={() => setIsDraggingOver(false)}
      onDrop={handleDropOnFolder}
    >
      <input
        ref={uploadInputRef}
        type="file"
        multiple
        accept={ACCEPT_ATTRIBUTE}
        onChange={handleFileInputPicked}
        className="hidden"
      />
      <input
        ref={folderInputRef}
        type="file"
        multiple
        {...({ webkitdirectory: "", directory: "" } as Record<string, string>)}
        onChange={(e) => void handleFolderInputPicked(e)}
        className="hidden"
      />
      <input
        ref={versionInputRef}
        type="file"
        accept={ACCEPT_ATTRIBUTE}
        onChange={handleVersionInputPicked}
        className="hidden"
      />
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
              <Badge variant={permissionBadgeVariant(folderQuery.data.effectivePermission)} className="text-[10px]">
                {permissionLabel(folderQuery.data.effectivePermission)}
              </Badge>
              {folderQuery.data.canRenameCurrentFolder && (
                <Button
                  type="button"
                  variant="ghost"
                  size="sm"
                  className="h-6 px-2 text-[11px] text-muted-foreground hover:text-foreground"
                  onClick={() => {
                    setRenameTarget({
                      type: "FOLDER",
                      id: folderQuery.data!.folderId,
                      currentName: folderQuery.data!.displayName,
                    });
                    setRenameValue(folderQuery.data!.displayName);
                  }}
                >
                  <Pencil className="mr-1 h-3 w-3" />
                  Rename folder
                </Button>
              )}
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

        <div className="flex flex-wrap items-center gap-2 self-start">
          {canEditCurrentFolder && (
            <>
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => setNewFolderOpen(true)}
              >
                <FolderPlus className="h-3.5 w-3.5" />
                New folder
              </Button>
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={() => folderInputRef.current?.click()}
              >
                <FolderOpen className="h-3.5 w-3.5" />
                Upload folder
              </Button>
              <Button
                type="button"
                size="sm"
                onClick={() => uploadInputRef.current?.click()}
              >
                <Upload className="h-3.5 w-3.5" />
                Upload files
              </Button>
            </>
          )}
          <div className="flex items-center gap-1 rounded-lg border border-border bg-card p-0.5">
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
            When another OBSTRIX user grants you Viewer, Downloader, or Editor access, it will
            appear right here without using your storage quota.
          </p>
        </div>
      ) : folderId && folderQuery.data && folderQuery.data.items.length === 0 ? (
        <div className="flex flex-col items-center justify-center rounded-2xl border border-dashed border-border bg-card/50 px-6 py-14 text-center">
          <FolderOpen className="mb-2 h-8 w-8 text-muted-foreground" strokeWidth={1.5} />
          <p className="text-sm font-medium text-foreground">This shared folder is empty.</p>
          {canEditCurrentFolder && (
            <p className="mt-1 text-xs text-muted-foreground">
              Drag and drop files here, or click &ldquo;Upload files&rdquo; or &ldquo;New folder&rdquo;.
            </p>
          )}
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
                          variant={permissionBadgeVariant(item.permission)}
                          className="text-[10px]"
                        >
                          {permissionLabel(item.permission)}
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
                          {item.itemType === "FILE" && canPermDownload(item.permission) && (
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
                          <span className="flex flex-col">
                            <span className="truncate max-w-[260px] sm:max-w-[360px]">
                              {entry.displayName}
                            </span>
                            {entry.contributorEmail && (
                              <span className="text-[10px] font-normal text-muted-foreground truncate max-w-[260px]">
                                Uploaded by {entry.contributorEmail}
                              </span>
                            )}
                          </span>
                        </button>
                      </td>
                      <td className="px-3 py-3">
                        <Badge
                          variant={permissionBadgeVariant(entry.permission)}
                          className="text-[10px]"
                        >
                          {permissionLabel(entry.permission)}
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
                          {entry.entryType === "FILE" && canPermDownload(entry.permission) && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              disabled={busyId === entry.id}
                              aria-label={`Download ${entry.displayName}`}
                              onClick={() => void handleDownload(entry.id, entry.displayName)}
                            >
                              {busyId === entry.id ? (
                                <Loader2 className="h-3.5 w-3.5 animate-spin" />
                              ) : (
                                <Download className="h-3.5 w-3.5" />
                              )}
                            </Button>
                          )}
                          {entry.entryType === "FILE" && entry.permission === "EDITOR" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              title="Upload new version"
                              aria-label={`Upload new version of ${entry.displayName}`}
                              onClick={() => {
                                setVersionTarget({
                                  fileId: entry.id,
                                  displayName: entry.displayName,
                                  lockVersion: entry.lockVersion,
                                });
                                versionInputRef.current?.click();
                              }}
                            >
                              <Upload className="h-3.5 w-3.5" />
                            </Button>
                          )}
                          {canEditCurrentFolder && entry.permission === "EDITOR" && (
                            <Button
                              type="button"
                              variant="ghost"
                              size="icon-sm"
                              title="Rename"
                              aria-label={`Rename ${entry.displayName}`}
                              onClick={() => {
                                setRenameTarget({
                                  type: entry.entryType,
                                  id: entry.id,
                                  currentName: entry.displayName,
                                  lockVersion: entry.lockVersion,
                                });
                                setRenameValue(entry.displayName);
                              }}
                            >
                              <Pencil className="h-3.5 w-3.5" />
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
                      variant={permissionBadgeVariant(item.permission)}
                      className="text-[10px]"
                    >
                      {permissionLabel(item.permission)}
                    </Badge>
                    <div className="flex items-center gap-0.5">
                      {item.itemType === "FILE" && canPermDownload(item.permission) && (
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
                      variant={permissionBadgeVariant(entry.permission)}
                      className="text-[10px]"
                    >
                      {permissionLabel(entry.permission)}
                    </Badge>
                    {entry.entryType === "FILE" && canPermDownload(entry.permission) && (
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
                  {infoTarget.permission === "EDITOR"
                    ? "Editor (view, preview, download, upload, create folders & rename)"
                    : infoTarget.permission === "DOWNLOADER"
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

      {/* Create Subfolder Dialog (Editor) */}
      <Dialog open={newFolderOpen} onOpenChange={(o) => !o && setNewFolderOpen(false)}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>New subfolder</DialogTitle>
            <DialogDescription>
              Create a subfolder inside this shared directory.
            </DialogDescription>
          </DialogHeader>
          <input
            type="text"
            autoFocus
            maxLength={120}
            value={newFolderName}
            onChange={(e) => setNewFolderName(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleCreateSubfolder();
            }}
            placeholder="Folder name"
            aria-label="New subfolder name"
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          />
          <DialogFooter>
            <Button variant="outline" size="sm" onClick={() => setNewFolderOpen(false)}>
              Cancel
            </Button>
            <Button
              size="sm"
              disabled={creatingFolder || !newFolderName.trim()}
              onClick={() => void handleCreateSubfolder()}
            >
              {creatingFolder && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Create
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>

      {/* Rename Dialog (Editor) */}
      <Dialog open={Boolean(renameTarget)} onOpenChange={(o) => !o && setRenameTarget(null)}>
        <DialogContent className="sm:max-w-sm">
          <DialogHeader>
            <DialogTitle>Rename {renameTarget?.type === "FOLDER" ? "folder" : "file"}</DialogTitle>
            <DialogDescription>
              Enter a new name for &ldquo;{renameTarget?.currentName}&rdquo;.
            </DialogDescription>
          </DialogHeader>
          <input
            type="text"
            autoFocus
            maxLength={255}
            value={renameValue}
            onChange={(e) => setRenameValue(e.target.value)}
            onKeyDown={(e) => {
              if (e.key === "Enter") void handleRenameSubmit();
            }}
            aria-label="New item name"
            className="h-9 w-full rounded-lg border border-input bg-background px-3 text-sm text-foreground focus:outline-none focus:ring-2 focus:ring-ring"
          />
          <DialogFooter>
            <Button variant="outline" size="sm" onClick={() => setRenameTarget(null)}>
              Cancel
            </Button>
            <Button
              size="sm"
              disabled={renaming || !renameValue.trim()}
              onClick={() => void handleRenameSubmit()}
            >
              {renaming && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Save
            </Button>
          </DialogFooter>
        </DialogContent>
      </Dialog>
    </div>
  );
}
