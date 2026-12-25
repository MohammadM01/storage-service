package com.objectstorage.search;

import com.objectstorage.file.FolderHierarchyService;
import com.objectstorage.identity.AuthService;
import com.objectstorage.search.SearchModels.BreadcrumbSegment;
import com.objectstorage.search.SearchModels.FileTypeCategory;
import com.objectstorage.search.SearchModels.ScopeFilter;
import com.objectstorage.search.SearchModels.SearchAppliedFilters;
import com.objectstorage.search.SearchModels.SearchFilters;
import com.objectstorage.search.SearchModels.SearchRequest;
import com.objectstorage.search.SearchModels.SearchResponse;
import com.objectstorage.search.SearchModels.SearchResultItem;
import com.objectstorage.search.SearchModels.SearchSuggestResponse;
import com.objectstorage.search.SearchModels.SortDirection;
import com.objectstorage.search.SearchModels.SortField;
import com.objectstorage.search.SearchModels.SuggestRequest;
import com.objectstorage.search.SearchQueryParser.ParsedQuery;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Owner-scoped PostgreSQL global search engine for OBSTRIX Phase 18.
 *
 * Guarantees:
 * - Single SQL round trip for normal queries via recursive active-folder CTE + COUNT(*) OVER().
 * - Zero N+1 breadcrumb queries; zero deleted ancestors; zero quarantined/pending/other-user leaks.
 * - Automatic pg_trgm GIN trigram + similarity support with safe ILIKE fallback when pg_trgm is absent.
 * - Strictly parameterized SQL with escaped LIKE wildcards; raw search terms are never logged.
 */
@Service
public class SearchService {

    private static final int DEFAULT_PAGE_SIZE = 24;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int DEFAULT_SUGGEST_LIMIT = 8;
    private static final int MAX_SUGGEST_LIMIT = 10;
    private static final int MIN_FUZZY_TERM_LENGTH = 3;
    private static final double FUZZY_THRESHOLD = 0.30;
    private static final long TRGM_RECHECK_INTERVAL_MS = 5 * 60_000L;

    private final JdbcTemplate jdbcTemplate;
    private final FolderHierarchyService folderHierarchyService;
    private final AuthService authService;
    private final boolean malwareScanEnabled;

    private volatile Boolean pgTrgmAvailable;
    private volatile long lastTrgmCheckMs;

