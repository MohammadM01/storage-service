package com.objectstorage.storage;

import com.objectstorage.storage.s3.S3MultipartStorageAdapter;
import com.objectstorage.storage.s3.S3StorageAdapter;
import com.objectstorage.storage.s3.S3UrlSignerAdapter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.CORSConfiguration;
import software.amazon.awssdk.services.s3.model.CORSRule;
import software.amazon.awssdk.services.s3.model.PutBucketCorsRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.util.List;
import java.util.Objects;

/**
 * Configures an explicit S3-compatible {@link S3Client}, local {@link S3Presigner}
 * (bound to {@code publicEndpoint} for browser-reachable signed URLs), storage ports,
 * and optional least-privilege private-bucket CORS rules (never wildcard {@code *}).
 */
@Configuration
@EnableConfigurationProperties(StorageProperties.class)
@ConditionalOnProperty(name = "storage.s3.enabled", havingValue = "true")
class StorageConfiguration {

    private static final Logger log = LoggerFactory.getLogger(StorageConfiguration.class);

    @Bean(destroyMethod = "close")
    S3Client s3Client(StorageProperties props) {
        validateCoreProperties(props);

        StandardRetryStrategy retryStrategy = StandardRetryStrategy.builder()
                .maxAttempts(props.maxRetries() + 1)
                .build();

        var builder = S3Client.builder()
                .endpointOverride(props.endpoint())
                .region(Region.of(props.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.accessKey(), props.secretKey())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(props.pathStyleAccess())
                        .build())
                .httpClientBuilder(Apache5HttpClient.builder()
                        .connectionTimeout(props.connectTimeout())
                        .socketTimeout(props.socketTimeout()))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(props.apiCallAttemptTimeout())
                        .apiCallTimeout(props.apiCallTimeout())
                        .retryStrategy(retryStrategy)
                        .build());

        if (props.checksumWhenRequired()) {
            // Backblaze B2 & stricter S3-compatible providers reject default SDK v2 flexible checksum headers.
            builder.requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                    .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED);
        }
        return builder.build();
    }

    @Bean(destroyMethod = "close")
    S3Presigner s3Presigner(StorageProperties props) {
        validateCoreProperties(props);
        return S3Presigner.builder()
                .endpointOverride(props.effectivePublicEndpoint())
                .region(Region.of(props.region()))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(props.accessKey(), props.secretKey())))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(props.pathStyleAccess())
                        .build())
                .build();
    }

    @Bean
    ObjectStoragePort objectStoragePort(S3Client s3Client, StorageProperties props) {
        return new S3StorageAdapter(
                s3Client,
                props.bucket(),
                props.sendSha256ChecksumHeaders(),
                props.versionAwareDeletion());
    }

    @Bean
    MultipartStoragePort multipartStoragePort(S3Client s3Client, StorageProperties props) {
        return new S3MultipartStorageAdapter(s3Client, props.bucket(), props.sendSha256ChecksumHeaders());
    }

    @Bean
    StorageUrlSigner storageUrlSigner(S3Presigner s3Presigner, StorageProperties props) {
        return new S3UrlSignerAdapter(s3Presigner, props.bucket(), props.sendSha256ChecksumHeaders());
    }

    @Bean
    ApplicationRunner bucketCorsConfigurator(S3Client s3Client, StorageProperties props) {
        return args -> {
            if (!props.autoConfigureCors()) {
                return;
            }
            List<String> origins = props.corsAllowedOrigins().stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (origins.isEmpty()) {
                log.info("Skipping bucket CORS auto-configuration: no explicit origins configured");
                return;
            }
            if (origins.stream().anyMatch(o -> "*".equals(o) || o.contains("*"))) {
                throw new IllegalStateException("Wildcard CORS origins are strictly forbidden on private storage bucket");
            }
            List<String> allowedHeaders = props.sendSha256ChecksumHeaders()
                    ? List.of("Content-Type", "x-amz-checksum-sha256")
                    : List.of("Content-Type");
            s3Client.putBucketCors(PutBucketCorsRequest.builder()
                    .bucket(props.bucket())
                    .corsConfiguration(CORSConfiguration.builder()
                            .corsRules(CORSRule.builder()
                                    .allowedOrigins(origins)
                                    .allowedMethods("GET", "PUT", "HEAD")
                                    .allowedHeaders(allowedHeaders)
                                    .exposeHeaders("ETag")
                                    .maxAgeSeconds(300)
                                    .build())
                            .build())
                    .build());
            log.info("Applied least-privilege private bucket CORS for {} explicit origin(s)", origins.size());
        };
    }

    private static void validateCoreProperties(StorageProperties props) {
        Objects.requireNonNull(props.endpoint(), "storage.s3.endpoint must be configured");
        if (props.region() == null || props.region().isBlank()) {
            throw new IllegalArgumentException("storage.s3.region must be configured");
        }
        if (props.bucket() == null || props.bucket().isBlank()) {
            throw new IllegalArgumentException("storage.s3.bucket must be configured");
        }
        if (props.accessKey() == null || props.accessKey().isBlank()
                || props.secretKey() == null || props.secretKey().isBlank()) {
            throw new IllegalArgumentException("storage.s3 explicit credentials must be configured");
        }
    }
}
