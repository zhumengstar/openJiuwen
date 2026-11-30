package com.openjiuwen.swarm.server.config;

import static org.assertj.core.api.Assertions.assertThat;
import com.openjiuwen.service.adapters.agentcore.external.AgentCoreExternalProperties;
import com.openjiuwen.swarm.common.extensions.ExtensionManager;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.common.extensions.ExtensionMetadata;
import com.openjiuwen.swarm.common.McpConfig;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.context.SmartLifecycle;

class ExtensionRuntimeConfigurationTest {
    @Test
    void ownsAgentServerExtensionHooksAndShutdownOrdering() {
        List<String> events = new ArrayList<>();
        ExtensionManager manager = new ExtensionManager() {
            @Override public CompletableFuture<Void> loadAllExtensions() {
                events.add("load"); return CompletableFuture.completedFuture(null);
            }
            @Override public CompletableFuture<Void> shutdownAllExtensions() {
                events.add("shutdown"); return CompletableFuture.completedFuture(null);
            }
            @Override public List<ExtensionMetadata> listExtensions() { return List.of(); }
        };
        DefaultExtensionRegistry registry = new DefaultExtensionRegistry(new ExtensionConfig(
                Map.of(), org.slf4j.LoggerFactory.getLogger(getClass())));
        registry.registerHook(com.openjiuwen.swarm.common.extensions.AgentServerHookEvents.AGENT_SERVER_STARTED,
                ignored -> record(events, "started"), 0);
        registry.registerHook(com.openjiuwen.swarm.common.extensions.AgentServerHookEvents.AGENT_SERVER_STOPPED,
                ignored -> record(events, "stopped"), 0);
        ExtensionRuntimeConfiguration configuration = new ExtensionRuntimeConfiguration();
        SmartLifecycle lifecycle = configuration.extensionRuntimeLifecycle(manager, registry);

        assertThat(lifecycle.isRunning()).isFalse();
        assertThat(lifecycle.getPhase()).isEqualTo(Integer.MIN_VALUE + 100);
        lifecycle.start();
        assertThat(lifecycle.isRunning()).isTrue();
        lifecycle.stop();
        lifecycle.stop();

        assertThat(events).containsExactly("load", "started", "stopped", "shutdown");
        assertThat(configuration.extensionManager(configuration.extensionRegistry())).isNotNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void filtersInvalidMcpServersAndCopiesValidIdentity() throws Exception {
        Method method = SwarmAgentConfiguration.class.getDeclaredMethod(
                "collectMcpServers", AgentCoreExternalProperties.class);
        method.setAccessible(true);
        assertThat((List<Object>) method.invoke(null, new Object[] {null})).isEmpty();

        AgentCoreExternalProperties properties = new AgentCoreExternalProperties();
        assertThat((List<Object>) method.invoke(null, properties)).isEmpty();
        AgentCoreExternalProperties.McpPolicy policy = new AgentCoreExternalProperties.McpPolicy();
        properties.setMcp(policy);
        policy.setServers(List.of());
        assertThat((List<Object>) method.invoke(null, properties)).isEmpty();

        AgentCoreExternalProperties.McpServer blank = new AgentCoreExternalProperties.McpServer();
        blank.setServerName(" ");
        AgentCoreExternalProperties.McpServer valid = new AgentCoreExternalProperties.McpServer();
        valid.setServerId("server-id");
        valid.setServerName("filesystem");
        valid.setServerPath("stdio://filesystem");
        valid.setClientType("stdio");
        valid.setParams(Map.of("command", "node", "args", List.of("server.js")));
        valid.setTimeoutMs(2500);
        AgentCoreExternalProperties.McpServer noId = new AgentCoreExternalProperties.McpServer();
        noId.setServerName("search");
        policy.setServers(List.of(blank, valid, noId));

        List<com.openjiuwen.core.foundation.tool.mcp.McpServerConfig> result =
                (List<com.openjiuwen.core.foundation.tool.mcp.McpServerConfig>) method.invoke(null, properties);
        assertThat(result).hasSize(2);
        assertThat(result.get(0).getServerId()).isEqualTo("server-id");
        assertThat(result.get(0).getServerPath()).isEqualTo("stdio://filesystem");
        assertThat(result.get(0).getClientType()).isEqualTo("stdio");
        assertThat(result.get(0).getParams()).containsEntry("command", "node");
        assertThat(result.get(0).getCallTimeoutSeconds()).isEqualTo(2.5D);
        assertThat(result).extracting(com.openjiuwen.core.foundation.tool.mcp.McpServerConfig::getServerName)
                .containsExactly("filesystem", "search");
    }

    @Test
    void convertsPersistedMcpTransportParametersAndAuthHeaders() {
        McpConfig.McpServerConfig source = new McpConfig.McpServerConfig(
                "search", "streamable-http", "mcp-search", "https://mcp.example.test/rpc",
                Map.of("timeout_s", 7), Map.of("Authorization", "Bearer secret"));

        com.openjiuwen.core.foundation.tool.mcp.McpServerConfig converted =
                SwarmAgentConfiguration.toAgentCoreMcp(source);

        assertThat(converted.getServerId()).isEqualTo("mcp-search");
        assertThat(converted.getServerName()).isEqualTo("search");
        assertThat(converted.getClientType()).isEqualTo("streamable-http");
        assertThat(converted.getServerPath()).isEqualTo("https://mcp.example.test/rpc");
        assertThat(converted.getAuthHeaders()).containsEntry("Authorization", "Bearer secret");
        assertThat(converted.getConnectTimeoutSeconds()).isEqualTo(7.0D);
        assertThat(converted.getCallTimeoutSeconds()).isEqualTo(7.0D);
    }

    private static CompletableFuture<Void> record(List<String> events, String event) {
        events.add(event);
        return CompletableFuture.completedFuture(null);
    }
}
