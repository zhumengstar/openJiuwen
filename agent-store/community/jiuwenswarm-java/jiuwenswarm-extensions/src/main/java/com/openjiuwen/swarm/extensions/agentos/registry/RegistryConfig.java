package com.openjiuwen.swarm.extensions.agentos.registry;

/** Gateway-to-AgentOS-registry connection settings. Empty endpoint enables local-only mode. */
public record RegistryConfig(String endpoint, double requestTimeoutSeconds, String node) {
    public RegistryConfig {
        endpoint = endpoint == null ? "" : endpoint.strip();
        node = node == null ? "" : node.strip();
    }
}
