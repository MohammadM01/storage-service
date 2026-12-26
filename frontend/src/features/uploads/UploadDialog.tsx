import { useRef, useState, type ChangeEvent, type DragEvent } from "react";
import { Link, useMatch } from "react-router-dom";
import { AlertTriangle, UploadCloud } from "lucide-react";
import { Button } from "@/components/ui/button";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@/components/ui/dialog";
import { ACCEPT_ATTRIBUTE, ALLOWED_EXTENSIONS } from "@/lib/constants";
import { cn } from "@/lib/utils";
import type { DuplicatePolicy } from "./types";
import { useUploads } from "./UploadContext";

interface UploadDialogProps {
  open: boolean;
  onOpenChange: (open: boolean) => void;
}

export function UploadDialog({ open, onOpenChange }: UploadDialogProps) {
  const { enqueueFiles, uploadsAvailable, uploadUnavailableReason } = useUploads();
  const folderMatch = useMatch("/folders/:folderId");
  const currentFolderId = folderMatch?.params.folderId ?? null;
  const inputRef = useRef<HTMLInputElement>(null);
  const [dragging, setDragging] = useState(false);
  const [duplicatePolicy, setDuplicatePolicy] = useState<DuplicatePolicy>("KEEP_BOTH");

  const handleFiles = (fileList: FileList | null) => {
    if (!uploadsAvailable) return;
    if (!fileList || fileList.length === 0) return;
    enqueueFiles(Array.from(fileList), duplicatePolicy, currentFolderId);
    onOpenChange(false);
  };

  const handleInputChange = (e: ChangeEvent<HTMLInputElement>) => {
    handleFiles(e.target.files);
    e.target.value = "";
  };

  const handleDrop = (e: DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    e.stopPropagation();
    setDragging(false);
    handleFiles(e.dataTransfer.files);
  };

  return (
    <Dialog open={open} onOpenChange={onOpenChange}>
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>Upload files</DialogTitle>
          <DialogDescription>
            Files up to 100 MiB stream directly; larger files up to 1 GiB use resumable 8 MiB multipart chunks (max 3 simultaneous uploads).
          </DialogDescription>
        </DialogHeader>

        {!uploadsAvailable && (
          <div
            role="alert"
            className="flex items-start gap-2.5 rounded-xl border border-warning/40 bg-warning/10 p-3.5 text-xs text-foreground"
          >
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-warning" />
            <div className="min-w-0 space-y-1.5 leading-relaxed">
              <p className="font-semibold">Cloud uploads are currently paused</p>
              <p className="text-muted-foreground">
                {uploadUnavailableReason ??
                  "Malware scanning is unavailable in this deployment. Nothing will be uploaded or quarantined."}
              </p>
              <Link
                to="/demo"
                onClick={() => onOpenChange(false)}
                className="inline-block font-medium text-brand-turquoise-deep hover:underline"
              >
                Try uploading in the local 10 MB /demo workspace →
              </Link>
            </div>
          </div>
        )}

        <div
          onDragOver={(e) => {
            e.preventDefault();
            if (uploadsAvailable) setDragging(true);
          }}
          onDragLeave={() => setDragging(false)}
          onDrop={handleDrop}
          className={cn(
            "flex flex-col items-center justify-center rounded-xl border-2 border-dashed px-6 py-10 text-center transition-colors",
            !uploadsAvailable && "opacity-60 pointer-events-none",
            dragging
              ? "border-primary bg-accent/60"
              : "border-border bg-background/50 hover:border-primary/50"
          )}
        >
          <span className="inline-flex h-12 w-12 items-center justify-center rounded-xl bg-primary/10 text-primary">
            <UploadCloud className="h-6 w-6" />
          </span>
          <p className="mt-4 text-sm font-medium text-foreground">
            Drag and drop files here, or browse from your device
          </p>
          <p className="mt-1.5 text-xs text-muted-foreground max-w-sm leading-relaxed">
            Supported: {ALLOWED_EXTENSIONS.map((ext) => ext.toUpperCase()).join(", ")}
          </p>
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="mt-5"
            onClick={() => inputRef.current?.click()}
          >
            Select files
          </Button>
          <input
            ref={inputRef}
            type="file"
            multiple
            accept={ACCEPT_ATTRIBUTE}
            onChange={handleInputChange}
            className="hidden"
          />
        </div>

        <fieldset className="space-y-2">
          <legend className="text-xs font-medium text-foreground">If a filename already exists</legend>
          <div className="grid grid-cols-1 gap-2 sm:grid-cols-3">
            <label
              className={cn(
                "flex cursor-pointer flex-col rounded-lg border px-3 py-2.5 text-left transition-colors",
                duplicatePolicy === "KEEP_BOTH"
                  ? "border-primary bg-accent/50"
                  : "border-border hover:bg-secondary/60"
              )}
            >
              <span className="flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="radio"
                  name="duplicatePolicy"
                  checked={duplicatePolicy === "KEEP_BOTH"}
                  onChange={() => setDuplicatePolicy("KEEP_BOTH")}
                  className="accent-primary"
                />
                Keep both
              </span>
              <span className="mt-0.5 pl-5 text-[11px] text-muted-foreground">
                Adds a numeric suffix like (1)
              </span>
            </label>

            <label
              className={cn(
                "flex cursor-pointer flex-col rounded-lg border px-3 py-2.5 text-left transition-colors",
                duplicatePolicy === "NEW_VERSION"
                  ? "border-primary bg-accent/50"
                  : "border-border hover:bg-secondary/60"
              )}
            >
              <span className="flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="radio"
                  name="duplicatePolicy"
                  checked={duplicatePolicy === "NEW_VERSION"}
                  onChange={() => setDuplicatePolicy("NEW_VERSION")}
                  className="accent-primary"
                />
                New version
              </span>
              <span className="mt-0.5 pl-5 text-[11px] text-muted-foreground">
                Retains up to 5 versions
              </span>
            </label>

            <label
              className={cn(
                "flex cursor-pointer flex-col rounded-lg border px-3 py-2.5 text-left transition-colors",
                duplicatePolicy === "CANCEL"
                  ? "border-primary bg-accent/50"
                  : "border-border hover:bg-secondary/60"
              )}
            >
              <span className="flex items-center gap-2 text-xs font-medium text-foreground">
                <input
                  type="radio"
                  name="duplicatePolicy"
                  checked={duplicatePolicy === "CANCEL"}
                  onChange={() => setDuplicatePolicy("CANCEL")}
                  className="accent-primary"
                />
                Cancel duplicate
              </span>
              <span className="mt-0.5 pl-5 text-[11px] text-muted-foreground">
                Rejects clashing filename
              </span>
            </label>
          </div>
        </fieldset>
      </DialogContent>
    </Dialog>
  );
}
