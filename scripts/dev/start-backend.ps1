<#
.SYNOPSIS
    Starts OBSTRIX Spring Boot backend on port 8081 using JDK 21 and Maven Wrapper in an independent terminal.
    Prevents duplicate processes, loads ignored .env privately (never prints secrets), preserves antivirus.
#>
param(
    [switch]$Inline
)
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$BackendDir = Join-Path $RepoRoot "backend"
$EnvFile = Join-Path $RepoRoot ".env"
$Jdk21 = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$Port = 8081

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing .env file. Copy .env.example to .env and populate fresh local credentials first."
    exit 1
}
if (-not (Test-Path (Join-Path $Jdk21 "bin\java.exe"))) {
    Write-Error "Temurin JDK 21 not found at $Jdk21"
    exit 1
}

# Read SERVER_PORT without printing any secrets.
Get-Content $EnvFile | ForEach-Object {
    if ($_ -match '^\s*SERVER_PORT\s*=\s*(\d+)\s*$') {
        $Port = [int]$Matches[1]
    }
}

# Guard against duplicate processes / port conflicts.
$listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
if ($listener) {
    $proc = Get-Process -Id $listener.OwningProcess -ErrorAction SilentlyContinue
    try {
        $health = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/actuator/health" -TimeoutSec 2
        if ($health.status -eq "UP") {
            Write-Host "[OBSTRIX] Backend already running and UP on :$Port (PID=$($listener.OwningProcess)). Reusing." -ForegroundColor Green
            exit 0
        }
    } catch { }
    Write-Warning "[OBSTRIX] Port :$Port is already in use by PID=$($listener.OwningProcess) ($($proc.Name)). Stop it before starting backend."
    exit 2
}

$RunnerScript = @"
`$Host.UI.RawUI.WindowTitle = 'OBSTRIX Backend (:$Port)'
`$env:JAVA_HOME = '$Jdk21'
`$env:PATH = "`$env:JAVA_HOME\bin;`$env:PATH"
`$env:MAVEN_OPTS = '-Xmx512m'
Get-Content '$EnvFile' | ForEach-Object {
    `$line = `$_.Trim()
    if (`$line -and -not `$line.StartsWith('#') -and `$line -match '^([^=]+)=(.*)$') {
        [Environment]::SetEnvironmentVariable(`$Matches[1].Trim(), `$Matches[2].Trim().Trim('"').Trim("'"), 'Process')
    }
}
Set-Location '$BackendDir'
Write-Host '[OBSTRIX] Starting Spring Boot backend on :$Port (JDK 21, incremental Maven Wrapper)...' -ForegroundColor Cyan
.\mvnw.cmd spring-boot:run "-Dspring-boot.run.jvmArguments=-Xmx512m -XX:+UseG1GC"
"@

if ($Inline) {
    Invoke-Expression $RunnerScript
} else {
    $Encoded = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($RunnerScript))
    Start-Process powershell.exe -ArgumentList "-NoExit", "-EncodedCommand", $Encoded -WorkingDirectory $BackendDir | Out-Null
    Write-Host "[OBSTRIX] Launched backend in an independent PowerShell window (http://127.0.0.1:$Port)." -ForegroundColor Green
}

