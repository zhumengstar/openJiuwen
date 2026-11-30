/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * SSH server channel configuration.
 *
 * <p>Mirrors Python's {@code SshChannelConfig} dataclass in
 * {@code channel_manager/protocol/ssh/ssh_connect.py}.
 *
 * @since 0.2.0
 */
public class SshChannelConfig {

    private boolean enabled = false;
    private String listenHost = "0.0.0.0";
    private int listenPort = 2222;
    private String hostKeyPath = "";
    private double relayTimeoutSec = 3600.0;
    private SshAuthConfig auth = new SshAuthConfig();

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getListenHost() { return listenHost; }
    public void setListenHost(String listenHost) { this.listenHost = listenHost; }
    public int getListenPort() { return listenPort; }
    public void setListenPort(int listenPort) { this.listenPort = listenPort; }
    public String getHostKeyPath() { return hostKeyPath; }
    public void setHostKeyPath(String hostKeyPath) { this.hostKeyPath = hostKeyPath; }
    public double getRelayTimeoutSec() { return relayTimeoutSec; }
    public void setRelayTimeoutSec(double relayTimeoutSec) { this.relayTimeoutSec = relayTimeoutSec; }
    public SshAuthConfig getAuth() { return auth; }
    public void setAuth(SshAuthConfig auth) { this.auth = auth; }

    /**
     * Convert to {@link ProxyConfig}.
     */
    public ProxyConfig toProxyConfig() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("listen_host", listenHost);
        raw.put("listen_port", listenPort);
        raw.put("host_key_path", hostKeyPath);
        return ProxyConfig.fromDict(raw);
    }

    /**
     * Build from raw config map.
     */
    public static SshChannelConfig fromDict(Map<String, Object> conf) {
        SshChannelConfig cfg = new SshChannelConfig();
        if (conf == null) {
            return cfg;
        }
        cfg.enabled = boolOr(conf.get("enabled"), false);
        cfg.listenHost = strOr(conf.get("listen_host"), "0.0.0.0");
        cfg.listenPort = intOr(conf.get("listen_port"), 2222);
        cfg.hostKeyPath = strOr(conf.get("host_key_path"), "");
        cfg.relayTimeoutSec = doubleOr(conf.get("relay_timeout_sec"), 3600.0);
        Object authRaw = conf.get("auth");
        cfg.auth = SshAuthConfig.fromDict(authRaw instanceof Map ? (Map<String, Object>) authRaw : null);
        return cfg;
    }

    private static boolean boolOr(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean b) return b;
        return Boolean.parseBoolean(String.valueOf(v));
    }

    private static String strOr(Object v, String def) {
        if (v == null || String.valueOf(v).strip().isEmpty()) return def;
        return String.valueOf(v);
    }

    private static int intOr(Object v, int def) {
        if (v == null) return def;
        if (v instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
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
}
