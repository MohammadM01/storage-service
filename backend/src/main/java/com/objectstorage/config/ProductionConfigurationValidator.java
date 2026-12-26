package com.objectstorage.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Fail-closed startup guard active strictly under the {@code prod} Spring profile
 * ({@code SPRING_PROFILES_ACTIVE=cloud,prod}).
 *
 * Prevents accidental deployment with local development defaults (Mailpit, localhost S3,
 * HTTP public URLs, insecure cookies, disabled malware scanning, missing maintenance secret,
 * wildcard CORS/proxy trust, or dev demo mode).
 *
 * Skips runtime-only service checks when {@code app.migration-only=true} so schema migrations
 * can execute cleanly without requiring SMTP, ClamAV, or proxy runtime configuration.
 * Never logs or includes secret values in error messages.
 */
@Component
@Profile("prod")
public class ProductionConfigurationValidator implements InitializingBean {

    private static final Set<String> LOCAL_HOSTS = Set.of("localhost", "127.0.0.1", "::1", "[::1]", "0.0.0.0", "mailpit");

    private final Environment env;

    public ProductionConfigurationValidator(Environment env) {
        this.env = Objects.requireNonNull(env, "env must not be null");
    }

    @Override
    public void afterPropertiesSet() {
        boolean migrationOnly = env.getProperty("app.migration-only", Boolean.class, false);
        List<String> errors = validate(env, migrationOnly);
        if (!errors.isEmpty()) {
            throw new IllegalStateException(
                    "OBSTRIX production configuration rejected (" + errors.size() + " violation(s)):\n - "
                            + String.join("\n - ", errors));
        }
    }

