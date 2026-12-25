export type SearchFileTypeCategory =
  | "ALL"
  | "FOLDERS"
  | "DOCUMENTS"
  | "PDF"
  | "IMAGES"
  | "VIDEOS"
  | "SPREADSHEETS"
  | "PRESENTATIONS"
  | "TEXT"
  | "OTHER";

export type SearchScopeFilter = "ALL" | "FILES" | "FOLDERS";
export type SearchAccessScope = "MY_FILES" | "SHARED_WITH_ME" | "ALL_ACCESSIBLE";
export type SearchSortField = "RELEVANCE" | "NAME" | "SIZE" | "MODIFIED";
export type SearchSortDirection = "ASC" | "DESC";

export interface SearchBreadcrumb {
  folderId: string;
  displayName: string;
}

export interface SearchFilters {
  fileType?: SearchFileTypeCategory;
  scope?: SearchScopeFilter;
  starredOnly?: boolean;
  recentOnly?: boolean;
  minSizeBytes?: number | null;
  maxSizeBytes?: number | null;
  modifiedFrom?: string | null; // YYYY-MM-DD
  modifiedTo?: string | null; // YYYY-MM-DD
  folderId?: string | null;
  includeSubfolders?: boolean;
  timezone?: string;
}

export interface SearchResultItem {
  id: string;
  itemType: "FILE" | "FOLDER";
  displayName: string;
  contentType: string;
  extension: string;
  fileCategory: string;
  sizeBytes: number | null;
  updatedAt: string | null;
  createdAt: string | null;
  parentFolderId: string | null;
  parentFolderName: string | null;
  breadcrumbs: SearchBreadcrumb[];
  starred: boolean;
  lastAccessedAt: string | null;
  sha256: string | null;
  versionId: string | null;
  versionNumber: number | null;
  lockVersion: number;
  score: number;
  matchKind: "EXACT" | "STEM" | "PREFIX" | "WORD" | "SUBSTRING" | "FUZZY" | "FILTER";
  shared?: boolean;
  permission?: "OWNER" | "VIEWER" | "DOWNLOADER";
  ownerEmail?: string | null;
}

export interface SearchAppliedFilters {
  fileType: string;
  scope: string;
  starredOnly: boolean;
  recentOnly: boolean;
  minSizeBytes: number | null;
  maxSizeBytes: number | null;
  modifiedFrom: string | null;
  modifiedTo: string | null;
  folderId: string | null;
  includeSubfolders: boolean;
  terms: string[];
  phrases: string[];
}

export interface SearchResponse {
  items: SearchResultItem[];
  page: number;
  size: number;
  totalItems: number;
  totalPages: number;
  sort: SearchSortField;
  direction: SearchSortDirection;
  fuzzyEnabled: boolean;
  pgTrgmActive: boolean;
  tookMs: number;
  appliedFilters: SearchAppliedFilters;
}

export interface SearchSuggestResponse {
  suggestions: SearchResultItem[];
  pgTrgmActive: boolean;
  tookMs: number;
  appliedFilters: SearchAppliedFilters;
}

export interface SearchNavigationState {
  query?: string;
  filters?: SearchFilters;
  sort?: SearchSortField;
  direction?: SearchSortDirection;
}

export const FILE_TYPE_LABELS: Array<{ value: SearchFileTypeCategory; label: string; syntax?: string }> = [
  { value: "ALL", label: "All types" },
  { value: "FOLDERS", label: "Folders", syntax: "type:folder" },
  { value: "PDF", label: "PDF", syntax: "type:pdf" },
  { value: "DOCUMENTS", label: "Documents", syntax: "type:document" },
  { value: "SPREADSHEETS", label: "Spreadsheets", syntax: "type:spreadsheet" },
  { value: "PRESENTATIONS", label: "Presentations", syntax: "type:presentation" },
  { value: "IMAGES", label: "Images", syntax: "type:image" },
  { value: "VIDEOS", label: "Videos", syntax: "type:video" },
  { value: "TEXT", label: "Text & CSV", syntax: "type:text" },
  { value: "OTHER", label: "Other", syntax: "type:other" },
];
