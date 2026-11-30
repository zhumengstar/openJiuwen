package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class RemoteMemberLifecycleManagerTest {
    @Test
    void retriesBootstrapThenSupportsLeaseDisconnectReconnectAndReplacement() throws Exception {
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        AtomicInteger attempts = new AtomicInteger();
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try (RemoteMemberLifecycleManager manager = new RemoteMemberLifecycleManager(registry,
                entry -> CompletableFuture.completedFuture(true), Duration.ofHours(1),
                Duration.ofMillis(1), 2, scheduler)) {
            CompletableFuture<RemoteMemberLifecycleManager.Snapshot> bootstrap = manager.bootstrap("remote", name -> {
                if (attempts.getAndIncrement() == 0) {
                    return CompletableFuture.failedFuture(new IllegalStateException("temporarily unavailable"));
                }
                return CompletableFuture.completedFuture(
                        new RemoteMemberLifecycleManager.Registration(card("v1"), 30, true));
            });

            assertThat(bootstrap.get(1, TimeUnit.SECONDS).status())
                    .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
            try (RemoteMemberLifecycleManager.Lease lease = manager.acquire("remote")) {
                assertThat(lease.generation()).isPositive();
                assertThat(manager.snapshot("remote").orElseThrow().activeLeases()).isEqualTo(1);
            }
            assertThat(manager.disconnect("remote")).isTrue();
            assertThat(manager.reconnect("remote").get(1, TimeUnit.SECONDS).status())
                    .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
            long generation = manager.snapshot("remote").orElseThrow().generation();
            assertThat(manager.replace("remote", card("v2"), 40, false).generation()).isGreaterThan(generation);
        }
    }

    @Test
    void sharesConcurrentBootstrapAndReconnectsAfterHeartbeatFailure() throws Exception {
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        CompletableFuture<RemoteMemberLifecycleManager.Registration> pending = new CompletableFuture<>();
        AtomicInteger bootstrapAttempts = new AtomicInteger();
        AtomicInteger probes = new AtomicInteger();
        try (RemoteMemberLifecycleManager manager = new RemoteMemberLifecycleManager(registry,
                entry -> CompletableFuture.completedFuture(probes.getAndIncrement() > 0),
                Duration.ofMillis(5), Duration.ofMillis(5), 2, scheduler)) {
            RemoteMemberLifecycleManager.Bootstrapper bootstrapper = name -> {
                int attempt = bootstrapAttempts.incrementAndGet();
                return attempt == 1 ? pending : CompletableFuture.completedFuture(
                        new RemoteMemberLifecycleManager.Registration(card("v" + attempt), 30, true));
            };
            CompletableFuture<RemoteMemberLifecycleManager.Snapshot> first =
                    manager.bootstrap("remote", bootstrapper);
            assertThat(manager.bootstrap("remote", bootstrapper)).isSameAs(first);
            pending.complete(new RemoteMemberLifecycleManager.Registration(card("v1"), 30, true));
            assertThat(first.get(1, TimeUnit.SECONDS).status())
                    .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);

            await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> {
                assertThat(bootstrapAttempts).hasValueGreaterThanOrEqualTo(2);
                assertThat(manager.snapshot("remote").orElseThrow().status())
                        .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
            });
        }
    }

    @Test
    void staleLeaseCannotStartOrDisconnectReplacementGeneration() {
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("remote", card("v1"), 30, true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        try (RemoteMemberLifecycleManager manager = new RemoteMemberLifecycleManager(registry,
                entry -> CompletableFuture.completedFuture(true), Duration.ofHours(1),
                Duration.ofMillis(1), 1, scheduler)) {
            manager.observe("remote");
            RemoteMemberLifecycleManager.Lease stale = manager.acquire("remote");
            long firstGeneration = stale.generation();
            try (stale) {
                RemoteMemberLifecycleManager.Snapshot replacement = manager.replace(
                        "remote", card("v2"), 30, true);
                assertThat(replacement.generation()).isGreaterThan(firstGeneration);
                assertThatThrownBy(() -> stale.start(() -> "must-not-start"))
                        .isInstanceOf(RemoteMemberLifecycleManager.RemoteLifecycleException.class)
                        .extracting(error -> ((RemoteMemberLifecycleManager.RemoteLifecycleException) error).code())
                        .isEqualTo("REMOTE_GENERATION_REPLACED");

                manager.reportFailure(stale, new IllegalStateException("old endpoint failed"));
                assertThat(manager.snapshot("remote").orElseThrow().status())
                        .isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
            }
        }
    }

    @Test
    void lateHeartbeatFailureCannotDisconnectReplacementGeneration() {
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("remote", card("v1"), 30, true);
        var scheduler = Executors.newSingleThreadScheduledExecutor();
        CompletableFuture<Boolean> staleProbe = new CompletableFuture<>();
        AtomicInteger probes = new AtomicInteger();
        try (RemoteMemberLifecycleManager manager = new RemoteMemberLifecycleManager(registry,
                entry -> probes.getAndIncrement() == 0 ? staleProbe : CompletableFuture.completedFuture(true),
                Duration.ofMillis(5), Duration.ofMillis(5), 1, scheduler)) {
            manager.observe("remote");
            await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> assertThat(probes).hasValueGreaterThan(0));

            RemoteMemberLifecycleManager.Snapshot replacement = manager.replace("remote", card("v2"), 30, true);
            staleProbe.complete(false);

            await().atMost(Duration.ofSeconds(1)).untilAsserted(() -> {
                RemoteMemberLifecycleManager.Snapshot current = manager.snapshot("remote").orElseThrow();
                assertThat(current.status()).isEqualTo(RemoteMemberLifecycleManager.Status.CONNECTED);
                assertThat(current.generation()).isEqualTo(replacement.generation());
            });
        }
    }

    private static AgentCard card(String version) {
        String endpoint = "http://127.0.0.1:12345/a2a";
        return AgentCard.builder().name("remote").description("remote").version(version)
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Collections.emptyMap()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", endpoint, null, "1.0"))).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }
}
