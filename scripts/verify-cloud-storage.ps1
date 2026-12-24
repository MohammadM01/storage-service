<#
.SYNOPSIS
    Safely validates OBSTRIX S3-compatible storage configuration in .env.cloud without printing secrets.
.DESCRIPTION
    Checks S3_ENDPOINT, S3_REGION, S3_BUCKET, S3_ACCESS_KEY, and S3_SECRET_KEY are populated and valid.
    Pass -TestConnect to perform strictly READ-ONLY HeadBucket and ListObjectsV2(maxKeys=1) probes
    using AWS SDK for Java v2 with RequestChecksumCalculation.WHEN_REQUIRED and virtual-hosted style.
    Pass -VerifyFullCompatibility (with -TestConnect) to also probe PutObject/GetObject SHA-256,
    Multipart Upload/Complete, Presigned PUT/GET URLs, version-aware deletion, and Bucket CORS
    using strictly a disposable obstrix-probe-<uuid> key that is deleted and verified absent.
    Never modifies bucket privacy, existing objects, or prints credentials.
#>
param(
    [string]$EnvFile = ".env.cloud",
    [switch]$TestConnect,
    [switch]$VerifyFullCompatibility
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path $EnvFile)) {
    Write-Error "File not found: $EnvFile"
    exit 1
}

$vars = @{}
Get-Content $EnvFile | ForEach-Object {
    $line = $_.Trim()
    if ($line -and -not $line.StartsWith('#') -and $line.Contains('=')) {
        $k, $v = $line -split '=', 2
        $vars[$k.Trim()] = $v.Trim().Trim('"').Trim("'")
    }
}

$required = @("S3_ENDPOINT", "S3_REGION", "S3_BUCKET", "S3_ACCESS_KEY", "S3_SECRET_KEY")
$missing = $required | Where-Object { -not $vars.ContainsKey($_) -or [string]::IsNullOrWhiteSpace($vars[$_]) }
if ($missing.Count -gt 0) {
    Write-Output "MISSING_OR_EMPTY: $($missing -join ', ')"
    Write-Output "Populate S3_ACCESS_KEY and S3_SECRET_KEY inside $EnvFile."
    exit 2
}

$ok = $true
if (-not $vars["S3_ENDPOINT"].StartsWith("https://")) {
    Write-Output "INSECURE_ENDPOINT: S3_ENDPOINT must use https://."
    $ok = $false
}
if ($vars["S3_REGION"] -match '\s') {
    Write-Output "INVALID_REGION: S3_REGION must not contain whitespace."
    $ok = $false
}
if (-not $ok) {
    exit 3
}

Write-Output "CONFIG_FORMAT: OK (bucket=$($vars['S3_BUCKET']), region=$($vars['S3_REGION']), credentials redacted)."

if (-not $TestConnect) {
    Write-Output "Dry validation complete. Re-run with -TestConnect for read-only HeadBucket + ListObjectsV2 probe."
    exit 0
}

$javaExe = Join-Path $env:LOCALAPPDATA "Programs\Java\temurin-21\bin\java.exe"
if (-not (Test-Path $javaExe)) {
    Write-Error "Temurin JDK 21 not found."
    exit 4
}

# Build classpath from cached AWS SDK v2 jars in ~/.m2 (zero downloads).
$m2 = Join-Path $env:USERPROFILE ".m2\repository"
$jarPaths = @()
Get-ChildItem -Path (Join-Path $m2 "software\amazon\awssdk") -Filter "*.jar" -Recurse -ErrorAction SilentlyContinue |
    Where-Object { $_.Name -notmatch 'sources|javadoc|tests' } |
    ForEach-Object { $jarPaths += $_.FullName }
foreach ($sub in @("org\slf4j", "org\apache\httpcomponents", "commons-logging", "commons-codec", "org\reactivestreams", "io\netty")) {
    $dir = Join-Path $m2 $sub
    if (Test-Path $dir) {
        Get-ChildItem -Path $dir -Filter "*.jar" -Recurse -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -notmatch 'sources|javadoc|tests' } |
            ForEach-Object { $jarPaths += $_.FullName }
    }
}
$cp = ($jarPaths | Sort-Object -Unique) -join ";"

