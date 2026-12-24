import { Download, FileQuestion } from "lucide-react";
import { Button } from "@/components/ui/button";
import { formatBytes } from "@/lib/format";

interface UnsupportedPreviewProps {
  filename: string;
  contentType: string;
  sizeBytes: number;
  reason?: string;
  onDownload: () => void;
}

export function UnsupportedPreview({
  filename,
  contentType,
  sizeBytes,
  reason,
  onDownload,
}: UnsupportedPreviewProps) {
  const isPptx = filename.toLowerCase().endsWith(".pptx");
  return (
    <div className="flex h-full w-full items-center justify-center p-6">
      <div className="max-w-md rounded-2xl border border-zinc-800 bg-zinc-900 p-8 text-center text-zinc-200 shadow-2xl">
        <div className="mx-auto mb-4 flex h-14 w-14 items-center justify-center rounded-2xl border border-zinc-700/80 bg-zinc-800">
          <FileQuestion className="h-7 w-7 text-[#3FC1C9]" />
        </div>
        <h3 className="truncate text-base font-semibold text-white">{filename}</h3>
        <p className="mt-2 text-xs leading-relaxed text-zinc-400">
          {reason ??
            (isPptx
              ? "Safe client-side slide rendering is not available for PowerPoint (.pptx) presentations without external conversion services. Download the file to open it locally."
              : "Inline preview is not available for this file format to keep your workspace secure.")}
        </p>
        <div className="mt-4 flex items-center justify-center gap-3 font-mono text-[11px] text-zinc-500 tabular-nums">
          <span>{contentType || "unknown"}</span>
          <span>•</span>
          <span>{formatBytes(sizeBytes)}</span>
        </div>
        <Button
          type="button"
          className="mt-6 bg-[#3FC1C9] text-zinc-950 hover:bg-[#56d2da]"
          onClick={onDownload}
        >
          <Download className="mr-1.5 h-4 w-4" />
          Download file
        </Button>
      </div>
    </div>
  );
}
