# OBSTRIX shared Windows PowerShell 5.1 helper functions (ASCII-only, never prints secrets).

function Get-ObstrixRepoRoot {
    return (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
}

function Read-ObstrixEnvFile {
    param([Parameter(Mandatory = $true)][string]$EnvFile)
    $vars = @{}
    if (-not (Test-Path $EnvFile)) { return $vars }
    foreach ($rawLine in [IO.File]::ReadAllLines($EnvFile)) {
        $line = $rawLine.Trim()
        if ($line -and -not $line.StartsWith('#') -and $line -match '^([A-Za-z0-9_]+)=(.*)$') {
            $k = $Matches[1].Trim()
            $v = $Matches[2].Trim()
            if (($v.StartsWith('"') -and $v.EndsWith('"')) -or ($v.StartsWith("'") -and $v.EndsWith("'"))) {
                if ($v.Length -ge 2) { $v = $v.Substring(1, $v.Length - 2) }
            }
            $vars[$k] = $v
        }
    }
    return $vars
}

function Get-ObstrixStringSha256 {
    param([Parameter(Mandatory = $true)][string]$InputText)
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [Text.Encoding]::UTF8.GetBytes($InputText)
        $hash = $sha.ComputeHash($bytes)
        return ([BitConverter]::ToString($hash)).Replace("-", "").ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
}

function Get-ObstrixFileHash {
    param([Parameter(Mandatory = $true)][string]$Path)
    if (-not (Test-Path $Path)) { return "missing" }
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        $bytes = [IO.File]::ReadAllBytes($Path)
        $hash = $sha.ComputeHash($bytes)
        return ([BitConverter]::ToString($hash)).Replace("-", "").ToLowerInvariant()
    } finally {
        $sha.Dispose()
    }
}

function Get-ObstrixBackendFingerprint {
    param([Parameter(Mandatory = $true)][string]$BackendDir)
    $pomPath = Join-Path $BackendDir "pom.xml"
    $pomHash = Get-ObstrixFileHash -Path $pomPath

    $srcMain = Join-Path $BackendDir "src\main"
    $sb = New-Object Text.StringBuilder
    [void]$sb.AppendLine("pom:$pomHash")
    $mainFileCount = 0
    if (Test-Path $srcMain) {
        $files = Get-ChildItem -Path $srcMain -Recurse -File | Sort-Object FullName
        $mainFileCount = $files.Count
        foreach ($f in $files) {
            $rel = $f.FullName.Substring($BackendDir.Length)
            [void]$sb.Append($rel).Append('|').Append($f.Length).Append('|').AppendLine($f.LastWriteTimeUtc.Ticks)
        }
    }
    $sourceHash = Get-ObstrixStringSha256 -InputText $sb.ToString()
    return [pscustomobject]@{
        PomHash       = $pomHash
        SourceHash    = $sourceHash
        MainFileCount = $mainFileCount
    }
}

function Get-ObstrixRuntimeStatePath {
    param([Parameter(Mandatory = $true)][string]$BackendDir)
    return (Join-Path $BackendDir "target\obstrix-runtime-state.json")
}

function Get-ObstrixRuntimeState {
    param([Parameter(Mandatory = $true)][string]$BackendDir)
    $path = Get-ObstrixRuntimeStatePath -BackendDir $BackendDir
    if (-not (Test-Path $path)) { return $null }
    try {
        return (Get-Content -Raw -Path $path | ConvertFrom-Json)
    } catch {
        return $null
    }
}

function Set-ObstrixRuntimeState {
    param(
        [Parameter(Mandatory = $true)][string]$BackendDir,
        [Parameter(Mandatory = $true)][string]$Profile,
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][int]$ProcessId,
        [Parameter(Mandatory = $true)][string]$SourceHash,
        [Parameter(Mandatory = $true)][string]$EnvHash
    )
    $targetDir = Join-Path $BackendDir "target"
    if (-not (Test-Path $targetDir)) {
        New-Item -ItemType Directory -Path $targetDir -Force | Out-Null
    }
    $state = [ordered]@{
        profile    = $Profile
        port       = $Port
        pid        = $ProcessId
        sourceHash = $SourceHash
        envHash    = $EnvHash
        startedAt  = (Get-Date).ToUniversalTime().ToString("o")
    }
    $json = $state | ConvertTo-Json -Compress
    [IO.File]::WriteAllText((Get-ObstrixRuntimeStatePath -BackendDir $BackendDir), $json, [Text.Encoding]::ASCII)
}

