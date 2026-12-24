import {
  File,
  FileArchive,
  FileAudio,
  FileCode2,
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
 * Crisp custom SVG folder icon tailored to OBSTRIX Deep Blue / Zinc & Turquoise identity.
 */
export function FolderIconSvg({
  className = "h-8 w-8",
  open = false,
}: {
  className?: string;
  open?: boolean;
}) {
  return (
    <svg
      xmlns="http://www.w3.org/2000/svg"
      viewBox="0 0 36 30"
      fill="none"
      aria-hidden="true"
      className={cn("shrink-0", className)}
    >
      {/* Back tab */}
      <path
        d="M2 6C2 3.791 3.791 2 6 2H13.172C14.233 2 15.25 2.421 16 3.172L18.5 5.672C18.875 6.047 19.383 6.258 19.914 6.258H30C32.209 6.258 34 8.049 34 10.258V24C34 26.209 32.209 28 30 28H6C3.791 28 2 26.209 2 24V6Z"
        className="fill-brand-navy/85 dark:fill-[#3F3F46]"
      />
      {/* Front folder flap */}
      {open ? (
        <path
          d="M2 12.5C2 10.843 3.343 9.5 5 9.5H31C32.657 9.5 34 10.843 34 12.5L32.4 24.4C32.15 26.45 30.4 28 28.33 28H7.67C5.6 28 3.85 26.45 3.6 24.4L2 12.5Z"
          className="fill-brand-turquoise"
        />
      ) : (
        <rect
          x="2"
          y="9.5"
          width="32"
          height="18.5"
          rx="3.8"
          className="fill-brand-turquoise/90 dark:fill-brand-turquoise"
        />
      )}
      <path
        d="M5.5 13H15.5"
        stroke="white"
        strokeOpacity="0.4"
        strokeWidth="1.4"
        strokeLinecap="round"
      />
    </svg>
  );
}

/**
 * Category-coded file type icon badges with neutral Zinc dark-mode surfaces.
 */
export function FileTypeIcon({
  filename,
  contentType,
  className,
  containerClassName,
}: FileTypeIconProps) {
  const ext = getFileExtension(filename);

  let Icon = File;
  let tone = "bg-muted text-muted-foreground border-border";

  if (ext === "pdf" || contentType === "application/pdf") {
    Icon = FileText;
    tone = "bg-brand-coral/12 text-brand-coral-deep border-brand-coral/20";
  } else if (
    ["doc", "docx", "txt", "md", "rtf"].includes(ext) ||
    contentType === "text/plain" ||
    contentType?.includes("wordprocessing")
  ) {
    Icon = FileText;
    tone = "bg-brand-navy/10 text-brand-navy dark:bg-[#27272A] dark:text-[#D4D4D8] border-brand-navy/15 dark:border-[#3F3F46]";
  } else if (
    ["csv", "xlsx", "xls"].includes(ext) ||
    contentType?.includes("csv") ||
    contentType?.includes("spreadsheet")
  ) {
    Icon = FileSpreadsheet;
    tone = "bg-emerald-600/10 text-emerald-700 dark:bg-emerald-400/12 dark:text-emerald-300 border-emerald-600/20";
  } else if (ext === "pptx" || contentType?.includes("presentation")) {
    Icon = Presentation;
    tone = "bg-amber-500/12 text-amber-800 dark:bg-amber-400/12 dark:text-amber-300 border-amber-500/25";
  } else if (["png", "jpg", "jpeg", "webp", "svg", "gif"].includes(ext) || contentType?.startsWith("image/")) {
    Icon = FileImage;
    tone = "bg-brand-turquoise/14 text-brand-turquoise-deep border-brand-turquoise/25";
  } else if (["mp4", "mov", "webm"].includes(ext) || contentType?.startsWith("video/")) {
    Icon = FileVideo;
    tone = "bg-brand-navy/12 text-brand-navy dark:bg-[#27272A] dark:text-[#D4D4D8] border-brand-navy/20 dark:border-[#3F3F46]";
  } else if (["mp3", "wav", "ogg", "m4a"].includes(ext) || contentType?.startsWith("audio/")) {
    Icon = FileAudio;
    tone = "bg-brand-turquoise/12 text-brand-turquoise-deep border-brand-turquoise/20";
  } else if (["zip", "tar", "gz", "7z"].includes(ext) || contentType?.includes("zip")) {
    Icon = FileArchive;
    tone = "bg-muted text-foreground border-border-strong";
  } else if (["json", "xml", "yaml", "yml", "js", "ts", "html", "css"].includes(ext)) {
    Icon = FileCode2;
    tone = "bg-brand-navy/10 text-brand-navy dark:bg-[#27272A] dark:text-[#D4D4D8] border-brand-navy/15 dark:border-[#3F3F46]";
  }

  return (
    <span
      className={cn(
        "inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-lg border",
        tone,
        containerClassName
      )}
    >
      <Icon className={cn("h-4 w-4", className)} strokeWidth={1.75} aria-hidden="true" />
    </span>
  );
}
