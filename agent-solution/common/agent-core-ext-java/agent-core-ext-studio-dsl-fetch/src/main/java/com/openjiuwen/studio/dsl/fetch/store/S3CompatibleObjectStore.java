/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.net.URI;
import java.util.Objects;

/**
 * Default ObjectStore delivery (FEAT-031 §4 / L2): S3-compatible, path-style, private bucket,
 * read-only credentials. Endpoint is host-supplied (real OBS or MinIO) — never hard-coded.
 *
 * @since 0.1.1
 */
public final class S3CompatibleObjectStore implements ObjectStore, AutoCloseable {
    private final S3Client client;
    private final String bucket;
    private final boolean ownsClient;

    /**
     * Creates a new S3CompatibleObjectStore instance.
     *
     * @param config ObsFetchConfig value
     */
    public S3CompatibleObjectStore(ObsFetchConfig config) {
        Objects.requireNonNull(config, "config");
        config.requireCompleteForS3();
        this.bucket = config.bucket();
        this.ownsClient = true;
        try {
            this.client = S3Client.builder()
                    .endpointOverride(URI.create(normalizeEndpoint(config.endpoint())))
                    .region(Region.of(config.region()))
                    .credentialsProvider(
                            StaticCredentialsProvider.create(
                                    AwsBasicCredentials.create(config.accessKey(), config.secretKey())))
                    .serviceConfiguration(
                            S3Configuration.builder().pathStyleAccessEnabled(true).build())
                    .build();
        } catch (FetchException e) {
            throw e;
        } catch (IllegalArgumentException | NullPointerException | IllegalStateException e) {
            throw new FetchException(
                    "FETCH_OBS_UNAVAILABLE",
                    "cannot create S3 client: " + e.getClass().getSimpleName() + ": " + e.getMessage(),
                    e);
        }
    }

    /**
     * Creates a new S3CompatibleObjectStore instance.
     *
     * @param client S3Client value
     * @param bucket String value
     */
    public S3CompatibleObjectStore(S3Client client, String bucket) {
        if (client == null || bucket == null || bucket.isBlank()) {
            throw new FetchException("FETCH_OBS_UNAVAILABLE", "S3 client/bucket required");
        }
        this.client = client;
        this.bucket = bucket.trim();
        this.ownsClient = false;
    }

    @Override
    public byte[] getObject(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            throw new FetchException("FETCH_OBS_KEY_MISSING", "empty object key");
        }
        String key = ObjectKeyNormalizer.toObjectKey(objectKey).orElse(null);
        if (key == null || key.isBlank()) {
            throw new FetchException(
                    "FETCH_OBS_KEY_MISSING", "empty object key after normalize: " + objectKey);
        }
        try {
            ResponseBytes<GetObjectResponse> bytes =
                    client.getObjectAsBytes(
                            GetObjectRequest.builder().bucket(bucket).key(key).build());
            return bytes.asByteArray();
        } catch (NoSuchKeyException e) {
            throw toFetchException(key, e);
        } catch (S3Exception e) {
            throw toFetchException(key, e);
        } catch (SdkClientException e) {
            throw toFetchException(key, e);
        } catch (FetchException e) {
            throw e;
        } catch (SdkException e) {
            throw toFetchException(key, e);
        }
    }

    /**
     * to fetch exception.
     *
     * @param key String value
     * @param e NoSuchKeyException value
     * @return FetchException result
     */
    private static FetchException toFetchException(String key, NoSuchKeyException e) {
        return new FetchException(
                "FETCH_OBS_KEY_MISSING", "object key not found: " + key, e);
    }

    /**
     * to fetch exception.
     *
     * @param key String value
     * @param e S3Exception value
     * @return FetchException result
     */
    private static FetchException toFetchException(String key, S3Exception e) {
        int status = e.statusCode();
        if (status == 404) {
            return new FetchException(
                    "FETCH_OBS_KEY_MISSING", "object key not found: " + key, e);
        }
        if (status == 401 || status == 403) {
            return new FetchException(
                    "FETCH_OBS_READ_FAILED",
                    "OBS read denied for key " + key + " (HTTP " + status + ")",
                    e);
        }
        return new FetchException(
                "FETCH_OBS_READ_FAILED",
                "OBS read failed for key "
                        + key
                        + " (HTTP "
                        + status
                        + "): "
                        + e.awsErrorDetails().errorMessage(),
                e);
    }

    /**
     * to fetch exception.
     *
     * @param key String value
     * @param e SdkClientException value
     * @return FetchException result
     */
    private static FetchException toFetchException(String key, SdkClientException e) {
        return new FetchException(
                "FETCH_OBS_UNAVAILABLE",
                "OBS unreachable or credentials invalid: " + e.getMessage(),
                e);
    }

    /**
     * to fetch exception.
     *
     * @param key String value
     * @param e SdkException value
     * @return FetchException result
     */
    private static FetchException toFetchException(String key, SdkException e) {
        return new FetchException(
                "FETCH_OBS_READ_FAILED",
                "OBS read failed for key " + key + ": " + e.getClass().getSimpleName(),
                e);
    }

    @Override
    public void close() {
        if (ownsClient) {
            client.close();
        }
    }

    /**
     * normalize endpoint.
     *
     * @param endpoint String value
     * @return String result
     */
    private static String normalizeEndpoint(String endpoint) {
        String e = endpoint.trim();
        if (!e.contains("://")) {
            e = "https://" + e;
        }
        return e;
    }
}
