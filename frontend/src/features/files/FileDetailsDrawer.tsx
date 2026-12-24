import { useQuery } from "@tanstack/react-query";
import { Copy, Download, Eye, History, Link2, Pencil, Trash2 } from "lucide-react";
import { useFilePreview } from "@/features/preview/FilePreviewContext";
import { toast } from "sonner";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Sheet, SheetContent, SheetDescription, SheetTitle } from "@/components/ui/sheet";
import { Skeleton } from "@/components/ui/skeleton";
import type { ShareTarget } from "@/features/shares/ShareDialog";
import { formatBytes, formatDateTime } from "@/lib/format";
import { fetchFileMetadata } from "./api";
import { FileTypeIcon } from "./FileTypeIcon";
import type { FileListItem } from "./types";

interface FileDetailsDrawerProps {
  file: FileListItem | null;
  open: boolean;
  onOpenChange: (open: boolean) => void;
  onDownload: (file: FileListItem) => void;
  onRequestVersions: (file: FileListItem) => void;
  onRequestShare: (target: ShareTarget) => void;
  onRequestRename: (file: FileListItem, etag?: string) => void;
  onRequestDelete: (file: FileListItem, etag?: string) => void;
}

export function FileDetailsDrawer({
  file,
  open,
  onOpenChange,
  onDownload,
  onRequestVersions,
  onRequestShare,
  onRequestRename,
  onRequestDelete,
}: FileDetailsDrawerProps) {
  const { openPreview } = useFilePreview();
  const { data, isLoading, isError, refetch } = useQuery({
    queryKey: ["files", "detail", file?.fileId],
    queryFn: () => fetchFileMetadata(file!.fileId, { recordAccess: true }),
    enabled: open && Boolean(file?.fileId),
  });

  const copyValue = async (label: string, value: string) => {
    try {
      await navigator.clipboard.writeText(value);
      toast.success(`${label} copied`);
    } catch {
      toast.error(`Could not copy ${label.toLowerCase()}`);
    }
  };

  return (
    <Sheet open={open} onOpenChange={onOpenChange}>
      <SheetContent side="right" className="p-0">
        <div className="border-b border-border px-6 py-5 pr-12">
          <div className="flex items-start gap-3">
            {file && <FileTypeIcon filename={file.displayName} contentType={file.contentType} />}
            <div className="min-w-0">
              <SheetTitle className="truncate text-base font-semibold text-foreground">
                {file?.displayName ?? "File details"}
              </SheetTitle>
              <SheetDescription className="text-xs text-muted-foreground mt-0.5">
                Verified file metadata &amp; integrity details
              </SheetDescription>
            </div>
          </div>
        </div>

        <div className="flex-1 overflow-y-auto px-6 py-5">
          {isLoading && (
            <div className="space-y-4">
              {Array.from({ length: 6 }).map((_, i) => (
                <div key={i} className="space-y-1.5">
                  <Skeleton className="h-3 w-20" />
                  <Skeleton className="h-4 w-full" />
                </div>
              ))}
            </div>
          )}

          {isError && (
            <div className="rounded-lg border border-destructive/30 bg-destructive/10 p-4 text-sm text-destructive">
              <p>Could not load file metadata.</p>
              <Button variant="outline" size="sm" className="mt-3" onClick={() => void refetch()}>
                Retry
              </Button>
            </div>
          )}

          {data && (
            <div className="space-y-5">
              <div className="flex items-center gap-2">
                <Badge variant="success">{data.metadata.fileState}</Badge>
                <Badge variant="secondary">v{data.metadata.versionNumber}</Badge>
                {data.etag && (
                  <Badge variant="outline" className="font-mono text-[11px]">
                    ETag {data.etag}
                  </Badge>
                )}
              </div>

              <dl className="divide-y divide-border rounded-xl border border-border bg-background/50">
                <DetailRow label="File size" value={formatBytes(data.metadata.sizeBytes)} mono />
                <DetailRow label="Exact bytes" value={data.metadata.sizeBytes.toLocaleString()} mono />
                <DetailRow label="MIME type" value={data.metadata.contentType} mono />
                <DetailRow label="Versions retained" value={String(data.metadata.versionCount)} />
                <DetailRow label="Created" value={formatDateTime(data.metadata.createdAt)} />
                <DetailRow label="Last modified" value={formatDateTime(data.metadata.updatedAt)} />
                <div className="px-4 py-3 space-y-1.5">
                  <dt className="flex items-center justify-between text-xs font-medium text-muted-foreground">
                    <span>SHA-256 checksum</span>
                    <button
                      type="button"
                      onClick={() => void copyValue("SHA-256", data.metadata.sha256)}
                      className="inline-flex items-center gap-1 text-primary hover:underline cursor-pointer"
                    >
                      <Copy className="h-3 w-3" />
                      Copy
                    </button>
                  </dt>
                  <dd className="break-all font-mono text-[11px] leading-relaxed text-foreground">
                    {data.metadata.sha256}
                  </dd>
                </div>
                <div className="px-4 py-3 space-y-1">
                  <dt className="flex items-center justify-between text-xs font-medium text-muted-foreground">
                    <span>File ID</span>
                    <button
                      type="button"
                      onClick={() => void copyValue("File ID", data.metadata.fileId)}
                      className="inline-flex items-center gap-1 text-primary hover:underline cursor-pointer"
                    >
                      <Copy className="h-3 w-3" />
                      Copy
                    </button>
                  </dt>
                  <dd className="break-all font-mono text-[11px] text-muted-foreground">
                    {data.metadata.fileId}
                  </dd>
                </div>
              </dl>
            </div>
          )}
        </div>

        {file && (
          <div className="border-t border-border px-6 py-4 space-y-2">
            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                className="flex-1"
                onClick={() =>
                  openPreview([
                    {
                      id: file.fileId,
                      displayName: file.displayName,
                      contentType: data?.metadata.contentType ?? file.contentType,
                      sizeBytes: data?.metadata.sizeBytes ?? file.sizeBytes,
                      updatedAt: data?.metadata.updatedAt ?? file.updatedAt,
                      sha256: data?.metadata.sha256,
                      versionId: data?.metadata.versionId,
                      versionNumber: data?.metadata.versionNumber,
                      source: "cloud",
                    },
                  ])
                }
              >
                <Eye className="h-4 w-4" />
                Preview
              </Button>
              <Button className="flex-1" onClick={() => onDownload(file)}>
                <Download className="h-4 w-4" />
                Download
              </Button>
              <Button
                variant="outline"
                size="icon"
                aria-label="Share file"
                onClick={() =>
                  onRequestShare({
                    fileId: file.fileId,
                    displayName: file.displayName,
                    versionId: data?.metadata.versionId,
                    versionNumber: data?.metadata.versionNumber,
                  })
                }
              >
                <Link2 className="h-4 w-4" />
              </Button>
            </div>
            <div className="flex items-center gap-2">
              <Button
                variant="outline"
                className="flex-1"
                onClick={() => onRequestVersions(file)}
              >
                <History className="h-4 w-4" />
                Version history
              </Button>
              <Button
                variant="outline"
                onClick={() => onRequestRename(file, data?.etag)}
              >
                <Pencil className="h-4 w-4" />
                Rename
              </Button>
              <Button
                variant="outline"
                size="icon"
                aria-label="Move to Recycle Bin"
                className="text-destructive hover:bg-destructive/10 hover:text-destructive"
                onClick={() => onRequestDelete(file, data?.etag)}
              >
                <Trash2 className="h-4 w-4" />
              </Button>
            </div>
          </div>
        )}
      </SheetContent>
    </Sheet>
  );
}

function DetailRow({ label, value, mono = false }: { label: string; value: string; mono?: boolean }) {
  return (
    <div className="flex items-center justify-between gap-4 px-4 py-2.5">
      <dt className="text-xs font-medium text-muted-foreground shrink-0">{label}</dt>
      <dd className={`text-xs text-foreground text-right truncate ${mono ? "font-mono tabular-nums" : ""}`}>
        {value}
      </dd>
    </div>
  );
}
