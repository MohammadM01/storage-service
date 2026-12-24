<#
.SYNOPSIS
    Starts OBSTRIX backend locally on :8081 using SPRING_PROFILES_ACTIVE=cloud and gitignored .env.cloud.
    Hybrid mode: Neon PostgreSQL + Private Backblaze B2 + Local ClamAV + Local Mailpit.
    NEVER prints credentials or modifies local .env / obstrix-dev PostgreSQL / SeaweedFS.
#>
param(
    [switch]$Inline
)
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$BackendDir = Join-Path $RepoRoot "backend"
$EnvFile = Join-Path $RepoRoot ".env.cloud"
$Jdk21 = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$Port = 8081

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing .env.cloud. Copy .env.cloud.example to .env.cloud and populate Neon + Backblaze B2 values."
    exit 1
}
if (-not (Test-Path (Join-Path $Jdk21 "bin\java.exe"))) {
    Write-Error "Temurin JDK 21 not found at $Jdk21"
    exit 1
}

$vars = @{}
Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line -match '^([A-Z0-9_]+)=(.*)$') {
        $vars[$Matches[1].Trim()] = $Matches[2].Trim().Trim('"').Trim("'")
    }
}

$required = @(
    "DB_URL", "DB_USERNAME", "DB_PASSWORD",
    "S3_ENDPOINT", "S3_REGION", "S3_BUCKET", "S3_ACCESS_KEY", "S3_SECRET_KEY",
    "MFA_ENCRYPTION_KEY", "RATE_LIMIT_HMAC_SECRET", "CRON_SECRET"
)
$missing = $required | Where-Object { -not $vars.ContainsKey($_) -or [string]::IsNullOrWhiteSpace($vars[$_]) }
if ($missing.Count -gt 0) {
    Write-Output "CANNOT_START_CLOUD_HYBRID: Missing values in .env.cloud: $($missing -join ', ')"
    exit 2
}

if ($vars["SERVER_PORT"] -match '^\d+$') { $Port = [int]$vars["SERVER_PORT"] }

$listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    Write-Warning "[OBSTRIX] Port :$Port is already in use by PID=$($listener.OwningProcess). Stop the existing backend before launching hybrid cloud mode."
    exit 3
}

$RunnerScript = @"
`$Host.UI.RawUI.WindowTitle = 'OBSTRIX Cloud-Hybrid Backend (:$Port)'
`$env:JAVA_HOME = '$Jdk21'
`$env:PATH = "`$env:JAVA_HOME\bin;`$env:PATH"
`$env:MAVEN_OPTS = '-Xmx512m'
`$env:SPRING_PROFILES_ACTIVE = 'cloud'
Get-Content '$EnvFile' | ForEach-Object {
    `$line = `$_.Trim()
    if (`$line -and -not `$line.StartsWith('#') -and `$line -match '^([A-Z0-9_]+)=(.*)$') {
        [Environment]::SetEnvironmentVariable(`$Matches[1].Trim(), `$Matches[2].Trim().Trim('"').Trim("'"), 'Process')
    }
}
Set-Location '$BackendDir'
Write-Host '[OBSTRIX] Starting Cloud-Hybrid backend (profile=cloud) on :$Port...' -ForegroundColor Cyan
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.jvmArguments=-Xmx512m -XX:+UseG1GC"
"@

if ($Inline) {
    Invoke-Expression $RunnerScript
} else {
    $Encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($RunnerScript))
    Start-Process powershell.exe -ArgumentList "-NoExit", "-EncodedCommand", $Encoded -WorkingDirectory $BackendDir | Out-Null
    Write-Host "[OBSTRIX] Launched Cloud-Hybrid backend in an independent PowerShell window (http://127.0.0.1:$Port)." -ForegroundColor Green
}
