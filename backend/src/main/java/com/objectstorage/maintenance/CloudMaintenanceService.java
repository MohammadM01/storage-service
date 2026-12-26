package com.objectstorage.maintenance;

import com.objectstorage.file.BulkOperationWorker;
import com.objectstorage.file.BulkOperationWorker.BulkRunSummary;
import com.objectstorage.file.ObjectCleanupWorker;
import com.objectstorage.file.ObjectCleanupWorker.CleanupRunSummary;
import com.objectstorage.identity.AccountDeletionService;
import com.objectstorage.identity.EmailVerificationService;
import com.objectstorage.identity.MfaService;
import com.objectstorage.identity.PasswordResetService;
import com.objectstorage.identity.PostgresRateLimiter;
import com.objectstorage.identity.UserSessionService;
import com.objectstorage.navigation.NavigationService;
import com.objectstorage.scanning.MalwareScanner;
import com.objectstorage.scanning.VercelSandboxMalwareScanner;
import com.objectstorage.security.SecurityEventService;
import com.objectstorage.sharing.ShareService;
import com.objectstorage.upload.MalwareScanWorker;
import com.objectstorage.upload.MalwareScanWorker.ScanBatchSummary;
import com.objectstorage.upload.MultipartExpiryWorker;
import com.objectstorage.upload.MultipartExpiryWorker.ExpirySweepSummary;
import com.objectstorage.upload.MultipartVerificationWorker;
import com.objectstorage.upload.MultipartVerificationWorker.VerificationSummary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Instant;
import java.util.Objects;

/**
 * Orchestrates idempotent, lease-safe maintenance sweeps suitable for daily Vercel Cron
 * invocation on scale-to-zero deployments. Reuses the exact existing durable workers
 * ({@code SKIP LOCKED}, fencing tokens, and exact-once quota accounting).
 */
@Service
public class CloudMaintenanceService {

    private static final Logger log = LoggerFactory.getLogger(CloudMaintenanceService.class);

    private final MultipartVerificationWorker verificationWorker;
    private final MalwareScanWorker malwareScanWorker;
    private final MultipartExpiryWorker expiryWorker;
    private final ObjectCleanupWorker cleanupWorker;
    private final BulkOperationWorker bulkOperationWorker;
    private final EmailVerificationService emailVerificationService;
    private final PasswordResetService passwordResetService;
    private final AccountDeletionService accountDeletionService;
    private final MfaService mfaService;
    private final UserSessionService userSessionService;
    private final ObjectProvider<PostgresRateLimiter> postgresRateLimiterProvider;
    private final SecurityEventService securityEventService;
    private final NavigationService navigationService;
    private final ShareService shareService;
    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private ObjectProvider<MalwareScanner> malwareScannerProvider;

    @Autowired(required = false)
    void setMalwareScannerProvider(ObjectProvider<MalwareScanner> malwareScannerProvider) {
        this.malwareScannerProvider = malwareScannerProvider;
    }

