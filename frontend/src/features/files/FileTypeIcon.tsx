import {
  File,
  FileImage,
  FileSpreadsheet,
  FileText,
  FileVideo,
  Presentation,
} from "lucide-react";
import { getFileExtension } from "@/lib/format";
import { cn } from "@/lib/utils";

interface FileTypeIconProps {
  filename: string;
  contentType?: string;
  className?: string;
  containerClassName?: string;
}

/**
 * Restrained burgundy/rose/charcoal file-type icons matching OBSTRIX's brand system.
 */
export function FileTypeIcon({
  filename,
  contentType,
  className,
  containerClassName,
}: FileTypeIconProps) {
  const ext = getFileExtension(filename);

  let Icon = File;
  let accent = false;

  if (ext === "pdf" || contentType === "application/pdf") {
    Icon = FileText;
    accent = true;
  } else if (ext === "txt" || contentType === "text/plain" || ext === "docx" || contentType?.includes("wordprocessing")) {
    Icon = FileText;
  } else if (ext === "csv" || ext === "xlsx" || contentType?.includes("csv") || contentType?.includes("spreadsheet")) {
    Icon = FileSpreadsheet;
    accent = true;
  } else if (ext === "pptx" || contentType?.includes("presentation")) {
    Icon = Presentation;
  } else if (["png", "jpg", "jpeg", "webp"].includes(ext) || contentType?.startsWith("image/")) {
    Icon = FileImage;
    accent = true;
  } else if (ext === "mp4" || contentType?.startsWith("video/")) {
    Icon = FileVideo;
  }

  return (
    <span
      className={cn(
        "inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border",
        accent
          ? "bg-accent text-accent-foreground border-primary/20"
          : "bg-muted text-muted-foreground border-border",
        containerClassName
      )}
    >
      <Icon className={cn("h-4 w-4", className)} strokeWidth={1.75} aria-hidden="true" />
    </span>
  );
}
