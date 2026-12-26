<#
.SYNOPSIS
    Safe preflight inspection and Flyway migration runner for OBSTRIX cloud PostgreSQL (Neon).
.DESCRIPTION
    1. Loads .env.cloud privately (NEVER prints passwords, keys, or connection strings).
    2. Requires direct (non-pooled) FLYWAY_URL with strict TLS (sslmode=verify-full).
    3. Connects read-only to inspect current_database(), existing tables, and flyway_schema_history.
    4. Refuses unexpected database names (must match -ExpectedDatabase) and unrelated non-OBSTRIX tables.
    5. Refuses to run unless -Apply is explicitly supplied. NEVER runs Flyway clean or destructive resets.
#>
param(
    [string]$EnvFile = "",
    [string]$ExpectedDatabase = "",
    [switch]$Apply
)
$ErrorActionPreference = "Stop"
if ([string]::IsNullOrWhiteSpace($EnvFile)) {
    $EnvFile = Join-Path (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path ".env.cloud"
}

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing $EnvFile. Configure OBSTRIX cloud variables first."
    exit 1
}

$vars = @{}
Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line -match '^([A-Z0-9_]+)=(.*)$') {
        $vars[$Matches[1].Trim()] = $Matches[2].Trim().Trim('"').Trim("'")
    }
}

$flyUrl = $vars["FLYWAY_URL"]
$flyUser = if ($vars["FLYWAY_USERNAME"]) { $vars["FLYWAY_USERNAME"] } else { $vars["DB_USERNAME"] }
$flyPass = if ($vars["FLYWAY_PASSWORD"]) { $vars["FLYWAY_PASSWORD"] } else { $vars["DB_PASSWORD"] }

if ([string]::IsNullOrWhiteSpace($flyUrl) -or [string]::IsNullOrWhiteSpace($flyUser) -or [string]::IsNullOrWhiteSpace($flyPass)) {
    Write-Output "MISSING_OR_EMPTY: FLYWAY_URL, DB_USERNAME/FLYWAY_USERNAME, DB_PASSWORD/FLYWAY_PASSWORD"
    exit 2
}
if (-not $flyUrl.StartsWith("jdbc:postgresql://")) {
    Write-Output "INVALID_SCHEME: FLYWAY_URL must start with jdbc:postgresql://"
    exit 3
}
if ($flyUrl -match '://[^/@]+@') {
    Write-Output "INVALID_EMBEDDED_CREDS: Do not embed credentials inside FLYWAY_URL."
    exit 3
}
if ($flyUrl -match '-pooler\.') {
    Write-Output "FLYWAY_ERROR: FLYWAY_URL must point to the DIRECT (non-pooled) PostgreSQL endpoint."
    exit 3
}
if ($flyUrl -notmatch 'sslmode=verify-full') {
    Write-Output "TLS_ERROR: FLYWAY_URL must enforce sslmode=verify-full for strict certificate and hostname verification."
    exit 3
}
if ([string]::IsNullOrWhiteSpace($ExpectedDatabase)) {
    Write-Output "TARGET_REQUIRED: Pass -ExpectedDatabase <exact-neon-db-name> to confirm target OBSTRIX database identity."
    exit 4
}

$javaHome = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$javaExe = Join-Path $javaHome "bin\java.exe"
$pgJar = Get-ChildItem -Path (Join-Path $env:USERPROFILE ".m2\repository\org\postgresql\postgresql") -Filter "postgresql-*.jar" -Recurse |
    Where-Object { $_.Name -notmatch 'sources|javadoc' } |
    Sort-Object FullName -Descending |
    Select-Object -First 1
if (-not (Test-Path $javaExe) -or -not $pgJar) {
    Write-Error "Requires Temurin JDK 21 and cached PostgreSQL JDBC driver in ~/.m2."
    exit 5
}

