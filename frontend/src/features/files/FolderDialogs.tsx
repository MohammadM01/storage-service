import { useState, type FormEvent } from "react";
import { useQuery } from "@tanstack/react-query";
import { Folder, Loader2, Trash2 } from "lucide-react";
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
import { Label } from "@/components/ui/label";
import { Skeleton } from "@/components/ui/skeleton";
import { toApiClientError } from "@/lib/errors";
import { formatBytes, formatDateTime } from "@/lib/format";
import { fetchFolderProperties, FOLDERS_QUERY_KEY } from "./foldersApi";

export function CreateFolderDialog({
  open,
  onOpenChange,
  onSubmit,
  busy,
  error,
}: {
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onSubmit: (name: string) => Promise<void>;
  busy: boolean;
  error: string | null;
}) {
  const [name, setName] = useState("");
  const handleOpenChange = (next: boolean) => {
    if (!busy) {
      if (next) setName("");
      onOpenChange(next);
    }
  };

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!name.trim()) return;
    await onSubmit(name.trim());
  };

  return (
    <Dialog open={open} onOpenChange={handleOpenChange}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Folder className="h-4.5 w-4.5 text-primary" />
            New folder
          </DialogTitle>
          <DialogDescription>Create a folder inside the current directory.</DialogDescription>
        </DialogHeader>
        <form onSubmit={(e) => void handleSubmit(e)} className="space-y-4">
          {error && (
            <div role="alert" className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive">
              {error}
            </div>
          )}
          <div className="space-y-1.5">
            <Label htmlFor="new-folder-name">Folder name</Label>
            <Input
              id="new-folder-name"
              placeholder="Documents"
              value={name}
              onChange={(e) => setName(e.target.value)}
              maxLength={255}
              autoFocus
              disabled={busy}
              required
            />
          </div>
          <DialogFooter className="gap-2 sm:gap-0">
            <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>
              Cancel
            </Button>
            <Button type="submit" disabled={busy || !name.trim()}>
              {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Create folder
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

export function RenameFolderDialog({
  open,
  initialName,
  onOpenChange,
  onSubmit,
  busy,
  error,
}: {
  open: boolean;
  initialName: string;
  onOpenChange: (open: boolean) => void;
  onSubmit: (name: string) => Promise<void>;
  busy: boolean;
  error: string | null;
}) {
  const [name, setName] = useState(initialName);
  const [prevOpen, setPrevOpen] = useState(open);
  const [prevInitial, setPrevInitial] = useState(initialName);
  if (open !== prevOpen || initialName !== prevInitial) {
    setPrevOpen(open);
    setPrevInitial(initialName);
    if (open) setName(initialName);
  }

  const handleSubmit = async (e: FormEvent) => {
    e.preventDefault();
    if (!name.trim()) return;
    await onSubmit(name.trim());
  };

  return (
    <Dialog open={open} onOpenChange={(next) => !busy && onOpenChange(next)}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle>Rename folder</DialogTitle>
          <DialogDescription>Enter a new name for this folder.</DialogDescription>
        </DialogHeader>
        <form onSubmit={(e) => void handleSubmit(e)} className="space-y-4">
          {error && (
            <div role="alert" className="rounded-lg border border-destructive/30 bg-destructive/10 px-3 py-2 text-xs text-destructive">
              {error}
            </div>
          )}
          <div className="space-y-1.5">
            <Label htmlFor="rename-folder-name">Folder name</Label>
            <Input
              id="rename-folder-name"
              value={name}
              onChange={(e) => setName(e.target.value)}
              maxLength={255}
              autoFocus
              disabled={busy}
              required
            />
          </div>
          <DialogFooter className="gap-2 sm:gap-0">
            <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>
              Cancel
            </Button>
            <Button type="submit" disabled={busy || !name.trim()}>
              {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
              Save name
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

export function FolderPropertiesDialog({
  folderId,
  open,
  onOpenChange,
}: {
  folderId: string | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
}) {
  const { data, isLoading, isError, error } = useQuery({
    queryKey: [...FOLDERS_QUERY_KEY, "properties", folderId],
    queryFn: () => fetchFolderProperties(folderId!),
    enabled: open && Boolean(folderId),
    staleTime: 10_000,
    refetchOnReconnect: false,
  });

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2">
            <Folder className="h-4.5 w-4.5 text-primary" />
            Folder properties
          </DialogTitle>
          <DialogDescription>Recursive counts and active logical file size.</DialogDescription>
        </DialogHeader>
        {isLoading ? (
          <div className="space-y-2 py-2">
            <Skeleton className="h-5 w-48" />
            <Skeleton className="h-24 w-full" />
          </div>
        ) : isError || !data ? (
          <p className="text-sm text-destructive py-2">{toApiClientError(error).message}</p>
        ) : (
          <dl className="grid grid-cols-2 gap-x-4 gap-y-2.5 text-xs py-1">
            <dt className="text-muted-foreground">Name</dt>
            <dd className="font-medium text-foreground truncate">{data.displayName}</dd>
            <dt className="text-muted-foreground">Location</dt>
            <dd className="font-medium text-foreground truncate">{data.parentLocation}</dd>
            <dt className="text-muted-foreground">Immediate items</dt>
            <dd className="font-mono tabular-nums text-foreground">
              {data.immediateSubfolderCount} folders, {data.immediateFileCount} files
            </dd>
            <dt className="text-muted-foreground">All nested items</dt>
            <dd className="font-mono tabular-nums text-foreground">
              {data.recursiveSubfolderCount} folders, {data.recursiveFileCount} files
            </dd>
            <dt className="text-muted-foreground">Logical active size</dt>
            <dd className="font-mono tabular-nums font-semibold text-foreground">
              {formatBytes(data.totalActiveSizeBytes)}
            </dd>
            <dt className="text-muted-foreground">Created</dt>
            <dd className="font-mono tabular-nums text-muted-foreground">{formatDateTime(data.createdAt)}</dd>
            <dt className="text-muted-foreground">Modified</dt>
            <dd className="font-mono tabular-nums text-muted-foreground">{formatDateTime(data.updatedAt)}</dd>
          </dl>
        )}
        <DialogFooter>
          <Button variant="outline" size="sm" onClick={() => onOpenChange(false)}>
            Close
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function DeleteFolderDialog({
  folderId,
  folderName,
  open,
  onOpenChange,
  onConfirm,
  busy,
}: {
  folderId: string | null;
  folderName: string;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onConfirm: () => Promise<void>;
  busy: boolean;
}) {
  const { data } = useQuery({
    queryKey: [...FOLDERS_QUERY_KEY, "properties", folderId],
    queryFn: () => fetchFolderProperties(folderId!),
    enabled: open && Boolean(folderId) && !busy,
    staleTime: 30_000,
    refetchOnReconnect: false,
  });

  return (
    <Dialog open={open} onOpenChange={(next) => !busy && onOpenChange(next)}>
      <DialogContent className="sm:max-w-md">
        <DialogHeader>
          <DialogTitle className="flex items-center gap-2 text-destructive">
            <Trash2 className="h-4.5 w-4.5" />
            Move folder to recycle bin?
          </DialogTitle>
          <DialogDescription>
            <strong>&quot;{folderName}&quot;</strong> and all of its active contents will be hidden
            and any active sharing links will be revoked immediately. You can restore it within 7 days.
          </DialogDescription>
        </DialogHeader>
        {data && (
          <div className="rounded-lg border border-border bg-secondary/50 px-3.5 py-2.5 text-xs text-muted-foreground">
            Affected contents:{" "}
            <strong className="text-foreground">
              {data.recursiveSubfolderCount} subfolder(s), {data.recursiveFileCount} file(s)
            </strong>{" "}
            ({formatBytes(data.totalActiveSizeBytes)}).
          </div>
        )}
        <DialogFooter className="gap-2 sm:gap-0">
          <Button type="button" variant="outline" onClick={() => onOpenChange(false)} disabled={busy}>
            Cancel
          </Button>
          <Button type="button" variant="destructive" onClick={() => void onConfirm()} disabled={busy}>
            {busy && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
            Move to recycle bin
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