    public static List<String> validate(Environment env, boolean migrationOnly) {
        List<String> errors = new ArrayList<>();

        // Always enforce DB TLS verification in prod (even for migration-only runs).
        String sslMode = lower(env.getProperty("spring.datasource.hikari.data-source-properties.sslmode",
                env.getProperty("DB_SSLMODE", "")));
        if (!"verify-full".equals(sslMode) && !"verify-ca".equals(sslMode)) {
            errors.add("DB_SSLMODE must be 'verify-full' or 'verify-ca' in production.");
        }

        if (migrationOnly) {
            return errors;
        }

        if (env.getProperty("spring.flyway.enabled", Boolean.class, false)) {
            errors.add("FLYWAY_ENABLED must be false during production runtime (run migrations separately with --app.migration-only=true).");
        }
        if (env.getProperty("app.demo.enabled", Boolean.class, false)) {
            errors.add("DEMO_MODE_ENABLED must be false in production.");
        }

        // Public application URL: HTTPS and non-local.
        String publicUrl = trim(env.getProperty("app.sharing.public-base-url",
                env.getProperty("APP_PUBLIC_BASE_URL", "")));
        validateHttpsPublicUrl("APP_PUBLIC_BASE_URL", publicUrl, errors);

        // Session cookie security.
        if (!env.getProperty("server.servlet.session.cookie.secure", Boolean.class, false)) {
            errors.add("SESSION_COOKIE_SECURE must be true in production.");
        }

        // Forwarded header strategy & proxy trust.
        String fwd = lower(env.getProperty("server.forward-headers-strategy", "none"));
        if (!"framework".equals(fwd) && !"native".equals(fwd)) {
            errors.add("FORWARD_HEADERS_STRATEGY must be 'framework' or 'native' behind a production HTTPS reverse proxy.");
        }
        String trustedProxies = trim(env.getProperty("app.sessions.trusted-proxies", ""));
        boolean vercelProxyEnabled = env.getProperty("app.sessions.vercel-proxy-enabled", Boolean.class, false);
        if (trustedProxies.isEmpty()) {
            if (!vercelProxyEnabled) {
                errors.add("SESSION_TRUSTED_PROXIES must specify explicit reverse-proxy IP/CIDR entries in production (or set VERCEL_PROXY_MODE=true strictly on Vercel).");
            }
        } else if (trustedProxies.contains("*") || trustedProxies.contains("0.0.0.0/0") || trustedProxies.contains("::/0")) {
            errors.add("SESSION_TRUSTED_PROXIES must not use wildcard or 0.0.0.0/0 / ::/0 ranges.");
        }

        // Rate limiter store.
        String rlStore = lower(env.getProperty("app.rate-limit.store", "postgres"));
        if (!"postgres".equals(rlStore)) {
            errors.add("RATE_LIMIT_STORE must be 'postgres' in production.");
        }

        // Object storage (external private HTTPS S3-compatible endpoint).
        if (!env.getProperty("storage.s3.enabled", Boolean.class, false)) {
            errors.add("STORAGE_S3_ENABLED must be true in production.");
        } else {
            String s3Endpoint = trim(env.getProperty("storage.s3.endpoint", ""));
            validateHttpsPublicUrl("S3_ENDPOINT", s3Endpoint, errors);
            if (isBlank(env.getProperty("storage.s3.bucket", ""))) {
                errors.add("S3_BUCKET is required in production.");
            }
            if (isBlank(env.getProperty("storage.s3.access-key", ""))
                    || isBlank(env.getProperty("storage.s3.secret-key", ""))) {
                errors.add("S3_ACCESS_KEY and S3_SECRET_KEY are required in production.");
            }
            String corsOrigins = trim(env.getProperty("storage.s3.cors-allowed-origins", ""));
            if (corsOrigins.contains("*")) {
                errors.add("S3_CORS_ALLOWED_ORIGINS must not contain wildcards in production.");
            }
            if (!corsOrigins.isEmpty()) {
                for (String origin : corsOrigins.split(",")) {
                    String o = origin.trim();
                    if (!o.isEmpty()) {
                        validateHttpsPublicUrl("S3_CORS_ALLOWED_ORIGINS entry", o, errors);
                    }
                }
            }
        }

        // SMTP (reject Mailpit / localhost / plaintext SMTP).
        String smtpHost = lower(env.getProperty("spring.mail.host", ""));
        int smtpPort = env.getProperty("spring.mail.port", Integer.class, 0);
        boolean smtpAuth = env.getProperty("spring.mail.properties.mail.smtp.auth", Boolean.class, false);
        boolean smtpStartTls = env.getProperty("spring.mail.properties.mail.smtp.starttls.enable", Boolean.class, false);
        if (smtpHost.isEmpty() || LOCAL_HOSTS.contains(smtpHost)) {
            errors.add("SMTP_HOST must point to a real external SMTP server (not blank, localhost, or Mailpit).");
        }
        if (smtpPort <= 0 || smtpPort == 1025) {
            errors.add("SMTP_PORT must be a valid production SMTP port (not 1025 Mailpit).");
        }
        if (!smtpAuth) {
            errors.add("SMTP_AUTH must be true in production.");
        }
        if (smtpPort != 465 && !smtpStartTls) {
            errors.add("SMTP_STARTTLS must be true in production for non-SMTPS ports.");
        }
        String fromAddr = lower(env.getProperty("app.email-verification.from-address", ""));
        if (fromAddr.isEmpty() || fromAddr.endsWith(".local") || !fromAddr.contains("@")) {
            errors.add("EMAIL_FROM_ADDRESS must be a valid real sender domain (not .local).");
        }

        // Malware scanning (must stay enabled; supports ClamAV TCP, ephemeral Vercel Sandbox, or explicit restricted mode).
        boolean restrictedUploadsDisabled =
                env.getProperty("malware.scan.restricted-uploads-disabled", Boolean.class, false);
        if (!env.getProperty("malware.scan.enabled", Boolean.class, true)) {
            errors.add("MALWARE_SCAN_ENABLED must be true in production.");
        } else if (!restrictedUploadsDisabled) {
            String scanProvider = lower(env.getProperty("malware.scan.provider", "clamav"));
            if ("vercel-sandbox".equals(scanProvider)) {
                String apiBase = trim(env.getProperty("malware.scan.sandbox-api-base-url", "https://api.vercel.com"));
                validateHttpsPublicUrl("OBSTRIX_SANDBOX_API_BASE_URL", apiBase, errors);
                boolean hasOidc = !isBlank(env.getProperty("malware.scan.vercel-oidc-token", ""))
                        || !isBlank(env.getProperty("VERCEL_OIDC_TOKEN", ""));
                boolean hasToken = !isBlank(env.getProperty("malware.scan.sandbox-token", ""))
                        || !isBlank(env.getProperty("OBSTRIX_SANDBOX_TOKEN", ""));
                if (!hasOidc && !hasToken) {
                    errors.add("VERCEL_OIDC_TOKEN or OBSTRIX_SANDBOX_TOKEN is required when MALWARE_SCAN_PROVIDER=vercel-sandbox.");
                }
                if (isBlank(env.getProperty("malware.scan.sandbox-snapshot-id", ""))) {
                    errors.add("OBSTRIX_SANDBOX_SNAPSHOT_ID is required when MALWARE_SCAN_PROVIDER=vercel-sandbox.");
                }
                String allowedDomain = trim(env.getProperty("malware.scan.sandbox-allowed-domain", ""));
                if (allowedDomain.contains("*")) {
                    errors.add("OBSTRIX_SANDBOX_ALLOWED_DOMAIN must not contain wildcards.");
                }
            } else if ("clamav".equals(scanProvider)) {
                String clamHost = lower(env.getProperty("malware.scan.host", ""));
                if (clamHost.isEmpty() || LOCAL_HOSTS.contains(clamHost)) {
                    errors.add("CLAMAV_HOST must reference a private scanner service hostname (not blank or loopback).");
                }
            } else {
                errors.add("MALWARE_SCAN_PROVIDER must be 'clamav' or 'vercel-sandbox'.");
            }
        }

        // Background recovery strategy: either all core workers enabled OR strong CRON_SECRET set.
        boolean allCoreWorkersOn =
                env.getProperty("app.cleanup.enabled", Boolean.class, false)
                        && env.getProperty("app.multipart.worker-enabled", Boolean.class, false)
                        && env.getProperty("malware.scan.worker-enabled", Boolean.class, false)
                        && env.getProperty("app.bulk.worker-enabled", Boolean.class, false)
                        && env.getProperty("app.security-monitoring.worker-enabled", Boolean.class, false);
        if (!allCoreWorkersOn) {
            String cronSecret = trim(env.getProperty("app.maintenance.cron-secret", ""));
            if (cronSecret.length() < 32) {
                errors.add("CRON_SECRET (min 32 characters) is required when any background worker is disabled.");
            }
        }

        return errors;
    }

    private static void validateHttpsPublicUrl(String name, String value, List<String> errors) {
        if (value == null || value.isBlank()) {
            errors.add(name + " is required in production.");
            return;
        }
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme())) {
                errors.add(name + " must use https:// in production.");
                return;
            }
            String host = lower(uri.getHost());
            if (host.isEmpty() || LOCAL_HOSTS.contains(host)) {
                errors.add(name + " must not target localhost or loopback in production.");
            }
        } catch (IllegalArgumentException ex) {
            errors.add(name + " is not a valid URI.");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String lower(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT);
    }
}
