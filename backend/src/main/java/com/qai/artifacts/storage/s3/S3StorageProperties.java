package com.qai.artifacts.storage.s3;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * S3-compatible object storage, used when {@code qai.storage.backend=s3} (env QAI_STORAGE_BACKEND).
 *
 * @param bucket bucket name (QAI_S3_BUCKET), required with the s3 backend
 * @param region signing region (QAI_S3_REGION, default us-east-1)
 * @param endpoint optional endpoint of an S3-compatible service such as MinIO (QAI_S3_ENDPOINT); blank = AWS
 * @param pathStyle path-style addressing, needed by most S3-compatible services (QAI_S3_PATH_STYLE)
 * @param prefix optional key prefix inside the bucket (QAI_S3_PREFIX)
 * @param accessKeyId optional static credentials (QAI_S3_ACCESS_KEY_ID); blank = the AWS default provider chain
 *     (environment, profile, container or instance role)
 * @param secretAccessKey secret of the static credentials (QAI_S3_SECRET_ACCESS_KEY)
 */
@ConfigurationProperties(prefix = "qai.storage.s3")
public record S3StorageProperties(
    String bucket,
    String region,
    String endpoint,
    Boolean pathStyle,
    String prefix,
    String accessKeyId,
    String secretAccessKey
) {
    public S3StorageProperties {
        region = region == null || region.isBlank() ? "us-east-1" : region.trim();
        pathStyle = pathStyle != null && pathStyle;
        prefix = normalize(prefix);
    }

    private static String normalize(String prefix) {
        if (prefix == null || prefix.isBlank()) return "";
        String p = prefix.trim().replaceAll("^/+", "").replaceAll("/+$", "");
        if (!p.matches("[A-Za-z0-9._/-]{1,200}") || p.contains("..") || p.contains("//")) {
            throw new IllegalStateException("QAI_S3_PREFIX may only contain letters, digits, '.', '_', '-' and '/'");
        }
        return p + "/";
    }
}
