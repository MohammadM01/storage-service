package com.objectstorage.admin;

import com.objectstorage.admin.AdminAnalyticsDtos.AdminOverviewDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminStorageAnalyticsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminTransferAnalyticsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminUserPageDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminUserRowDto;
import com.objectstorage.admin.AdminAnalyticsDtos.AdminUserStatusCountsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.BackgroundJobSummaryDto;
import com.objectstorage.admin.AdminAnalyticsDtos.ComponentHealthDto;
import com.objectstorage.admin.AdminAnalyticsDtos.DailyCountPointDto;
import com.objectstorage.admin.AdminAnalyticsDtos.DailyTransferPointDto;
import com.objectstorage.admin.AdminAnalyticsDtos.DateWindow;
import com.objectstorage.admin.AdminAnalyticsDtos.FileCategoryBreakdownDto;
import com.objectstorage.admin.AdminAnalyticsDtos.JvmMetricsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.MalwareScanStatsDto;
import com.objectstorage.admin.AdminAnalyticsDtos.MalwareScannerHealthDto;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.ScannerHealth;
import com.objectstorage.admin.AdminAnalyticsDtos.PlatformBudgetDto;
import com.objectstorage.admin.AdminAnalyticsDtos.RecentActivityItemDto;
import com.objectstorage.admin.AdminAnalyticsDtos.StorageSummaryDto;
import com.objectstorage.admin.AdminAnalyticsDtos.SystemHealthDto;
import com.objectstorage.admin.AdminAnalyticsDtos.TransferSummaryDto;
import com.objectstorage.admin.AdminAnalyticsDtos.UserSummaryDto;
import com.objectstorage.common.exception.ApiException;
import com.objectstorage.storage.ObjectStoragePort;
import com.objectstorage.storage.StorageOutcome;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * Read-only administrative analytics service enforcing defense-in-depth {@code ROLE_ADMIN}.
 *
 * Uses efficient PostgreSQL SQL aggregations (no full-table Java loads, no N+1 queries),
 * consistent UTC date windows, and honest availability reporting (zero fabricated metrics).
 */
@Service
@PreAuthorize("hasRole('ADMIN')")
public class AdminAnalyticsService {

    static final int MAX_RANGE_DAYS = 90;
    static final int MAX_PAGE_SIZE = 100;
    private static final String STORAGE_HEALTH_PROBE_KEY = "__obstrix_healthcheck_probe__";

    private final JdbcTemplate jdbcTemplate;
    private final ObjectProvider<ObjectStoragePort> storagePortProvider;
    private final ObjectProvider<MalwareScanner> malwareScannerProvider;
    private final Clock clock;

