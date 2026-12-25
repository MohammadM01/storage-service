<#
.SYNOPSIS
    Starts isolated OBSTRIX local infrastructure via Compose.
    Pass -CloudOnly to start only ClamAV and Mailpit (for Neon + Backblaze B2 cloud-hybrid mode).
    Reuses running healthy containers, never deletes volumes, never prints credentials.
#>
param(
    [switch]$CloudOnly
)
$ErrorActionPreference = "Stop"

$RepoRoot = (Resolve-Path (Join-Path $PSScriptRoot "..\..")).Path
$EnvFile = Join-Path $RepoRoot ".env"
$ComposeFile = Join-Path $RepoRoot "compose.yaml"

if (-not (Test-Path $EnvFile)) {
    Write-Error "Missing .env file. Copy .env.example to .env and populate fresh local credentials first."
    exit 1
}

docker info --format '{{.ServerVersion}}' | Out-Null
if ($LASTEXITCODE -ne 0) {
    Write-Error "Docker Desktop daemon is not running. Start Docker Desktop first."
    exit 1
}

Write-Host "[OBSTRIX] Starting isolated obstrix-dev infrastructure (reusing existing containers/volumes)..." -ForegroundColor Cyan
Push-Location $RepoRoot
try {
    if ($CloudOnly) {
        Write-Host "[OBSTRIX] Cloud-hybrid mode: starting only ClamAV and Mailpit (skipping local Postgres and SeaweedFS)..." -ForegroundColor Cyan
        docker compose -f $ComposeFile --env-file $EnvFile up -d --wait clamav mailpit
        if ($LASTEXITCODE -ne 0) {
            Write-Error "docker compose up (clamav mailpit) failed (exit $LASTEXITCODE)."
            exit $LASTEXITCODE
        }
        Write-Host "[OBSTRIX] Cloud-hybrid infra ready: ClamAV (:3310), Mailpit SMTP (:1025) / UI (http://127.0.0.1:8025)." -ForegroundColor Green
        return
    }

    docker compose -f $ComposeFile --env-file $EnvFile up -d --wait
    if ($LASTEXITCODE -ne 0) {
        Write-Error "docker compose up failed (exit $LASTEXITCODE)."
        exit $LASTEXITCODE
    }

    # Ensure private S3 bucket exists idempotently (credentials piped via stdin, never printed).
    $Bucket = "obstrix-dev"
    Get-Content $EnvFile | ForEach-Object {
        if ($_ -match '^\s*S3_BUCKET\s*=\s*(.+?)\s*$') {
            $Bucket = $Matches[1].Trim('"').Trim("'")
        }
    }
    $Region = "us-east-1"
    Get-Content $EnvFile | ForEach-Object {
        if ($_ -match '^\s*S3_REGION\s*=\s*(.+?)\s*$') {
            $Region = $Matches[1].Trim('"').Trim("'")
        }
    }

    $BucketScript = @"
url="http://127.0.0.1:8333/$Bucket"
sig="aws:amz:$Region:s3"
s3_req() {
  printf 'user = "%s:%s"\n' "`$AWS_ACCESS_KEY_ID" "`$AWS_SECRET_ACCESS_KEY" | curl -sS -K - -o /dev/null -w "%{http_code}" --aws-sigv4 "`$sig" "`$@" "`$url"
}
code=`$(s3_req -I)
if [ "`$code" = "200" ]; then
  echo "Bucket ready: $Bucket"
  exit 0
fi
put_code=`$(s3_req -X PUT)
if [ "`$put_code" != "200" ] && [ "`$put_code" != "409" ]; then
  echo "Bucket init failed: HTTP `$put_code" >&2
  exit 1
fi
verify_code=`$(s3_req -I)
test "`$verify_code" = "200" && echo "Bucket created and verified: $Bucket"
"@ -replace "`r`n", "`n"

    $BucketScript | docker compose -f $ComposeFile --env-file $EnvFile exec -T seaweedfs sh -e
    if ($LASTEXITCODE -ne 0) {
        Write-Warning "Bucket check returned exit $LASTEXITCODE; verify SeaweedFS logs if uploads fail."
    }

    Write-Host "[OBSTRIX] Infrastructure ready: Postgres (:5442), SeaweedFS (:9333), ClamAV (:3310), Mailpit SMTP (:1025) / UI (http://127.0.0.1:8025)." -ForegroundColor Green
} finally {
    Pop-Location
}

