package com.objectstorage.search;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * Request/response DTOs for Phase 18 global search and suggestion endpoints.
 * Raw queries are accepted via POST JSON body so sensitive filenames never enter URLs or access logs.
 */
public final class SearchModels {

    private SearchModels() {
    }

    public enum FileTypeCategory {
        ALL,
        FOLDERS,
        DOCUMENTS,
        PDF,
        IMAGES,
        VIDEOS,
        SPREADSHEETS,
        PRESENTATIONS,
        TEXT,
        OTHER
    }

    public enum ScopeFilter {
        ALL,
        FILES,
        FOLDERS
    }

    public enum SearchAccessScope {
        MY_FILES,
        SHARED_WITH_ME,
        ALL_ACCESSIBLE
    }

    public enum SortField {
        RELEVANCE,
        NAME,
        SIZE,
        MODIFIED
    }

    public enum SortDirection {
        ASC,
        DESC
    }

    public record SearchFilters(
            FileTypeCategory fileType,
            ScopeFilter scope,
            Boolean starredOnly,
            Boolean recentOnly,
            Long minSizeBytes,
            Long maxSizeBytes,
            LocalDate modifiedFrom,
            LocalDate modifiedTo,
            UUID folderId,
            Boolean includeSubfolders,
            String timezone
    ) {
        public static SearchFilters empty() {
            return new SearchFilters(
                    FileTypeCategory.ALL,
                    ScopeFilter.ALL,
                    false,
                    false,
                    null,
                    null,
                    null,
                    null,
                    null,
                    true,
                    "UTC");
        }
    }

    public record SearchRequest(
            String query,
            SearchFilters filters,
            SortField sort,
            SortDirection direction,
            Integer page,
            Integer size,
            SearchAccessScope accessScope
    ) {
        @Override
        public String toString() {
            return "SearchRequest{query=[REDACTED], sort=" + sort + ", page=" + page + ", size=" + size + ", accessScope=" + accessScope + "}";
        }
    }

    public record SuggestRequest(
            String query,
            UUID currentFolderId,
            Integer limit,
            SearchAccessScope accessScope
    ) {
        @Override
        public String toString() {
            return "SuggestRequest{query=[REDACTED], limit=" + limit + ", accessScope=" + accessScope + "}";
        }
    }

    public record BreadcrumbSegment(UUID folderId, String displayName) {
    }

    public record SearchResultItem(
            UUID id,
            String itemType, // "FILE" | "FOLDER"
            String displayName,
            String contentType,
            String extension,
            String fileCategory,
            Long sizeBytes,
            Instant updatedAt,
            Instant createdAt,
            UUID parentFolderId,
            String parentFolderName,
            List<BreadcrumbSegment> breadcrumbs,
            boolean starred,
            Instant lastAccessedAt,
            String sha256,
            UUID versionId,
            Integer versionNumber,
            long lockVersion,
            int score,
            String matchKind, // EXACT | STEM | PREFIX | WORD | SUBSTRING | FUZZY | FILTER
            boolean shared,
            String permission, // OWNER | VIEWER | DOWNLOADER
            String ownerEmail
    ) {
    }

    public record SearchAppliedFilters(
            String fileType,
            String scope,
            boolean starredOnly,
            boolean recentOnly,
            Long minSizeBytes,
            Long maxSizeBytes,
            String modifiedFrom,
            String modifiedTo,
            UUID folderId,
            boolean includeSubfolders,
            List<String> terms,
            List<String> phrases
    ) {
    }

    public record SearchResponse(
            List<SearchResultItem> items,
            int page,
            int size,
            long totalItems,
            int totalPages,
            String sort,
            String direction,
            boolean fuzzyEnabled,
            boolean pgTrgmActive,
            long tookMs,
            SearchAppliedFilters appliedFilters
    ) {
    }

    public record SearchSuggestResponse(
            List<SearchResultItem> suggestions,
            boolean pgTrgmActive,
            long tookMs,
            SearchAppliedFilters appliedFilters
    ) {
    }
}
