/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.security.cert.X509Certificate;

/**
 * Shared SSL verification configuration for HTTP tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.ssl_config}.
 *
 * <p>HTTP-based tools consult this helper to decide whether to enforce TLS
 * certificate verification. The behaviour is driven by the
 * {@code JIUWENSWARM_SSL_VERIFY} environment variable (default: verify).
 */
public final class SslConfig {

    private SslConfig() {
    }

    /**
     * Parse a boolean environment variable.
     *
     * @param key     the environment variable name
     * @param def     the default value when unset
     * @return the parsed boolean
     */
    private static boolean envBool(String key, boolean def) {
        String raw = System.getenv(key);
        if (raw == null) {
            return def;
        }
        String s = raw.trim().toLowerCase();
        if (s.equals("0") || s.equals("false") || s.equals("no") || s.equals("off")) {
            return false;
        }
        if (s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on")) {
            return true;
        }
        return def;
    }

    /**
     * Return whether SSL certificate verification is enabled.
     *
     * @return {@code true} if verification should be enforced
     */
    public static boolean getSslVerify() {
        return envBool("JIUWENSWARM_SSL_VERIFY", true);
    }

    /**
     * Return the verify value for HTTP client calls.
     *
     * @return {@code true} if verification should be enforced
     */
    public static boolean getRequestsVerify() {
        return getSslVerify();
    }

    /**
     * Return an SSL context that skips certificate verification.
     *
     * <p>Use only when {@link #getSslVerify()} returns {@code false}.
     *
     * @return a permissive SSL context
     */
    public static SSLContext getInsecureSslContext() {
        try {
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(null, new TrustManager[]{new X509TrustManager() {
                @Override
                public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    // no-op
                }

                @Override
                public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    // no-op
                }

                @Override
                public X509Certificate[] getAcceptedIssuers() {
                    return new X509Certificate[0];
                }
            }}, new java.security.SecureRandom());
            return ctx;
        } catch (Exception e) {
            throw new RuntimeException("Failed to create insecure SSL context", e);
        }
    }
}
