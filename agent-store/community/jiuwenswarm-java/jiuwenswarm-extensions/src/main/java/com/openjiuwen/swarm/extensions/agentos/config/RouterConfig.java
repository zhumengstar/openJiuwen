package com.openjiuwen.swarm.extensions.agentos.config;

import com.openjiuwen.swarm.extensions.agentos.registry.RegistryConfig;
import java.util.List;

/** Fully normalized AgentOS router configuration. */
public record RouterConfig(String frontendEndpoint, String functionVersionUrn, int concurrency,
        double invokeTimeoutSeconds, RegistryConfig registry, String agentNamespace, double agentTimeoutSeconds,
        double creatingTimeoutSeconds, List<String> agentKeyFields, String workspaceRoot,
        double sandboxIdleTimeoutSeconds, double sandboxIdleCheckIntervalSeconds, YuanrongSshSettings ssh,
        SshChannelEndpoint sshChannel, String authServiceUrl, double timeoutSeconds, boolean authEnabled) {
}
