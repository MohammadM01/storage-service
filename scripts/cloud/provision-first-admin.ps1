<#
.SYNOPSIS
    One-time secure administrator provisioning for OBSTRIX cloud database (zero-admin bootstrap).
.DESCRIPTION
    Safely promotes ONE pre-existing, email-verified, Argon2id-password-established account
    (default: mohammad@obstrix.com) to APPROVED + ADMIN strictly when ZERO admins exist.
    - NEVER hardcodes passwords or creates accounts without email verification.
    - NEVER weakens AdminProvisioningRunner or grants database superuser privileges.
    - Refuses execution if ANY ADMIN already exists (prevents duplicate admin creation).
    - Requires -ExpectedDatabase <exact-neon-db-name> and interactive typed CONFIRM.
    - Never prints credentials or connection strings.
#>
param(
    [string]$EnvFile = "d:\projects\storage-service\.env.cloud",
    [string]$AdminEmail = "mohammad@obstrix.com",
    [string]$ExpectedDatabase = ""
)
$ErrorActionPreference = "Stop"

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing $EnvFile."
    exit 1
}
if ([string]::IsNullOrWhiteSpace($ExpectedDatabase)) {
    Write-Output "TARGET_REQUIRED: Pass -ExpectedDatabase <exact-neon-db-name>."
    exit 2
}

$vars = @{}
Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line -match '^([A-Z0-9_]+)=(.*)$') {
        $vars[$Matches[1].Trim()] = $Matches[2].Trim().Trim('"').Trim("'")
    }
}

$flyUrl = $vars["FLYWAY_URL"]
$dbUser = if ($vars["FLYWAY_USERNAME"]) { $vars["FLYWAY_USERNAME"] } else { $vars["DB_USERNAME"] }
$dbPass = if ($vars["FLYWAY_PASSWORD"]) { $vars["FLYWAY_PASSWORD"] } else { $vars["DB_PASSWORD"] }

if ([string]::IsNullOrWhiteSpace($flyUrl) -or [string]::IsNullOrWhiteSpace($dbUser) -or [string]::IsNullOrWhiteSpace($dbPass)) {
    Write-Output "MISSING_OR_EMPTY: FLYWAY_URL, DB_USERNAME, DB_PASSWORD"
    exit 3
}
if ($flyUrl -notmatch 'sslmode=verify-full' -or $flyUrl -match '-pooler\.') {
    Write-Output "REFUSED: FLYWAY_URL must be direct (non-pooled) with sslmode=verify-full."
    exit 3
}

$normalizedEmail = $AdminEmail.Trim().ToLowerInvariant()
Write-Host "One-time zero-admin bootstrap target: email=$normalizedEmail | expectedDb=$ExpectedDatabase" -ForegroundColor Yellow
$confirm = Read-Host "Type CONFIRM to promote this verified account ONLY if zero admins exist"
if ($confirm -ne "CONFIRM") {
    Write-Output "ABORTED: Confirmation did not match CONFIRM."
    exit 0
}

$javaHome = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$javaExe = Join-Path $javaHome "bin\java.exe"
$pgJar = Get-ChildItem -Path (Join-Path $env:USERPROFILE ".m2\repository\org\postgresql\postgresql") -Filter "postgresql-*.jar" -Recurse |
    Where-Object { $_.Name -notmatch 'sources|javadoc' } |
    Sort-Object FullName -Descending |
    Select-Object -First 1

$tmpDir = Join-Path $env:TEMP ("obstrix-admin-prov-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null
try {
    $src = @'
import java.sql.*;
import java.util.*;

public class FirstAdminProvision {
    public static void main(String[] args) throws Exception {
        String expectedDb = args[0];
        String email = args[1];
        Properties props = new Properties();
        props.setProperty("user", System.getenv("P_USER"));
        props.setProperty("password", System.getenv("P_PASS"));
        props.setProperty("sslmode", "verify-full");
        props.setProperty("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        props.setProperty("connectTimeout", "15");

        try (Connection c = DriverManager.getConnection(System.getenv("P_URL"), props)) {
            c.setAutoCommit(false);
            try {
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT current_database(), COALESCE((SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()), false)")) {
                    rs.next();
                    // Client-side TLS is strictly enforced via sslmode=verify-full + DefaultJavaSSLFactory.
                    // Neon terminates TLS at its edge proxy, so pg_stat_ssl may report false on compute.
                    if (!expectedDb.equals(rs.getString(1))) {
                        System.out.println("REFUSED: Database identity check failed.");
                        System.exit(10);
                    }
                }
                // Refuse if ANY admin already exists (strictly one-time zero-admin bootstrap).
                try (Statement s = c.createStatement();
                     ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM users WHERE role = 'ADMIN'")) {
                    rs.next();
                    if (rs.getLong(1) > 0) {
                        System.out.println("REFUSED: An ADMIN account already exists. Use in-app Admin UI instead.");
                        System.exit(11);
                    }
                }
                UUID userId;
                String status;
                boolean verified;
                String hash;
                try (PreparedStatement ps = c.prepareStatement(
                        "SELECT user_id, account_status, email_verified, password_hash FROM users WHERE email = ? FOR UPDATE")) {
                    ps.setString(1, email);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            System.out.println("REFUSED: Account not found. Register and verify email ownership through OBSTRIX first.");
                            System.exit(12);
                        }
                        userId = rs.getObject(1, UUID.class);
                        status = rs.getString(2);
                        verified = rs.getBoolean(3);
                        hash = rs.getString(4);
                    }
                }
                if (!"ACTIVE".equals(status)) {
                    System.out.println("REFUSED: Account is not ACTIVE.");
                    System.exit(13);
                }
                if (!verified) {
                    System.out.println("REFUSED: Email ownership is not verified yet. Complete email verification first.");
                    System.exit(14);
                }
                if (hash == null || hash.isBlank() || hash.contains("!UNSET!") || !hash.startsWith("{argon2}")) {
                    System.out.println("REFUSED: Account does not have an established Argon2id password yet.");
                    System.exit(15);
                }
                try (PreparedStatement ps = c.prepareStatement(
                        "UPDATE users SET role = 'ADMIN', approval_status = 'APPROVED', updated_at = GREATEST(updated_at, now()) WHERE user_id = ?")) {
                    ps.setObject(1, userId);
                    ps.executeUpdate();
                }
                c.commit();
                System.out.println("PROVISIONED: Granted APPROVED + ADMIN to verified userId=" + userId);
            } catch (Exception ex) {
                c.rollback();
                throw ex;
            }
        }
    }
}
'@
    $javaFile = Join-Path $tmpDir "FirstAdminProvision.java"
    [System.IO.File]::WriteAllText($javaFile, $src, [System.Text.UTF8Encoding]::new($false))
    [Environment]::SetEnvironmentVariable("P_URL", $flyUrl, "Process")
    [Environment]::SetEnvironmentVariable("P_USER", $dbUser, "Process")
    [Environment]::SetEnvironmentVariable("P_PASS", $dbPass, "Process")
    try {
        & $javaExe -cp $pgJar.FullName $javaFile $ExpectedDatabase $normalizedEmail
        exit $LASTEXITCODE
    } finally {
        foreach ($k in @("P_URL", "P_USER", "P_PASS")) {
            [Environment]::SetEnvironmentVariable($k, $null, "Process")
        }
    }
} finally {
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
