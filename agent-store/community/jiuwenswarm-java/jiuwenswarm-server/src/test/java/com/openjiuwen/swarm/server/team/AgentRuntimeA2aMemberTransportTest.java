package com.openjiuwen.swarm.server.team;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCall;
import com.openjiuwen.service.app.controller.a2a.client.RemoteCallOutcome;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.a2aproject.sdk.spec.TaskState;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

class AgentRuntimeA2aMemberTransportTest {
    @Test
    void mapsRuntimeCallAndPropagatesIdentityWithoutSecrets() throws Exception {
        CapturingCaller caller = new CapturingCaller();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("remote", card(List.of(new AgentSkill("research", "Research", "", List.of("web"),
                List.of(), List.of("text"), List.of("text"), List.of()))));
        AgentRuntimeA2aMemberTransport transport = new AgentRuntimeA2aMemberTransport(caller, registry);
        TeamMemberTransport.Request request = request(Set.of("research"), Map.of(
                "authorization", "must-not-leak", "trace", "safe"));

        CompletableFuture<TeamMemberTransport.Outcome> result = transport.invoke(request, event -> { });
        caller.future.complete(new RemoteCallOutcome("remote-task", TaskState.TASK_STATE_COMPLETED,
                "COMPLETED", "answer", null));

        assertThat(result.get(1, TimeUnit.SECONDS).result()).isEqualTo("answer");
        assertThat(caller.call.agentName()).isEqualTo("remote");
        assertThat(caller.call.metadata()).containsEntry("session_id", "session-1")
                .containsEntry("tenant_id", "tenant-1").containsEntry("member_id", "member-1")
                .containsEntry("trace", "safe").doesNotContainKey("authorization");
    }

    @Test
    void rejectsCapabilityMismatchBeforeNetworkInvocation() {
        CapturingCaller caller = new CapturingCaller();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("remote", card(List.of()));
        AgentRuntimeA2aMemberTransport transport = new AgentRuntimeA2aMemberTransport(caller, registry);

        CompletableFuture<TeamMemberTransport.Outcome> result = transport.invoke(
                request(Set.of("research"), Map.of()), event -> { });

        assertThat(result).isCompletedExceptionally();
        assertThat(caller.call).isNull();
    }

    @Test
    void cancellationPropagatesToRuntimeFuture() {
        CapturingCaller caller = new CapturingCaller();
        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        registry.register("remote", card(List.of()));
        AgentRuntimeA2aMemberTransport transport = new AgentRuntimeA2aMemberTransport(caller, registry);

        CompletableFuture<TeamMemberTransport.Outcome> result = transport.invoke(request(Set.of(), Map.of()),
                event -> { });
        result.cancel(true);

        assertThat(caller.future).isCancelled();
    }

    private static TeamMemberTransport.Request request(Set<String> capabilities, Map<String, Object> metadata) {
        return new TeamMemberTransport.Request("session-1", "tenant-1", "team-1", "parent-1", "member-1",
                "request-1", "stream-1", "work", "remote", "context-1", "", capabilities,
                new TeamPermissionScope(Set.of("read"), Set.of(), Set.of(), Set.of(), Set.of(), Set.of(), Set.of()),
                metadata);
    }

    private static AgentCard card(List<AgentSkill> skills) {
        String endpoint = "http://127.0.0.1:12345/a2a";
        return AgentCard.builder().name("remote").description("remote").version("1.0")
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(skills)
                .securitySchemes(Collections.emptyMap()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", endpoint, null, "1.0"))).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    private static final class CapturingCaller implements RemoteAgentCaller {
        private final CompletableFuture<RemoteCallOutcome> future = new CompletableFuture<>();
        private RemoteCall call;

        @Override
        public CompletableFuture<RemoteCallOutcome> callOutcome(RemoteCall call, EventObserver eventObserver) {
            this.call = call;
            return future;
        }
    }
}
