<#
.SYNOPSIS
    Shows read-only status, health, and RAM usage of OBSTRIX local services without printing secrets.
#>
$ErrorActionPreference = "Continue"

Write-Host "=== OBSTRIX Local Status ===" -ForegroundColor Cyan

# Host RAM summary
$os = Get-CimInstance Win32_OperatingSystem
$totalGb = [math]::Round($os.TotalVisibleMemorySize / 1MB, 2)
$freeGb = [math]::Round($os.FreePhysicalMemory / 1MB, 2)
$usedGb = [math]::Round($totalGb - $freeGb, 2)
Write-Host ("Host RAM: {0} / {1} GiB used ({2} GiB free)" -f $usedGb, $totalGb, $freeGb)

# Backend & Frontend HTTP probes
$fe = "DOWN"
try {
    $r = Invoke-WebRequest -Uri "http://localhost:5174/" -UseBasicParsing -TimeoutSec 2
    if ($r.StatusCode -eq 200) { $fe = "UP (http://localhost:5174)" }
} catch { }
Write-Host ("Frontend (:5174): {0}" -f $fe)

$be = "DOWN"
try {
    $h = Invoke-RestMethod -Uri "http://127.0.0.1:8081/actuator/health" -TimeoutSec 2
    $be = "{0} (http://127.0.0.1:8081)" -f $h.status
} catch { }
. (Join-Path $PSScriptRoot "common.ps1")
$RepoRoot = Get-ObstrixRepoRoot
$BackendDir = Join-Path $RepoRoot "backend"
$rt = Get-ObstrixRuntimeState -BackendDir $BackendDir
$beExtra = ""
if ($be -ne "DOWN" -and $rt) {
    $fp = Get-ObstrixBackendFingerprint -BackendDir $BackendDir
    $stale = if ($rt.sourceHash -ne $fp.SourceHash) { "SOURCE CHANGED" } else { "current" }
    $beExtra = " [profile=$($rt.profile), $stale]"
}
Write-Host ("Backend  (:8081): {0}{1}" -f $be, $beExtra)

# ClamAV zPING probe
$av = "DOWN"
try {
    $client = New-Object System.Net.Sockets.TcpClient
    $ar = $client.BeginConnect("127.0.0.1", 3310, $null, $null)
    if ($ar.AsyncWaitHandle.WaitOne(1500)) {
        $client.EndConnect($ar)
        $stream = $client.GetStream()
        $stream.ReadTimeout = 1500
        $bytes = [Text.Encoding]::ASCII.GetBytes("zPING`0")
        $stream.Write($bytes, 0, $bytes.Length)
        $buf = New-Object byte[] 32
        $n = $stream.Read($buf, 0, $buf.Length)
        $reply = [Text.Encoding]::ASCII.GetString($buf, 0, $n).Trim([char]0, "`n", "`r", " ")
        if ($reply -eq "PONG") { $av = "UP (PONG on :3310)" }
    }
    $client.Close()
} catch { }
Write-Host ("ClamAV   (:3310): {0}" -f $av)

# Mailpit UI probe
$mp = "DOWN"
try {
    $mr = Invoke-WebRequest -Uri "http://127.0.0.1:8025/livez" -UseBasicParsing -TimeoutSec 2
    if ($mr.StatusCode -eq 200) { $mp = "UP (http://127.0.0.1:8025)" }
} catch { }
Write-Host ("Mailpit  (:8025): {0}" -f $mp)

# OBSTRIX port listeners
Write-Host "`nPorts:" -ForegroundColor DarkCyan
foreach ($p in @(5442, 9333, 3310, 1025, 8025, 8081, 5174)) {
    $c = Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($c) {
        $proc = Get-Process -Id $c.OwningProcess -ErrorAction SilentlyContinue
        $ramMb = if ($proc) { [math]::Round($proc.WorkingSet64 / 1MB, 1) } else { 0 }
        Write-Host ("  :{0} -> LISTENING ({1}, PID={2}, RAM={3} MiB)" -f $p, $proc.Name, $c.OwningProcess, $ramMb)
    } else {
        Write-Host ("  :{0} -> FREE" -f $p)
    }
}

# obstrix-dev containers & RAM
Write-Host "`nContainers (obstrix-dev):" -ForegroundColor DarkCyan
docker ps -a --filter "name=obstrix-dev" --format "table {{.Names}}\t{{.Status}}\t{{.Ports}}" 2>$null
docker stats --no-stream --format "table {{.Name}}\t{{.MemUsage}}\t{{.MemPerc}}" obstrix-dev-postgres-1 obstrix-dev-seaweedfs-1 obstrix-dev-clamav-1 obstrix-dev-mailpit-1 2>$null

