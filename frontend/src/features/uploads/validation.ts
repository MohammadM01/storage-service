import { ALLOWED_EXTENSIONS, MAX_MULTIPART_UPLOAD_BYTES } from "@/lib/constants";
import { getFileExtension } from "@/lib/format";

const ALLOWED_SET = new Set<string>(ALLOWED_EXTENSIONS);

export function validateUploadFile(file: File): string | null {
  if (file.size <= 0) {
    return "Empty files (0 bytes) cannot be uploaded.";
  }
  if (file.size > MAX_MULTIPART_UPLOAD_BYTES) {
    return "File exceeds the maximum upload limit (1 GiB).";
  }
  if (
    !file.name ||
    file.name.includes("/") ||
    file.name.includes("\\") ||
    file.name.includes("..")
  ) {
    return "Filename contains unsupported path characters.";
  }
  const ext = getFileExtension(file.name);
  if (!ALLOWED_SET.has(ext)) {
    return `File type ".${ext || "unknown"}" is not supported.`;
  }
  return null;
}
