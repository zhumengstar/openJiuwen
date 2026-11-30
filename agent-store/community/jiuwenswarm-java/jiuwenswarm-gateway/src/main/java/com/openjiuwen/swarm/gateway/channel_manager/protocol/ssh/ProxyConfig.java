/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.protocol.ssh;

import java.nio.file.Path;
import java.util.Map;

import com.openjiuwen.swarm.common.Paths;

/**
 * Configuration for the SSH server channel.
 *
 * <p>Mirrors Python's {@code ProxyConfig} dataclass in
 * {@code channel_manager/protocol/ssh/config.py}.
 *
 * @since 0.2.0
 */
public class ProxyConfig {

    private String listenHost;
    private int listenPort;
    private String hostKeyPath;

    public ProxyConfig() {
        this("0.0.0.0", 2222, "");
    }

    public ProxyConfig(String listenHost, int listenPort, String hostKeyPath) {
        this.listenHost = listenHost;
        this.listenPort = listenPort;
        if (hostKeyPath != null && !hostKeyPath.isEmpty()) {
            this.hostKeyPath = Path.of(hostKeyPath).toAbsolutePath().toString();
        } else {
            this.hostKeyPath = Paths.getUserWorkspaceDir().resolve("ssh")
                    .resolve("ssh_host_ed25519").toString();
        }
    }

    public String getListenHost() { return listenHost; }
    public void setListenHost(String listenHost) { this.listenHost = listenHost; }
    public int getListenPort() { return listenPort; }
    public void setListenPort(int listenPort) { this.listenPort = listenPort; }
    public String getHostKeyPath() { return hostKeyPath; }
    public void setHostKeyPath(String hostKeyPath) { this.hostKeyPath = hostKeyPath; }

    /**
     * Build proxy runtime config from channels.ssh YAML block.
     *
     * @param raw raw config map
     * @return proxy config
     */
    public static ProxyConfig fromDict(Map<String, Object> raw) {
        if (raw == null) {
            return new ProxyConfig();
        }
        String host = strOr(raw.get("listen_host"), "0.0.0.0");
        int port = intOr(raw.get("listen_port"), 2222);
        String keyPath = strOr(raw.get("host_key_path"), "");
        return new ProxyConfig(host, port, keyPath);
    }

    private static String strOr(Object v, String def) {
        return v == null ? def : String.valueOf(v);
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
}
