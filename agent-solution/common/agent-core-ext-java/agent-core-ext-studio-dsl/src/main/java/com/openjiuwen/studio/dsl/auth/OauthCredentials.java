/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

/**
 * Local OAUTH credentials for {@link OauthMcpAuth} (host-supplied; not from Studio).
 *
 * @since 0.1.1
 */
public record OauthCredentials(String tokenEndpoint, String clientId, String clientSecret, String scope) {

    /**
     * Redacted view for logs / exceptions (never include clientSecret).
     *
     * @return String result
     */
    @Override
    public String toString() {
        return "OauthCredentials[tokenEndpoint="
                + tokenEndpoint
                + ", clientId="
                + clientId
                + ", clientSecret=***, scope="
                + scope
                + "]";
    }

    /**
     * Returns whether usable.
     *
     * @return boolean result
     */
    public boolean isUsable() {
        return notBlank(tokenEndpoint) && notBlank(clientId) && notBlank(clientSecret);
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
