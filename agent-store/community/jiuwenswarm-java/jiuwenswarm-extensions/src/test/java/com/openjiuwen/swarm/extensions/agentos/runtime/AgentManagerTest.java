package com.openjiuwen.swarm.extensions.agentos.runtime;

import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AgentManagerTest {
    @Test
    void coalescesConcurrentCreationAndAcquiresEachCaller() {
        AgentManager manager = new AgentManager(2, List.of("user_id", "agent_type"));
        CompletableFuture<AgentInfo> creation = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();

        var first = manager.getOrCreateAgent("u", "tool", Map.of(), info -> {
            calls.incrementAndGet();
            return creation;
        }, null, Map.of(), true);
        var second = manager.getOrCreateAgent("u", "tool", Map.of(), info -> {
            calls.incrementAndGet();
            return CompletableFuture.completedFuture(info);
        }, null, Map.of(), true);
        AgentInfo created = new AgentInfo("u", "tool");
        created.setSandboxId("sandbox-1");
        creation.complete(created);

        assertThat(first.join().getInfo().getSandboxId()).isEqualTo("sandbox-1");
        assertThat(second.join().getInfo().getSandboxId()).isEqualTo("sandbox-1");
        assertThat(calls).hasValue(1);
        assertThat(manager.getAgent("u", "tool", Map.of(), false).orElseThrow().getTaskCount()).isEqualTo(2);
    }

    @Test
    void validatesConfiguredCompositeKey() {
        assertThat(AgentManager.normalizeKeyFields("user_id+agent_type+session_id"))
                .containsExactly("user_id", "agent_type", "session_id");
    }

    @Test
    void tracksTuiConnectionsAndOnlyRemovesUnusedRuntimesAfterLastDisconnect() {
        AgentManager manager = new AgentManager(2, List.of("user_id", "agent_type"));
        manager.getOrCreateAgent("u", "tool", Map.of(), info -> {
            info.setSandboxId("sandbox");
            return CompletableFuture.completedFuture(info);
        }, null, Map.of(), false).join();
        manager.incrementUserConnections("u");
        manager.incrementUserConnections("u");

        assertThat(manager.decrementUserConnections("u")).isEqualTo(1);
        assertThat(manager.popUserAgentsIfUnused("u")).isEmpty();
        assertThat(manager.decrementUserConnections("u")).isZero();
        assertThat(manager.popUserAgentsIfUnused("u")).hasSize(1);
    }
}
