package com.openjiuwen.swarm.extensions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.common.extensions.DefaultExtensionRegistry;
import com.openjiuwen.swarm.common.extensions.ExtensionConfig;
import com.openjiuwen.swarm.extensions.agentos.router.AgentOsExtensionProvider;
import com.openjiuwen.swarm.extensions.agentos.router.AgentOsRouterClient;
import com.openjiuwen.swarm.extensions.agentos.router.AgentOsRouterExtension;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongAgentApiException;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongAgentServerClientExtension;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongExtensionProvider;
import com.openjiuwen.swarm.extensions.yuanrong.YuanrongFrontendAgentClient;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

class ExtensionProviderContractTest {
    @Test
    void yuanrongProviderHonorsSelectionDefaultsAndTypedConfiguration() {
        YuanrongExtensionProvider provider = new YuanrongExtensionProvider();
        assertThat(provider.getType()).isEqualTo("yuanrong");
        assertThat(provider.createExtensions(registry(Map.of("gateway", Map.of(
                "agent_client", Map.of("type", "websocket")))))).isEmpty();

        Map<String, Object> clientConfig = Map.of(
                "type", " YUANRONG ",
                "frontend_endpoint", "http://127.0.0.1:8080",
                "function_version_urn", "urn:test",
                "concurrency", "3",
                "invoke_timeout_s", "12.5",
                "agent_timeout_s", 20,
                "agent_namespace", "namespace",
                "session_ttl_s", "30");
        YuanrongFrontendAgentClient direct = (YuanrongFrontendAgentClient) provider.create(clientConfig);
        direct.close();
        var extensions = provider.createExtensions(registry(Map.of("gateway", Map.of(
                "agent_client", clientConfig))));
        assertThat(extensions).singleElement().isInstanceOfSatisfying(YuanrongAgentServerClientExtension.class,
                extension -> {
                    assertThat(extension.getMetadata().getId()).isEqualTo("agent_client");
                    assertThat(extension.getClient()).isSameAs(extension.getYuanrongClient());
                    extension.shutdown().join();
                });

        assertThatThrownBy(() -> provider.create(Map.of("function_version_urn", "urn:test")))
                .hasMessageContaining("frontend_endpoint");
        assertThatThrownBy(() -> provider.create(Map.of("frontend_endpoint", "http://localhost")))
                .hasMessageContaining("function_version_urn");
    }

    @Test
    void agentOsProviderCreatesOnlyWhenSelectedAndOwnsRouterClient() {
        AgentOsExtensionProvider provider = new AgentOsExtensionProvider();
        assertThat(provider.getType()).isEqualTo("agentos_router");
        Map<String, Object> client = Map.of(
                "type", "agentos_router",
                "frontend_endpoint", "http://127.0.0.1:8080",
                "function_version_urn", "urn:test",
                "agentos", Map.of("registry", Map.of("endpoint", "")),
                "channels", Map.of());
        AgentOsRouterClient direct = (AgentOsRouterClient) provider.create(client);
        direct.close();

        assertThat(provider.createExtensions(registry(Map.of("gateway", Map.of(
                "agent_client", Map.of("type", "websocket")))))).isEmpty();
        Map<String, Object> root = Map.of("gateway", Map.of(
                "agent_client", Map.of("type", "agentos_router",
                        "frontend_endpoint", "http://127.0.0.1:8080",
                        "function_version_urn", "urn:test"),
                "agentos", Map.of("registry", Map.of("endpoint", ""))),
                "channels", Map.of());
        var extensions = provider.createExtensions(registry(root));
        assertThat(extensions).singleElement().isInstanceOfSatisfying(AgentOsRouterExtension.class,
                extension -> {
                    assertThat(extension.getMetadata().getId()).isEqualTo("agentos_router");
                    assertThat(extension.getClient()).isNotNull();
                    assertThat(extension.getThirdAgent()).isNotNull();
                    extension.shutdown().join();
                });
    }

    @Test
    void yuanrongApiExceptionPreservesStatusCodeAndCauseContracts() {
        YuanrongAgentApiException defaultError = new YuanrongAgentApiException("default");
        assertThat(defaultError.getHttpStatus()).isEqualTo(500);
        assertThat(defaultError.getErrorCode()).isEqualTo("INTERNAL_ERROR");
        YuanrongAgentApiException typed = new YuanrongAgentApiException("missing", 404, "NOT_FOUND");
        assertThat(typed.getHttpStatus()).isEqualTo(404);
        assertThat(typed.getErrorCode()).isEqualTo("NOT_FOUND");
        IllegalStateException cause = new IllegalStateException("cause");
        YuanrongAgentApiException wrapped = new YuanrongAgentApiException("wrapped", cause);
        assertThat(wrapped).hasCause(cause);
        assertThat(wrapped.getHttpStatus()).isEqualTo(500);
        assertThat(wrapped.getErrorCode()).isEqualTo("INTERNAL_ERROR");
    }

    private DefaultExtensionRegistry registry(Map<String, Object> config) {
        return new DefaultExtensionRegistry(new ExtensionConfig(config, LoggerFactory.getLogger(getClass())));
    }
}