function Clear-ObstrixRuntimeState {
    param([Parameter(Mandatory = $true)][string]$BackendDir)
    $path = Get-ObstrixRuntimeStatePath -BackendDir $BackendDir
    if (Test-Path $path) {
        Remove-Item -Path $path -Force -ErrorAction SilentlyContinue
    }
}

function Stop-ObstrixPortListener {
    param(
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][string]$Label,
        [Parameter(Mandatory = $true)][string[]]$AllowedNames,
        [Parameter(Mandatory = $true)][string]$CmdHint,
        [Parameter(Mandatory = $true)][string]$RepoRoot
    )
    $conns = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if (-not $conns) { return $false }
    $stoppedAny = $false
    $pids = $conns | Select-Object -ExpandProperty OwningProcess -Unique
    foreach ($procId in $pids) {
        $cim = Get-CimInstance Win32_Process -Filter "ProcessId = $procId" -ErrorAction SilentlyContinue
        if (-not $cim) { continue }
        $name = [string]$cim.Name
        $cmdLine = [string]$cim.CommandLine
        $isAllowedName = $AllowedNames | Where-Object { $name -ieq $_ }
        $isObstrixOwned = ($cmdLine -match [regex]::Escape($RepoRoot)) -or ($cmdLine -match $CmdHint)
        if ($isAllowedName -and $isObstrixOwned) {
            Write-Host "[OBSTRIX] Stopping $Label PID=$procId ($name)..." -ForegroundColor Yellow
            Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
            # Also clean up lingering Maven wrapper parent process if it launched this JVM.
            if ($cim.ParentProcessId) {
                $parent = Get-CimInstance Win32_Process -Filter "ProcessId = $($cim.ParentProcessId)" -ErrorAction SilentlyContinue
                if ($parent -and $parent.CommandLine -match "MavenWrapperMain|spring-boot:run") {
                    Stop-Process -Id $parent.ProcessId -Force -ErrorAction SilentlyContinue
                }
            }
            $stoppedAny = $true
        } else {
            Write-Warning "[OBSTRIX] Skipping PID=$procId ($name) on :$Port - not recognized as OBSTRIX-owned."
            throw "Port :$Port is occupied by an unrelated process (PID=$procId, $name)."
        }
    }
    return $stoppedAny
}

function Ensure-ObstrixBackendBuild {
    param(
        [Parameter(Mandatory = $true)][string]$BackendDir,
        [Parameter(Mandatory = $true)][string]$Jdk21
    )
    $targetDir = Join-Path $BackendDir "target"
    $classesDir = Join-Path $targetDir "classes"
    $cpFile = Join-Path $targetDir "dev-runtime.cp"
    $srcStamp = Join-Path $targetDir "obstrix-dev-source.stamp"
    $pomStamp = Join-Path $targetDir "obstrix-dev-pom.stamp"
    $countStamp = Join-Path $targetDir "obstrix-dev-count.stamp"
    $appClass = Join-Path $classesDir "com\objectstorage\ObjectStorageApplication.class"

    $fp = Get-ObstrixBackendFingerprint -BackendDir $BackendDir
    $prevSrc = if (Test-Path $srcStamp) { (Get-Content -Raw $srcStamp).Trim() } else { "" }
    $prevPom = if (Test-Path $pomStamp) { (Get-Content -Raw $pomStamp).Trim() } else { "" }
    $prevCount = if (Test-Path $countStamp) { [int](Get-Content -Raw $countStamp).Trim() } else { -1 }

    $needClasspath = (-not (Test-Path $cpFile)) -or ($prevPom -ne $fp.PomHash) -or ([string]::IsNullOrWhiteSpace((Get-Content -Raw $cpFile -ErrorAction SilentlyContinue)))
    $needCompile = $needClasspath -or ($prevSrc -ne $fp.SourceHash) -or (-not (Test-Path $appClass))
    $filesDeleted = ($prevCount -gt 0) -and ($fp.MainFileCount -lt $prevCount)

    if (-not $needCompile -and -not $needClasspath) {
        Write-Host "[OBSTRIX] Backend classes and classpath are current (skipping Maven)." -ForegroundColor DarkGreen
        return [pscustomobject]@{
            Fingerprint   = $fp
            ClasspathFile = $cpFile
            RanMaven      = $false
        }
    }

    $env:JAVA_HOME = $Jdk21
    $env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
    $env:MAVEN_OPTS = "-Xmx512m"

    Push-Location $BackendDir
    try {
        # If source files were deleted, wipe target/classes (NOT ~/.m2 or test-classes) to prevent ghost classes.
        if ($filesDeleted -and (Test-Path $classesDir)) {
            Write-Host "[OBSTRIX] Deleted main source detected - refreshing target/classes..." -ForegroundColor Yellow
            Remove-Item -Path $classesDir -Recurse -Force -ErrorAction SilentlyContinue
        }

        if ($needClasspath) {
            Write-Host "[OBSTRIX] Compiling main sources and generating dev runtime classpath..." -ForegroundColor Cyan
            & ".\mvnw.cmd" -B -q -DskipTests compile dependency:build-classpath "-Dmdep.outputFile=target\dev-runtime.cp" "-DincludeScope=runtime"
        } else {
            Write-Host "[OBSTRIX] Incremental compile of main sources (skipping test-compile and packaging)..." -ForegroundColor Cyan
            & ".\mvnw.cmd" -B -q -DskipTests compile
        }

        if ($LASTEXITCODE -ne 0) {
            throw "Backend Maven compilation failed (exit $LASTEXITCODE). Refusing to launch stale code."
        }
        if (-not (Test-Path $appClass)) {
            throw "Expected compiled class missing after build: $appClass"
        }
        if (-not (Test-Path $cpFile)) {
            throw "Expected runtime classpath file missing after build: $cpFile"
        }

        [IO.File]::WriteAllText($srcStamp, $fp.SourceHash, [Text.Encoding]::ASCII)
        [IO.File]::WriteAllText($pomStamp, $fp.PomHash, [Text.Encoding]::ASCII)
        [IO.File]::WriteAllText($countStamp, [string]$fp.MainFileCount, [Text.Encoding]::ASCII)
    } finally {
        Pop-Location
    }

    return [pscustomobject]@{
        Fingerprint   = $fp
        ClasspathFile = $cpFile
        RanMaven      = $true
    }
}

