<#
.SYNOPSIS
    Stops ONLY OBSTRIX-owned local processes (backend :8081, frontend :5174) and obstrix-dev containers.
    Never stops unrelated applications or other Compose stacks. Never deletes Docker volumes.
#>
param(
    [switch]$KeepInfra
)
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "common.ps1")
$RepoRoot = Get-ObstrixRepoRoot
$BackendDir = Join-Path $RepoRoot "backend"
$EnvFile = Join-Path $RepoRoot ".env"
$ComposeFile = Join-Path $RepoRoot "compose.yaml"

try {
    $stoppedBe = Stop-ObstrixPortListener -Port 8081 -Label "Backend" -AllowedNames @("java.exe", "javaw.exe") -CmdHint "backend-0\.1\.0-SNAPSHOT\.jar|ObjectStorageApplication|spring-boot:run" -RepoRoot $RepoRoot
    if (-not $stoppedBe) { Write-Host "[OBSTRIX] Backend (:8081) is not running." -ForegroundColor DarkGray }
} catch {
    Write-Warning $_.Exception.Message
}
Clear-ObstrixRuntimeState -BackendDir $BackendDir

try {
    $stoppedFe = Stop-ObstrixPortListener -Port 5174 -Label "Frontend" -AllowedNames @("node.exe") -CmdHint "vite|obstrix" -RepoRoot $RepoRoot
    if (-not $stoppedFe) { Write-Host "[OBSTRIX] Frontend (:5174) is not running." -ForegroundColor DarkGray }
} catch {
    Write-Warning $_.Exception.Message
}

if (-not $KeepInfra) {
    if (Test-Path $EnvFile) {
        Write-Host "[OBSTRIX] Stopping obstrix-dev containers (volumes preserved)..." -ForegroundColor Cyan
        Push-Location $RepoRoot
        try {
            docker compose -f $ComposeFile --env-file $EnvFile stop
        } finally {
            Pop-Location
        }
    } else {
        Write-Warning "[OBSTRIX] .env missing; skipping docker compose stop."
    }
} else {
    Write-Host "[OBSTRIX] Keeping obstrix-dev containers running (-KeepInfra)." -ForegroundColor Cyan
}

Write-Host "[OBSTRIX] Stop complete. No volumes removed and no unrelated apps touched." -ForegroundColor Green
