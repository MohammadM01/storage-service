export const MAX_SIMPLE_UPLOAD_BYTES = 100 * 1024 * 1024; // 100 MiB
export const MAX_MULTIPART_UPLOAD_BYTES = 1024 * 1024 * 1024; // 1 GiB
export const DEFAULT_MULTIPART_PART_SIZE_BYTES = 8 * 1024 * 1024; // 8 MiB
export const MAX_PARALLEL_PARTS = 2;
export const MAX_CONCURRENT_UPLOADS = 3;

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
