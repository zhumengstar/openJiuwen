/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.external;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.intent.api.IntentSuite;
import com.openjiuwen.agents.intent.deepagent.IntentDeepAgentBinder;
import com.openjiuwen.agents.intent.initializer.DefaultIntentInitializer;
import com.openjiuwen.agents.intent.model.AgentCardInput;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests user and model intent selection through DeepAgent and A2A delegation.
 *
 * @since 2026-09-19
 */
class IntentSelectionIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void userSelectionReasksThenDelegatesOnceAndResumesRemoteResult(boolean streaming) throws Exception {
        try (Fixture fixture = new Fixture(false, streaming)) {
            String initial = fixture.run("我要换卡");
            assertThat(initial).contains("借记卡", "信用卡");
            assertThat(fixture.matches).hasValue(1);
            assertThat(fixture.models).hasValue(1);
            String reask = fixture.run(resume("match-call", "都可以"));
            assertThat(reask).contains("confirmationId");
            assertThat(fixture.models).hasValue(1);
            String selected = fixture.run(resume("match-call", "2"));
            assertThat(selected).contains("a2a_delegate", "credit-agent", "我要换卡");
            assertThat(fixture.models).hasValue(1);
            String completed = fixture.run(resume("match-call", "REMOTE_DONE:credit"));
            assertThat(completed).contains("REMOTE_DONE:credit");
            assertThat(fixture.matches).hasValue(1);
            assertThat(fixture.models).hasValue(2);
            assertThat(fixture.toolResults).hasSize(1);
            assertThat(fixture.toolResults.get(0).getToolCallId()).isEqualTo("match-call");
            assertThat(fixture.toolResults.get(0).getContentAsString()).contains("REMOTE_DONE:credit");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidStructuredSelectionEndsWithoutAnotherModelOrDelegate(boolean streaming) throws Exception {
        try (Fixture fixture = new Fixture(false, streaming)) {
            fixture.run("我要换卡");
            String failed = fixture.run(
                    resume("match-call", "{\"intentId\":\"foreign\",\"confirmationId\":\"stale\"}"));
            assertThat(failed).contains("selection format or confirmationId is invalid");
            assertThat(fixture.models).hasValue(1);
            assertThat(fixture.matches).hasValue(1);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void modelSelectionUsesOriginalLoopAndNewExecutionCall(boolean streaming) throws Exception {
        try (Fixture fixture = new Fixture(true, streaming)) {
            String delegated = fixture.run("我要换信用卡");
            assertThat(delegated).contains("a2a_delegate", "credit-agent");
            assertThat(fixture.models).hasValue(2);
            String completed = fixture.run(resume("selection-call", "REMOTE_DONE:model-credit"));
            assertThat(completed).contains("REMOTE_DONE:model-credit");
            assertThat(fixture.models).hasValue(3);
            assertThat(fixture.matches).hasValue(1);
            assertThat(fixture.toolResults).extracting(ToolMessage::getToolCallId)
                    .containsExactly("match-call", "selection-call");
        }
    }

    private static InteractiveInput resume(String id, Object answer) {
        InteractiveInput input = new InteractiveInput();
        input.update(id, answer);
        return input;
    }

    @ParameterizedTest
    @CsvSource({"false,unable", "true,unable", "false,text", "true,text", "false,empty", "true,empty",
            "false,invalid", "true,invalid", "false,semantic", "true,semantic", "false,mixed", "true,mixed",
            "false,malformed", "true,malformed"})
    void modelUncertaintyWaitsThenUserResumesOriginalSemantic(boolean streaming, String choice)
            throws Exception {
        try (Fixture fixture = new Fixture(true, streaming)) {
            fixture.choice = choice;
            String waiting = fixture.run("我要换卡");
            assertThat(waiting).contains("请选择要办理的业务", "confirmationId")
                    .doesNotContain("SHOULD_NOT_BE_AN_ANSWER", "remoteInput");
            assertThat(fixture.models).hasValue(2);
            assertThat(fixture.matches).hasValue(1);
            // The interruption contains the new waiting call, not the completed matching call.
            JsonNode root = JSON.readTree(waiting);
            List<JsonNode> ids = root.findValues("id");
            String callId = ids.stream().filter(JsonNode::isTextual).map(JsonNode::asText)
                    .filter(id -> "selection-call".equals(id) || id.startsWith("intent-confirm-"))
                    .findFirst().orElseThrow(() -> new AssertionError("missing waiting call ID: " + waiting));
            assertThat(callId).isNotEqualTo("match-call");
            String reask = fixture.run(resume(callId, "都可以"));
            assertThat(reask).contains("请选择要办理的业务");
            assertThat(fixture.models).hasValue(2);
            String delegated = fixture.run(resume(callId, "2"));
            assertThat(delegated).contains("a2a_delegate", "credit-agent", "我要换卡");
            assertThat(fixture.models).hasValue(2);
            String completed = fixture.run(resume(callId, "REMOTE_DONE:fallback-credit"));
            assertThat(completed).contains("REMOTE_DONE:fallback-credit");
            assertThat(fixture.matches).hasValue(1);
            assertThat(fixture.models).hasValue(3);
            assertThat(fixture.toolResults).extracting(ToolMessage::getToolCallId)
                    .containsExactly("match-call", callId);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteFailureEndsWithoutRematching(boolean streaming) throws Exception {
        try (Fixture fixture = new Fixture(false, streaming)) {
            fixture.run("我要换卡");
            fixture.run(resume("match-call", "2"));
            String failed = fixture.run(resume("match-call",
                    Map.of("ok", false, "code", "REMOTE_TIMEOUT", "message", "timed out")));
            assertThat(failed).contains("服务响应超时");
            assertThat(fixture.models).hasValue(1);
            assertThat(fixture.matches).hasValue(1);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final AtomicInteger matches = new AtomicInteger();
        private final AtomicInteger models = new AtomicInteger();
        private final List<ToolMessage> toolResults = new ArrayList<>();
        private final String sessionId = "intent-selection-" + UUID.randomUUID();
        private final DeepAgent agent;
        private final boolean streaming;
        private String choice = "valid";

        private Fixture(boolean modelChoice, boolean streaming) throws Exception {
            this.streaming = streaming;
            CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
            Model model = mock(Model.class, withSettings().useConstructor(mock(Model.ModelClient.class)));
            when(model.getModelConfig()).thenReturn(ModelRequestConfig.builder().modelName("test-model").build());
            when(model.getModelClientConfig()).thenReturn(ModelClientConfig.builder().clientProvider("OpenAI")
                    .apiKey("unused-test-key").apiBase("http://localhost:1").build());
            when(model.invoke(org.mockito.ArgumentMatchers.anyList(), any()))
                    .thenAnswer(call -> CompletableFuture.completedFuture(reply(call.getArgument(0))));
            when(model.stream(org.mockito.ArgumentMatchers.anyList(), any()))
                    .thenAnswer(call -> {
                        AssistantMessage response = reply(call.getArgument(0));
                        return List.of(AssistantMessageChunk.builder().content(response.getContent())
                                .toolCalls(response.getToolCalls()).build()).iterator();
                    });
            agent = new DeepAgent(null, DeepAgentConfig.builder().model(model).enableTaskLoop(true)
                    .maxIterations(5).build(), null);
            agent.ensureInitialized();
            A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
            List<AgentCardInput> cards = new ArrayList<>();
            for (String name : List.of("debit", "credit")) {
                AgentCard card = card(name);
                registry.register(name + "-agent", card);
                cards.add(new AgentCardInput(card, name + "-agent"));
            }
            IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.builder().disambiguationStrategy(modelChoice
                    ? IntentSuiteConfig.DisambiguationStrategy.MODEL : IntentSuiteConfig.DisambiguationStrategy.USER)
                    .build()).initializer(new DefaultIntentInitializer()).matcher(context -> {
                        matches.incrementAndGet();
                        return context.catalogSnapshot().initializedIntents().matchableIntents();
                    }).build();
            suite.replaceCatalog(new IntentCatalogInput(cards, List.of(), null));
            new IntentDeepAgentBinder().bind(agent, suite);
            agent.getAgent().registerRail(new A2ADelegateRail(registry));
        }

        private AssistantMessage reply(Object raw) throws Exception {
            models.incrementAndGet();
            List<?> messages = (List<?>) raw;
            List<ToolMessage> results = messages.stream().filter(ToolMessage.class::isInstance)
                    .map(ToolMessage.class::cast).toList();
            toolResults.clear();
            toolResults.addAll(results);
            if (results.isEmpty()) {
                return AssistantMessage.builder().content("").toolCalls(List.of(ToolCall.builder().id("match-call")
                        .name("intent_match").arguments("{\"semantic\":\"我要换卡\"}").build())).build();
            }
            String last = results.get(results.size() - 1).getContentAsString();
            if (last.contains("AMBIGUOUS")) {
                JsonNode control = JSON.readTree(last).get("result");
                if ("text".equals(choice)) {
                    return new AssistantMessage("SHOULD_NOT_BE_AN_ANSWER");
                }
                if ("empty".equals(choice)) {
                    return new AssistantMessage("");
                }
                String selection = JSON.writeValueAsString(Map.of("selection",
                        Map.of("intentId", "invalid".equals(choice) ? "foreign" : "a2a:credit-agent:replace",
                                "confirmationId", control.get("confirmationId").asText())));
                if ("unable".equals(choice)) {
                    selection = JSON.writeValueAsString(Map.of("unable",
                            Map.of("confirmationId", control.get("confirmationId").asText())));
                } else if ("semantic".equals(choice)) {
                    selection = "{\"semantic\":\"try matching again\"}";
                } else if ("malformed".equals(choice)) {
                    selection = "not-json";
                } else if ("mixed".equals(choice)) {
                    return AssistantMessage.builder().content("SHOULD_NOT_BE_AN_ANSWER")
                            .toolCalls(List.of(ToolCall.builder().id("selection-call").name("intent_match")
                                    .arguments(selection).build(), ToolCall.builder().id("bypass")
                                    .name("a2a_delegate").arguments("{}").build())).build();
                } else {
                    assertThat(choice).isIn("valid", "invalid");
                }
                return AssistantMessage.builder().content("").toolCalls(List.of(ToolCall.builder().id("selection-call")
                        .name("intent_match").arguments(selection).build())).build();
            }
            return new AssistantMessage("完成：" + last);
        }

        private String run(Object query) throws Exception {
            Map<String, Object> inputs = Map.of("query", query, "conversation_id", sessionId);
            AgentSessionApi session = AgentSession.createAgentSession(sessionId, null, agent.getCard());
            if (!streaming) {
                return JSON.writeValueAsString(agent.invoke(inputs, session));
            }
            List<Object> chunks = new ArrayList<>();
            agent.stream(inputs, session, List.of(StreamMode.OUTPUT)).forEachRemaining(chunks::add);
            // DeepAgent finishes the checkpoint before the next invocation; preRun loads it into a new Session.
            return JSON.writeValueAsString(chunks);
        }

        /**
         * Releases the agent and its test checkpoint.
         */
        @Override
        public void close() {
            agent.close();
            CheckpointerFactory.getCheckpointer().release(sessionId);
        }
    }

    private static AgentCard card(String name) {
        String description = "debit".equals(name) ? "借记卡换卡" : "信用卡换卡";
        return AgentCard.builder().name(name).description(description).version("1.0")
                .capabilities(new AgentCapabilities(false, false, false, null)).defaultInputModes(List.of("text/plain"))
                .defaultOutputModes(List.of("text/plain"))
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", "http://localhost/a2a", null, "1.0")))
                .skills(List.of(new AgentSkill("replace", description, description, List.of(), List.of(),
                        List.of("text/plain"), List.of("text/plain"), List.of()))).build();
    }
}
