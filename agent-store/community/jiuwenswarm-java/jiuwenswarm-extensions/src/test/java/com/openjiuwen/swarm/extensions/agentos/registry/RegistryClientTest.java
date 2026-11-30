package com.openjiuwen.swarm.extensions.agentos.registry;

import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;
import com.openjiuwen.swarm.extensions.agentos.model.AgentStatus;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RegistryClientTest {
    @Test
    void generatesStableServiceIdAndKind() {
        assertThat(RegistryClient.instanceServiceId("alice", "tool")).startsWith("generic_").hasSize(16);
        assertThat(RegistryClient.instanceServiceId("alice", "tool"))
                .isEqualTo(RegistryClient.instanceServiceId("alice", "tool"));
        assertThat(RegistryClient.resolveInstanceKind("jiuwenswarm")).isEqualTo("九问");
        assertThat(RegistryClient.resolveInstanceKind("external-cli")).isEqualTo("三方");
    }

    @Test
    void usesLocalStubWhenEndpointIsEmpty() {
        try (RegistryClient client = new RegistryClient(new RegistryConfig("", 10, ""))) {
            assertThat(client.listImages(null, null).join())
                    .extracting(ImageEntry::framework)
                    .containsExactly("jiuwenswarm");
        }
    }

    @Test
    void localStubImplementsTheCompleteRegistryContract() {
        try (RegistryClient client = new RegistryClient(new RegistryConfig("", 10, "node-a"))) {
            assertThat(client.isEnabled()).isFalse();
            assertThat(client.getEndpoint()).isEmpty();
            assertThat(client.getNode()).isEqualTo("node-a");
            assertThat(client.getLaunchSpec(" custom ", " 1.0 ").join())
                    .satisfies(spec -> {
                        assertThat(spec.framework()).isEqualTo("custom");
                        assertThat(spec.frameworkVersion()).isEqualTo("1.0");
                    });
            assertThat(client.getLaunchSpec("custom", "").join().frameworkVersion()).isEqualTo("default");

            InstanceRecord registered = client.registerInstance("service-1", RegistryClient.KIND_THIRD_PARTY,
                    "custom", "1", "node-a", "127.0.0.1", "alice").join();
            assertThat(registered.serviceId()).isEqualTo("service-1");
            assertThat(registered.status()).isEqualTo("运行");
            assertThat(client.updateInstance("service-1", "node-b", null).join().node()).isEqualTo("node-b");
            assertThat(client.unregisterInstance("service-1").join()).containsEntry("deleted", true);
            assertThat(client.reportNodeHeartbeat(null, Map.of("load", 1)).join())
                    .satisfies(result -> {
                        assertThat(result.node()).isEqualTo("node-a");
                        assertThat(result.state()).isEqualTo("healthy");
                        assertThat(result.ttlSeconds()).isEqualTo(90);
                    });

            var image = client.getImageInfo("custom").join();
            assertThat(image.imageUri()).isEqualTo("local/stub/custom:latest");
            assertThat(image.metadata()).containsEntry("agent_type", "custom");
            assertThat(client.listUserImages("alice").join())
                    .singleElement().satisfies(item -> assertThat(item.metadata())
                            .containsEntry("user_id", "alice")
                            .containsEntry("source", "local_stub"));

            AgentInfo agent = new AgentInfo("alice", "custom");
            agent.setSandboxId("sandbox-1");
            agent.setStatus(AgentStatus.READY);
            agent.setMetadata(Map.of("framework_version", "1", "node", "node-a",
                    "image_info", Map.of("framework_version", "2"),
                    "sandbox", Map.of("address", "10.0.0.1")));
            client.registerAgent(agent).join();
            client.unregisterAgent(agent.getAgentId(), null, null).join();
            client.reportHeartbeat(agent.getAgentId()).join();
        }
    }

    @Test
    void validatesRegistryInputsAndDtoCoercions() {
        try (RegistryClient client = new RegistryClient(new RegistryConfig("", 10, ""))) {
            assertThatThrownBy(() -> client.getLaunchSpec(" ", null))
                    .isInstanceOf(RegistryValidationException.class);
            assertThatThrownBy(() -> client.registerInstance("", "", "", "", "", "", "").join())
                    .hasCauseInstanceOf(RegistryValidationException.class);
            assertThatThrownBy(() -> client.updateInstance("", null, null).join())
                    .hasCauseInstanceOf(RegistryValidationException.class);
            assertThatThrownBy(() -> client.updateInstance("service", null, null).join())
                    .hasCauseInstanceOf(RegistryValidationException.class);
            assertThatThrownBy(() -> client.unregisterInstance(" ").join())
                    .hasCauseInstanceOf(RegistryValidationException.class);
            assertThatThrownBy(() -> client.reportNodeHeartbeat(null, null).join())
                    .hasCauseInstanceOf(RegistryValidationException.class);
        }

        ImageEntry entry = ImageEntry.fromMap(Map.of(
                "framework", "x", "is_default", true, "cpu", "100", "memory", "bad",
                "ports", List.of("tcp:22"), "mounts", List.of(Map.of("source", "/tmp")),
                "env", Map.of(1, "one")));
        assertThat(entry.defaultImage()).isTrue();
        assertThat(entry.cpu()).isEqualTo(100);
        assertThat(entry.memory()).isNull();
        assertThat(entry.mounts()).hasSize(1);
        assertThat(entry.env()).containsEntry("1", "one");

        assertThat(LaunchSpec.fromMap(Map.of("runtime_spec", Map.of(1, "value"))).runtimeSpec())
                .containsEntry("1", "value");
        assertThat(InstanceRecord.fromMap(null).serviceId()).isEmpty();
        assertThat(HeartbeatResult.fromMap(Map.of("ttl_seconds", "invalid", "expires_at", "1.5")))
                .satisfies(result -> {
                    assertThat(result.ttlSeconds()).isNull();
                    assertThat(result.expiresAt()).isEqualTo(1.5);
                });
        RegistryException error = new RegistryException("failure", 503, Map.of("detail", "down"));
        assertThat(error.getStatusCode()).isEqualTo(503);
        assertThat(error.getPayload()).containsEntry("detail", "down");
    }
}
