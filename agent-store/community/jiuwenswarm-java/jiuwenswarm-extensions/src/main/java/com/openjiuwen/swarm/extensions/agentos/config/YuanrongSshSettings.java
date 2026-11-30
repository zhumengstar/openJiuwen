package com.openjiuwen.swarm.extensions.agentos.config;

/** Southbound SSH settings for a YuanRong instance. */
public record YuanrongSshSettings(int port, String userTemplate, double connectTimeoutSeconds,
        String clientKeysDirectory, String knownHostsPath, String hostFingerprint,
        boolean allowInsecureHostKey, int retryCount, double retryIntervalSeconds) {
    public YuanrongSshSettings(int port, String userTemplate, double connectTimeoutSeconds,
            String clientKeysDirectory) {
        this(port, userTemplate, connectTimeoutSeconds, clientKeysDirectory,
                "", "", false, 3, 1.0);
    }
    public static final YuanrongSshSettings DEFAULT =
            new YuanrongSshSettings(2222, "yr:instance:{instance}", 30.0, "/root/.ssh");
}
