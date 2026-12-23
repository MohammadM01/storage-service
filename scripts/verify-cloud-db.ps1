<#
.SYNOPSIS
    Safely validates OBSTRIX cloud PostgreSQL configuration (.env.cloud) without printing credentials.
.DESCRIPTION
    Checks that DB_URL, DB_USERNAME, DB_PASSWORD, and FLYWAY_URL are populated, use jdbc:postgresql://,
    enforce TLS (sslmode=require/verify-ca/verify-full), and separate pooled vs direct endpoints.
    Never prints passwords or full connection strings.
    Pass -TestConnect to run a read-only PostgreSQL TLS connectivity & version probe (no migrations run).
#>
param(
    [string]$EnvFile = ".env.cloud",
    [switch]$TestConnect
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $EnvFile)) {
    Write-Error "File not found: $EnvFile. Copy .env.cloud.example to .env.cloud and populate it manually."
    exit 1
}

$vars = @{}
Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
        $k, $v = $line -split '=', 2
        $vars[$k.Trim()] = $v.Trim().Trim('"').Trim("'")
    }
}

$required = @("DB_URL", "DB_USERNAME", "DB_PASSWORD", "FLYWAY_URL")
$missing = $required | Where-Object { -not $vars.ContainsKey($_) -or [string]::IsNullOrWhiteSpace($vars[$_]) }
if ($missing.Count -gt 0) {
    Write-Output "MISSING_OR_EMPTY: $($missing -join ', ')"
    Write-Output "Populate these values manually in $EnvFile before running connectivity checks."
    exit 2
}

$ok = $true
foreach ($name in @("DB_URL", "FLYWAY_URL")) {
    $url = $vars[$name]
    if (-not $url.StartsWith("jdbc:postgresql://")) {
        Write-Output "INVALID_SCHEME: $name must start with jdbc:postgresql:// (not postgresql://)."
        $ok = $false
    }
    if ($url -notmatch 'sslmode=(require|verify-ca|verify-full)') {
        Write-Output "INSECURE_TLS: $name must include sslmode=require, verify-ca, or verify-full."
        $ok = $false
    }
    if ($url -match 'channel_binding=') {
        Write-Output "PARAM_WARNING: $name uses snake_case channel_binding=; PgJDBC expects camelCase channelBinding=require."
    }
    if ($url -match '://[^/@]+@') {
        Write-Output "INVALID_EMBEDDED_CREDS: $name must not embed username:password inside the JDBC URL; use DB_USERNAME and DB_PASSWORD."
        $ok = $false
    }
}

if ($vars["DB_URL"] -notmatch '-pooler\.') {
    Write-Output "POOL_WARNING: DB_URL hostname does not contain '-pooler.' (expected pooled endpoint when using a connection pooler)."
}
if ($vars["FLYWAY_URL"] -match '-pooler\.') {
    Write-Output "FLYWAY_ERROR: FLYWAY_URL must use a DIRECT (non-pooled) PostgreSQL endpoint (without '-pooler.')."
    $ok = $false
}

if (-not $ok) {
    exit 3
}

Write-Output "CONFIG_FORMAT: OK (values redacted)."

if (-not $TestConnect) {
    Write-Output "Dry validation complete. Re-run with -TestConnect to probe live TLS connectivity (read-only; runs no migrations)."
    exit 0
}

# Resolve Temurin JDK 21 and the existing PgJDBC JAR from the local Maven repository.
$javaHome = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$javaExe = Join-Path $javaHome "bin\java.exe"
$pgJar = Get-ChildItem -Path (Join-Path $env:USERPROFILE ".m2\repository\org\postgresql\postgresql") -Filter "postgresql-*.jar" -Recurse |
    Where-Object { $_.Name -notmatch 'sources|javadoc' } |
    Sort-Object FullName -Descending |
    Select-Object -First 1

if (-not (Test-Path $javaExe) -or -not $pgJar) {
    Write-Error "Requires Temurin JDK 21 and cached PostgreSQL JDBC driver in ~/.m2."
    exit 4
}

$tmpDir = Join-Path $env:TEMP ("obstrix-db-check-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null
try {
    $probeSrc = @'
import java.sql.*;
import java.util.Properties;

public class CloudDbProbe {
    public static void main(String[] args) throws Exception {
        String label = args[0];
        String url = System.getenv(args[1]);
        Properties props = new Properties();
        props.setProperty("user", System.getenv("DB_USERNAME"));
        props.setProperty("password", System.getenv("DB_PASSWORD"));
        props.setProperty("connectTimeout", "15");
        props.setProperty("socketTimeout", "15");
        long t0 = System.nanoTime();
        try (Connection c = DriverManager.getConnection(url, props);
             Statement s = c.createStatement();
             ResultSet rs = s.executeQuery("SELECT current_database(), version(), pg_is_in_recovery(), COALESCE((SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()), false)")) {
            if (rs.next()) {
                long ms = (System.nanoTime() - t0) / 1_000_000L;
                System.out.println(label + ": CONNECTED (" + ms + " ms) | db=" + rs.getString(1) + " | version=" + rs.getString(2) + " | ssl=" + rs.getBoolean(4) + " | recovery=" + rs.getBoolean(3));
            }
        }
    }
}
'@
    $javaFile = Join-Path $tmpDir "CloudDbProbe.java"
    [System.IO.File]::WriteAllText($javaFile, $probeSrc, [System.Text.UTF8Encoding]::new($false))

    foreach ($k in $required) {
        [Environment]::SetEnvironmentVariable($k, $vars[$k], "Process")
    }
    try {
        & $javaExe -cp $pgJar.FullName $javaFile "POOLED" "DB_URL"
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
        & $javaExe -cp $pgJar.FullName $javaFile "DIRECT" "FLYWAY_URL"
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    } finally {
        foreach ($k in $required) {
            [Environment]::SetEnvironmentVariable($k, $null, "Process")
        }
    }
} finally {
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
