export const MAX_SIMPLE_UPLOAD_BYTES = 100 * 1024 * 1024; // 100 MiB
export const MAX_MULTIPART_UPLOAD_BYTES = 1024 * 1024 * 1024; // 1 GiB
export const DEFAULT_MULTIPART_PART_SIZE_BYTES = 8 * 1024 * 1024; // 8 MiB
export const SIXTEEN_MIB_PART_SIZE_BYTES = 16 * 1024 * 1024; // 16 MiB
export const THIRTY_TWO_MIB_PART_SIZE_BYTES = 32 * 1024 * 1024; // 32 MiB
export const MAX_PARALLEL_PARTS = 4; // Adaptive desktop default (2–6 bounded; benchmarked peak vs 2 and 6)
export const MAX_PARALLEL_PARTS_MOBILE = 2; // Constrained/mobile start (2–4 bounded)
export const MAX_CONCURRENT_UPLOADS = 3;

export function isConstrainedUploadDevice(): boolean {
  if (typeof navigator === "undefined") return false;
  const nav = navigator as Navigator & {
    deviceMemory?: number;
    connection?: { saveData?: boolean; effectiveType?: string };
  };
  if (nav.connection?.saveData) return true;
  if (nav.connection?.effectiveType && /2g|slow-2g/.test(nav.connection.effectiveType)) return true;
  if (typeof nav.deviceMemory === "number" && nav.deviceMemory <= 2) return true;
  if (typeof window !== "undefined" && typeof window.matchMedia === "function") {
    if (window.matchMedia("(max-width: 767px)").matches && window.matchMedia("(pointer: coarse)").matches) {
      return true;
    }
  }
  return false;
}

/**
 * Picks an optimal multipart chunk size (8 / 16 / 32 MiB) within S3 and backend limits
 * while preserving smaller retry units and lower memory pressure on constrained/mobile devices.
 */
export function selectOptimalPartSizeBytes(fileSizeBytes: number, constrained = isConstrainedUploadDevice()): number {
  if (constrained) {
    return fileSizeBytes > 256 * 1024 * 1024
      ? SIXTEEN_MIB_PART_SIZE_BYTES
      : DEFAULT_MULTIPART_PART_SIZE_BYTES;
  }
  if (fileSizeBytes > 256 * 1024 * 1024) {
    return THIRTY_TWO_MIB_PART_SIZE_BYTES;
  }
  if (fileSizeBytes > 64 * 1024 * 1024) {
    return SIXTEEN_MIB_PART_SIZE_BYTES;
  }
  return DEFAULT_MULTIPART_PART_SIZE_BYTES;
}

export const ALLOWED_EXTENSIONS = [
  "pdf",
  "txt",
  "csv",
  "png",
  "jpg",
  "jpeg",
  "webp",
  "docx",
  "xlsx",
  "pptx",
  "mp4",
] as const;

export const ACCEPT_ATTRIBUTE = ALLOWED_EXTENSIONS.map((ext) => `.${ext}`).join(",");

export type SortOptionValue =
  | "updatedAt,desc"
  | "updatedAt,asc"
  | "createdAt,desc"
  | "createdAt,asc"
  | "displayName,asc"
  | "displayName,desc"
  | "sizeBytes,desc"
  | "sizeBytes,asc";

export const SORT_OPTIONS: { value: SortOptionValue; label: string }[] = [
  { value: "updatedAt,desc", label: "Last modified (newest)" },
  { value: "updatedAt,asc", label: "Last modified (oldest)" },
  { value: "displayName,asc", label: "Name (A–Z)" },
  { value: "displayName,desc", label: "Name (Z–A)" },
  { value: "sizeBytes,desc", label: "Size (largest)" },
  { value: "sizeBytes,asc", label: "Size (smallest)" },
  { value: "createdAt,desc", label: "Created (newest)" },
  { value: "createdAt,asc", label: "Created (oldest)" },
];
