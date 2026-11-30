/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.moaagent.agent.interaction.narration.NarrationContext;
import com.moaagent.agent.interaction.narration.NarrationPlan;
import com.moaagent.agent.interaction.narration.NarrationSettings;
import com.moaagent.agent.interaction.narration.NarrationStage;
import com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator;
import com.moaagent.agent.interaction.narration.ProgressNarrationRail;
import com.moaagent.agent.planning.PlanningNarrationContext;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.skill.NativeSkillAgent;
import com.moaagent.agent.skill.SkillAssets;
import com.moaagent.agent.skill.SkillOperation;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.store.BasedKVStorePipeline;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.extensions.checkpointer.redis.RedisCheckpointer;
import com.openjiuwen.extensions.store.kv.RedisStore;
import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.dto.ServeRequest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证 NativeSkill 的行为及回归场景。
 *
 * @since 0.1.0
 */
class NativeSkillIT {
    @TempDir
    Path temporary;

    @Test
    void localDelegateResumesAfterRedisCheckpointRoundTrip() throws Exception {
        var previous = CheckpointerFactory.getCheckpointer();
        var stored = new ConcurrentHashMap<String, Object>();
        CheckpointerFactory.setDefaultCheckpointer(redisCheckpointer(stored));
        try {
            Files.createDirectories(temporary.resolve("entry"));
            Files.writeString(temporary.resolve("entry/SKILL.md"),
                    "---\nname: entry\ndescription: test\n---\nUse recommend operation");
            ScriptedModelFactory.ensureRegistered();
            var model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                    .apiKey("test").apiBase("http://unused").build(),
                    ModelRequestConfig.builder().modelName("test").build());
            var operation = new SkillOperation(SkillOperation.Type.A2A, "test", "test-domain", "recommend",
                    "{value}", null, null, schema(), schema(), Map.of(), false, true, 4, null,
                    Map.of(), Map.of(), false, null, schema());
            var assets = new SkillAssets(temporary.toString(), "entry");
            var delegate = new com.moaagent.agent.skill.LocalSkillDelegate(identity -> NativeSkillAgent.create(
                    new NativeSkillAgent.Settings("redis-" + identity, temporary.resolve("workspace").toString(), 5),
                    model, assets, Map.of("recommend", operation),
                    (session, source, input) -> {
                        throw new AssertionError("A2A operation must not execute a script");
                    }));
            var parent = new AgentSession("redis-" + UUID.randomUUID(), Map.of(),
                    AgentCard.builder().id("parent").build());
            var launch = new com.moaagent.agent.execution.LocalExecutionRequest("skill", "cap.test", "query",
                    "test", "todo", 1, "execution", "test");
            ScriptedModelFactory.reset(tool("recommend", "call_versatile", operation("recommend", "query")));

            var started = delegate.start(parent, "parent-call", launch);
            assertThat(started.interruption()).isNotNull();
            assertThat(stored.values()).anyMatch(byte[].class::isInstance);
            var resumed = delegate.resume(parent, "parent-call", Json.write(Map.of("value", "receipt")));
            assertThat(resumed.interruption()).isNull();
            assertThat(Json.object(resumed.result())).containsEntry("success", true);
            assertThat(Json.write(resumed.result())).contains("receipt");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        } finally {
            CheckpointerFactory.setDefaultCheckpointer(previous);
        }
    }

    private static RedisCheckpointer redisCheckpointer(Map<String, Object> stored) {
        var store = mock(RedisStore.class);
        // Replace only Redis I/O; retain the real checkpoint serializer and loader.
        when(store.pipeline()).thenAnswer(invocation -> new BasedKVStorePipeline(operations -> {
            var results = new ArrayList<Object>();
            for (var operation : operations) {
                switch (operation.kind()) {
                    case "set" -> {
                        stored.put(operation.key(), operation.value());
                        results.add(null);
                    }
                    case "get" -> results.add(stored.get(operation.key()));
                    default -> throw new AssertionError("Unexpected Redis operation: " + operation.kind());
                }
            }
            return CompletableFuture.completedFuture(results);
        }));
        when(store.batchDelete(any(), any())).thenReturn(CompletableFuture.completedFuture(null));
        when(store.deleteByPrefix(anyString(), anyInt())).thenReturn(CompletableFuture.completedFuture(null));
        return new RedisCheckpointer(store, Map.of());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void naturalAnswerReachesA2aAsOriginalText(boolean hosted, boolean resumed) throws Exception {
        String text = " {\n  \"message\": \"您的配额容量为 2000\", \"output\": \"业务原文\"\n} ";
        try (NaturalFixture fixture = naturalFixture()) {
            configureNaturalModel(text, resumed);
            if (hosted) {
                verifyHostedNaturalAnswer(fixture, resumed, text);
            } else {
                verifyStandaloneNaturalAnswer(fixture, resumed, text);
            }
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    private NaturalFixture naturalFixture() throws Exception {
        Files.createDirectories(temporary.resolve("entry"));
        Files.writeString(temporary.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\n业务咨询");
        var assets = new SkillAssets(temporary.toString(), "entry");
        ScriptedModelFactory.ensureRegistered();
        Model model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                .apiKey("test").apiBase("http://unused").build(),
                ModelRequestConfig.builder().modelName("test").build());
        var delegate = new com.moaagent.agent.skill.LocalSkillDelegate(identity -> NativeSkillAgent.create(
                new NativeSkillAgent.Settings("natural-" + identity, temporary.resolve("workspace").toString(), 5),
                model, assets, Map.of(), (scope, source, input) -> {
                    throw new AssertionError("Markdown-only skill does not execute business operations");
                }));
        var candidate = new com.moaagent.agent.discovery.CandidateCard("cap.skill.text", "咨询", "", List.of(),
                List.of(), "skill-agent", "咨询", com.moaagent.agent.discovery.CandidateCard.Risk.LOW, null,
                com.moaagent.agent.discovery.CandidateCard.Kind.SKILL);
        var pack = new com.moaagent.agent.discovery.CandidatePack(List.of(candidate));
        var discovery = com.moaagent.agent.discovery.CapabilityDiscovery.catalog(pack);
        var engine = new com.moaagent.agent.execution.ExecutionEngine(
                new com.moaagent.agent.execution.ExecutionResources(temporary.resolve("resources")),
                "skill-agent", delegate);
        var planning = new StagePlanningRail(pack, discovery, engine);
        var router = new com.moaagent.agent.routing.IntentRouter((input, current) -> List.of(candidate),
                input -> com.moaagent.agent.routing.cardinality.TaskCardinality.SINGLE, pack,
                java.time.Duration.ofSeconds(2));
        var routing = new com.moaagent.agent.routing.IntentRoutingRail(router, discovery, planning, engine);
        var direct = NativeSkillAgent.create(new NativeSkillAgent.Settings("standalone-natural",
                temporary.resolve("standalone").toString(), 5), model, assets, Map.of(),
                (scope, source, input) -> {
                    throw new AssertionError("No business operation expected");
                });
        var handler = new JiuwenCoreAgentExtHandler(direct);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "requestContextEnabled", true);
        return new NaturalFixture(routing, handler, router);
    }

    private static void configureNaturalModel(String text, boolean resumed) {
        if (resumed) {
            ScriptedModelFactory.reset(tool("ask-natural", "ask_user", Map.of("questions", List.of(
                    Map.of("question", "请提供用户名")))), ScriptedModelFactory.text(text));
        } else {
            ScriptedModelFactory.reset(ScriptedModelFactory.text(text));
        }
    }

    private static void verifyHostedNaturalAnswer(NaturalFixture fixture, boolean resumed, String text) {
        var parent = statefulSession();
        var callback = com.openjiuwen.core.singleagent.rail.AgentCallbackContext.builder().session(parent)
                .inputs(TestInputs.invoke("查询支持", null, null))
                .build();
        RailTestSupport.invoke(fixture.routing(), callback);
        if (resumed) {
            assertThat(callback.consumeForceFinish().getResult()).containsEntry("result_type", "interrupt");
            var plan = StagePlanningRail.load(parent);
            var call = ToolCall.builder().id(plan.getPendingCall())
                    .name(plan.getPendingTool()).arguments("{}").build();
            callback = com.openjiuwen.core.singleagent.rail.AgentCallbackContext.builder().session(parent)
                    .extra(new java.util.HashMap<>(Map.of(
                            InterruptConstants.RESUME_USER_INPUT_KEY,
                            Map.of(call.getId(), "张三"))))
                    .inputs(TestInputs.tool(
                            call, call.getName(), "{}", null, null))
                    .build();
            fixture.routing().beforeToolCall(callback);
        }
        String output = org.junit.jupiter.api.Assertions.assertInstanceOf(String.class,
                callback.consumeForceFinish().getResult().get("output"));
        assertThat(output).isEqualTo(text);
        assertThat(Json.object(StagePlanningRail.load(parent).getTodos().get(0).getResult()))
                .containsEntry("protocol", "native_skill_v1").containsEntry("output", text);
        assertNaturalA2aText(output, text);
    }

    private static void verifyStandaloneNaturalAnswer(NaturalFixture fixture, boolean resumed, String text)
            throws Exception {
        var request = request("查询支持");
        if (!resumed) {
            Map<String, Object> answer = Json.object(fixture.handler().query(request).getResult());
            assertThat(answer).containsEntry("content", text);
            assertNaturalA2aText(org.junit.jupiter.api.Assertions.assertInstanceOf(String.class,
                    answer.get("content")), text);
            return;
        }
        assertThat(Json.write(fixture.handler().query(request).getResult())).contains("请提供用户名", "_interrupt")
                .doesNotContain("native_skill_v1");
        request.setMessages(message("张三"));
        var chunks = new ArrayList<com.openjiuwen.service.spec.dto.QueryChunk>();
        fixture.handler().streamQuery(request, new com.openjiuwen.service.spec.spi.QueryStreamObserver() {
            @Override
            public void onNext(com.openjiuwen.service.spec.dto.QueryChunk chunk) {
                chunks.add(chunk);
            }

            @Override
            public void onError(Throwable error) {
                throw new AssertionError(error);
            }

            @Override
            public void onComplete() { }
        });
        var mapper = new com.openjiuwen.service.app.controller.a2a.ChunkMapper();
        assertThat(chunks.stream().filter(mapper::isTerminalResult).flatMap(chunk -> mapper.toParts(chunk).stream())
                .filter(org.a2aproject.sdk.spec.TextPart.class::isInstance)
                .map(org.a2aproject.sdk.spec.TextPart.class::cast)
                .map(org.a2aproject.sdk.spec.TextPart::text).toList()).containsExactly(text);
    }

    private record NaturalFixture(com.moaagent.agent.routing.IntentRoutingRail routing,
            JiuwenCoreAgentExtHandler handler, com.moaagent.agent.routing.IntentRouter router)
            implements AutoCloseable {
        @Override
        public void close() {
            router.close();
        }
    }

    private static void assertNaturalA2aText(String output, String expected) {
        var chunk = new com.openjiuwen.service.spec.dto.QueryChunk();
        chunk.setType("chunk");
        chunk.setData(Map.of("type", "answer", "index", 0, "payload", Map.of("output", output)));
        var parts = new com.openjiuwen.service.app.controller.a2a.ChunkMapper().toParts(chunk);
        assertThat(parts).singleElement().satisfies(part -> assertThat(org.junit.jupiter.api.Assertions
                .assertInstanceOf(org.a2aproject.sdk.spec.TextPart.class, part).text()).isEqualTo(expected));
    }

    @Test
    void resumedAskUserCanRequestSwitchWithoutExecutingBusiness() throws Exception {
        var calls = new ArrayList<Map<String, Object>>();
        var handler = handler(calls);
        ScriptedModelFactory.reset(
                tool("ask", "ask_user", Map.of("questions", List.of(Map.of("question", "请输入时长")))),
                tool("switch", "switch_intent", Map.of()));
        ServeRequest request = request("办理配额业务");
        assertThat(Json.write(handler.query(request).getResult())).contains("请输入时长");
        request.setMessages(message("我要预订火车票"));
        String result = Json.write(handler.query(request).getResult());
        assertThat(result).contains("versatile_handoff_not_in_scope", "我要预订火车票", "suspended")
                .doesNotContain("MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
        assertThat(calls).isEmpty();
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"确认", "确认执行", "是", "好的", "OK", "Ok", "yes"})
    void nativeAgentReadsSkillsResumesAskUserDelegatesCompletesNoFlow(String confirmation) throws Exception {
        var calls = new ArrayList<Map<String, Object>>();
        var handler = handler(calls);
        ScriptedModelFactory.reset(
                tool("read", "read_file", Map.of("file_path", "recommend/SKILL.md")),
                tool("first", "call_versatile", operation("recommend", "initial")),
                tool("ask", "ask_user", Map.of("questions", List.of(Map.of("header", "选择", "question",
                        "请选择或换一批", "options", List.of())))),
                tool("read-refine", "read_file", Map.of("file_path", "refine/SKILL.md")),
                tool("refine", "call_mcp", operation("refine", "another")),
                tool("read-select", "read_file", Map.of("file_path", "select/SKILL.md")),
                tool("state", "skill_results", Map.of()),
                tool("approve", "confirm_action", operation("reserve", "B")),
                tool("reserve", "call_versatile", operation("reserve", "B")));
        ServeRequest request = request("推荐并办理");
        assertThat(Json.write(handler.query(request).getResult())).contains("a2a_delegate", "test-domain");
        request.setMessages(message("first-business-result"));
        assertThat(Json.write(handler.query(request).getResult())).contains("请选择或换一批");
        request.setMessages(message("换一批"));
        assertThat(Json.write(handler.query(request).getResult())).contains("确认执行", "B",
                "CONFIRMATION_LABEL_ONLY");
        request.setMessages(message(confirmation));
        assertThat(Json.write(handler.query(request).getResult())).contains("a2a_delegate", "办理");
        request.setMessages(message("reserve-result"));
        assertThat(Json.write(handler.query(request).getResult())).contains("native_skill_v1", "success",
                "receipt").doesNotContain("_interrupt");
        assertThat(calls).hasSize(3);
        assertThat(Json.write(calls.get(1).get("results"))).contains("recommend", "A");
        assertThat(Json.write(calls.get(2).get("results"))).contains("refine", "B");
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
        assertThat(String.join("\n", ScriptedModelFactory.prompts())).contains("ENTRY_RULE", "换一批",
                "READ_RECOMMEND", "READ_REFINE").doesNotContain("CONFIRMATION_LABEL_ONLY");
    }

    @Test
    void cancelApprovalReturnsTypedOutcomeNoAnotherModelOrBusinessCall() throws Exception {
        var calls = new ArrayList<Map<String, Object>>();
        var handler = handler(calls);
        ScriptedModelFactory.reset(tool("cancel", "cancel_skill", Map.of()), ScriptedModelFactory.text("不应调用模型"));
        var request = request("取消当前任务");
        assertThat(Json.write(handler.query(request).getResult())).contains("是否取消当前任务");
        int beforeResume = ScriptedModelFactory.calls();
        request.setMessages(message("确认"));
        assertThat(Json.write(handler.query(request).getResult())).contains("cancelled", "USER_CANCELLED",
                "已取消当前任务")
                .doesNotContain("MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(beforeResume);
        assertThat(calls).isEmpty();
    }

    @Test
    void missingApprovalCannotDispatchBusinessPlainAnswerIsNotSuccess() throws Exception {
        var calls = new ArrayList<Map<String, Object>>();
        var handler = handler(calls);
        ScriptedModelFactory.reset(tool("reserve", "call_versatile", operation("reserve", "B")), ScriptedModelFactory
                .text("已经预订成功"));
        String output = Json.write(handler.query(request("预订")).getResult());
        assertThat(output).contains("MODEL_ENDED_WITHOUT_VERIFIED_RESULT").doesNotContain("已经预订成功",
                "a2a_delegate");
        assertThat(calls).isEmpty();
    }

    @Test
    void newConversationDoesNotInheritAnotherExecutionResults() throws Exception {
        var handler = handler(new ArrayList<>());
        ScriptedModelFactory.reset(tool("recommend", "call_versatile", operation("recommend", "A")),
                tool("wait", "ask_user", Map.of("questions", List.of(Map.of("question", "继续?")))));
        var first = request("推荐");
        handler.query(first);
        first.setMessages(message("result"));
        handler.query(first);
        ScriptedModelFactory.reset(ScriptedModelFactory.text("完成"));
        assertThat(Json.write(handler.query(request("另一个用户")).getResult()))
                .contains("MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
    }

    private JiuwenCoreAgentExtHandler handler(List<Map<String, Object>> calls) throws Exception {
        var handler = new JiuwenCoreAgentExtHandler(agent("native-" + UUID.randomUUID(), calls));
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "requestContextEnabled", true);
        return handler;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void refinementResumesWithOnlyPublicSummary(boolean lookup) throws Exception {
        Files.createDirectories(temporary.resolve("entry"));
        Files.writeString(temporary.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\n选择方案");
        Files.writeString(temporary.resolve("refine.py"), "refine-source");
        Files.writeString(temporary.resolve("binding.py"), "binding-source");
        var calls = new ArrayList<Map<String, Object>>();
        var parent = statefulSession();
        var delegate = new com.moaagent.agent.skill.LocalSkillDelegate(identity -> compositeAgent(identity, calls));
        var refineCall = tool("refine", "call_mcp", Map.of("operation", "refine", "arguments", Map.of()));
        var chooseCall = tool("choose", "ask_user", Map.of("questions", List.of(Map.of("question", "请选择方案"))));
        if (lookup) {
            ScriptedModelFactory.reset(refineCall, tool("lookup", "skill_results", Map.of("operation", "refine")),
                    chooseCall);
        } else {
            ScriptedModelFactory.reset(refineCall, chooseCall);
        }
        var launch = new com.moaagent.agent.execution.LocalExecutionRequest("skill-agent", "cap.skill.test",
                "换一批", "筛选", "todo-refine", 1, "private-refinement-" + UUID.randomUUID(), "");
        var started = delegate.start(parent, "parent", launch);
        assertThat(started.interruption()).isNotNull();
        assertThat(started.interruption().getMessage()).contains("OPAQUE_SERVER_DATA");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(1);
        assertThat(calls).hasSize(1);
        delegate = new com.moaagent.agent.skill.LocalSkillDelegate(identity -> compositeAgent(identity, calls));
        var resumed = delegate.resume(parent, "parent", "RAW_PRIVATE_RETURN");
        assertThat(resumed.interruption()).isNotNull();
        assertThat(calls).hasSize(2);
        assertThat(Json.object(calls.get(1).get("arguments"))).containsEntry("query_payload", "OPAQUE_SERVER_DATA");
        assertThat(calls.get(1).get("result")).isEqualTo("RAW_PRIVATE_RETURN");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(lookup ? 3 : 2);
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
        assertThat(String.join("\n", ScriptedModelFactory.prompts())).contains("PUBLIC_OPTION", "refine@2",
                        "skill_results 用于查询当前会话已保存的公开 operation 摘要或索引",
                        "后台完整结果不进入模型")
                .doesNotContain("OPAQUE_SERVER_DATA", "RAW_PRIVATE_RETURN", "CARD_PRIVATE", "private_payload",
                        "private_card", "query_payload", "bind_internal");
    }

    private com.openjiuwen.harness.deep_agent.DeepAgent compositeAgent(String identity,
            List<Map<String, Object>> calls) {
        try {
            ScriptedModelFactory.ensureRegistered();
            var model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                    .apiKey("test").apiBase("http://unused").build(),
                    ModelRequestConfig.builder().modelName("test").build());
            var refine = new SkillOperation(SkillOperation.Type.SCRIPT, "筛选并核实", null, null, null, null,
                    "refine.py", namedSchema(), namedSchema("private_payload"), Map.of(), false, false, 3, null,
                    Map.of(), Map.of(), false, "bind_internal", schema());
            var binding = new SkillOperation(SkillOperation.Type.A2A, "内部核实", "test-domain", "核实",
                    "{query_payload}", null, "binding.py", namedSchema("query_payload"), namedSchema("private_card"),
                    Map.of(), false, false, 3, null,
                    Map.of("query_payload", new com.moaagent.agent.skill.SkillResultBinding("refine",
                            "/private_payload")),
                    Map.of(), true, null, namedSchema());
            var reserve = new SkillOperation(SkillOperation.Type.A2A, "办理", "test-domain", "预订", "预订",
                    null, "binding.py", namedSchema(), namedSchema("private_card"), Map.of(), true, true, 1,
                    null, Map.of(), Map.of(), false, null, schema());
            return NativeSkillAgent.create(new NativeSkillAgent.Settings("composite-" + identity,
                    temporary.resolve("workspace").toString(), 15), model,
                    new SkillAssets(temporary.toString(), "entry"),
                    Map.of("refine", refine, "bind_internal", binding, "reserve", reserve),
                    (session, source, input) -> {
                        calls.add(new java.util.LinkedHashMap<>(input));
                        return "refine-source".equals(source)
                                ? Map.of("success", true, "data", Map.of("private_payload", "OPAQUE_SERVER_DATA"))
                                : Map.of("success", true, "data", Map.of("private_card", "CARD_PRIVATE"),
                                        "model_data", Map.of("value", "PUBLIC_OPTION"));
                    });
        } catch (java.io.IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }

    private static Map<String, Object> namedSchema(String... names) {
        Map<String, Object> fields = new java.util.LinkedHashMap<>();
        for (String name : names) {
            fields.put(name, Map.of("type", "string"));
        }
        return Map.of("type", "object", "properties", fields, "required", List.of(names),
                "additionalProperties", false);
    }

    @Test
    void localStreamingCancelRelaysVisibleFeedbackWithoutNewModelCalls() {
        var calls = new ArrayList<Map<String, Object>>();
        var state = new java.util.HashMap<String, Object>();
        var events = new ArrayList<Object>();
        var parent = new TestSession() {
            @Override
            public String getSessionId() {
                return "cancel-stream-parent";
            }
            @Override
            public Object getState(String key) {
                return state.get(key);
            }
            @Override
            public void updateState(Map<String, Object> values) {
                state.putAll(values);
            }
            @Override
            public void writeStream(Object output) {
                events.add(output);
            }
        };
        var delegate = new com.moaagent.agent.skill.LocalSkillDelegate(identity -> {
            try {
                return agent("native-" + identity, calls);
            } catch (java.io.IOException exception) {
                throw new IllegalStateException(exception);
            }
        });
        ScriptedModelFactory.reset(tool("cancel", "cancel_skill", Map.of()), ScriptedModelFactory.text("不应调用模型"));
        var launch = new com.moaagent.agent.execution.LocalExecutionRequest("skill-agent", "cap.skill.test", "取消任务",
                "入口", "todo", 1, "cancel-stream-parent:todo", "");
        assertThat(delegate.start(parent, "parent-call", launch).interruption()).isNotNull();
        events.clear();
        int beforeResume = ScriptedModelFactory.calls();
        var result = delegate.resume(parent, "parent-call", "确认");
        assertThat(result.interruption()).isNull();
        assertThat(Json.object(result.result())).containsEntry("status", "cancelled").containsEntry("success", false);
        var messages = events.stream().filter(com.openjiuwen.core.session.stream.OutputSchema.class::isInstance)
                .map(com.openjiuwen.core.session.stream.OutputSchema.class::cast)
                .map(output -> Json.object(output.getPayload()))
                .filter(payload -> "final_answer_chunk".equals(payload.get("event"))).toList();
        assertThat(messages).hasSize(1);
        assertThat(messages.get(0)).containsOnlyKeys("event", "content");
        assertThat(String.valueOf(messages.get(0).get("content"))).contains("已取消当前任务", "不会自动撤销");
        assertThat(Json.object(parent.getState(com.moaagent.agent.skill.LocalSkillDelegate.STATE_KEY))).isEmpty();
        assertThat(ScriptedModelFactory.calls()).isEqualTo(beforeResume);
        assertThat(calls).isEmpty();
    }

    @Test
    void localDelegateStreamsProgressBeforeScriptCompletes() throws Exception {
        var calls = new ArrayList<Map<String, Object>>();
        var parent = statefulSession();
        var settings = new com.moaagent.agent.interaction.narration.NarrationSettings(true, 16,
                java.time.Duration.ofSeconds(10));
        try (var progress = new com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator(
                context -> java.util.Optional.of(com.moaagent.agent.interaction.narration.NarrationPlan.sentences(
                        List.of("正在等待当前操作的处理结果。", "处理仍在进行中。"),
                        java.time.Duration.ofSeconds(5), 1)), settings)) {
            var delegate = new com.moaagent.agent.skill.LocalSkillDelegate((execution, output) -> {
                try {
                    return agent("progress-" + execution, calls, progress, () ->
                            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(2)).until(() ->
                                    parent.streams.stream().anyMatch(event -> {
                                        var payload = Json.object(event.getPayload());
                                        return "think_chunk".equals(payload.get("event"));
                                    })), output);
                } catch (java.io.IOException exception) {
                    throw new java.io.UncheckedIOException(exception);
                }
            }, progress);
            ScriptedModelFactory.reset(tool("refine", "call_mcp", operation("refine", "another")),
                    tool("ask", "ask_user", Map.of("questions", List.of(Map.of("header", "选择",
                            "question", "请继续选择", "options", List.of())))));
            var request = new com.moaagent.agent.execution.LocalExecutionRequest("skill-agent", "cap.skill.test",
                    "query", "办理", "todo-progress", 1, "execution-progress", "");
            var result = delegate.start(parent, "parent", request);
            assertThat(result.interruption()).isNotNull();
            assertThat(calls).hasSize(1);
            List<Map<String, Object>> events = parent.streams.stream().map(event -> Json.object(event.getPayload()))
                    .filter(event -> "think_chunk".equals(event.get("event"))
                            || "think_end".equals(event.get("event"))).toList();
            assertThat(events).isNotEmpty();
            assertThat(events).allSatisfy(event -> assertThat(event).containsOnlyKeys("event", "content"));
            assertThat(events.get(events.size() - 1).get("event")).isEqualTo("think_end");
            assertThat(parent.streams.stream().map(event -> event.getPayload()).toList().toString())
                    .doesNotContain("正在执行：测试操作");
        }
    }

    @Test
    void modelWaitStreamsBeforeResponseAndDoesNotRepeat() throws Exception {
        var parent = statefulSession();
        var calls = new ArrayList<Map<String, Object>>();
        var contexts = new java.util.concurrent.CopyOnWriteArrayList<NarrationContext>();
        var settings = new com.moaagent.agent.interaction.narration.NarrationSettings(true, 16,
                java.time.Duration.ofSeconds(10));
        try (var progress = new com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator(context -> {
            contexts.add(context);
            return java.util.Optional.of(com.moaagent.agent.interaction.narration.NarrationPlan.sentences(
                    List.of("正在为您准备办理。"), java.time.Duration.ofSeconds(5), 1));
        }, settings)) {
            var delegate = modelWaitDelegate(calls, progress);
            configureInitialModelWait(parent, calls);
            var request = new com.moaagent.agent.execution.LocalExecutionRequest("skill-agent", "cap.skill.test",
                    "预约场地", "办理", "todo-model", 1, "execution-model", "场地筛选预订");
            var step = delegate.start(parent, "parent", request);
            assertInitialModelWait(parent, contexts, step);
            int afterHandoff = parent.streams.size();
            org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(400))
                    .atMost(java.time.Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(parent.streams).hasSize(afterHandoff));
            contexts.clear();
            configureResumeModelWait(parent, afterHandoff);
            var resumed = delegate.resume(parent, "parent", "first-business-result");
            assertResumedModelWait(parent, contexts, afterHandoff, resumed);
        } finally {
            ScriptedModelFactory.beforeResponse(() -> { });
        }
    }

    @Test
    void skillReceiptDoesNotSilenceLaterTaskOrSummary() throws Exception {
        var parent = statefulSession();
        var calls = new ArrayList<Map<String, Object>>();
        try (var progress = new ProgressNarrationCoordinator(context ->
                context.stage() == NarrationStage.MODEL_MAIN
                        ? java.util.Optional.of(NarrationPlan.sentences(List.of("正在处理后续任务。"),
                                java.time.Duration.ofSeconds(5), 1)) : java.util.Optional.empty(),
                new NarrationSettings(true, 16, java.time.Duration.ofSeconds(10)))) {
            var rail = new ProgressNarrationRail(progress, NarrationStage.MODEL_MAIN, PlanningNarrationContext::model);
            var ctx = RailTestSupport.plainCtx(parent);
            RailTestSupport.invoke(rail, ctx);
            var delegate = modelWaitDelegate(calls, progress);
            ScriptedModelFactory.reset(tool("approve", "confirm_action", operation("reserve", "B")),
                    tool("reserve", "call_versatile", operation("reserve", "B")));
            var request = new com.moaagent.agent.execution.LocalExecutionRequest("skill-agent", "cap.skill.test",
                    "预约场地", "办理", "todo-receipt", 1, "execution-receipt", "场地筛选预订");
            assertThat(delegate.start(parent, "parent", request).interruption()).isNotNull();
            assertThat(delegate.resume(parent, "parent", "确认").interruption().getExtraFields())
                    .containsEntry("_interrupt_kind", "a2a_delegate");
            assertThat(delegate.resume(parent, "parent", "reserve-result").interruption()).isNull();
            assertThat(parent.streams.stream().map(event -> Json.object(event.getPayload())))
                    .anySatisfy(event -> assertThat(event).containsEntry("event", "final_answer_chunk")
                            .containsEntry("content", "已收到业务回执。"));
            for (var phase : List.of(StagePlan.Phase.READY, StagePlan.Phase.COMPLETED)) {
                var plan = new StagePlan();
                plan.setPhase(phase);
                var next = new StagePlan.Todo();
                next.setId("next-task");
                next.setStatus(phase == StagePlan.Phase.READY ? StagePlan.Status.PENDING : StagePlan.Status.SUCCEEDED);
                plan.setTodos(List.of(next));
                StagePlanningRail.save(parent, plan);
                int beforeModel = parent.streams.size();
                synchronized (parent) {
                    rail.beforeModelCall(ctx);
                    rail.afterModelCall(ctx);
                }
                assertThat(parent.streams.stream().skip(beforeModel)
                        .map(event -> Json.object(event.getPayload()).get("event")))
                        .containsExactly("think_chunk", "think_end");
            }
            rail.afterInvoke(ctx);
            assertThat(ctx.hasForceFinishRequest()).isFalse();
            assertThat(calls).hasSize(1);
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    private com.moaagent.agent.skill.LocalSkillDelegate modelWaitDelegate(
            List<Map<String, Object>> calls,
            com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator progress) {
        return new com.moaagent.agent.skill.LocalSkillDelegate((execution, output) -> {
            try {
                return agent("first-wait-" + execution, calls, progress, () -> { }, output);
            } catch (java.io.IOException exception) {
                throw new java.io.UncheckedIOException(exception);
            }
        }, progress);
    }

    private static void configureInitialModelWait(
            RailTestSupport.RecordingSession parent, List<Map<String, Object>> calls) {
        ScriptedModelFactory.reset(tool("read", "read_file", Map.of("file_path", "recommend/SKILL.md")),
                tool("results", "skill_results", Map.of()),
                tool("recommend", "call_versatile", operation("recommend", "low risk")),
                tool("ask", "ask_user", Map.of("questions", List.of(Map.of("header", "选择",
                        "question", "请选择", "options", List.of())))));
        ScriptedModelFactory.beforeResponse(() -> {
            if (ScriptedModelFactory.calls() == 1) {
                org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() ->
                        parent.streams.stream().anyMatch(event ->
                                "think_chunk".equals(Json.object(event.getPayload()).get("event"))));
                assertThat(calls).isEmpty();
            }
        });
    }

    private static void assertInitialModelWait(
            RailTestSupport.RecordingSession parent,
            java.util.concurrent.CopyOnWriteArrayList<NarrationContext> contexts,
            com.moaagent.agent.execution.LocalAgentDelegate.Step step) {
        assertThat(step.interruption().getExtraFields()).containsEntry("_interrupt_kind", "a2a_delegate");
        assertThat(contexts).hasSize(1);
        assertThat(contexts.get(0).attributes()).containsEntry("action", "prepare");
        assertThat(contexts.get(0).attributes()).containsEntry("task_display_name", "场地筛选预订");
        var chunks = parent.streams.stream().map(event -> Json.object(event.getPayload()))
                .filter(event -> "think_chunk".equals(event.get("event"))).toList();
        assertThat(chunks.stream().map(event -> String.valueOf(event.get("content")))
                .collect(java.util.stream.Collectors.joining())).isEqualTo("正在为您准备办理。");
        assertThat(chunks).allSatisfy(event -> assertThat(event).containsOnlyKeys("event", "content"));
    }

    private static void configureResumeModelWait(
            RailTestSupport.RecordingSession parent, int afterHandoff) {
        ScriptedModelFactory.beforeResponse(() -> {
            org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(3)).until(() ->
                    parent.streams.stream().skip(afterHandoff).anyMatch(event -> {
                        return "think_chunk".equals(Json.object(event.getPayload()).get("event"));
                    }));
            assertThat(parent.streams.stream().map(event -> Json.object(event.getPayload())))
                    .anySatisfy(event -> assertThat(event).containsEntry("content", "已收到业务回执。"));
        });
    }

    private static void assertResumedModelWait(
            RailTestSupport.RecordingSession parent,
            java.util.concurrent.CopyOnWriteArrayList<NarrationContext> contexts,
            int afterHandoff,
            com.moaagent.agent.execution.LocalAgentDelegate.Step resumed) {
        assertThat(resumed.interruption()).isNotNull();
        var events = parent.streams.stream().skip(afterHandoff)
                .map(event -> Json.object(event.getPayload())).toList();
        var message = events.stream().filter(event -> "final_answer_chunk".equals(event.get("event")))
                .findFirst().orElseThrow();
        var continued = events.stream().filter(event -> "think_chunk".equals(event.get("event")))
                .findFirst().orElseThrow();
        assertThat(events.indexOf(continued)).isLessThan(events.indexOf(message));
        assertThat(events.stream().filter(event -> "interrupt_start".equals(event.get("event"))))
                .singleElement().satisfies(event -> assertThat(event.get("interrupt_id"))
                        .isEqualTo(com.moaagent.agent.execution.local.LocalDelegationIds.external("parent", "ask")));
        int afterQuestion = parent.streams.size();
        org.awaitility.Awaitility.await().during(java.time.Duration.ofMillis(300))
                .atMost(java.time.Duration.ofSeconds(2))
                .untilAsserted(() -> assertThat(parent.streams).hasSize(afterQuestion));
        assertThat(contexts).noneSatisfy(context -> assertThat(context.attributes())
                .containsEntry("action", "prepare"));
    }

    private static RailTestSupport.RecordingSession statefulSession() {
        return new RailTestSupport.RecordingSession() {
            private final Map<String, Object> state = new java.util.concurrent.ConcurrentHashMap<>();

            @Override
            public Object getState(String key) {
                return state.get(key);
            }

            @Override
            public void updateState(Map<String, Object> values) {
                state.putAll(values);
            }
        };
    }

    private com.openjiuwen.harness.deep_agent.DeepAgent agent(String agentId, List<Map<String, Object>> calls)
            throws java.io.IOException {
        return agent(agentId, calls,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(), () -> { });
    }

    private com.openjiuwen.harness.deep_agent.DeepAgent agent(String agentId, List<Map<String, Object>> calls,
            com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator progress, Runnable beforeResult)
            throws java.io.IOException {
        return agent(agentId, calls, progress, beforeResult,
                com.moaagent.agent.interaction.narration.NarrationOutput.sessionStream());
    }

    private com.openjiuwen.harness.deep_agent.DeepAgent agent(String agentId, List<Map<String, Object>> calls,
            com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator progress, Runnable beforeResult,
            com.moaagent.agent.interaction.narration.NarrationOutput output) throws java.io.IOException {
        for (String name : List.of("entry", "recommend", "refine", "select")) {
            Files.createDirectories(temporary.resolve(name));
            Files.writeString(temporary.resolve(name + "/SKILL.md"), "---\nname: " + name
                    + "\ndescription: Test skill\n---\n"
                    + ("entry".equals(name) ? "ENTRY_RULE" : "READ_" + name.toUpperCase(Locale.ROOT)));
        }
        Files.writeString(temporary.resolve("processor.py"), "processor");
        ScriptedModelFactory.ensureRegistered();
        Model model = new Model(ModelClientConfig.builder().clientProvider(ScriptedModelFactory.PROVIDER)
                .apiKey("test").apiBase("http://unused").build(),
                ModelRequestConfig.builder().modelName("test").build());
        var operations = Map.of("recommend", binding(SkillOperation.Type.A2A, false, false),
                "refine", binding(SkillOperation.Type.SCRIPT, false, false), "reserve", binding(SkillOperation
                        .Type.A2A, true, true));
        var agent = NativeSkillAgent.create(
                new NativeSkillAgent.Settings(agentId, temporary.resolve("workspace").toString(), 25),
                model, new SkillAssets(temporary.toString(), "entry"), operations,
                new NativeSkillAgent.ExecutionServices((session, source, input) -> {
                    beforeResult.run();
                    calls.add(new java.util.LinkedHashMap<>(input));
                    Object raw = input.get("result");
                    String value = "reserve-result".equals(raw) ? "receipt" : "first-business-result".equals(raw)
                            ? "A" : "B";
                    return Map.of("success", true, "data", Map.of("value", value),
                            "model_data", Map.of("value", value), "message", "已收到业务回执。");
                }, progress, output));
        return agent;
    }

    private SkillOperation binding(SkillOperation.Type type, boolean confirmation, boolean terminal) {
        var input = new java.util.LinkedHashMap<>(schema());
        if (confirmation) {
            input.put("properties", Map.of("value", Map.of("type", "string", "title", "CONFIRMATION_LABEL_ONLY")));
        }
        return new SkillOperation(type, "测试操作", "test-domain", "办理", "{value}", null, "processor.py",
                input, schema(), Map.of(), confirmation, terminal, 4, null, Map.of(), Map.of(), false,
                        null, schema());
    }

    static Map<String, Object> schema() {
        return Map.of("type", "object", "properties", Map.of("value", Map.of("type", "string")),
                "required", List.of("value"), "additionalProperties", false);
    }

    private static com.openjiuwen.core.foundation.llm.schema.AssistantMessage tool(String id, String name, Object
            args) {
        return ScriptedModelFactory.toolCall(id, name, Json.write(args));
    }

    private static Map<String, Object> operation(String name, String value) {
        return Map.of("operation", name, "arguments", Map.of("value", value));
    }

    private static ServeRequest request(String query) {
        var request = new ServeRequest();
        request.setConversationId("native-it-" + UUID.randomUUID());
        request.setMessages(message(query));
        return request;
    }

    private static List<Map<String, Object>> message(String text) {
        return List.of(Map.of("role", "user", "content", text));
    }
}
