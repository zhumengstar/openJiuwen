/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.fetch.store;

import com.openjiuwen.studio.dsl.fetch.error.FetchException;

import java.util.Optional;

/**
 * OBS / S3-compatible fetch settings (CLI flags or {@code FETCH_OBS_*} env).
 *
 * @since 0.1.1
 */
public final class ObsFetchConfig {
    /**
     * ENV_ENDPOINT field.
     */
    public static final String ENV_ENDPOINT = "FETCH_OBS_ENDPOINT";

    /**
     * ENV_REGION field.
     */
    public static final String ENV_REGION = "FETCH_OBS_REGION";

    /**
     * ENV_ACCESS_KEY field.
     */
    public static final String ENV_ACCESS_KEY = "FETCH_OBS_ACCESS_KEY";

    /**
     * ENV_SECRET_KEY field.
     */
    public static final String ENV_SECRET_KEY = "FETCH_OBS_SECRET_KEY";

    /**
     * ENV_BUCKET field.
     */
    public static final String ENV_BUCKET = "FETCH_OBS_BUCKET";

    private final String endpoint;
    private final String region;
    private final String accessKey;
    private final String secretKey;
    private final String bucket;

    /**
     * Creates a new ObsFetchConfig instance.
     *
     * @param endpoint String value
     * @param region String value
     * @param accessKey String value
     * @param secretKey String value
     * @param bucket String value
     */
    public ObsFetchConfig(
            String endpoint, String region, String accessKey, String secretKey, String bucket) {
        this.endpoint = trim(endpoint).orElse(null);
        this.region = trim(region).orElse(null);
        this.accessKey = trim(accessKey).orElse(null);
        this.secretKey = trim(secretKey).orElse(null);
        this.bucket = trim(bucket).orElse(null);
    }

    /**
     * from environment.
     *
     * @return ObsFetchConfig result
     */
    public static ObsFetchConfig fromEnvironment() {
        return new ObsFetchConfig(
                System.getenv(ENV_ENDPOINT),
                firstNonBlank(System.getenv(ENV_REGION), "us-east-1"),
                System.getenv(ENV_ACCESS_KEY),
                System.getenv(ENV_SECRET_KEY),
                System.getenv(ENV_BUCKET));
    }

    /**
     * with overrides.
     *
     * @param endpoint String value
     * @param region String value
     * @param accessKey String value
     * @param secretKey String value
     * @param bucket String value
     * @return ObsFetchConfig result
     */
    public ObsFetchConfig withOverrides(
            String endpoint, String region, String accessKey, String secretKey, String bucket) {
        return new ObsFetchConfig(
                firstNonBlank(endpoint, this.endpoint),
                firstNonBlank(region, this.region),
                firstNonBlank(accessKey, this.accessKey),
                firstNonBlank(secretKey, this.secretKey),
                firstNonBlank(bucket, this.bucket));
    }

    /**
     * require complete for s3.
     */
    public void requireCompleteForS3() {
        if (isBlank(endpoint) || isBlank(accessKey) || isBlank(secretKey) || isBlank(bucket)) {
            throw new FetchException(
                    "FETCH_OBS_UNAVAILABLE",
                    "S3/OBS config incomplete: need endpoint, access-key, secret-key, bucket"
                            + " (CLI --endpoint/--access-key/--secret-key/--bucket"
                            + " or env "
                            + ENV_ENDPOINT
                            + "/"
                            + ENV_ACCESS_KEY
                            + "/"
                            + ENV_SECRET_KEY
                            + "/"
                            + ENV_BUCKET
                            + ")");
        }
    }

    /**
     * Returns whether complete.
     *
     * @return boolean result
     */
    public boolean isComplete() {
        return !isBlank(endpoint) && !isBlank(accessKey) && !isBlank(secretKey) && !isBlank(bucket);
    }

    /**
     * endpoint.
     *
     * @return String result
     */
    public String endpoint() {
        return endpoint;
    }

    /**
     * region.
     *
     * @return String result
     */
    public String region() {
        return isBlank(region) ? "us-east-1" : region;
    }

    /**
     * access key.
     *
     * @return String result
     */
    public String accessKey() {
        return accessKey;
    }

    /**
     * secret key.
     *
     * @return String result
     */
    public String secretKey() {
        return secretKey;
    }

    /**
     * bucket.
     *
     * @return String result
     */
    public String bucket() {
        return bucket;
    }

    /**
     * trim.
     *
     * @param s String value
     * @return Optional&lt;String&gt; result
     */
    private static Optional<String> trim(String s) {
        return s == null ? Optional.empty() : Optional.of(s.trim());
    }

    /**
     * Returns whether blank.
     *
     * @param s String value
     * @return boolean result
     */
    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /**
     * first non blank.
     *
     * @param preferred String value
     * @param fallback String value
     * @return String result
     */
    private static String firstNonBlank(String preferred, String fallback) {
        if (!isBlank(preferred)) {
            return preferred.trim();
        }
        return fallback;
    }
}
