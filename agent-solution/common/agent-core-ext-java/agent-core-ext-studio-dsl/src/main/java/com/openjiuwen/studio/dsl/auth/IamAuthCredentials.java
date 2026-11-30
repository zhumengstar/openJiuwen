/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

/**
 * Creates a new IamAuthCredentials instance.
 *
 * @param url String value
 * @param domain String value
 * @param project String value
 * @param user String value
 * @param password String value
 * @param accessKey String value
 * @param secretKey String value
 * @since 0.1.1
 */
public record IamAuthCredentials(
        String url,
        String domain,
        String project,
        String user,
        String password,
        String accessKey,
        String secretKey) {

    /**
     * Redacted view for logs / exceptions (never include secrets).
     *
     * @return String result
     */
    @Override
    public String toString() {
        return "IamAuthCredentials[url="
                + url
                + ", domain="
                + domain
                + ", project="
                + project
                + ", user="
                + user
                + ", password=***, accessKey=" // NOSONAR: java:S2068 - 刻意脱敏占位符（***），无明文凭证
                + mask(accessKey)
                + ", secretKey=***]";
    }

    private static String mask(String value) {
        if (value == null || value.isBlank()) {
            return String.valueOf(value);
        }
        return "***";
    }

    /**
     * has password auth.
     *
     * @return boolean result
     */
    public boolean hasPasswordAuth() {
        return notBlank(url) && notBlank(user) && notBlank(password);
    }

    /**
     * has ak sk.
     *
     * @return boolean result
     */
    public boolean hasAkSk() {
        return notBlank(url) && notBlank(accessKey) && notBlank(secretKey);
    }

    /**
     * Returns whether usable.
     *
     * @return boolean result
     */
    public boolean isUsable() {
        return hasPasswordAuth() || hasAkSk();
    }

    /**
     * not blank.
     *
     * @param s String value
     * @return boolean result
     */
    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
