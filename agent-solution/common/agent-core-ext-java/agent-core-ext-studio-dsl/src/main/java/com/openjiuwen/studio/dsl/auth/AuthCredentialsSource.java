/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

/**
 * Resolves local IAM/OAUTH credentials from host override or environment / system properties.
 *
 * <p>Env (preferred): {@code STUDIO_DSL_IAM_URL}, {@code STUDIO_DSL_IAM_DOMAIN},
 * {@code STUDIO_DSL_IAM_PROJECT}, {@code STUDIO_DSL_IAM_USER}, {@code STUDIO_DSL_IAM_PASSWORD},
 * {@code STUDIO_DSL_IAM_AK}, {@code STUDIO_DSL_IAM_SK}; {@code STUDIO_DSL_OAUTH_TOKEN_ENDPOINT},
 * {@code STUDIO_DSL_OAUTH_CLIENT_ID}, {@code STUDIO_DSL_OAUTH_CLIENT_SECRET},
 * {@code STUDIO_DSL_OAUTH_SCOPE}.
 *
 * <p>System properties: {@code studio.dsl.auth.iam.*} / {@code studio.dsl.auth.oauth.*}.
 *
 * @since 0.1.1
 */
public final class AuthCredentialsSource {
    private static volatile IamAuthCredentials iamOverride;
    private static volatile OauthCredentials oauthOverride;

    /**
     * Creates a new AuthCredentialsSource instance.
     */
    private AuthCredentialsSource() {
        throw new AssertionError("no AuthCredentialsSource instances");
    }

    /**
     * Sets the iam override.
     *
     * @param credentials IamAuthCredentials value
     */
    public static void setIamOverride(IamAuthCredentials credentials) {
        iamOverride = credentials;
    }

    /**
     * Sets the oauth override.
     *
     * @param credentials OauthCredentials value
     */
    public static void setOauthOverride(OauthCredentials credentials) {
        oauthOverride = credentials;
    }

    /**
     * clear overrides.
     */
    public static void clearOverrides() {
        iamOverride = null;
        oauthOverride = null;
    }

    /**
     * resolve iam.
     *
     * @return IamAuthCredentials result
     */
    public static IamAuthCredentials resolveIam() {
        if (iamOverride != null) {
            return iamOverride;
        }
        return new IamAuthCredentials(
                first("STUDIO_DSL_IAM_URL", "studio.dsl.auth.iam.url"),
                first("STUDIO_DSL_IAM_DOMAIN", "studio.dsl.auth.iam.domain"),
                first("STUDIO_DSL_IAM_PROJECT", "studio.dsl.auth.iam.project"),
                first("STUDIO_DSL_IAM_USER", "studio.dsl.auth.iam.user"),
                first("STUDIO_DSL_IAM_PASSWORD", "studio.dsl.auth.iam.password"),
                first("STUDIO_DSL_IAM_AK", "studio.dsl.auth.iam.ak"),
                first("STUDIO_DSL_IAM_SK", "studio.dsl.auth.iam.sk"));
    }

    /**
     * resolve oauth.
     *
     * @return OauthCredentials result
     */
    public static OauthCredentials resolveOauth() {
        if (oauthOverride != null) {
            return oauthOverride;
        }
        return new OauthCredentials(
                first("STUDIO_DSL_OAUTH_TOKEN_ENDPOINT", "studio.dsl.auth.oauth.tokenEndpoint"),
                first("STUDIO_DSL_OAUTH_CLIENT_ID", "studio.dsl.auth.oauth.clientId"),
                first("STUDIO_DSL_OAUTH_CLIENT_SECRET", "studio.dsl.auth.oauth.clientSecret"),
                first("STUDIO_DSL_OAUTH_SCOPE", "studio.dsl.auth.oauth.scope"));
    }

    /**
     * first.
     *
     * @param envKey String value
     * @param propKey String value
     * @return String result
     */
    private static String first(String envKey, String propKey) {
        String env = System.getenv(envKey);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String prop = System.getProperty(propKey);
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        return "";
    }
}
