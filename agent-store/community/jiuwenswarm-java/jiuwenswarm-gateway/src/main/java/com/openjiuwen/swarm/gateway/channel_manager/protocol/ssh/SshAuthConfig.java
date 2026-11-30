/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.util.Map;

/**
 * SSH Channel public-key authentication settings.
 *
 * <p>Mirrors Python's {@code SshAuthConfig} dataclass in
 * {@code channel_manager/protocol/ssh/ssh_connect.py}.
 *
 * @since 0.2.0
 */
public class SshAuthConfig {

    private boolean enabled = true;
    private boolean allowInsecureAuth = false;
    private double ephemeralKeyTtlSec = 300.0;
    private String ephemeralKeyType = "ssh-ed25519";
    private double cleanupIntervalSec = 60.0;

    public SshAuthConfig() {
    }

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public boolean isAllowInsecureAuth() { return allowInsecureAuth; }
    public void setAllowInsecureAuth(boolean allowInsecureAuth) { this.allowInsecureAuth = allowInsecureAuth; }
    public double getEphemeralKeyTtlSec() { return ephemeralKeyTtlSec; }
    public void setEphemeralKeyTtlSec(double ephemeralKeyTtlSec) { this.ephemeralKeyTtlSec = ephemeralKeyTtlSec; }
    public String getEphemeralKeyType() { return ephemeralKeyType; }
    public void setEphemeralKeyType(String ephemeralKeyType) { this.ephemeralKeyType = ephemeralKeyType; }
    public double getCleanupIntervalSec() { return cleanupIntervalSec; }
    public void setCleanupIntervalSec(double cleanupIntervalSec) { this.cleanupIntervalSec = cleanupIntervalSec; }

    /**
     * Build from raw config map.
     */
    public static SshAuthConfig fromDict(Map<String, Object> conf) {
        SshAuthConfig cfg = new SshAuthConfig();
        if (conf == null) {
            return cfg;
        }
        cfg.enabled = boolOr(conf.get("enabled"), true);
        cfg.allowInsecureAuth = boolOr(conf.get("allow_insecure_auth"), false);
        cfg.ephemeralKeyTtlSec = doubleOr(conf.get("ephemeral_key_ttl_sec"), 300.0);
        cfg.ephemeralKeyType = strOr(conf.get("ephemeral_key_type"), "ssh-ed25519");
        cfg.cleanupIntervalSec = doubleOr(conf.get("cleanup_interval_sec"), 60.0);
        return cfg;
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(String.valueOf(v));
    }

    private static double doubleOr(Object v, double def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String strOr(Object v, String def) {
        if (v == null || String.valueOf(v).strip().isEmpty()) return def;
        return String.valueOf(v);
    }
}