$tmpDir = Join-Path $env:TEMP ("obstrix-migrate-probe-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null
try {
    $probeSrc = @'
import java.sql.*;
import java.util.*;

public class MigrationPreflight {
    private static final Set<String> KNOWN_TABLES = Set.of(
        "flyway_schema_history", "spring_session", "spring_session_attributes",
        "users", "recovery_tokens", "email_verification_tokens", "password_reset_tokens",
        "user_mfa_totp", "mfa_recovery_codes", "mfa_challenges", "mfa_audit_events",
        "user_sessions", "login_history_events", "rate_limit_windows", "rate_limit_buckets",
        "security_events", "user_notifications", "notification_preferences", "security_email_outbox",
        "storage_quotas", "files", "file_versions", "folders", "folder_upload_batches",
        "folder_upload_batch_folders", "bulk_operations", "bulk_operation_items",
        "user_stars", "user_recent_files", "user_pinned_folders", "user_navigation_preferences",
        "upload_sessions", "upload_parts", "quota_reservations", "share_links",
        "share_download_redemptions", "resource_shares",
        "background_jobs", "analytics_metadata", "activity_events", "admin_audit_logs",
        "platform_storage_config"
    );

    public static void main(String[] args) throws Exception {
        String expectedDb = args[0];
        Properties props = new Properties();
        props.setProperty("user", System.getenv("P_USER"));
        props.setProperty("password", System.getenv("P_PASS"));
        props.setProperty("sslmode", "verify-full");
        props.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        props.setProperty("connectTimeout", "15");
        props.setProperty("socketTimeout", "20");

        try (Connection c = DriverManager.getConnection(System.getenv("P_URL"), props)) {
            String actualDb;
            try (Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT current_database(), current_schema(), current_user, version(), COALESCE((SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()), false)")) {
                rs.next();
                actualDb = rs.getString(1);
                String schema = rs.getString(2);
                String role = rs.getString(3);
                String ver = rs.getString(4);
                boolean pgStatSsl = rs.getBoolean(5);
                // NOTE: PgJDBC was explicitly configured with sslmode=verify-full + DefaultJavaSSLFactory
                // (handshake fails closed if TLS/cert/hostname verification fails).
                // Managed serverless proxies (e.g. Neon) terminate TLS at the edge proxy, so pg_stat_ssl on
                // the backend compute node can legitimately report false.
                System.out.println("TARGET_DB=" + actualDb + " | schema=" + schema + " | role=" + role + " | clientTls=verify-full | pgStatSsl=" + pgStatSsl);
                System.out.println("PG_VERSION=" + ver);
                if (!expectedDb.equals(actualDb)) {
                    System.out.println("REFUSED: Connected database does not match -ExpectedDatabase.");
                    System.exit(11);
                }
            }

            List<String> tables = new ArrayList<>();
            List<String> unknown = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String t = rs.getString(1).toLowerCase(Locale.ROOT);
                    tables.add(t);
                    if (!KNOWN_TABLES.contains(t)) unknown.add(t);
                }
            }
            System.out.println("EXISTING_TABLE_COUNT=" + tables.size());
            if (!unknown.isEmpty()) {
                System.out.println("REFUSED: Unrelated non-OBSTRIX tables detected: " + unknown);
                System.exit(12);
            }
            if (tables.contains("flyway_schema_history")) {
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 5")) {
                    while (rs.next()) {
                        System.out.println("MIGRATION_HISTORY version=" + rs.getString(1) + " success=" + rs.getBoolean(2));
                    }
                }
            } else {
                System.out.println("MIGRATION_HISTORY=EMPTY (fresh schema ready for Flyway migrations)");
            }
        }
    }
}
'@
    $javaFile = Join-Path $tmpDir "MigrationPreflight.java"
    [System.IO.File]::WriteAllText($javaFile, $probeSrc, [System.Text.UTF8Encoding]::new($false))
    [Environment]::SetEnvironmentVariable("P_URL", $flyUrl, "Process")
    [Environment]::SetEnvironmentVariable("P_USER", $flyUser, "Process")
    [Environment]::SetEnvironmentVariable("P_PASS", $flyPass, "Process")
    try {
        & $javaExe -cp $pgJar.FullName $javaFile $ExpectedDatabase
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        foreach ($k in @("P_URL", "P_USER", "P_PASS")) {
            [Environment]::SetEnvironmentVariable($k, $null, "Process")
        }
    }
} finally {
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}

if (-not $Apply) {
    Write-Output "PREFLIGHT_OK: Read-only check passed. Re-run with -Apply to execute pending Flyway migrations (never runs clean)."
    exit 0
}

# Run Flyway migrate explicitly using Temurin JDK 21 and cached Maven dependencies.
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$backendDir = Join-Path $repoRoot "backend"
$env:JAVA_HOME = $javaHome
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
[Environment]::SetEnvironmentVariable("SPRING_PROFILES_ACTIVE", "cloud", "Process")
[Environment]::SetEnvironmentVariable("FLYWAY_ENABLED", "true", "Process")
[Environment]::SetEnvironmentVariable("FLYWAY_URL", $flyUrl, "Process")
[Environment]::SetEnvironmentVariable("FLYWAY_USERNAME", $flyUser, "Process")
[Environment]::SetEnvironmentVariable("FLYWAY_PASSWORD", $flyPass, "Process")
[Environment]::SetEnvironmentVariable("DB_URL", $vars["DB_URL"], "Process")
[Environment]::SetEnvironmentVariable("DB_USERNAME", $vars["DB_USERNAME"], "Process")
[Environment]::SetEnvironmentVariable("DB_PASSWORD", $vars["DB_PASSWORD"], "Process")
[Environment]::SetEnvironmentVariable("S3_ENDPOINT", $vars["S3_ENDPOINT"], "Process")
[Environment]::SetEnvironmentVariable("S3_BUCKET", $vars["S3_BUCKET"], "Process")
[Environment]::SetEnvironmentVariable("S3_ACCESS_KEY", $vars["S3_ACCESS_KEY"], "Process")
[Environment]::SetEnvironmentVariable("S3_SECRET_KEY", $vars["S3_SECRET_KEY"], "Process")
[Environment]::SetEnvironmentVariable("STORAGE_S3_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("MFA_ENCRYPTION_KEY_ID", $vars["MFA_ENCRYPTION_KEY_ID"], "Process")
[Environment]::SetEnvironmentVariable("MFA_ENCRYPTION_KEY", $vars["MFA_ENCRYPTION_KEY"], "Process")
[Environment]::SetEnvironmentVariable("RATE_LIMIT_HMAC_SECRET", $vars["RATE_LIMIT_HMAC_SECRET"], "Process")
[Environment]::SetEnvironmentVariable("CLEANUP_WORKER_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("BULK_WORKER_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("MULTIPART_WORKER_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("MALWARE_SCAN_WORKER_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("SECURITY_MONITORING_WORKER_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("RATE_LIMIT_CLEANUP_ENABLED", "false", "Process")
[Environment]::SetEnvironmentVariable("ADMIN_BOOTSTRAP_EMAIL", "", "Process")
[Environment]::SetEnvironmentVariable("SPRING_SESSION_JDBC_CLEANUP_CRON", "-", "Process")

Write-Output "Applying pending Flyway migrations via Spring Boot migration-only mode (direct TLS endpoint; no clean)..."
Set-Location $backendDir
& .\mvnw.cmd -B spring-boot:run "-Dspring-boot.run.arguments=--server.port=0 --spring.main.web-application-type=none --spring.task.scheduling.enabled=false --app.migration-only=true" "-Dspring-boot.run.jvmArguments=-Xmx384m"
exit $LASTEXITCODE
