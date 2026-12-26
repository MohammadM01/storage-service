package com.objectstorage.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProductionConfigurationValidatorTest {

    private MockEnvironment validProdEnv() {
        return new MockEnvironment()
                .withProperty("DB_SSLMODE", "verify-full")
                .withProperty("spring.flyway.enabled", "false")
                .withProperty("app.demo.enabled", "false")
                .withProperty("app.sharing.public-base-url", "https://obstrix.example.com")
                .withProperty("server.servlet.session.cookie.secure", "true")
                .withProperty("server.forward-headers-strategy", "framework")
                .withProperty("app.sessions.trusted-proxies", "172.16.0.0/12")
                .withProperty("app.rate-limit.store", "postgres")
                .withProperty("storage.s3.enabled", "true")
                .withProperty("storage.s3.endpoint", "https://s3.us-east-005.backblazeb2.com")
                .withProperty("storage.s3.bucket", "obstrix-prod-bucket")
                .withProperty("storage.s3.access-key", "synthetic-access-key")
                .withProperty("storage.s3.secret-key", "synthetic-secret-key")
                .withProperty("storage.s3.cors-allowed-origins", "https://obstrix.example.com")
                .withProperty("spring.mail.host", "smtp-relay.brevo.com")
                .withProperty("spring.mail.port", "587")
                .withProperty("spring.mail.properties.mail.smtp.auth", "true")
                .withProperty("spring.mail.properties.mail.smtp.starttls.enable", "true")
                .withProperty("app.email-verification.from-address", "no-reply@obstrix.example.com")
                .withProperty("malware.scan.enabled", "true")
                .withProperty("malware.scan.host", "clamav")
                .withProperty("app.cleanup.enabled", "true")
                .withProperty("app.multipart.worker-enabled", "true")
                .withProperty("malware.scan.worker-enabled", "true")
                .withProperty("app.bulk.worker-enabled", "true")
                .withProperty("app.security-monitoring.worker-enabled", "true");
    }

    @Test
    void acceptsCompleteHardenedProductionConfiguration() {
        List<String> errors = ProductionConfigurationValidator.validate(validProdEnv(), false);
        assertTrue(errors.isEmpty(), () -> "Expected zero errors, got: " + errors);
    }

    @Test
    void migrationOnlyAllowsMissingRuntimeServicesButStillEnforcesDbTls() {
        MockEnvironment migEnv = new MockEnvironment()
                .withProperty("DB_SSLMODE", "verify-full");
        assertTrue(ProductionConfigurationValidator.validate(migEnv, true).isEmpty());

        MockEnvironment insecureMig = new MockEnvironment()
                .withProperty("DB_SSLMODE", "disable");
        List<String> errs = ProductionConfigurationValidator.validate(insecureMig, true);
        assertFalse(errs.isEmpty());
        assertTrue(errs.stream().anyMatch(e -> e.contains("DB_SSLMODE")));
    }

    @Test
    void rejectsMailpitLocalhostInsecureCookiesDisabledScanWildcardProxyAndHttpUrls() {
        MockEnvironment bad = validProdEnv()
                .withProperty("spring.flyway.enabled", "true")
                .withProperty("app.demo.enabled", "true")
                .withProperty("app.sharing.public-base-url", "http://localhost:5174")
                .withProperty("server.servlet.session.cookie.secure", "false")
                .withProperty("server.forward-headers-strategy", "none")
                .withProperty("app.sessions.trusted-proxies", "0.0.0.0/0")
                .withProperty("storage.s3.endpoint", "http://127.0.0.1:9333")
                .withProperty("storage.s3.cors-allowed-origins", "*")
                .withProperty("spring.mail.host", "127.0.0.1")
                .withProperty("spring.mail.port", "1025")
                .withProperty("spring.mail.properties.mail.smtp.auth", "false")
                .withProperty("spring.mail.properties.mail.smtp.starttls.enable", "false")
                .withProperty("app.email-verification.from-address", "no-reply@obstrix.local")
                .withProperty("malware.scan.host", "127.0.0.1")
                .withProperty("malware.scan.worker-enabled", "false")
                .withProperty("app.maintenance.cron-secret", "short");

        List<String> errs = ProductionConfigurationValidator.validate(bad, false);
        assertTrue(errs.stream().anyMatch(e -> e.contains("FLYWAY_ENABLED")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("DEMO_MODE_ENABLED")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("APP_PUBLIC_BASE_URL")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SESSION_COOKIE_SECURE")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("FORWARD_HEADERS_STRATEGY")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SESSION_TRUSTED_PROXIES")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("S3_ENDPOINT")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("S3_CORS_ALLOWED_ORIGINS")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SMTP_HOST")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SMTP_PORT")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SMTP_AUTH")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("SMTP_STARTTLS")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("EMAIL_FROM_ADDRESS")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("CLAMAV_HOST")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("CRON_SECRET")), errs.toString());
        // Never leak secret value itself!
        assertFalse(errs.toString().contains("synthetic-secret-key"));
    }

    @Test
    void rejectsDisabledMalwareScanningAndScaleToZeroWithoutCronSecret() {
        MockEnvironment noScan = validProdEnv().withProperty("malware.scan.enabled", "false");
        assertTrue(ProductionConfigurationValidator.validate(noScan, false)
                .stream().anyMatch(e -> e.contains("MALWARE_SCAN_ENABLED")));

        MockEnvironment noCron = validProdEnv()
                .withProperty("app.cleanup.enabled", "false")
                .withProperty("app.maintenance.cron-secret", "");
        assertTrue(ProductionConfigurationValidator.validate(noCron, false)
                .stream().anyMatch(e -> e.contains("CRON_SECRET")));

        MockEnvironment withCron = validProdEnv()
                .withProperty("app.cleanup.enabled", "false")
                .withProperty("app.maintenance.cron-secret", "a".repeat(32));
        assertTrue(ProductionConfigurationValidator.validate(withCron, false).isEmpty());
    }

    @Test
    void restrictedModeAllowsMissingClamAvOnlyWhenScanningRemainsEnabled() {
        MockEnvironment restricted = validProdEnv()
                .withProperty("malware.scan.restricted-uploads-disabled", "true")
                .withProperty("malware.scan.host", "");
        assertTrue(ProductionConfigurationValidator.validate(restricted, false).isEmpty(),
                "Explicit restricted mode should boot with uploads paused when MALWARE_SCAN_ENABLED=true");

        MockEnvironment restrictedButBypassed = restricted
                .withProperty("malware.scan.enabled", "false");
        assertTrue(ProductionConfigurationValidator.validate(restrictedButBypassed, false)
                .stream().anyMatch(e -> e.contains("MALWARE_SCAN_ENABLED")),
                "Restricted mode must never allow disabling malware scanning");

        MockEnvironment normalWithoutClam = validProdEnv()
                .withProperty("malware.scan.restricted-uploads-disabled", "false")
                .withProperty("malware.scan.host", "");
        assertTrue(ProductionConfigurationValidator.validate(normalWithoutClam, false)
                .stream().anyMatch(e -> e.contains("CLAMAV_HOST")),
                "Default production mode must still require private CLAMAV_HOST");
    }

    @Test
    void vercelProxyModeAllowsEmptyTrustedProxiesButStillRejectsWildcards() {
        MockEnvironment vercelEnv = validProdEnv()
                .withProperty("app.sessions.trusted-proxies", "")
                .withProperty("app.sessions.vercel-proxy-enabled", "true")
                .withProperty("malware.scan.restricted-uploads-disabled", "true")
                .withProperty("malware.scan.host", "");
        assertTrue(ProductionConfigurationValidator.validate(vercelEnv, false).isEmpty(),
                "Vercel proxy mode + restricted uploads should pass prod validation");

        MockEnvironment vercelWildcard = vercelEnv
                .withProperty("app.sessions.trusted-proxies", "0.0.0.0/0");
        assertTrue(ProductionConfigurationValidator.validate(vercelWildcard, false)
                .stream().anyMatch(e -> e.contains("SESSION_TRUSTED_PROXIES")),
                "Wildcard trusted proxies must stay rejected even in Vercel mode");

        MockEnvironment nonVercelEmpty = validProdEnv()
                .withProperty("app.sessions.trusted-proxies", "")
                .withProperty("app.sessions.vercel-proxy-enabled", "false");
        assertTrue(ProductionConfigurationValidator.validate(nonVercelEmpty, false)
                .stream().anyMatch(e -> e.contains("SESSION_TRUSTED_PROXIES")));
    }

    @Test
    void vercelSandboxProviderValidatesOidcOrTokenSnapshotAndHttpsApiBase() {
        MockEnvironment validStaticToken = validProdEnv()
                .withProperty("malware.scan.provider", "vercel-sandbox")
                .withProperty("malware.scan.host", "")
                .withProperty("malware.scan.sandbox-api-base-url", "https://api.vercel.com")
                .withProperty("malware.scan.sandbox-token", "synthetic-token")
                .withProperty("malware.scan.sandbox-snapshot-id", "snap_123");
        assertTrue(ProductionConfigurationValidator.validate(validStaticToken, false).isEmpty(),
                "Valid OBSTRIX_SANDBOX_TOKEN config must pass without CLAMAV_HOST");

        MockEnvironment validOidc = validProdEnv()
                .withProperty("malware.scan.provider", "vercel-sandbox")
                .withProperty("malware.scan.host", "")
                .withProperty("malware.scan.sandbox-api-base-url", "https://api.vercel.com")
                .withProperty("malware.scan.vercel-oidc-token", "synthetic-oidc-jwt")
                .withProperty("malware.scan.sandbox-snapshot-id", "snap_123");
        assertTrue(ProductionConfigurationValidator.validate(validOidc, false).isEmpty(),
                "System-managed VERCEL_OIDC_TOKEN must satisfy sandbox auth without static token");

        MockEnvironment missingFields = validProdEnv()
                .withProperty("malware.scan.provider", "vercel-sandbox")
                .withProperty("malware.scan.host", "")
                .withProperty("malware.scan.sandbox-api-base-url", "http://api.vercel.com")
                .withProperty("malware.scan.sandbox-token", "")
                .withProperty("malware.scan.vercel-oidc-token", "")
                .withProperty("malware.scan.sandbox-snapshot-id", "")
                .withProperty("malware.scan.sandbox-allowed-domain", "*.backblazeb2.com");
        List<String> errs = ProductionConfigurationValidator.validate(missingFields, false);
        assertTrue(errs.stream().anyMatch(e -> e.contains("OBSTRIX_SANDBOX_API_BASE_URL")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("VERCEL_OIDC_TOKEN") && e.contains("OBSTRIX_SANDBOX_TOKEN")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("OBSTRIX_SANDBOX_SNAPSHOT_ID")), errs.toString());
        assertTrue(errs.stream().anyMatch(e -> e.contains("OBSTRIX_SANDBOX_ALLOWED_DOMAIN")), errs.toString());
    }
}