    public SearchService(JdbcTemplate jdbcTemplate,
                         FolderHierarchyService folderHierarchyService,
                         AuthService authService,
                         @Value("${malware.scan.enabled:true}") boolean malwareScanEnabled) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.folderHierarchyService = Objects.requireNonNull(folderHierarchyService);
        this.authService = Objects.requireNonNull(authService);
        this.malwareScanEnabled = malwareScanEnabled;
    }

    public boolean isPgTrgmActive() {
        Boolean cached = pgTrgmAvailable;
        if (Boolean.TRUE.equals(cached)) {
            return true;
        }
        long now = System.currentTimeMillis();
        if (cached != null && (now - lastTrgmCheckMs) < TRGM_RECHECK_INTERVAL_MS) {
            return false;
        }
        boolean present;
        try {
            Boolean res = jdbcTemplate.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'pg_trgm')",
                    Boolean.class);
            present = Boolean.TRUE.equals(res);
        } catch (Exception ex) {
            present = false;
        }
        pgTrgmAvailable = present;
        lastTrgmCheckMs = now;
        return present;
    }

    public SearchResponse search(UUID ownerUserId, SearchRequest request) {
        long startNs = System.nanoTime();
        Objects.requireNonNull(ownerUserId, "ownerUserId is required");
        if (!authService.isUserActive(ownerUserId)) {
            throw SearchQueryParser.invalidSyntax("Account is not active.");
        }

        String rawQuery = request != null ? request.query() : "";
        SearchFilters explicitFilters = request != null ? request.filters() : null;
        ParsedQuery parsed = SearchQueryParser.parse(rawQuery, explicitFilters);

        int page = request != null && request.page() != null ? Math.max(1, request.page()) : 1;
        int size = request != null && request.size() != null
                ? Math.min(Math.max(1, request.size()), MAX_PAGE_SIZE)
                : DEFAULT_PAGE_SIZE;
        SortField sort = request != null && request.sort() != null
                ? request.sort()
                : (parsed.hasTextQuery() ? SortField.RELEVANCE : SortField.MODIFIED);
        SortDirection direction = request != null && request.direction() != null
                ? request.direction()
                : (sort == SortField.NAME ? SortDirection.ASC : SortDirection.DESC);

        UUID locationFolderId = explicitFilters != null ? explicitFilters.folderId() : null;
        boolean includeSubfolders = explicitFilters == null
                || explicitFilters.includeSubfolders() == null
                || Boolean.TRUE.equals(explicitFilters.includeSubfolders());

        boolean trgm = isPgTrgmActive();
        boolean fuzzyEligible = trgm && canUseFuzzy(parsed);

        QueryResult result = executeSearch(
                ownerUserId, parsed, locationFolderId, includeSubfolders,
                sort, direction, page, size, fuzzyEligible);

        long totalItems = result.totalItems();
        int totalPages = totalItems == 0 ? 0 : (int) Math.ceil((double) totalItems / size);
        long tookMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);

        return new SearchResponse(
                result.items(),
                page,
                size,
                totalItems,
                totalPages,
                sort.name(),
                direction.name(),
                fuzzyEligible,
                trgm,
                tookMs,
                toAppliedFilters(parsed, locationFolderId, includeSubfolders));
    }

    public SearchSuggestResponse suggest(UUID ownerUserId, SuggestRequest request) {
        long startNs = System.nanoTime();
        Objects.requireNonNull(ownerUserId, "ownerUserId is required");
        if (!authService.isUserActive(ownerUserId)) {
            throw SearchQueryParser.invalidSyntax("Account is not active.");
        }

        String rawQuery = request != null ? request.query() : "";
        int limit = request != null && request.limit() != null
                ? Math.min(Math.max(1, request.limit()), MAX_SUGGEST_LIMIT)
                : DEFAULT_SUGGEST_LIMIT;

        ParsedQuery parsed = SearchQueryParser.parse(rawQuery, null);
        boolean trgm = isPgTrgmActive();
        boolean fuzzyEligible = trgm && canUseFuzzy(parsed);

        QueryResult result = executeSearch(
                ownerUserId,
                parsed,
                null,
                true,
                parsed.hasTextQuery() ? SortField.RELEVANCE : SortField.MODIFIED,
                SortDirection.DESC,
                1,
                limit,
                fuzzyEligible);

        long tookMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
        return new SearchSuggestResponse(
                result.items(),
                trgm,
                tookMs,
                toAppliedFilters(parsed, null, true));
    }

    private record QueryResult(List<SearchResultItem> items, long totalItems) {
    }

    private QueryResult executeSearch(UUID ownerUserId,
                                      ParsedQuery parsed,
                                      UUID locationFolderId,
                                      boolean includeSubfolders,
                                      SortField sort,
                                      SortDirection direction,
                                      int page,
                                      int size,
                                      boolean fuzzyEligible) {
        boolean wantFolders = shouldIncludeFolders(parsed);
        boolean wantFiles = shouldIncludeFiles(parsed);
        if (!wantFolders && !wantFiles) {
            return new QueryResult(List.of(), 0L);
        }

        int maxDepth = folderHierarchyService.getMaxDepth();
        String primaryText = parsed.primaryText().toLowerCase(Locale.ROOT);
        String primaryEscaped = SearchQueryParser.escapeLikePattern(primaryText);
        boolean hasText = parsed.hasTextQuery();

        List<Object> params = new ArrayList<>();
        StringBuilder sql = new StringBuilder(2048);

        // 1. Recursive active folder hierarchy CTE (computed ONCE per query, cycle-safe, owner-scoped).
        sql.append("""
                WITH RECURSIVE active_folders AS (
                    SELECT f.folder_id, f.parent_folder_id, f.display_name, f.normalized_name,
                           f.created_at, f.updated_at, f.lock_version,
                           ARRAY[f.folder_id] AS path_ids,
                           ARRAY[f.display_name] AS path_names,
                           1 AS depth
                    FROM folders f
                    WHERE f.owner_user_id = ?
                      AND f.parent_folder_id IS NULL
                      AND f.folder_state = 'ACTIVE'
                    UNION ALL
                    SELECT c.folder_id, c.parent_folder_id, c.display_name, c.normalized_name,
                           c.created_at, c.updated_at, c.lock_version,
                           af.path_ids || c.folder_id,
                           af.path_names || c.display_name,
                           af.depth + 1
                    FROM folders c
                    JOIN active_folders af ON c.parent_folder_id = af.folder_id
                    WHERE c.owner_user_id = ?
                      AND c.folder_state = 'ACTIVE'
                      AND af.depth < ?
                      AND NOT (c.folder_id = ANY(af.path_ids))
                ),
                candidates AS (
                """);
        params.add(ownerUserId);
        params.add(ownerUserId);
        params.add(maxDepth);

        boolean addedBranch = false;

        if (wantFolders) {
            addedBranch = true;
            sql.append("""
                    SELECT af.folder_id AS item_id,
                           'FOLDER'::text AS item_type,
                           af.display_name AS display_name,
                           af.normalized_name AS lower_name,
                           'inode/directory'::text AS content_type,
                           NULL::bigint AS size_bytes,
                           af.updated_at AS updated_at,
                           af.created_at AS created_at,
                           af.parent_folder_id AS parent_folder_id,
                           CASE WHEN af.depth > 1 THEN af.path_names[af.depth - 1] ELSE NULL END AS parent_folder_name,
                           CASE WHEN af.depth > 1 THEN af.path_ids[1:(af.depth - 1)] ELSE ARRAY[]::uuid[] END AS path_ids,
                           CASE WHEN af.depth > 1 THEN af.path_names[1:(af.depth - 1)] ELSE ARRAY[]::text[] END AS path_names,
                           (st.star_id IS NOT NULL) AS is_starred,
                           NULL::timestamptz AS last_accessed_at,
                           NULL::text AS sha256,
                           NULL::uuid AS version_id,
                           NULL::integer AS version_number,
                           af.lock_version AS lock_version
                    FROM active_folders af
                    LEFT JOIN user_stars st
                      ON st.user_id = ? AND st.item_type = 'FOLDER' AND st.item_id = af.folder_id
                    WHERE 1 = 1
                    """);
            params.add(ownerUserId);

            if (parsed.starredOnly()) {
                sql.append(" AND st.star_id IS NOT NULL ");
            }
            if (parsed.modifiedFromInclusive() != null) {
                sql.append(" AND af.updated_at >= ? ");
                params.add(Timestamp.from(parsed.modifiedFromInclusive()));
            }
            if (parsed.modifiedToExclusive() != null) {
                sql.append(" AND af.updated_at < ? ");
                params.add(Timestamp.from(parsed.modifiedToExclusive()));
            }
            if (locationFolderId != null) {
                if (includeSubfolders) {
                    sql.append(" AND (? = ANY(af.path_ids) AND af.folder_id <> ?) ");
                    params.add(locationFolderId);
                    params.add(locationFolderId);
                } else {
                    sql.append(" AND af.parent_folder_id = ? ");
                    params.add(locationFolderId);
                }
            }
            appendTextPredicates(sql, params, "af.normalized_name", parsed, fuzzyEligible);
        }

        if (wantFiles) {
            if (addedBranch) {
                sql.append("\n UNION ALL \n");
            }
            sql.append("""
                    SELECT f.file_id AS item_id,
                           'FILE'::text AS item_type,
                           f.display_name AS display_name,
                           lower(f.display_name) AS lower_name,
                           fv.content_type AS content_type,
                           fv.size_bytes AS size_bytes,
                           f.updated_at AS updated_at,
                           f.created_at AS created_at,
                           f.folder_id AS parent_folder_id,
                           af.display_name AS parent_folder_name,
                           COALESCE(af.path_ids, ARRAY[]::uuid[]) AS path_ids,
                           COALESCE(af.path_names, ARRAY[]::text[]) AS path_names,
                           (st.star_id IS NOT NULL) AS is_starred,
                           rf.last_accessed_at AS last_accessed_at,
                           fv.sha256_hex AS sha256,
                           fv.version_id AS version_id,
                           fv.version_number AS version_number,
                           f.lock_version AS lock_version
                    FROM files f
                    LEFT JOIN active_folders af ON f.folder_id = af.folder_id
                    JOIN file_versions fv
                      ON fv.file_id = f.file_id
                     AND fv.owner_user_id = f.owner_user_id
                     AND fv.version_state = 'ACTIVE'
                    """);
            if (malwareScanEnabled) {
                sql.append(" AND fv.scan_status = 'CLEAN' ");
            }
            sql.append("""
                    LEFT JOIN user_stars st
                      ON st.user_id = f.owner_user_id AND st.item_type = 'FILE' AND st.item_id = f.file_id
                    LEFT JOIN user_recent_files rf
                      ON rf.user_id = f.owner_user_id AND rf.file_id = f.file_id
                    WHERE f.owner_user_id = ?
                      AND f.file_state = 'ACTIVE'
                      AND (f.folder_id IS NULL OR af.folder_id IS NOT NULL)
                    """);
            params.add(ownerUserId);

            if (parsed.starredOnly()) {
                sql.append(" AND st.star_id IS NOT NULL ");
            }
            if (parsed.recentOnly()) {
                sql.append(" AND rf.last_accessed_at IS NOT NULL ");
            }
            if (parsed.minSizeBytes() != null) {
                sql.append(" AND fv.size_bytes >= ? ");
                params.add(parsed.minSizeBytes());
            }
            if (parsed.maxSizeBytes() != null) {
                sql.append(" AND fv.size_bytes <= ? ");
                params.add(parsed.maxSizeBytes());
            }
            if (parsed.modifiedFromInclusive() != null) {
                sql.append(" AND f.updated_at >= ? ");
                params.add(Timestamp.from(parsed.modifiedFromInclusive()));
            }
            if (parsed.modifiedToExclusive() != null) {
                sql.append(" AND f.updated_at < ? ");
                params.add(Timestamp.from(parsed.modifiedToExclusive()));
            }
            if (locationFolderId != null) {
                if (includeSubfolders) {
                    sql.append(" AND (f.folder_id = ? OR ? = ANY(af.path_ids)) ");
                    params.add(locationFolderId);
                    params.add(locationFolderId);
                } else {
                    sql.append(" AND f.folder_id = ? ");
                    params.add(locationFolderId);
                }
            }
            appendFileTypePredicate(sql, parsed.fileType());
            appendTextPredicates(sql, params, "lower(f.display_name)", parsed, fuzzyEligible);
        }

        sql.append("\n), scored AS (\n SELECT c.*, ");
        if (hasText) {
            appendRelevanceScoreExpression(sql, params, primaryText, primaryEscaped, fuzzyEligible);
        } else {
            sql.append(" (CASE WHEN c.is_starred THEN 20 ELSE 0 END) + (CASE WHEN c.last_accessed_at IS NOT NULL THEN 10 ELSE 0 END) AS rel_score, 'FILTER'::text AS match_kind ");
        }
        sql.append("\n FROM candidates c\n)\n");
        sql.append("SELECT s.*, COUNT(*) OVER() AS total_count FROM scored s ORDER BY ");
        sql.append(buildOrderByClause(sort, direction));
        sql.append(" LIMIT ? OFFSET ?");

        params.add(size);
        params.add((long) (page - 1) * size);

        long[] totalHolder = {0L};
        List<SearchResultItem> items = jdbcTemplate.query(sql.toString(), (rs, rowNum) -> {
            totalHolder[0] = rs.getLong("total_count");
            String itemType = rs.getString("item_type");
            String displayName = rs.getString("display_name");
            String contentType = rs.getString("content_type");
            String ext = "FOLDER".equals(itemType) ? "" : SearchQueryParser.extractExtension(displayName);
            String category = "FOLDER".equals(itemType) ? "FOLDERS" : SearchQueryParser.categorizeMime(contentType, displayName);
            long rawSize = rs.getLong("size_bytes");
            Long sizeBytes = rs.wasNull() ? null : rawSize;
            Timestamp updatedTs = rs.getTimestamp("updated_at");
            Timestamp createdTs = rs.getTimestamp("created_at");
            Timestamp accessedTs = rs.getTimestamp("last_accessed_at");
            UUID parentFolderId = rs.getObject("parent_folder_id", UUID.class);
            UUID versionId = rs.getObject("version_id", UUID.class);
            int rawVer = rs.getInt("version_number");
            Integer versionNumber = rs.wasNull() ? null : rawVer;

            List<BreadcrumbSegment> breadcrumbs = extractBreadcrumbs(
                    rs.getArray("path_ids"),
                    rs.getArray("path_names"));

            return new SearchResultItem(
                    rs.getObject("item_id", UUID.class),
                    itemType,
                    displayName,
                    contentType,
                    ext,
                    category,
                    sizeBytes,
                    updatedTs != null ? updatedTs.toInstant() : null,
                    createdTs != null ? createdTs.toInstant() : null,
                    parentFolderId,
                    rs.getString("parent_folder_name"),
                    breadcrumbs,
                    rs.getBoolean("is_starred"),
                    accessedTs != null ? accessedTs.toInstant() : null,
                    rs.getString("sha256"),
                    versionId,
                    versionNumber,
                    rs.getLong("lock_version"),
                    rs.getInt("rel_score"),
                    rs.getString("match_kind"));
        }, params.toArray());

        return new QueryResult(items, totalHolder[0]);
    }

    private void appendTextPredicates(StringBuilder sql,
                                      List<Object> params,
                                      String lowerNameExpr,
                                      ParsedQuery parsed,
                                      boolean fuzzyEligible) {
        for (String phrase : parsed.phrases()) {
            String esc = SearchQueryParser.escapeLikePattern(phrase);
            sql.append(" AND ").append(lowerNameExpr).append(" LIKE ? ESCAPE '\\' ");
            params.add("%" + esc + "%");
        }
        for (String term : parsed.terms()) {
            String esc = SearchQueryParser.escapeLikePattern(term);
            if (fuzzyEligible && term.length() >= MIN_FUZZY_TERM_LENGTH) {
                sql.append(" AND (")
                        .append(lowerNameExpr).append(" LIKE ? ESCAPE '\\' OR similarity(")
                        .append(lowerNameExpr).append(", ?) >= ? OR word_similarity(?, ")
                        .append(lowerNameExpr).append(") >= ?) ");
                params.add("%" + esc + "%");
                params.add(term);
                params.add(FUZZY_THRESHOLD);
                params.add(term);
                params.add(FUZZY_THRESHOLD + 0.10);
            } else {
                sql.append(" AND ").append(lowerNameExpr).append(" LIKE ? ESCAPE '\\' ");
                params.add("%" + esc + "%");
            }
        }
    }

    private void appendRelevanceScoreExpression(StringBuilder sql,
                                                List<Object> params,
                                                String primaryText,
                                                String primaryEscaped,
                                                boolean fuzzyEligible) {
        // Deterministic tiers: EXACT(1000) > STEM(850) > PREFIX(700) > WORD(550) > SUBSTRING(400) > FUZZY(100..280)
        // Small tie-breakers: +20 starred, +10 recently accessed.
        String wordNorm = "(' ' || translate(c.lower_name, '-_.', '   '))";
        String stemExpr = "CASE WHEN c.item_type = 'FILE' THEN regexp_replace(c.lower_name, '\\.[^.]+$', '') ELSE c.lower_name END";

        sql.append(" (CASE ");
        sql.append(" WHEN c.lower_name = ? THEN 1000 ");
        params.add(primaryText);
        sql.append(" WHEN ").append(stemExpr).append(" = ? THEN 850 ");
        params.add(primaryText);
        sql.append(" WHEN c.lower_name LIKE ? ESCAPE '\\' THEN 700 ");
        params.add(primaryEscaped + "%");
        sql.append(" WHEN ").append(wordNorm).append(" LIKE ? ESCAPE '\\' THEN 550 ");
        params.add("% " + primaryEscaped + "%");
        sql.append(" WHEN c.lower_name LIKE ? ESCAPE '\\' THEN 400 ");
        params.add("%" + primaryEscaped + "%");
        if (fuzzyEligible) {
            sql.append(" ELSE 100 + LEAST(180, ROUND(GREATEST(similarity(c.lower_name, ?), word_similarity(?, c.lower_name)) * 180))::int ");
            params.add(primaryText);
            params.add(primaryText);
        } else {
            sql.append(" ELSE 100 ");
        }
        sql.append(" END) + (CASE WHEN c.is_starred THEN 20 ELSE 0 END) + (CASE WHEN c.last_accessed_at IS NOT NULL THEN 10 ELSE 0 END) AS rel_score, ");

        sql.append(" CASE ");
        sql.append(" WHEN c.lower_name = ? THEN 'EXACT' ");
        params.add(primaryText);
        sql.append(" WHEN ").append(stemExpr).append(" = ? THEN 'STEM' ");
        params.add(primaryText);
        sql.append(" WHEN c.lower_name LIKE ? ESCAPE '\\' THEN 'PREFIX' ");
        params.add(primaryEscaped + "%");
        sql.append(" WHEN ").append(wordNorm).append(" LIKE ? ESCAPE '\\' THEN 'WORD' ");
        params.add("% " + primaryEscaped + "%");
        sql.append(" WHEN c.lower_name LIKE ? ESCAPE '\\' THEN 'SUBSTRING' ");
        params.add("%" + primaryEscaped + "%");
        sql.append(" ELSE 'FUZZY' END AS match_kind ");
    }

    private static void appendFileTypePredicate(StringBuilder sql, FileTypeCategory category) {
        switch (category) {
            case ALL, FOLDERS -> {
            }
            case PDF -> sql.append(" AND lower(fv.content_type) = 'application/pdf' ");
            case IMAGES -> sql.append(" AND lower(fv.content_type) LIKE 'image/%' ");
            case VIDEOS -> sql.append(" AND lower(fv.content_type) LIKE 'video/%' ");
            case TEXT -> sql.append(" AND lower(fv.content_type) IN ('text/plain', 'text/csv') ");
            case SPREADSHEETS -> sql.append(" AND (lower(fv.content_type) LIKE '%spreadsheetml%' OR lower(fv.content_type) = 'application/vnd.ms-excel') ");
            case PRESENTATIONS -> sql.append(" AND (lower(fv.content_type) LIKE '%presentationml%' OR lower(fv.content_type) = 'application/vnd.ms-powerpoint') ");
            case DOCUMENTS -> sql.append(" AND (lower(fv.content_type) LIKE '%wordprocessingml%' OR lower(fv.content_type) = 'application/msword') ");
            case OTHER -> sql.append("""
                     AND lower(fv.content_type) <> 'application/pdf'
                     AND lower(fv.content_type) NOT LIKE 'image/%'
                     AND lower(fv.content_type) NOT LIKE 'video/%'
                     AND lower(fv.content_type) NOT IN ('text/plain', 'text/csv', 'application/vnd.ms-excel', 'application/vnd.ms-powerpoint', 'application/msword')
                     AND lower(fv.content_type) NOT LIKE '%spreadsheetml%'
                     AND lower(fv.content_type) NOT LIKE '%presentationml%'
                     AND lower(fv.content_type) NOT LIKE '%wordprocessingml%'
                    """);
        }
    }

    private static boolean shouldIncludeFolders(ParsedQuery parsed) {
        if (parsed.scope() == ScopeFilter.FILES) return false;
        if (parsed.recentOnly()) return false;
        if (parsed.minSizeBytes() != null || parsed.maxSizeBytes() != null) return false;
        return parsed.fileType() == FileTypeCategory.ALL || parsed.fileType() == FileTypeCategory.FOLDERS;
    }

    private static boolean shouldIncludeFiles(ParsedQuery parsed) {
        if (parsed.scope() == ScopeFilter.FOLDERS) return false;
        return parsed.fileType() != FileTypeCategory.FOLDERS;
    }

    private static boolean canUseFuzzy(ParsedQuery parsed) {
        if (parsed.terms().isEmpty()) return false;
        for (String t : parsed.terms()) {
            if (t.length() >= MIN_FUZZY_TERM_LENGTH) return true;
        }
        return false;
    }

    private static String buildOrderByClause(SortField sort, SortDirection dir) {
        String d = dir == SortDirection.ASC ? "ASC" : "DESC";
        return switch (sort) {
            case RELEVANCE -> "s.rel_score DESC, s.updated_at DESC, s.item_type DESC, s.item_id ASC";
            case NAME -> "s.lower_name " + d + ", s.item_type DESC, s.item_id ASC";
            case SIZE -> "COALESCE(s.size_bytes, -1) " + d + ", s.lower_name ASC, s.item_id ASC";
            case MODIFIED -> "s.updated_at " + d + ", s.item_type DESC, s.item_id ASC";
        };
    }

    private static List<BreadcrumbSegment> extractBreadcrumbs(Array idsArr, Array namesArr) {
        if (idsArr == null || namesArr == null) {
            return Collections.emptyList();
        }
        try {
            Object rawIds = idsArr.getArray();
            Object rawNames = namesArr.getArray();
            if (!(rawIds instanceof Object[] ids) || !(rawNames instanceof Object[] names)) {
                return Collections.emptyList();
            }
            int len = Math.min(ids.length, names.length);
            if (len == 0) return Collections.emptyList();
            List<BreadcrumbSegment> out = new ArrayList<>(len);
            for (int i = 0; i < len; i++) {
                if (ids[i] instanceof UUID id && names[i] != null) {
                    out.add(new BreadcrumbSegment(id, names[i].toString()));
                }
            }
            return out;
        } catch (Exception ex) {
            return Collections.emptyList();
        }
    }

    private static SearchAppliedFilters toAppliedFilters(ParsedQuery parsed, UUID folderId, boolean includeSubfolders) {
        return new SearchAppliedFilters(
                parsed.fileType().name(),
                parsed.scope().name(),
                parsed.starredOnly(),
                parsed.recentOnly(),
                parsed.minSizeBytes(),
                parsed.maxSizeBytes(),
                parsed.modifiedFromDate(),
                parsed.modifiedToDate(),
                folderId,
                includeSubfolders,
                parsed.terms(),
                parsed.phrases());
    }
}
