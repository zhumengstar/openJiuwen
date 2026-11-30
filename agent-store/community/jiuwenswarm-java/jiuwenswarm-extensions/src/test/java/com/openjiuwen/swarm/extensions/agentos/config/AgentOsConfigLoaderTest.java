package com.openjiuwen.swarm.extensions.agentos.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AgentOsConfigLoaderTest {
    @Test
    void loadsPythonCompatibleSettingsAndEnvironmentOverride() {
        Map<String, Object> config = Map.of(
                "gateway", Map.of(
                        "agent_client", Map.of("type", "AGENTOS_ROUTER",
                                "frontend_endpoint", "http://127.0.0.1:8080",
                                "function_version_urn", "urn:test", "concurrency", "3",
                                "invoke_timeout_s", 12, "agent_timeout_s", 30,
                                "agent_namespace", " ns "),
                        "agentos", Map.of("creating_timeout_seconds", 4,
                                "agent_key_fields", "user_id+agent_type+session_id",
                                "workspace_root", "/work", "sandbox_idle_timeout_seconds", 0,
                                "sandbox_idle_check_interval_seconds", 0,
                                "auth_enabled", "yes", "auth_service_url", "http://auth", "timeout", 8,
                                "registry", Map.of("endpoint", "http://registry/", "request_timeout_s", 2,
                                        "node", "node-a"),
                                "ssh", Map.of("port", "2223", "user_template", "u:{instance}:{user_id}",
                                        "connect_timeout_s", 5, "client_keys_dir", "/keys/{user_id}",
                                        "known_hosts", "/keys/known_hosts", "host_fingerprint", "SHA256:x",
                                        "allow_insecure_host_key", "no", "retry_count", 4,
                                        "retry_interval_s", .5))),
                "channels", Map.of("ssh", Map.of("enabled", "true", "listen_host", "127.0.0.1",
                        "listen_port", "2200")));

        assertThat(AgentOsConfigLoader.isSelected(config)).isTrue();
        RouterConfig loaded = AgentOsConfigLoader.load(config,
                Map.of(AgentOsConfigLoader.IDLE_TIMEOUT_ENV, "15"));
        assertThat(loaded.frontendEndpoint()).isEqualTo("http://127.0.0.1:8080");
        assertThat(loaded.concurrency()).isEqualTo(3);
        assertThat(loaded.agentNamespace()).isEqualTo("ns");
        assertThat(loaded.agentKeyFields()).containsExactly("user_id", "agent_type", "session_id");
        assertThat(loaded.sandboxIdleTimeoutSeconds()).isEqualTo(15);
        assertThat(loaded.sandboxIdleCheckIntervalSeconds()).isZero();
        assertThat(loaded.registry().node()).isEqualTo("node-a");
        assertThat(loaded.ssh()).satisfies(ssh -> {
            assertThat(ssh.port()).isEqualTo(2223);
            assertThat(ssh.retryCount()).isEqualTo(4);
            assertThat(ssh.allowInsecureHostKey()).isFalse();
        });
        assertThat(loaded.sshChannel()).isEqualTo(new SshChannelEndpoint("127.0.0.1", 2200));
        assertThat(loaded.authEnabled()).isTrue();
    }

    @Test
    void appliesDefaultsAndRejectsMissingRequiredClientValues() {
        Map<String, Object> minimal = Map.of("gateway", Map.of("agent_client", Map.of(
                "frontend_endpoint", "http://localhost", "function_version_urn", "urn:test")));
        assertThat(AgentOsConfigLoader.isSelected(minimal)).isFalse();
        RouterConfig loaded = AgentOsConfigLoader.load(minimal, Map.of());
        assertThat(loaded.concurrency()).isOne();
        assertThat(loaded.agentKeyFields()).isEqualTo(List.of("user_id", "agent_type"));
        assertThat(loaded.ssh()).isEqualTo(YuanrongSshSettings.DEFAULT);
        assertThat(loaded.sshChannel()).isNull();
        assertThat(loaded.sandboxIdleTimeoutSeconds()).isEqualTo(600);

        assertThatThrownBy(() -> AgentOsConfigLoader.load(Map.of(), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("frontend_endpoint");
        assertThatThrownBy(() -> AgentOsConfigLoader.load(minimal,
                Map.of(AgentOsConfigLoader.IDLE_TIMEOUT_ENV, "not-a-number")))
                .isInstanceOf(NumberFormatException.class);
    }
}
