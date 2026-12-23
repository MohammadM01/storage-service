<#
.SYNOPSIS
    Stops ONLY OBSTRIX-owned local processes (backend :8081, frontend :5174) and obstrix-dev containers.
    Never stops unrelated applications or other Compose stacks. Never deletes Docker volumes.
#>
param(
    [switch]$KeepInfra
)
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$EnvFile = Join-Path $RepoRoot ".env"
$ComposeFile = Join-Path $RepoRoot "compose.yaml"

function Stop-ObstrixPortListener([int]$Port, [string]$Label, [string[]]$AllowedNames, [string]$CmdHint) {
    $conns = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if (-not $conns) {
        Write-Host "[OBSTRIX] $Label (:$Port) is not running." -ForegroundColor DarkGray
        return
    }
    $pids = $conns | Select-Object -ExpandProperty OwningProcess -Unique
    foreach ($procId in $pids) {
        $cim = Get-CimInstance Win32_Process -Filter "ProcessId = $procId" -ErrorAction SilentlyContinue
        if (-not $cim) { continue }
        $name = $cim.Name
        $cmdLine = [string]$cim.CommandLine
        $isAllowedName = $AllowedNames | Where-Object { $name -ieq $_ }
        $isObstrixOwned = $cmdLine -match [regex]::Escape($RepoRoot) -or $cmdLine -match $CmdHint
        if ($isAllowedName -and $isObstrixOwned) {
            Write-Host "[OBSTRIX] Stopping $Label PID=$procId ($name)..." -ForegroundColor Yellow
            Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
        } else {
            Write-Warning "[OBSTRIX] Skipping PID=$procId ($name) on :$Port — does not look OBSTRIX-owned."
        }
    }
}

Stop-ObstrixPortListener -Port 8081 -Label "Backend" -AllowedNames @("java.exe", "javaw.exe") -CmdHint "backend-0\.1\.0-SNAPSHOT\.jar|ObjectStorageApplication|spring-boot:run"
Stop-ObstrixPortListener -Port 5174 -Label "Frontend" -AllowedNames @("node.exe") -CmdHint "vite|obstrix"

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

