<#
.SYNOPSIS
    Starts OBSTRIX local Spring Boot backend on port 8081 using JDK 21 fast direct classpath launch.
    Reuses healthy unchanged services, skips Maven/test-compile on unchanged restarts, never prints secrets.
#>
param(
    [switch]$Inline,
    [switch]$ForceRestart
)
$ErrorActionPreference = "Stop"

. (Join-Path $PSScriptRoot "common.ps1")

$RepoRoot = Get-ObstrixRepoRoot
$BackendDir = Join-Path $RepoRoot "backend"
$EnvFile = Join-Path $RepoRoot ".env"
$Jdk21 = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21"
$Port = 8081
$Profile = "local"

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing .env file. Copy .env.example to .env and populate fresh local credentials first."
    exit 1
}
if (-not (Test-Path (Join-Path $Jdk21 "bin\java.exe"))) {
    Write-Error "Temurin JDK 21 not found at $Jdk21"
    exit 1
}

$vars = Read-ObstrixEnvFile -EnvFile $EnvFile
if ($vars["SERVER_PORT"] -match '^\d+$') { $Port = [int]$vars["SERVER_PORT"] }

$envHash = Get-ObstrixFileHash -Path $EnvFile
$check = Test-ObstrixBackendReusable -BackendDir $BackendDir -ExpectedProfile $Profile -Port $Port -EnvHash $envHash

if ($check.Status -eq "CONFLICT") {
    Write-Warning "[OBSTRIX] $($check.Reason). Stop the conflicting process before starting."
    exit 2
}
if (-not $ForceRestart -and $check.Status -eq "REUSABLE") {
    Write-Host "[OBSTRIX] Local backend already UP and current on :$Port (PID=$($check.Pid)). Reusing." -ForegroundColor Green
    exit 0
}
if ($check.Status -ne "STOPPED") {
    Write-Host "[OBSTRIX] Restarting backend ($($check.Reason))..." -ForegroundColor Yellow
    [void](Stop-ObstrixPortListener -Port $Port -Label "Backend" -AllowedNames @("java.exe", "javaw.exe") -CmdHint "backend-0\.1\.0-SNAPSHOT\.jar|ObjectStorageApplication|spring-boot:run" -RepoRoot $RepoRoot)
    Clear-ObstrixRuntimeState -BackendDir $BackendDir
    Start-Sleep -Milliseconds 400
}

$build = Ensure-ObstrixBackendBuild -BackendDir $BackendDir -Jdk21 $Jdk21
$fpHash = $build.Fingerprint.SourceHash
$cpFile = $build.ClasspathFile
$JavaExe = Join-Path $Jdk21 "bin\java.exe"

$RunnerScript = @"
`$ErrorActionPreference = 'Stop'
. '$($PSScriptRoot)\common.ps1'
if (`$Host.UI.RawUI) { `$Host.UI.RawUI.WindowTitle = 'OBSTRIX Backend (:$Port)' }
`$env:JAVA_HOME = '$Jdk21'
`$env:PATH = "`$env:JAVA_HOME\bin;`$env:PATH"
`$envVars = Read-ObstrixEnvFile -EnvFile '$EnvFile'
foreach (`$k in `$envVars.Keys) {
    [Environment]::SetEnvironmentVariable(`$k, `$envVars[`$k], 'Process')
}
`$cp = "target\classes;" + (Get-Content -Raw '$cpFile').Trim()
Set-Location '$BackendDir'
Set-ObstrixRuntimeState -BackendDir '$BackendDir' -Profile '$Profile' -Port $Port -ProcessId `$PID -SourceHash '$fpHash' -EnvHash '$envHash'
Write-Host '[OBSTRIX] Launching local backend directly with JDK 21 (profile=local, :$Port)...' -ForegroundColor Cyan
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
    Write-Host "[OBSTRIX] Launched local backend in an independent PowerShell window (http://127.0.0.1:$Port)." -ForegroundColor Green
}