    CloudMaintenanceService(MultipartVerificationWorker verificationWorker,
                            MalwareScanWorker malwareScanWorker,
                            MultipartExpiryWorker expiryWorker,
                            ObjectCleanupWorker cleanupWorker,
                            BulkOperationWorker bulkOperationWorker,
                            EmailVerificationService emailVerificationService,
                            PasswordResetService passwordResetService,
                            AccountDeletionService accountDeletionService,
                            MfaService mfaService,
                            UserSessionService userSessionService,
                            ObjectProvider<PostgresRateLimiter> postgresRateLimiterProvider,
                            SecurityEventService securityEventService,
                            NavigationService navigationService,
                            ShareService shareService,
                            JdbcTemplate jdbcTemplate,
                            Clock clock) {
        this.verificationWorker = Objects.requireNonNull(verificationWorker);
        this.malwareScanWorker = Objects.requireNonNull(malwareScanWorker);
        this.expiryWorker = Objects.requireNonNull(expiryWorker);
        this.cleanupWorker = Objects.requireNonNull(cleanupWorker);
        this.bulkOperationWorker = Objects.requireNonNull(bulkOperationWorker);
        this.emailVerificationService = Objects.requireNonNull(emailVerificationService);
        this.passwordResetService = Objects.requireNonNull(passwordResetService);
        this.accountDeletionService = Objects.requireNonNull(accountDeletionService);
        this.mfaService = Objects.requireNonNull(mfaService);
        this.userSessionService = Objects.requireNonNull(userSessionService);
        this.postgresRateLimiterProvider = Objects.requireNonNull(postgresRateLimiterProvider);
        this.securityEventService = Objects.requireNonNull(securityEventService);
        this.navigationService = Objects.requireNonNull(navigationService);
        this.shareService = Objects.requireNonNull(shareService);
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate);
        this.clock = Objects.requireNonNull(clock);
    }

    public record MaintenanceReport(
            Instant executedAt,
            VerificationSummary verifications,
            ScanBatchSummary malwareScans,
            ExpirySweepSummary multipartExpiry,
            int expiredTrashTransitioned,
            CleanupRunSummary objectCleanup,
            int expiredSessionsDeleted,
            int expiredVerificationTokensDeleted,
            int expiredPasswordResetTokensDeleted,
            int expiredMfaRecordsDeleted,
            int expiredSessionMetadataDeleted,
            int expiredLoginHistoryDeleted,
            int expiredRateLimitRecordsDeleted,
            int securityEmailsSent,
            int expiredSecurityRecordsDeleted,
            int accountsPurged,
            BulkRunSummary bulkOperations,
            int expiredRecentAccessDeleted,
            int expiredShareRedemptionsDeleted
    ) {
    }

    public MaintenanceReport runAll() {
        Instant now = clock.instant();
        if (malwareScannerProvider != null
                && malwareScannerProvider.getIfAvailable() instanceof VercelSandboxMalwareScanner sandboxScanner) {
            try {
                var refresh = sandboxScanner.refreshSignaturesIfNeeded();
                log.info("Vercel Sandbox signature maintenance status={} snapshotId={} pruned={}",
                        refresh.status(), refresh.snapshotId(), refresh.prunedCount());
            } catch (RuntimeException ex) {
                log.warn("Vercel Sandbox signature refresh skipped (type={})", ex.getClass().getSimpleName());
            }
        }
        VerificationSummary verifications = verificationWorker.runVerificationBatch();
        ScanBatchSummary malwareScans = malwareScanWorker.runScanBatch();
        ExpirySweepSummary expiry = expiryWorker.runExpirySweep();
        int trashTransitioned = cleanupWorker.sweepExpiredTrash();
        CleanupRunSummary cleanup = cleanupWorker.runCleanupBatch();
        BulkRunSummary bulkSummary = bulkOperationWorker.runBatch();
        var purgeSummary = accountDeletionService.sweepAndPurgeDueAccounts();
        int sessionsDeleted = jdbcTemplate.update(
                "DELETE FROM SPRING_SESSION WHERE EXPIRY_TIME < ?",
                now.toEpochMilli());
        int verificationTokensDeleted = emailVerificationService.cleanupExpiredTokensBatch();
        int passwordResetTokensDeleted = passwordResetService.cleanupExpiredTokensBatch();
        int mfaRecordsDeleted = mfaService.cleanupExpiredRecordsBatch();
        var sessionCleanup = userSessionService.cleanupExpiredRecordsBatch();
        int rateLimitDeleted = 0;
        PostgresRateLimiter pgLimiter = postgresRateLimiterProvider.getIfAvailable();
        if (pgLimiter != null) {
            var rlSummary = pgLimiter.cleanupExpiredRecordsBatch();
            rateLimitDeleted = rlSummary.deletedWindows() + rlSummary.deletedBuckets();
        }
        var outboxSummary = securityEventService.processOutboxBatch();
        var secCleanup = securityEventService.cleanupExpiredRecordsBatch();
        int expiredRecentDeleted = navigationService.cleanupExpiredRecentAccessBatch();
        int expiredShareRedemptionsDeleted = shareService.cleanupOldRedemptionsBatch();
        return new MaintenanceReport(
                now, verifications, malwareScans, expiry, trashTransitioned, cleanup,
                sessionsDeleted, verificationTokensDeleted, passwordResetTokensDeleted,
                mfaRecordsDeleted, sessionCleanup.deletedUserSessions(), sessionCleanup.deletedLoginHistory(),
                rateLimitDeleted, outboxSummary.sent(),
                secCleanup.deletedEvents() + secCleanup.deletedNotifications() + secCleanup.deletedOutbox(),
                purgeSummary.accountsPurged(),
                bulkSummary,
                expiredRecentDeleted,
                expiredShareRedemptionsDeleted);
    }
}
