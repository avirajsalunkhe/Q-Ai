package com.qai.artifacts.storage.local;

import com.qai.artifacts.storage.StorageProperties;
import com.qai.artifacts.storage.StorageService;
import com.qai.artifacts.storage.s3.S3StorageProperties;
import com.qai.artifacts.storage.s3.S3StorageService;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.core.checksums.ResponseChecksumValidation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3ClientBuilder;

/** Selects the storage backend from {@code qai.storage.backend}. */
@Configuration(proxyBeanMethods = false)
public class StorageConfiguration {

    @Bean
    @ConditionalOnProperty(
        prefix = "qai.storage",
        name = "backend",
        havingValue = "local",
        matchIfMissing = true
    )
    StorageService localStorageService(StorageProperties properties) {
        return new LocalFileSystemStorageService(
            Path.of(properties.root()),
            optional(properties.repositoriesRoot()),
            optional(properties.temporaryRoot())
        );
    }

    @Bean
    @ConditionalOnProperty(prefix = "qai.storage", name = "backend", havingValue = "s3")
    StorageService s3StorageService(StorageProperties properties, S3StorageProperties s3, S3Client client) {
        return new S3StorageService(
            localStorageService(properties),
            client,
            s3.bucket().trim(),
            s3.prefix()
        );
    }

    @Bean
    @ConditionalOnProperty(prefix = "qai.storage", name = "backend", havingValue = "s3")
    S3Client s3Client(S3StorageProperties s3) {
        if (s3.bucket() == null || s3.bucket().isBlank()) {
            throw new IllegalStateException("QAI_S3_BUCKET is required when QAI_STORAGE_BACKEND=s3");
        }
        AwsCredentialsProvider credentials =
            s3.accessKeyId() == null || s3.accessKeyId().isBlank()
                ? DefaultCredentialsProvider.builder().build()
                : StaticCredentialsProvider.create(
                      AwsBasicCredentials.create(s3.accessKeyId(), s3.secretAccessKey())
                  );
        S3ClientBuilder builder = S3Client.builder()
            .region(Region.of(s3.region()))
            .credentialsProvider(credentials)
            .forcePathStyle(s3.pathStyle())
            // S3-compatible services do not all accept the SDK's default extra checksums.
            .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
            .responseChecksumValidation(ResponseChecksumValidation.WHEN_REQUIRED)
            .overrideConfiguration(c ->
                c.apiCallTimeout(Duration.ofMinutes(5)).apiCallAttemptTimeout(Duration.ofMinutes(2))
            );
        if (s3.endpoint() != null && !s3.endpoint().isBlank()) {
            builder.endpointOverride(URI.create(s3.endpoint().trim()));
        }
        return builder.build();
    }

    private static Path optional(String path) {
        return path == null || path.isBlank() ? null : Path.of(path);
    }
}