function Test-ObstrixBackendReusable {
    param(
        [Parameter(Mandatory = $true)][string]$BackendDir,
        [Parameter(Mandatory = $true)][string]$ExpectedProfile,
        [Parameter(Mandatory = $true)][int]$Port,
        [Parameter(Mandatory = $true)][string]$EnvHash
    )
    $listener = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $listener) { return [pscustomobject]@{ Status = "STOPPED"; Reason = "Port free" } }

    $proc = Get-CimInstance Win32_Process -Filter "ProcessId = $($listener.OwningProcess)" -ErrorAction SilentlyContinue
    if (-not $proc -or ($proc.Name -ine "java.exe" -and $proc.Name -ine "javaw.exe")) {
        return [pscustomobject]@{ Status = "CONFLICT"; Reason = "Port :$Port held by non-Java process PID=$($listener.OwningProcess)" }
    }
    if ($proc.CommandLine -notmatch "ObjectStorageApplication|backend-0\.1\.0-SNAPSHOT\.jar") {
        return [pscustomobject]@{ Status = "CONFLICT"; Reason = "Port :$Port held by unrelated Java process PID=$($listener.OwningProcess)" }
    }

    $healthy = $false
    try {
        $h = Invoke-RestMethod -Uri "http://127.0.0.1:$Port/actuator/health" -TimeoutSec 2
        $healthy = ($h -and $h.status -eq "UP")
    } catch { }
    if (-not $healthy) {
        return [pscustomobject]@{ Status = "UNHEALTHY"; Reason = "Process PID=$($listener.OwningProcess) not responding UP" }
    }

    $state = Get-ObstrixRuntimeState -BackendDir $BackendDir
    if (-not $state) {
        return [pscustomobject]@{ Status = "UNKNOWN_STATE"; Reason = "Healthy OBSTRIX process running without runtime stamp (profile unknown)" }
    }
    if ($state.profile -ne $ExpectedProfile) {
        return [pscustomobject]@{ Status = "PROFILE_MISMATCH"; Reason = "Running profile '$($state.profile)', expected '$ExpectedProfile'" }
    }
    if ($state.envHash -ne $EnvHash) {
        return [pscustomobject]@{ Status = "ENV_CHANGED"; Reason = "Environment file changed since launch" }
    }
    $fp = Get-ObstrixBackendFingerprint -BackendDir $BackendDir
    if ($state.sourceHash -ne $fp.SourceHash) {
        return [pscustomobject]@{ Status = "SOURCE_CHANGED"; Reason = "Backend main sources/resources changed since launch" }
    }

    return [pscustomobject]@{
        Status = "REUSABLE"
        Pid    = $listener.OwningProcess
        Reason = "Healthy, profile=$ExpectedProfile, sources and env current"
    }
}
