<#
.SYNOPSIS
    Starts all OBSTRIX local services with coordinated readiness checks.
    Order: infrastructure -> verify ready -> backend -> wait /actuator/health UP -> frontend -> verify API proxy.
    Reuses any service already running cleanly. Windows PowerShell 5.1 compatible.
#>
param(
    [int]$TimeoutSeconds = 120
)
$ErrorActionPreference = "Stop"

if ($TimeoutSeconds -lt 10) {
    Write-Error "TimeoutSeconds must be at least 10."
    exit 1
}

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$EnvFile = Join-Path $RepoRoot ".env"
$BackendPort = 8081
$FrontendPort = 5174
$PollIntervalSeconds = 2

if (Test-Path $EnvFile) {
    Get-Content $EnvFile | ForEach-Object {
        if ($_ -match '^\s*SERVER_PORT\s*=\s*(\d+)\s*$') {
            $BackendPort = [int]$Matches[1]
        }
    }
}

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
        } catch {
            # Ignore transient connection errors until timeout.
        }
        if ((Get-Date).AddSeconds($IntervalSec) -gt $deadline) {
            break
        }
        Start-Sleep -Seconds $IntervalSec
    }
    return $false
}

function Show-BackendDiagnostics {
    Write-Host ""
    Write-Host "[OBSTRIX] Backend diagnostics (port :$BackendPort):" -ForegroundColor Yellow
    $listener = Get-NetTCPConnection -LocalPort $BackendPort -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($listener) {
        $proc = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
        Write-Host "  Port :$BackendPort is LISTENING by PID=$($listener.OwningProcess) ($($proc.Name))."
    } else {
        Write-Host "  Port :$BackendPort is NOT listening (backend may have failed to compile/start or exited)."
    }
    try {
        $resp = Invoke-WebRequest -Uri $BackendHealthUrl -UseBasicParsing -TimeoutSec 3
        Write-Host "  GET $BackendHealthUrl -> HTTP $($resp.StatusCode): $($resp.Content)"
    } catch {
        Write-Host "  GET $BackendHealthUrl -> FAILED: $($_.Exception.Message)"
    }
    Write-Host "  Check the 'OBSTRIX Backend (:$BackendPort)' PowerShell window for Spring Boot logs."
}

function Show-FrontendDiagnostics {
    Write-Host ""
    Write-Host "[OBSTRIX] Frontend diagnostics (port :$FrontendPort):" -ForegroundColor Yellow
    $listener = Get-NetTCPConnection -LocalPort $FrontendPort -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($listener) {
        $proc = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
        Write-Host "  Port :$FrontendPort is LISTENING by PID=$($listener.OwningProcess) ($($proc.Name))."
    } else {
        Write-Host "  Port :$FrontendPort is NOT listening."
    }
    try {
        $resp = Invoke-WebRequest -Uri $FrontendProxyCsrfUrl -UseBasicParsing -TimeoutSec 3
        Write-Host "  GET $FrontendProxyCsrfUrl -> HTTP $($resp.StatusCode)"
    } catch {
        Write-Host "  GET $FrontendProxyCsrfUrl -> FAILED: $($_.Exception.Message)"
    }
    Write-Host "  Check the 'OBSTRIX Frontend (:$FrontendPort)' PowerShell window for Vite logs."
}

# 1. Start or reuse infrastructure (docker compose up -d --wait already checks health).
& (Join-Path $PSScriptRoot "start-infra.ps1")
if ($LASTEXITCODE -ne 0) {
    Write-Error "[OBSTRIX] Infrastructure startup failed (exit $LASTEXITCODE)."
    exit $LASTEXITCODE
}

# 2. Verify infrastructure readiness before starting backend.
$infraReady = Wait-HttpCheck -Label "Infrastructure (Mailpit :8025)" -TimeoutSec 30 -IntervalSec $PollIntervalSeconds -Check {
    $r = Invoke-WebRequest -Uri "$MailpitUrl/api/v1/messages?limit=1" -UseBasicParsing -TimeoutSec 2
    return $r.StatusCode -eq 200
}
if (-not $infraReady) {
    Write-Error "[OBSTRIX] Infrastructure readiness check failed. Verify Docker Desktop and obstrix-dev containers."
    exit 1
}

# 3. Start or reuse backend.
& (Join-Path $PSScriptRoot "start-backend.ps1")
if ($LASTEXITCODE -ne 0) {
    Show-BackendDiagnostics
    exit $LASTEXITCODE
}

# 4. Wait for backend /actuator/health to return UP before launching frontend.
Write-Host "[OBSTRIX] Waiting for backend health at $BackendHealthUrl (timeout ${TimeoutSeconds}s, polling every ${PollIntervalSeconds}s)..." -ForegroundColor Cyan
$backendReady = Wait-HttpCheck -Label "Backend (:$BackendPort)" -TimeoutSec $TimeoutSeconds -IntervalSec $PollIntervalSeconds -Check {
    $h = Invoke-RestMethod -Uri $BackendHealthUrl -TimeoutSec 2
    return ($h -and $h.status -eq "UP")
}
if (-not $backendReady) {
    Show-BackendDiagnostics
    Write-Error "[OBSTRIX] Backend did not become UP within ${TimeoutSeconds}s. Frontend was NOT started to avoid ECONNREFUSED/502."
    exit 1
}

# 5. Start or reuse frontend only after backend is UP.
& (Join-Path $PSScriptRoot "start-frontend.ps1")
if ($LASTEXITCODE -ne 0) {
    Show-FrontendDiagnostics
    exit $LASTEXITCODE
}

# 6. Verify frontend server and Vite -> backend API proxy connectivity.
Write-Host "[OBSTRIX] Verifying frontend and API proxy at $FrontendProxyCsrfUrl (timeout ${TimeoutSeconds}s)..." -ForegroundColor Cyan
$proxyReady = Wait-HttpCheck -Label "Frontend API proxy ($FrontendProxyCsrfUrl)" -TimeoutSec $TimeoutSeconds -IntervalSec $PollIntervalSeconds -Check {
    $r = Invoke-WebRequest -Uri $FrontendProxyCsrfUrl -UseBasicParsing -TimeoutSec 3 -Headers @{ "Cache-Control" = "no-store" }
    return ($r.StatusCode -eq 200 -and $r.Content -match '"token"')
}
if (-not $proxyReady) {
    Show-FrontendDiagnostics
    Write-Error "[OBSTRIX] Frontend API proxy check failed within ${TimeoutSeconds}s."
    exit 1
}

# 7. Print final service health and URLs.
Write-Host ""
Write-Host "[OBSTRIX] All local services are UP and verified." -ForegroundColor Green
Write-Host "  Frontend: $FrontendUrl (proxy verified: /api/v1/auth/csrf -> 200)"
Write-Host "  Backend:  $BackendHealthUrl (status: UP)"
Write-Host "  Mailpit:  $MailpitUrl"
Write-Host "  Postgres: 127.0.0.1:5442 | SeaweedFS: 127.0.0.1:9333 | ClamAV: 127.0.0.1:3310"
Write-Host "  Status:   .\scripts\dev\status.ps1"
