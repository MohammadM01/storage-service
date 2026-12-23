<#
.SYNOPSIS
    Starts all OBSTRIX local services (infra containers + backend window + frontend window).
    Reuses any service already running cleanly.
#>
$ErrorActionPreference = "Stop"

& (Join-Path $PSScriptRoot "start-infra.ps1")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& (Join-Path $PSScriptRoot "start-backend.ps1")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& (Join-Path $PSScriptRoot "start-frontend.ps1")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host ""
Write-Host "[OBSTRIX] All local services launched." -ForegroundColor Green
Write-Host "  Frontend: http://localhost:5174"
Write-Host "  Backend:  http://127.0.0.1:8081/actuator/health"
Write-Host "  Mailpit:  http://127.0.0.1:8025"
Write-Host "  Check:    .\scripts\dev\status.ps1"

