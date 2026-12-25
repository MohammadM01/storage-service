<#
.SYNOPSIS
    Starts OBSTRIX Vite frontend on port 5174 using direct node execution (skips npm wrapper overhead).
    Reuses healthy running server, preserves node_modules and Vite cache, supports -ForceRestart.
#>
param(
    [switch]$Inline,
    [switch]$ForceRestart
)
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "common.ps1")

$RepoRoot = Get-ObstrixRepoRoot
$FrontendDir = Join-Path $RepoRoot "frontend"
$ViteBin = Join-Path $FrontendDir "node_modules\vite\bin\vite.js"
$Port = 5174

$listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    $reusable = $false
    try {
        $resp = Invoke-WebRequest -Uri "http://localhost:$Port/" -UseBasicParsing -TimeoutSec 2
        if ($resp.StatusCode -eq 200 -and $resp.Content -match "OBSTRIX") {
            $reusable = $true
        }
    } catch { }

    if ($reusable -and -not $ForceRestart) {
        Write-Host "[OBSTRIX] Frontend already running on http://localhost:$Port (PID=$($listener.OwningProcess)). Reusing." -ForegroundColor Green
        exit 0
    }
    if ($reusable -and $ForceRestart) {
        Write-Host "[OBSTRIX] Force-restarting Vite frontend on :$Port..." -ForegroundColor Yellow
        [void](Stop-ObstrixPortListener -Port $Port -Label "Frontend" -AllowedNames @("node.exe") -CmdHint "vite|obstrix" -RepoRoot $RepoRoot)
        Start-Sleep -Milliseconds 300
    } else {
        $proc = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
        Write-Warning "[OBSTRIX] Port :$Port is already in use by PID=$($listener.OwningProcess) ($($proc.Name)). Stop it before starting frontend."
        exit 2
    }
}

$InstallStep = ""
if (-not (Test-Path $ViteBin)) {
    $InstallStep = "Write-Host '[OBSTRIX] node_modules missing - running npm ci...' -ForegroundColor Yellow; npm ci; if (`$LASTEXITCODE -ne 0) { exit `$LASTEXITCODE }"
}

$RunnerScript = @"
if (`$Host.UI.RawUI) { `$Host.UI.RawUI.WindowTitle = 'OBSTRIX Frontend (:$Port)' }
Set-Location '$FrontendDir'
$InstallStep
Write-Host '[OBSTRIX] Starting Vite frontend directly on http://localhost:$Port (HMR enabled)...' -ForegroundColor Cyan
node node_modules/vite/bin/vite.js
"@

if ($Inline) {
    Invoke-Expression $RunnerScript
} else {
    $Encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($RunnerScript))
    Start-Process powershell.exe -ArgumentList "-NoExit", "-EncodedCommand", $Encoded -WorkingDirectory $FrontendDir | Out-Null
    Write-Host "[OBSTRIX] Launched frontend in an independent PowerShell window (http://localhost:$Port)." -ForegroundColor Green
}
