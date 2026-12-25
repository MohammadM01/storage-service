<#
.SYNOPSIS
    Starts OBSTRIX backend locally on :8081 using SPRING_PROFILES_ACTIVE=cloud and gitignored .env.cloud.
    Uses fast direct Java classpath launch (no lingering Maven JVM, no test-compile, no jar repackage).
    Automatically detects changes to src/main/**, pom.xml, and .env.cloud. NEVER prints credentials.
#>
param(
    [switch]$Inline,
    [switch]$ForceRestart
)
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "..\dev\common.ps1")

$RepoRoot = Get-ObstrixRepoRoot
$BackendDir = Join-Path $RepoRoot "backend"
$EnvFile = Join-Path $RepoRoot ".env.cloud"
$Jdk21 = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$Port = 8081
$Profile = "cloud"

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing .env.cloud. Copy .env.cloud.example to .env.cloud and populate Neon + Backblaze B2 values."
    exit 1
}
if (-not (Test-Path (Join-Path $Jdk21 "bin\java.exe"))) {
    Write-Error "Temurin JDK 21 not found at $Jdk21"
    exit 1
}

$vars = Read-ObstrixEnvFile -EnvFile $EnvFile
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

$envHash = Get-ObstrixFileHash -Path $EnvFile
$check = Test-ObstrixBackendReusable -BackendDir $BackendDir -ExpectedProfile $Profile -Port $Port -EnvHash $envHash

if ($check.Status -eq "CONFLICT") {
    Write-Warning "[OBSTRIX] $($check.Reason). Stop the conflicting process before starting."
    exit 3
}
if (-not $ForceRestart -and $check.Status -eq "REUSABLE") {
    Write-Host "[OBSTRIX] Cloud-Hybrid backend already UP and current on :$Port (PID=$($check.Pid)). Reusing." -ForegroundColor Green
    exit 0
}
if ($check.Status -ne "STOPPED") {
    if ($ForceRestart -or $check.Status -in @("SOURCE_CHANGED", "ENV_CHANGED", "UNHEALTHY", "PROFILE_MISMATCH", "UNKNOWN_STATE")) {
        Write-Host "[OBSTRIX] Restarting backend ($($check.Reason))..." -ForegroundColor Yellow
        [void](Stop-ObstrixPortListener -Port $Port -Label "Backend" -AllowedNames @("java.exe", "javaw.exe") -CmdHint "backend-0\.1\.0-SNAPSHOT\.jar|ObjectStorageApplication|spring-boot:run" -RepoRoot $RepoRoot)
        Clear-ObstrixRuntimeState -BackendDir $BackendDir
        Start-Sleep -Milliseconds 400
    }
}

$build = Ensure-ObstrixBackendBuild -BackendDir $BackendDir -Jdk21 $Jdk21
$fpHash = $build.Fingerprint.SourceHash
$cpFile = $build.ClasspathFile
$JavaExe = Join-Path $Jdk21 "bin\java.exe"

$RunnerScript = @"
`$ErrorActionPreference = 'Stop'
. '$($PSScriptRoot)\..\dev\common.ps1'
if (`$Host.UI.RawUI) { `$Host.UI.RawUI.WindowTitle = 'OBSTRIX Cloud-Hybrid Backend (:$Port)' }
`$env:JAVA_HOME = '$Jdk21'
`$env:PATH = "`$env:JAVA_HOME\bin;`$env:PATH"
`$env:SPRING_PROFILES_ACTIVE = 'cloud'
`$envVars = Read-ObstrixEnvFile -EnvFile '$EnvFile'
foreach (`$k in `$envVars.Keys) {
    [Environment]::SetEnvironmentVariable(`$k, `$envVars[`$k], 'Process')
}
`$cp = "target\classes;" + (Get-Content -Raw '$cpFile').Trim()
Set-Location '$BackendDir'
Set-ObstrixRuntimeState -BackendDir '$BackendDir' -Profile '$Profile' -Port $Port -ProcessId `$PID -SourceHash '$fpHash' -EnvHash '$envHash'
Write-Host '[OBSTRIX] Launching Cloud-Hybrid backend directly with JDK 21 (profile=cloud, :$Port)...' -ForegroundColor Cyan
try {
    & '$JavaExe' -Xmx512m -XX:+UseG1GC -XX:TieredStopAtLevel=1 -cp `$cp com.objectstorage.ObjectStorageApplication
} finally {
    Clear-ObstrixRuntimeState -BackendDir '$BackendDir'
}
"@

if ($Inline) {
    Invoke-Expression $RunnerScript
} else {
    $Encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($RunnerScript))
    Start-Process powershell.exe -ArgumentList "-NoExit", "-EncodedCommand", $Encoded -WorkingDirectory $BackendDir | Out-Null
    Write-Host "[OBSTRIX] Launched Cloud-Hybrid backend in an independent PowerShell window (http://127.0.0.1:$Port)." -ForegroundColor Green
}
