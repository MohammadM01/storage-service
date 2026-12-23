package com.objectstorage.storage;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Shared package-private helper for SeaweedFS Testcontainers integration tests.
 * Keeps test setup minimal and avoids duplicating container/client boilerplate.
 */
final class SeaweedFsTestFixture {

    static final String SEAWEEDFS_IMAGE = "chrislusf/seaweedfs:4.58";
    static final int S3_PORT = 8333;
    static final Region TEST_REGION = Region.US_EAST_1;

    private SeaweedFsTestFixture() {
    }

    static String randomCredential(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "");
    }

    static GenericContainer<?> newSeaweedFsContainer(String accessKey, String secretKey) {
        // Expose only the S3 API port on a dynamically mapped host port (no admin ports).
        return new GenericContainer<>(DockerImageName.parse(SEAWEEDFS_IMAGE))
                .withCommand("mini", "-dir=/data", "-s3.port=" + S3_PORT)
                .withEnv("AWS_ACCESS_KEY_ID", accessKey)
                .withEnv("AWS_SECRET_ACCESS_KEY", secretKey)
                .withExposedPorts(S3_PORT)
                .waitingFor(Wait.forHttp("/")
                        .forPort(S3_PORT)
                        .forStatusCodeMatching(code -> code == 200 || code == 403)
                        .withStartupTimeout(Duration.ofSeconds(60)));
    }

    static S3Client newS3Client(GenericContainer<?> container, String accessKey, String secretKey) {
        URI endpoint = URI.create("http://" + container.getHost() + ":" + container.getMappedPort(S3_PORT));

        // Preserve default AWS SDK checksum behaviour (do not silently disable validation).
        return S3Client.builder()
                .endpointOverride(endpoint)
                .region(TEST_REGION)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .build())
                .httpClientBuilder(Apache5HttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(5))
                        .socketTimeout(Duration.ofSeconds(30)))
                .overrideConfiguration(ClientOverrideConfiguration.builder()
                        .apiCallAttemptTimeout(Duration.ofSeconds(60))
                        .apiCallTimeout(Duration.ofSeconds(120))
                        .build())
                .build();
    }

    static S3Presigner newS3Presigner(GenericContainer<?> container, String accessKey, String secretKey) {
        URI endpoint = URI.create("http://" + container.getHost() + ":" + container.getMappedPort(S3_PORT));

        return S3Presigner.builder()
                .endpointOverride(endpoint)
                .region(TEST_REGION)
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(accessKey, secretKey)))
                .serviceConfiguration(S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .build())
                .build();
    }

    static String sha256Base64(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.Base64.getEncoder().encodeToString(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable in JDK 21", e);
        }
    }

    static String uniqueBucketName(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().substring(0, 12);
    }

    static String uniqueObjectKey(String prefix) {
        return prefix + "/" + UUID.randomUUID() + ".bin";
    }

    static byte[] deterministicPayload(String label, int sizeBytes) {
        byte[] seed = (label + ":").getBytes(StandardCharsets.UTF_8);
        byte[] bytes = new byte[sizeBytes];
        for (int i = 0; i < sizeBytes; i++) {
            bytes[i] = (byte) (seed[i % seed.length] ^ (i & 0xFF));
        }
        return bytes;
    }

    static String sha256Hex(byte[] data) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable in JDK 21", e);
        }
    }

    static String extractErrorCode(S3Exception exception) {
        if (exception.awsErrorDetails() == null || exception.awsErrorDetails().errorCode() == null) {
            return "<none>";
        }
        return exception.awsErrorDetails().errorCode();
    }
}