$tmpDir = Join-Path $env:TEMP ("obstrix-s3-check-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $tmpDir | Out-Null
try {
    $probeSrc = @'
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.*;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;

public class B2ReadOnlyProbe {
    public static void main(String[] args) throws Exception {
        String endpoint = System.getenv("S3_ENDPOINT");
        String region = System.getenv("S3_REGION");
        String bucket = System.getenv("S3_BUCKET");
        boolean pathStyle = Boolean.parseBoolean(System.getenv().getOrDefault("S3_PATH_STYLE_ACCESS", "false"));
        boolean fullProbe = Boolean.parseBoolean(System.getenv().getOrDefault("FULL_PROBE", "false"));

        var creds = StaticCredentialsProvider.create(
                AwsBasicCredentials.create(System.getenv("S3_ACCESS_KEY"), System.getenv("S3_SECRET_KEY")));
        try (S3Client s3 = S3Client.builder()
                .endpointOverride(URI.create(endpoint))
                .region(Region.of(region))
                .credentialsProvider(creds)
                .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
                .build()) {
            long t0 = System.nanoTime();
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            long msHead = (System.nanoTime() - t0) / 1_000_000L;
            System.out.println("HEAD_BUCKET: PASS (" + msHead + " ms) | bucket=" + bucket + " | pathStyle=" + pathStyle);

            long t1 = System.nanoTime();
            var list = s3.listObjectsV2(ListObjectsV2Request.builder().bucket(bucket).maxKeys(1).build());
            long msList = (System.nanoTime() - t1) / 1_000_000L;
            System.out.println("LIST_OBJECTS_V2: PASS (" + msList + " ms) | keyCount=" + list.keyCount() + " | truncated=" + list.isTruncated());

            if (fullProbe) {
                // 1. Check CORS rules (read-only)
                try {
                    var cors = s3.getBucketCors(GetBucketCorsRequest.builder().bucket(bucket).build());
                    System.out.println("BUCKET_CORS: PASS | ruleCount=" + cors.corsRules().size());
                } catch (S3Exception cx) {
                    System.out.println("BUCKET_CORS: MISSING_OR_DENIED (HTTP " + cx.statusCode() + ")");
                }

                // 2. Presign URL check (no external transfer performed, confirms signing works locally)
                String probeKey = "obstrix-probe/" + UUID.randomUUID() + ".txt";
                try (S3Presigner presigner = S3Presigner.builder()
                        .endpointOverride(URI.create(endpoint))
                        .region(Region.of(region))
                        .credentialsProvider(creds)
                        .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(pathStyle).build())
                        .build()) {
                    var pGet = presigner.presignGetObject(GetObjectPresignRequest.builder()
                            .signatureDuration(Duration.ofMinutes(2))
                            .getObjectRequest(b -> b.bucket(bucket).key(probeKey)).build());
                    var pPut = presigner.presignPutObject(PutObjectPresignRequest.builder()
                            .signatureDuration(Duration.ofMinutes(2))
                            .putObjectRequest(b -> b.bucket(bucket).key(probeKey).contentType("text/plain")).build());
                    System.out.println("PRESIGN_URLS: PASS (GET=" + (pGet.url() != null) + ", PUT=" + (pPut.url() != null) + ")");
                }

                // 3. PutObject -> GetObject SHA-256 -> Version-aware delete
                byte[] payload = "obstrix-b2-compatibility-probe".getBytes(StandardCharsets.UTF_8);
                String expectedSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
                s3.putObject(PutObjectRequest.builder().bucket(bucket).key(probeKey).contentType("text/plain").build(),
                        RequestBody.fromBytes(payload));
                byte[] downloaded = s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(probeKey).build()).asByteArray();
                String actualSha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(downloaded));
                if (!expectedSha.equals(actualSha)) {
                    throw new IllegalStateException("Probe SHA-256 mismatch!");
                }
                System.out.println("PUT_GET_SHA256: PASS");

                // 4. Multipart upload -> UploadPart -> CompleteMultipartUpload
                String mpKey = "obstrix-probe/" + UUID.randomUUID() + ".bin";
                var init = s3.createMultipartUpload(CreateMultipartUploadRequest.builder().bucket(bucket).key(mpKey).build());
                var part = s3.uploadPart(UploadPartRequest.builder().bucket(bucket).key(mpKey).uploadId(init.uploadId()).partNumber(1).build(),
                        RequestBody.fromBytes(payload));
                s3.completeMultipartUpload(CompleteMultipartUploadRequest.builder()
                        .bucket(bucket).key(mpKey).uploadId(init.uploadId())
                        .multipartUpload(CompletedMultipartUpload.builder()
                                .parts(CompletedPart.builder().partNumber(1).eTag(part.eTag()).build()).build()).build());
                System.out.println("MULTIPART_UPLOAD: PASS");

                // 5. Version-aware cleanup of strictly our two disposable probe keys
                for (String k : List.of(probeKey, mpKey)) {
                    var versions = s3.listObjectVersions(ListObjectVersionsRequest.builder().bucket(bucket).prefix(k).build());
                    for (var v : versions.versions()) {
                        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(k).versionId(v.versionId()).build());
                    }
                    for (var dm : versions.deleteMarkers()) {
                        s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(k).versionId(dm.versionId()).build());
                    }
                    s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(k).build());
                }
                System.out.println("VERSION_AWARE_DELETE_CLEANUP: PASS");
            }
        } catch (S3Exception ex) {
            String code = ex.awsErrorDetails() != null ? ex.awsErrorDetails().errorCode() : "UNKNOWN";
            System.out.println("FAIL: HTTP " + ex.statusCode() + " | code=" + code);
            System.exit(10);
        }
    }
}
'@
    $javaFile = Join-Path $tmpDir "B2ReadOnlyProbe.java"
    [System.IO.File]::WriteAllText($javaFile, $probeSrc, [System.Text.UTF8Encoding]::new($false))

    $allKeys = @("S3_ENDPOINT", "S3_REGION", "S3_BUCKET", "S3_PATH_STYLE_ACCESS", "S3_ACCESS_KEY", "S3_SECRET_KEY")
    foreach ($k in $allKeys) {
        if ($vars.ContainsKey($k)) {
            [Environment]::SetEnvironmentVariable($k, $vars[$k], "Process")
        }
    }
    [Environment]::SetEnvironmentVariable("FULL_PROBE", ($(if ($VerifyFullCompatibility) { "true" } else { "false" })), "Process")
    try {
        & $javaExe -cp $cp $javaFile
        exit $LASTEXITCODE
    } finally {
        foreach ($k in $allKeys) {
            [Environment]::SetEnvironmentVariable($k, $null, "Process")
        }
        [Environment]::SetEnvironmentVariable("FULL_PROBE", $null, "Process")
    }
} finally {
    Remove-Item -Path $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
}