    AdminAnalyticsService(JdbcTemplate jdbcTemplate,
                          ObjectProvider<ObjectStoragePort> storagePortProvider,
                          ObjectProvider<MalwareScanner> malwareScannerProvider,
                          Clock clock) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.storagePortProvider = Objects.requireNonNull(storagePortProvider);
        this.malwareScannerProvider = Objects.requireNonNull(malwareScannerProvider);
        this.clock = Objects.requireNonNull(clock);
    }

    // Deliberately non-transactional so external S3/ClamAV probes in checkSystemHealth()
    // never hold a pooled PostgreSQL connection open across network I/O.
    public AdminOverviewDto getOverview(String range, String from, String to) {
        DateWindow window = resolveWindow(range, from, to);
        UserSummaryDto users = queryUserSummary(window);
        StorageSummaryDto storage = queryStorageSummary();
        TransferSummaryDto transfers = queryTransferSummary(window);
        List<FileCategoryBreakdownDto> categories = queryStorageByCategory();
        List<DailyTransferPointDto> dailyTransfers = queryDailyTransfers(window);
        List<DailyCountPointDto> dailyRegs = queryDailyRegistrations(window);
        List<RecentActivityItemDto> recent = queryRecentActivity(15, window);
        SystemHealthDto health = checkSystemHealth();
        return new AdminOverviewDto(
                window, users, storage, transfers, categories, dailyTransfers, dailyRegs, recent, health);
    }

    @Transactional(readOnly = true)
    public AdminUserPageDto listUsers(String searchQuery, int page, int size) {
        return listUsers(searchQuery, "ALL", page, size);
    }

    @Transactional(readOnly = true)
    public AdminUserPageDto listUsers(String searchQuery, String statusFilter, int page, int size) {
        if (page < 1) {
            throw invalidParam("Page number must be at least 1.");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalidParam("Page size must be between 1 and " + MAX_PAGE_SIZE + ".");
        }
        String normalizedStatus = normalizeStatusFilter(statusFilter);
        String pattern = buildLikePattern(searchQuery);

        AdminUserStatusCountsDto counts = queryUserStatusCounts();
        PlatformBudgetDto platformBudget = queryPlatformBudget();

        List<String> predicates = new ArrayList<>();
        List<Object> countParams = new ArrayList<>();
        if (pattern != null) {
            predicates.add("LOWER(u.email) LIKE ? ESCAPE '\\'");
            countParams.add(pattern);
        }
        if (normalizedStatus != null) {
            if ("PENDING_DELETION".equals(normalizedStatus)) {
                predicates.add("u.account_status = 'DISABLED'");
            } else if ("PURGING".equals(normalizedStatus) || "PURGED".equals(normalizedStatus)) {
                predicates.add("u.account_status = ?");
                countParams.add(normalizedStatus);
            } else {
                predicates.add("u.approval_status = ?");
                countParams.add(normalizedStatus);
            }
        }
        String whereClause = predicates.isEmpty() ? "" : "WHERE " + String.join(" AND ", predicates) + " ";

        long total = Objects.requireNonNullElse(
                jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM users u " + whereClause,
                        Long.class,
                        countParams.toArray()),
                0L);

        int totalPages = total == 0L ? 0 : (int) ((total + size - 1L) / size);
        int offset = (page - 1) * size;
        if (total == 0L || offset >= total) {
            return new AdminUserPageDto(List.of(), page, size, total, totalPages, counts, platformBudget);
        }

        String sql = """
                SELECT
                    u.user_id,
                    u.email,
                    u.account_status,
                    u.approval_status,
                    u.approval_updated_at,
                    u.email_verified,
                    u.email_verified_at,
                    u.role,
                    u.created_at,
                    u.disabled_at,
                    u.purge_after,
                    u.purge_started_at,
                    u.purge_completed_at,
                    u.purge_attempts,
                    u.purge_last_error,
                    COALESCE(fc.active_file_count, 0) AS active_file_count,
                    COALESCE(sq.active_bytes + sq.historical_bytes + sq.recycle_bin_bytes + sq.pending_cleanup_bytes, 0) AS used_bytes,
                    COALESCE(sq.reserved_bytes, 0) AS reserved_bytes,
                    COALESCE(sq.max_quota_bytes, 0) AS max_quota_bytes
                FROM users u
                LEFT JOIN storage_quotas sq ON sq.user_id = u.user_id
                LEFT JOIN (
                    SELECT owner_user_id, COUNT(*) AS active_file_count
                    FROM files
                    WHERE file_state = 'ACTIVE'
                    GROUP BY owner_user_id
                ) fc ON fc.owner_user_id = u.user_id
                """ + whereClause + """
                ORDER BY
                    CASE WHEN u.approval_status = 'PENDING_APPROVAL' THEN 0 ELSE 1 END ASC,
                    u.created_at DESC,
                    u.user_id ASC
                LIMIT ? OFFSET ?
                """;

        List<Object> params = new ArrayList<>(countParams);
        params.add(size);
        params.add(offset);

        List<AdminUserRowDto> items = jdbcTemplate.query(
                sql,
                (rs, rowNum) -> {
                    long used = rs.getLong("used_bytes");
                    long reserved = rs.getLong("reserved_bytes");
                    long maxQuota = rs.getLong("max_quota_bytes");
                    long available = Math.max(0L, maxQuota - used - reserved);
                    Timestamp approvalTs = rs.getTimestamp("approval_updated_at");
                    Timestamp verifiedTs = rs.getTimestamp("email_verified_at");
                    Timestamp disabledTs = rs.getTimestamp("disabled_at");
                    Timestamp purgeAfterTs = rs.getTimestamp("purge_after");
                    Timestamp purgeStartedTs = rs.getTimestamp("purge_started_at");
                    Timestamp purgeCompletedTs = rs.getTimestamp("purge_completed_at");
                    return new AdminUserRowDto(
                            rs.getObject("user_id", UUID.class),
                            rs.getString("email"),
                            rs.getString("account_status"),
                            rs.getString("approval_status"),
                            approvalTs != null ? approvalTs.toInstant() : null,
                            rs.getBoolean("email_verified"),
                            verifiedTs != null ? verifiedTs.toInstant() : null,
                            rs.getString("role"),
                            rs.getTimestamp("created_at").toInstant(),
                            disabledTs != null ? disabledTs.toInstant() : null,
                            purgeAfterTs != null ? purgeAfterTs.toInstant() : null,
                            purgeStartedTs != null ? purgeStartedTs.toInstant() : null,
                            purgeCompletedTs != null ? purgeCompletedTs.toInstant() : null,
                            rs.getInt("purge_attempts"),
                            rs.getString("purge_last_error"),
                            rs.getLong("active_file_count"),
                            used,
                            reserved,
                            maxQuota,
                            available);
                },
                params.toArray());

        return new AdminUserPageDto(items, page, size, total, totalPages, counts, platformBudget);
    }

    @Transactional(readOnly = true)
    public AdminStorageAnalyticsDto getStorageAnalytics() {
        return new AdminStorageAnalyticsDto(queryStorageSummary(), queryStorageByCategory());
    }

    @Transactional(readOnly = true)
    public AdminTransferAnalyticsDto getTransferAnalytics(String range, String from, String to, int limit) {
        int safeLimit = Math.max(1, Math.min(100, limit));
        DateWindow window = resolveWindow(range, from, to);
        return new AdminTransferAnalyticsDto(
                window,
                queryTransferSummary(window),
                queryDailyTransfers(window),
                queryRecentActivity(safeLimit, window));
    }

    /**
     * Checks live health of PostgreSQL, SeaweedFS (using RD-05 GET probe — never HEAD 404),
     * durable background job counts, and measured JVM memory/uptime.
     */
    public SystemHealthDto checkSystemHealth() {
        Instant now = clock.instant();

        // 1. Database probe + job counts
        long dbStart = System.nanoTime();
        ComponentHealthDto dbHealth;
        BackgroundJobSummaryDto jobs;
        try {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            long dbLatencyMs = Math.max(0L, (System.nanoTime() - dbStart) / 1_000_000L);
            dbHealth = new ComponentHealthDto("UP", "PostgreSQL reachable", dbLatencyMs);
            jobs = queryJobSummary();
        } catch (RuntimeException ex) {
            dbHealth = new ComponentHealthDto("DOWN", "PostgreSQL unreachable", null);
            jobs = new BackgroundJobSummaryDto(0, 0, 0, 0, 0);
        }

        // 2. Object storage probe & malware scanner probe (outside any DB transaction!)
        ComponentHealthDto storageHealth = probeObjectStorage();
        MalwareScannerHealthDto scannerHealth = probeMalwareScanner(
                "UP".equals(dbHealth.status()));

        // 3. JVM metrics
        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        long uptimeSeconds = ManagementFactory.getRuntimeMXBean().getUptime() / 1_000L;
        JvmMetricsDto jvm = new JvmMetricsDto(
                heap.getUsed(),
                heap.getCommitted(),
                heap.getMax(),
                Runtime.getRuntime().availableProcessors(),
                uptimeSeconds);

        ComponentHealthDto appHealth = new ComponentHealthDto("UP", "OBSTRIX API running", null);

        String overall;
        if ("DOWN".equals(dbHealth.status()) || "DOWN".equals(storageHealth.status())
                || "DOWN".equals(scannerHealth.status())) {
            overall = "DOWN";
        } else if ("DEGRADED".equals(storageHealth.status()) || "DISABLED".equals(storageHealth.status())
                || "DEGRADED".equals(scannerHealth.status())) {
            overall = "DEGRADED";
        } else {
            overall = "UP";
        }

        return new SystemHealthDto(overall, appHealth, dbHealth, storageHealth, scannerHealth, jobs, jvm, now);
    }

    private MalwareScannerHealthDto probeMalwareScanner(boolean dbUp) {
        MalwareScanStatsDto stats = dbUp ? queryMalwareScanStats()
                : new MalwareScanStatsDto(0, 0, 0, 0, 0, 0, 0, null);
        MalwareScanner scanner = malwareScannerProvider.getIfAvailable();
        if (scanner == null) {
            return new MalwareScannerHealthDto("DISABLED", "Malware scanner bean not configured",
                    null, null, null, null, null, false, stats);
        }
        ScannerHealth h = scanner.checkHealth();
        return new MalwareScannerHealthDto(
                h.status(), h.summary(), h.latencyMs(), h.engineVersion(),
                h.signatureVersion(), h.signatureDate(), h.signatureAgeHours(), h.signaturesFresh(), stats);
    }

    private MalwareScanStatsDto queryMalwareScanStats() {
        var row = jdbcTemplate.queryForMap("""
                SELECT
                    COUNT(*) FILTER (WHERE scan_status = 'PENDING_SCAN') AS pending_scans,
                    COUNT(*) FILTER (WHERE scan_status = 'SCANNING') AS scanning_now,
                    COUNT(*) FILTER (WHERE scan_status = 'CLEAN') AS clean_count,
                    COUNT(*) FILTER (WHERE scan_status = 'INFECTED') AS infected_count,
                    COUNT(*) FILTER (WHERE scan_status = 'SCAN_FAILED') AS failed_scans,
                    COUNT(*) FILTER (WHERE scan_status = 'SKIPPED') AS skipped_count,
                    MAX(scan_completed_at) AS last_completed
                FROM file_versions
                """);
        Long retrying = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM background_jobs
                WHERE job_type = 'MALWARE_SCAN' AND job_state = 'PENDING' AND attempts > 0
                """, Long.class);
        java.sql.Timestamp lastTs = (java.sql.Timestamp) row.get("last_completed");
        return new MalwareScanStatsDto(
                ((Number) row.get("pending_scans")).longValue(),
                ((Number) row.get("scanning_now")).longValue(),
                ((Number) row.get("clean_count")).longValue(),
                ((Number) row.get("infected_count")).longValue(),
                ((Number) row.get("failed_scans")).longValue(),
                ((Number) row.get("skipped_count")).longValue(),
                retrying != null ? retrying : 0L,
                lastTs != null ? lastTs.toInstant() : null);
    }

    private ComponentHealthDto probeObjectStorage() {
        ObjectStoragePort storage = storagePortProvider.getIfAvailable();
        if (storage == null) {
            return new ComponentHealthDto("DISABLED", "Object storage adapter is disabled", null);
        }
        long start = System.nanoTime();
        try {
            // GET distinguishes NoSuchKey (CONFIRMED_ABSENT = bucket exists & auth OK)
            // vs NoSuchBucket (MISSING_BUCKET = misconfigured bucket) under RD-05.
            var res = storage.getObject(STORAGE_HEALTH_PROBE_KEY);
            long latencyMs = Math.max(0L, (System.nanoTime() - start) / 1_000_000L);
            if (res.isSuccess()) {
                try (var handle = res.value()) {
                    // close probe stream cleanly
                } catch (Exception ignored) {
                }
                return new ComponentHealthDto("UP", "SeaweedFS reachable", latencyMs);
            }
            if (res.outcome() == StorageOutcome.CONFIRMED_ABSENT) {
                return new ComponentHealthDto("UP", "SeaweedFS bucket accessible", latencyMs);
            }
            if (res.outcome() == StorageOutcome.MISSING_BUCKET) {
                return new ComponentHealthDto("DEGRADED", "Configured bucket does not exist", latencyMs);
            }
            if (res.outcome() == StorageOutcome.ACCESS_DENIED) {
                return new ComponentHealthDto("DOWN", "Storage authentication rejected", latencyMs);
            }
            return new ComponentHealthDto("DOWN", "SeaweedFS unreachable", latencyMs);
        } catch (RuntimeException ex) {
            return new ComponentHealthDto("DOWN", "Storage health check failed", null);
        }
    }

    private UserSummaryDto queryUserSummary(DateWindow w) {
        return jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) AS total_users,
                    COUNT(*) FILTER (WHERE account_status = 'ACTIVE') AS active_users,
                    COUNT(*) FILTER (WHERE account_status = 'DISABLED') AS disabled_users,
                    COUNT(*) FILTER (WHERE account_status IN ('PURGING', 'PURGED')) AS purging_or_purged,
                    COUNT(*) FILTER (WHERE role = 'ADMIN') AS admin_users,
                    COUNT(*) FILTER (WHERE created_at >= ? AND created_at < ?) AS new_regs,
                    (SELECT COUNT(DISTINCT owner_user_id) FROM activity_events
                     WHERE occurred_at >= ? AND occurred_at < ?) AS active_in_period,
                    COUNT(*) FILTER (WHERE approval_status = 'PENDING_APPROVAL') AS pending_approval_users,
                    COUNT(*) FILTER (WHERE approval_status = 'APPROVED') AS approved_users,
                    COUNT(*) FILTER (WHERE approval_status = 'REJECTED') AS rejected_users,
                    COUNT(*) FILTER (WHERE approval_status = 'SUSPENDED') AS suspended_users
                FROM users
                """,
                (rs, rowNum) -> new UserSummaryDto(
                        rs.getLong("total_users"),
                        rs.getLong("active_users"),
                        rs.getLong("disabled_users"),
                        rs.getLong("purging_or_purged"),
                        rs.getLong("admin_users"),
                        rs.getLong("new_regs"),
                        rs.getLong("active_in_period"),
                        rs.getLong("pending_approval_users"),
                        rs.getLong("approved_users"),
                        rs.getLong("rejected_users"),
                        rs.getLong("suspended_users")),
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()),
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()));
    }

    private AdminUserStatusCountsDto queryUserStatusCounts() {
        return jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) AS all_users,
                    COUNT(*) FILTER (WHERE approval_status = 'PENDING_APPROVAL') AS pending_approval,
                    COUNT(*) FILTER (WHERE approval_status = 'APPROVED') AS approved,
                    COUNT(*) FILTER (WHERE approval_status = 'REJECTED') AS rejected,
                    COUNT(*) FILTER (WHERE approval_status = 'SUSPENDED') AS suspended
                FROM users
                """,
                (rs, rowNum) -> new AdminUserStatusCountsDto(
                        rs.getLong("all_users"),
                        rs.getLong("pending_approval"),
                        rs.getLong("approved"),
                        rs.getLong("rejected"),
                        rs.getLong("suspended")));
    }

    private PlatformBudgetDto queryPlatformBudget() {
        return jdbcTemplate.queryForObject("""
                SELECT
                    p.max_platform_bytes,
                    p.accounted_bytes,
                    COALESCE((SELECT SUM(sq.max_quota_bytes) FROM storage_quotas sq), 0) AS allocated_quota_bytes
                FROM platform_storage_config p
                WHERE p.config_id = 1
                """,
                (rs, rowNum) -> new PlatformBudgetDto(
                        rs.getLong("max_platform_bytes"),
                        rs.getLong("accounted_bytes"),
                        rs.getLong("allocated_quota_bytes"),
                        80));
    }

    private StorageSummaryDto queryStorageSummary() {
        PlatformBudgetDto budget = queryPlatformBudget();
        return jdbcTemplate.queryForObject("""
                SELECT
                    (SELECT COUNT(*) FROM files WHERE file_state = 'ACTIVE') AS active_files,
                    (SELECT COUNT(*) FROM files WHERE file_state = 'SOFT_DELETED') AS soft_deleted_files,
                    (SELECT COUNT(*) FROM file_versions WHERE version_state IN ('ACTIVE', 'SUPERSEDED')) AS retained_versions,
                    COALESCE(SUM(active_bytes), 0) AS active_bytes,
                    COALESCE(SUM(historical_bytes), 0) AS historical_bytes,
                    COALESCE(SUM(recycle_bin_bytes), 0) AS recycle_bin_bytes,
                    COALESCE(SUM(pending_cleanup_bytes), 0) AS pending_cleanup_bytes,
                    COALESCE(SUM(reserved_bytes), 0) AS reserved_bytes,
                    COALESCE(SUM(max_quota_bytes), 0) AS max_quota_bytes
                FROM storage_quotas
                """,
                (rs, rowNum) -> {
                    long active = rs.getLong("active_bytes");
                    long historical = rs.getLong("historical_bytes");
                    long recycle = rs.getLong("recycle_bin_bytes");
                    long cleanup = rs.getLong("pending_cleanup_bytes");
                    long reserved = rs.getLong("reserved_bytes");
                    long logicalUsed = active + historical + recycle + cleanup + reserved;
                    return new StorageSummaryDto(
                            rs.getLong("active_files"),
                            rs.getLong("soft_deleted_files"),
                            rs.getLong("retained_versions"),
                            active,
                            historical,
                            recycle,
                            cleanup,
                            reserved,
                            logicalUsed,
                            rs.getLong("max_quota_bytes"),
                            false,
                            budget != null ? budget.maxPlatformBytes() : 0L,
                            budget != null ? budget.accountedBytes() : logicalUsed);
                });
    }

    private List<FileCategoryBreakdownDto> queryStorageByCategory() {
        return jdbcTemplate.query("""
                SELECT
                    content_type,
                    COUNT(*) AS version_count,
                    COALESCE(SUM(size_bytes), 0) AS total_bytes
                FROM file_versions
                WHERE version_state IN ('ACTIVE', 'SUPERSEDED')
                GROUP BY content_type
                ORDER BY total_bytes DESC, content_type ASC
                """,
                (rs, rowNum) -> {
                    String mime = rs.getString("content_type");
                    return new FileCategoryBreakdownDto(
                            labelForMime(mime),
                            mime,
                            rs.getLong("version_count"),
                            rs.getLong("total_bytes"));
                });
    }

    private TransferSummaryDto queryTransferSummary(DateWindow w) {
        Instant startedAt = jdbcTemplate.queryForObject(
                "SELECT collection_started_at FROM analytics_metadata WHERE id = 1",
                (rs, rowNum) -> {
                    Timestamp ts = rs.getTimestamp(1);
                    return ts != null ? ts.toInstant() : null;
                });

        return jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_ATTEMPT') AS upload_attempts,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED') AS uploads_succeeded,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_FAILED') AS uploads_failed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_REQUESTED') AS download_requests,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED') AS downloads_completed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_FAILED') AS downloads_failed,
                    COUNT(*) FILTER (WHERE event_type = 'FILE_SOFT_DELETED') AS files_soft_deleted,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED'), 0) AS incoming_bytes,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED'), 0) AS outgoing_bytes,
                    AVG(duration_ms) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED' AND duration_ms IS NOT NULL) AS avg_upload_ms,
                    AVG(duration_ms) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED' AND duration_ms IS NOT NULL) AS avg_download_ms
                FROM activity_events
                WHERE occurred_at >= ? AND occurred_at < ?
                """,
                (rs, rowNum) -> {
                    long upOk = rs.getLong("uploads_succeeded");
                    long upFail = rs.getLong("uploads_failed");
                    long dlOk = rs.getLong("downloads_completed");
                    long dlFail = rs.getLong("downloads_failed");
                    long totalOutcomes = upOk + upFail + dlOk + dlFail;
                    Double successRate = totalOutcomes == 0L
                            ? null
                            : ((upOk + dlOk) * 100.0) / totalOutcomes;
                    return new TransferSummaryDto(
                            rs.getLong("upload_attempts"),
                            upOk,
                            upFail,
                            rs.getLong("download_requests"),
                            dlOk,
                            dlFail,
                            rs.getLong("files_soft_deleted"),
                            rs.getLong("incoming_bytes"),
                            rs.getLong("outgoing_bytes"),
                            rs.getObject("avg_upload_ms") != null ? rs.getDouble("avg_upload_ms") : null,
                            rs.getObject("avg_download_ms") != null ? rs.getDouble("avg_download_ms") : null,
                            successRate,
                            startedAt);
                },
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()));
    }

    private List<DailyTransferPointDto> queryDailyTransfers(DateWindow w) {
        return jdbcTemplate.query("""
                SELECT
                    (occurred_at AT TIME ZONE 'UTC')::date AS day_utc,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED') AS uploads_succeeded,
                    COUNT(*) FILTER (WHERE event_type = 'UPLOAD_FAILED') AS uploads_failed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED') AS downloads_completed,
                    COUNT(*) FILTER (WHERE event_type = 'DOWNLOAD_FAILED') AS downloads_failed,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'UPLOAD_SUCCEEDED'), 0) AS incoming_bytes,
                    COALESCE(SUM(bytes_transferred) FILTER (WHERE event_type = 'DOWNLOAD_STREAM_COMPLETED'), 0) AS outgoing_bytes
                FROM activity_events
                WHERE occurred_at >= ? AND occurred_at < ?
                GROUP BY day_utc
                ORDER BY day_utc ASC
                """,
                (rs, rowNum) -> {
                    Date d = rs.getDate("day_utc");
                    return new DailyTransferPointDto(
                            d.toLocalDate(),
                            rs.getLong("uploads_succeeded"),
                            rs.getLong("uploads_failed"),
                            rs.getLong("downloads_completed"),
                            rs.getLong("downloads_failed"),
                            rs.getLong("incoming_bytes"),
                            rs.getLong("outgoing_bytes"));
                },
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()));
    }

    private List<DailyCountPointDto> queryDailyRegistrations(DateWindow w) {
        return jdbcTemplate.query("""
                SELECT
                    (created_at AT TIME ZONE 'UTC')::date AS day_utc,
                    COUNT(*) AS count
                FROM users
                WHERE created_at >= ? AND created_at < ?
                GROUP BY day_utc
                ORDER BY day_utc ASC
                """,
                (rs, rowNum) -> new DailyCountPointDto(rs.getDate("day_utc").toLocalDate(), rs.getLong("count")),
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()));
    }

    private List<RecentActivityItemDto> queryRecentActivity(int limit, DateWindow w) {
        return jdbcTemplate.query("""
                SELECT
                    e.event_id,
                    e.owner_user_id,
                    u.email,
                    e.display_name,
                    e.event_type,
                    e.bytes_transferred,
                    e.duration_ms,
                    e.error_code,
                    e.occurred_at
                FROM activity_events e
                JOIN users u ON u.user_id = e.owner_user_id
                WHERE e.occurred_at >= ? AND e.occurred_at < ?
                ORDER BY e.occurred_at DESC, e.event_id ASC
                LIMIT ?
                """,
                (rs, rowNum) -> new RecentActivityItemDto(
                        rs.getObject("event_id", UUID.class),
                        rs.getObject("owner_user_id", UUID.class),
                        rs.getString("email"),
                        rs.getString("display_name"),
                        rs.getString("event_type"),
                        rs.getObject("bytes_transferred") != null ? rs.getLong("bytes_transferred") : null,
                        rs.getObject("duration_ms") != null ? rs.getLong("duration_ms") : null,
                        rs.getString("error_code"),
                        rs.getTimestamp("occurred_at").toInstant()),
                Timestamp.from(w.fromInstant()),
                Timestamp.from(w.toInstantExclusive()),
                limit);
    }

    private BackgroundJobSummaryDto queryJobSummary() {
        return jdbcTemplate.queryForObject("""
                SELECT
                    COUNT(*) FILTER (WHERE job_state = 'PENDING') AS pending_jobs,
                    COUNT(*) FILTER (WHERE job_state = 'CLAIMED') AS claimed_jobs,
                    COUNT(*) FILTER (WHERE job_state = 'PENDING' AND attempts > 0) AS retrying_jobs,
                    COUNT(*) FILTER (WHERE job_state = 'FAILED') AS failed_jobs,
                    COUNT(*) FILTER (WHERE job_state = 'SUCCEEDED') AS succeeded_jobs
                FROM background_jobs
                """,
                (rs, rowNum) -> new BackgroundJobSummaryDto(
                        rs.getLong("pending_jobs"),
                        rs.getLong("claimed_jobs"),
                        rs.getLong("retrying_jobs"),
                        rs.getLong("failed_jobs"),
                        rs.getLong("succeeded_jobs")));
    }

    private DateWindow resolveWindow(String range, String from, String to) {
        LocalDate todayUtc = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        if (from != null && !from.isBlank() && to != null && !to.isBlank()) {
            try {
                LocalDate start = LocalDate.parse(from.trim());
                LocalDate end = LocalDate.parse(to.trim());
                if (end.isBefore(start)) {
                    throw invalidParam("End date must not precede start date.");
                }
                long days = ChronoUnit.DAYS.between(start, end) + 1L;
                if (days > MAX_RANGE_DAYS) {
                    throw invalidParam("Custom date range must not exceed " + MAX_RANGE_DAYS + " days.");
                }
                return new DateWindow(
                        "custom",
                        start,
                        end,
                        start.atStartOfDay(ZoneOffset.UTC).toInstant(),
                        end.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
                        "UTC");
            } catch (DateTimeParseException ex) {
                throw invalidParam("Dates must use ISO format YYYY-MM-DD.");
            }
        }

        String preset = (range == null || range.isBlank()) ? "7d" : range.trim().toLowerCase(Locale.ROOT);
        LocalDate start = switch (preset) {
            case "today", "1d" -> todayUtc;
            case "7d" -> todayUtc.minusDays(6);
            case "30d" -> todayUtc.minusDays(29);
            default -> throw invalidParam("Unsupported range preset. Use today, 7d, 30d, or from/to.");
        };
        return new DateWindow(
                preset.equals("1d") ? "today" : preset,
                start,
                todayUtc,
                start.atStartOfDay(ZoneOffset.UTC).toInstant(),
                todayUtc.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant(),
                "UTC");
    }

    private static String labelForMime(String mime) {
        if (mime == null) {
            return "Other";
        }
        return switch (mime) {
            case "application/pdf" -> "PDF";
            case "text/plain" -> "Text";
            case "text/csv" -> "CSV";
            case "image/png", "image/jpeg", "image/webp" -> "Images";
            case "video/mp4" -> "Video";
            case "application/vnd.openxmlformats-officedocument.wordprocessingml.document" -> "Word";
            case "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" -> "Excel";
            case "application/vnd.openxmlformats-officedocument.presentationml.presentation" -> "PowerPoint";
            default -> "Other";
        };
    }

    private static String buildLikePattern(String searchQuery) {
        if (searchQuery == null || searchQuery.isBlank()) {
            return null;
        }
        String trimmed = searchQuery.trim();
        if (trimmed.length() > 100) {
            throw invalidParam("Search query must not exceed 100 characters.");
        }
        String escaped = trimmed.toLowerCase(Locale.ROOT)
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
        return "%" + escaped + "%";
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "ALL" -> null;
            case "PENDING_APPROVAL", "APPROVED", "REJECTED", "SUSPENDED", "PENDING_DELETION", "PURGING", "PURGED" -> upper;
            default -> throw invalidParam(
                    "Unsupported status filter. Use ALL, PENDING_APPROVAL, APPROVED, REJECTED, SUSPENDED, PENDING_DELETION, PURGING, or PURGED.");
        };
    }

    private static ApiException invalidParam(String detail) {
        return new ApiException(
                HttpStatus.BAD_REQUEST, "invalid-parameter", "Invalid Request Parameter",
                detail, "INVALID_PARAMETER");
    }
}
