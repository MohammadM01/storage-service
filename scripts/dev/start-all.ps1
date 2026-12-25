<#
.SYNOPSIS
    Starts all OBSTRIX services with coordinated readiness checks.
    Pass -Cloud for cloud-hybrid mode (Neon + Backblaze B2 + local ClamAV + local Mailpit).
    Reuses healthy unchanged services. Windows PowerShell 5.1 compatible.
#>
param(
    [switch]$Cloud,
    [switch]$ForceRestart,
    [int]$TimeoutSeconds = 120
)
$ErrorActionPreference = "Stop"

if ($TimeoutSeconds -lt 10) {
    Write-Error "TimeoutSeconds must be at least 10."
    exit 1
}

. (Join-Path $PSScriptRoot "common.ps1")
$RepoRoot = Get-ObstrixRepoRoot
$EnvFile = if ($Cloud) { Join-Path $RepoRoot ".env.cloud" } else { Join-Path $RepoRoot ".env" }
$BackendPort = 8081
$FrontendPort = 5174
$PollIntervalSeconds = 2

$vars = Read-ObstrixEnvFile -EnvFile $EnvFile
if ($vars["SERVER_PORT"] -match '^\d+$') { $BackendPort = [int]$vars["SERVER_PORT"] }

$BackendHealthUrl = "http://127.0.0.1:$BackendPort/actuator/health"
$FrontendUrl = "http://localhost:$FrontendPort"
$FrontendProxyCsrfUrl = "$FrontendUrl/api/v1/auth/csrf"
$MailpitUrl = "http://127.0.0.1:8025"

function Wait-HttpCheck {
    param(
        [string]$Label,
        [int]$TimeoutSec,
        [int]$IntervalSec,
        [scriptblock]$Check
    )
    $started = Get-Date
    $deadline = $started.AddSeconds($TimeoutSec)
    $attempt = 0
    while ((Get-Date) -lt $deadline) {
        $attempt++
        try {
            if (& $Check) {
                $elapsed = [int][Math]::Round(((Get-Date) - $started).TotalSeconds)
                Write-Host "[OBSTRIX] $Label is ready (${elapsed}s, $attempt check(s))." -ForegroundColor Green
                return $true
            }
        } catch { }
        if ((Get-Date).AddSeconds($IntervalSec) -gt $deadline) { break }
        Start-Sleep -Seconds $IntervalSec
    }
    return $false
}

# 1. Start or reuse required infrastructure only.
if ($Cloud) {
    & (Join-Path $PSScriptRoot "start-infra.ps1") -CloudOnly
} else {
    & (Join-Path $PSScriptRoot "start-infra.ps1")
}
if ($LASTEXITCODE -ne 0) {
    Write-Error "[OBSTRIX] Infrastructure startup failed (exit $LASTEXITCODE)."
    exit $LASTEXITCODE
}

# 2. Verify Mailpit readiness quickly.
$infraReady = Wait-HttpCheck -Label "Infrastructure (Mailpit :8025)" -TimeoutSec 30 -IntervalSec $PollIntervalSeconds -Check {
    $r = Invoke-WebRequest -Uri "$MailpitUrl/livez" -UseBasicParsing -TimeoutSec 2
    return $r.StatusCode -eq 200
}
if (-not $infraReady) {
    Write-Error "[OBSTRIX] Infrastructure readiness check failed."
    exit 1
}

# 3. Start or reuse backend (direct JDK 21 classpath launch).
$backendScript = if ($Cloud) {
    Join-Path $RepoRoot "scripts\cloud\start-backend-cloud.ps1"
} else {
    Join-Path $PSScriptRoot "start-backend.ps1"
}
if ($ForceRestart) {
    & $backendScript -ForceRestart
} else {
    & $backendScript
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 4. Wait for /actuator/health UP before launching frontend.
$backendReady = Wait-HttpCheck -Label "Backend (:$BackendPort)" -TimeoutSec $TimeoutSeconds -IntervalSec $PollIntervalSeconds -Check {
    $h = Invoke-RestMethod -Uri $BackendHealthUrl -TimeoutSec 2
    return ($h -and $h.status -eq "UP")
}
if (-not $backendReady) {
    Write-Error "[OBSTRIX] Backend did not become UP within ${TimeoutSeconds}s."
    exit 1
}

# 5. Start or reuse frontend (direct Vite node launch, HMR enabled).
if ($ForceRestart) {
    & (Join-Path $PSScriptRoot "start-frontend.ps1") -ForceRestart
} else {
    & (Join-Path $PSScriptRoot "start-frontend.ps1")
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 6. Verify frontend API proxy connectivity.
$proxyReady = Wait-HttpCheck -Label "Frontend API proxy ($FrontendProxyCsrfUrl)" -TimeoutSec $TimeoutSeconds -IntervalSec $PollIntervalSeconds -Check {
    $r = Invoke-WebRequest -Uri $FrontendProxyCsrfUrl -UseBasicParsing -TimeoutSec 3 -Headers @{ "Cache-Control" = "no-store" }
    return ($r.StatusCode -eq 200 -and $r.Content -match '"token"')
}
if (-not $proxyReady) {
    Write-Error "[OBSTRIX] Frontend API proxy check failed within ${TimeoutSeconds}s."
    exit 1
}

$mode = if ($Cloud) { "cloud-hybrid" } else { "local" }
Write-Host ""
Write-Host "[OBSTRIX] All $mode services are UP and verified." -ForegroundColor Green
Write-Host "  Frontend : $FrontendUrl (Demo: $FrontendUrl/demo)"
Write-Host "  Backend  : http://127.0.0.1:$BackendPort"
Write-Host "  Mailpit  : $MailpitUrl"
