<#
.SYNOPSIS
    Starts OBSTRIX Vite frontend on port 5174 in an independent terminal.
    Reuses existing node_modules cache and prevents duplicate processes / port conflicts.
#>
param(
    [switch]$Inline
)
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$FrontendDir = Join-Path $RepoRoot "frontend"
$Port = 5174

$listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    $proc = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
    try {
        $resp = Invoke-WebRequest -Uri "http://localhost:$Port/" -UseBasicParsing -TimeoutSec 2
        if ($resp.StatusCode -eq 200 -and $resp.Content -match "OBSTRIX") {
            Write-Host "[OBSTRIX] Frontend already running on http://localhost:$Port (PID=$($listener.OwningProcess)). Reusing." -ForegroundColor Green
            exit 0
        }
    } catch { }
    Write-Warning "[OBSTRIX] Port :$Port is already in use by PID=$($listener.OwningProcess) ($($proc.Name)). Stop it before starting frontend."
    exit 2
}

$InstallStep = ""
if (-not (Test-Path (Join-Path $FrontendDir "node_modules"))) {
    $InstallStep = "Write-Host '[OBSTRIX] node_modules missing - running npm ci...' -ForegroundColor Yellow; npm ci; if (`$LASTEXITCODE -ne 0) { exit `$LASTEXITCODE }"
}

$RunnerScript = @"
`$Host.UI.RawUI.WindowTitle = 'OBSTRIX Frontend (:$Port)'
Set-Location '$FrontendDir'
$InstallStep
Write-Host '[OBSTRIX] Starting Vite frontend on http://localhost:$Port...' -ForegroundColor Cyan
npm run dev
"@

if ($Inline) {
    Invoke-Expression $RunnerScript
} else {
    $Encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($RunnerScript))
    Start-Process powershell.exe -ArgumentList "-NoExit", "-EncodedCommand", $Encoded -WorkingDirectory $FrontendDir | Out-Null
    Write-Host "[OBSTRIX] Launched frontend in an independent PowerShell window (http://localhost:$Port)." -ForegroundColor Green
}

