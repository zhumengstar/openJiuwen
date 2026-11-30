/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.IntentRouter;
import com.moaagent.agent.routing.IntentRoutingRail;
import com.moaagent.agent.routing.policy.RequestRoutingPolicy;
import com.moaagent.agent.support.Json;
import com.moaagent.runtime.customrest.MoaCustomRestAdapter;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.workspace.Workspace;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.app.controller.a2a.ChunkMapper;
import com.openjiuwen.service.app.custom.rest.CustomRestProtocolAdapter;
import com.openjiuwen.service.spec.dto.QueryChunk;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.DataPart;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** Verifies the framework REPLY contract through real ReAct/TaskLoop output normalization. */
@Timeout(30)
class RequestRoutingReplyIT {
    @TempDir
    Path workspace;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void policyReplyPreservesBodyAndMetadataWithoutModelCall(boolean streaming) throws Exception {
        verifyPolicyReply(streaming, "查询处理状态", "当前请求已处理。", true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void declinedServiceLeadOutReachesClientWithoutModelCall(boolean streaming) throws Exception {
        verifyPolicyReply(streaming, "不用了", "好的，本次不办理推荐服务。", false);
    }

    private void verifyPolicyReply(boolean streaming, String query, String reply, boolean contextEnabled)
            throws Exception {
        String receipt = "reply-test-receipt";
        Map<String, Object> metadata = contextEnabled ? Map.of("policyReceipt", Map.of("id", receipt)) : Map.of();
        var observedQuery = new AtomicReference<String>();
        var observedMetadata = new AtomicReference<Map<String, Object>>();
        RequestRoutingPolicy policy = (request, analysis) -> {
            assertThat(request.query()).isEqualTo(query);
            observedQuery.set(com.moaagent.agent.support.RequestContextAccessor.latestUserQuery(request.session()));
            observedMetadata.set(com.moaagent.agent.support.RequestContextAccessor.metadata(request.session()));
            return IntentRouter.Decision.reply(reply, metadata, "test_policy_reply");
        };
        var pack = new CandidatePack(List.of());
        try (var router = createRouter(policy, pack)) {
            var discovery = CapabilityDiscovery.catalog(pack);
            var engine = new ExecutionEngine(new ExecutionResources(workspace));
            var planning = new StagePlanningRail(pack, discovery, engine);
            var routing = new IntentRoutingRail(router, discovery, planning, engine);
            try (var agent = createAgent(routing)) {
                var handler = new JiuwenCoreAgentExtHandler(agent);
                org.springframework.test.util.ReflectionTestUtils.setField(handler, "responseMetadataEnabled",
                        contextEnabled);
                org.springframework.test.util.ReflectionTestUtils.setField(handler, "requestContextEnabled",
                        contextEnabled);
                var request = new ServeRequest();
                request.setConversationId("reply-" + UUID.randomUUID());
                request.setMessages(List.of(Map.of("role", "user", "content", query)));
                request.setMetadata(Map.of("credential", "private-request-token"));
                QueryResponse response;
                if (streaming) {
                    response = verifyStreamingReply(handler, request, reply, receipt, contextEnabled);
                } else {
                    response = handler.query(request);
                    assertThat(Json.write(response.getResult())).contains(reply)
                            .doesNotContain(receipt, "private-request-token", "moa.request_environment");
                }
                assertThat(response).isNotNull();
                assertThat(response.getMetadata()).containsAllEntriesOf(metadata);
                if (contextEnabled) {
                    assertThat(observedQuery.get()).isEqualTo(query);
                    assertThat(observedMetadata.get()).containsEntry("credential", "private-request-token");
                }
                assertThat(ScriptedModelFactory.calls()).isZero();
            }
        }
    }

    private IntentRouter createRouter(RequestRoutingPolicy policy, CandidatePack pack) {
        var services = new IntentRouter.Services((input, session) -> {
            throw new AssertionError("Direct policy reply must not require intent recognition");
        }, input -> {
            throw new AssertionError("Direct policy reply must not require task cardinality analysis");
        }, (input, candidates) -> {
            throw new AssertionError("Direct policy reply must not require intent arbitration");
        });
        return new IntentRouter(services, pack, Duration.ofSeconds(2), Duration.ofSeconds(2),
                ProgressNarrationCoordinator.disabled(), policy);
    }

    private DeepAgent createAgent(IntentRoutingRail routing) {
        ScriptedModelFactory.ensureRegistered();
        ScriptedModelFactory.reset();
        var model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                .apiKey("test").apiBase("http://unused").build(),
                ModelRequestConfig.builder().modelName("test").build());
        var config = DeepAgentConfig.builder().systemPrompt("Routing should finish this request before model call")
                .model(model).rails(new ArrayList<>(List.of(routing)))
                .maxIterations(2).enableTaskLoop(true).enableTaskPlanning(false)
                .addGeneralPurposeAgent(false).workspacePath(workspace.toString()).build();
        return HarnessFactory.createDeepAgent(AgentCard.builder()
                .id("reply-it-" + UUID.randomUUID()).build(), config,
                Workspace.builder().rootPath(workspace.toString()).build());
    }

    private QueryResponse verifyStreamingReply(JiuwenCoreAgentExtHandler handler, ServeRequest request,
            String reply, String receipt, boolean contextEnabled) {
        var chunks = new ArrayList<QueryChunk>();
        var completed = new AtomicReference<QueryResponse>();
        handler.streamQuery(request, new QueryStreamObserver() {
            @Override
            public void onNext(QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }

            @Override
            public void onComplete() {
                assertThat(contextEnabled).as("Response metadata must accompany completion").isFalse();
                completed.set(new QueryResponse(null, request.getConversationId(), Map.of()));
            }

            @Override
            public void onComplete(QueryResponse value) {
                completed.set(value);
            }
        });
        verifyStreamChunks(chunks, reply, receipt, request.getConversationId());
        return completed.get();
    }

    private void verifyStreamChunks(List<QueryChunk> chunks, String reply, String receipt, String conversationId) {
        var mapper = new ChunkMapper();
        assertThat(Json.write(chunks)).doesNotContain("private-request-token", "moa.request_environment");
        var terminalParts = chunks.stream().filter(mapper::isTerminalResult)
                .flatMap(chunk -> mapper.toParts(chunk).stream()).toList();
        assertThat(terminalParts).isNotEmpty();
        assertThat(Json.write(terminalParts)).contains(reply).doesNotContain(receipt);
        // Match the actual frontend contract, rather than finding text anywhere in a Part.
        var visible = chunks.stream().flatMap(chunk -> mapper.toParts(chunk).stream())
                .filter(DataPart.class::isInstance).map(DataPart.class::cast)
                .map(part -> Json.object(part.data()))
                .filter(data -> reply.equals(Json.object(data.get("payload")).get("content")))
                .toList();
        assertThat(visible).hasSize(1);
        assertThat(visible.get(0)).containsEntry("type", "custom");
        assertThat(Json.object(visible.get(0).get("payload")))
                .containsEntry("event", "final_answer_chunk");
        assertThat(Json.write(visible)).doesNotContain(receipt, "policyReceipt");
        verifyFrontendReply(visible.get(0), conversationId, reply, receipt);
    }

    private void verifyFrontendReply(Map<String, Object> visible, String conversationId, String reply, String receipt) {
        var artifact = Artifact.builder().artifactId("reply-presentation")
                .parts(new DataPart(visible)).build();
        var context = new CustomRestProtocolAdapter.Context(Map.of(),
                Map.of("agent_id", "test-agent", "conversation_id", conversationId), Map.of(), Map.of());
        var frontend = new MoaCustomRestAdapter(new ObjectMapper()).fromA2AStreamEvent(
                new TaskArtifactUpdateEvent("reply-task", artifact, conversationId, false, true, null), context);
        var presented = Json.object(Json.object(frontend.data()).get("custom_rsp_data"));
        assertThat(presented).containsEntry("event", "final_answer_chunk")
                .containsEntry("content", reply);
        assertThat(Json.write(frontend.data())).doesNotContain(receipt, "policyReceipt");
    }
}
