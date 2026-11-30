/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.interaction.ConversationInteraction;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.skill.SkillOperation;
import com.moaagent.agent.skill.SkillScriptRunner;
import com.moaagent.agent.support.Json;
import com.moaagent.runtime.MoaApplication;
import com.moaagent.runtime.skill.NativeSkillProperties;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.spec.spi.AgentHandler;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 验证 NativeSkillHttp 的行为及回归场景。
 *
 * @since 0.1.0
 */
@SpringBootTest(classes = {MoaApplication.class, NativeSkillHttpIT.Fixture.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"moa.skill-agent.enabled=true", "openjiuwen.service.agent-id=moa-agent",
                "openjiuwen.service.a2a.remote-agents=",
                "moa.orchestration.workspace=target/native-l1-workspace",
                        "openjiuwen.service.llm.provider=moa-l1-scripted",
                "openjiuwen.service.llm.api-key=dummy", "openjiuwen.service.llm.api-base=http://127.0.0.1:9",
                "openjiuwen.service.llm.model-name=dummy"})
@AutoConfigureTestRestTemplate
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NativeSkillHttpIT {
    static {
        ScriptedModelFactory.ensureRegistered();
    }

    @Autowired
    TestRestTemplate rest;
    @Autowired
    A2ARemoteAgentCardRegistry registry;
    @Autowired
    ApplicationContext context;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    SkillScriptRunner scripts;
    @Autowired
    StageFlowIT.InteractionFixture interactions;

    @Test
    void singleHostedAgentResumesLocalQuestionsAndNestedRemoteWaits() {
        successProcessor();
        assertThat(context.getBeansOfType(AgentHandler.class)).hasSize(1);
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior("请输入业务验证码", true),
                new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            ScriptedModelFactory.reset(
                    ScriptedModelFactory.toolCall("ask", "ask_user", Json.write(Map.of("questions", List.of(Map
                            .of("question", "请选择服务"))))),
                    ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", "B")),
                    ScriptedModelFactory.toolCall("compute", "call_mcp", operation("compute", "B")));
            String conversation = "local-" + UUID.randomUUID();
            String waiting = post(conversation, launch());
            assertThat(waiting).contains("请选择服务", "todo_start").doesNotContain("SUCCEEDED", "a2a_delegate_local");
            String remoteWaiting = post(conversation, "B");
            assertThat(remoteWaiting).contains("请输入业务验证码").doesNotContain("SUCCEEDED");
            String completed = post(conversation, "123456");
            assertThat(completed).contains("todo_end", "SUCCEEDED", "公开完成话术")
                    .doesNotContain("PRIVATE_RAW_ANSWER", "FAILED", "scripted model turns exhausted");
            assertThat(downstream.seenQueries()).hasSize(2);
            assertThat(Json.object(downstream.seenQueries().get(0))).containsEntry("intent", "固定意图");
            assertThat(downstream.seenQueries().get(1)).isEqualTo("123456");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
            org.mockito.Mockito.verify(scripts).run(org.mockito.ArgumentMatchers.any(), org.mockito
                    .ArgumentMatchers.anyString(),
                    org.mockito.ArgumentMatchers.argThat(input -> Json.write(input.get("metadata"))
                            .contains("request-marker")),
                    org.mockito.ArgumentMatchers.any());
        }
    }

    @Test
    void nativeHandlerNonStreamingInterruptUsesSameLocalResumeCredentials() {
        successProcessor();
        AgentHandler handler = context.getBean(AgentHandler.class);
        assertThat(handler).isExactlyInstanceOf(
                com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler.class);
        ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("sync-ask", "ask_user",
                Json.write(Map.of("questions", List.of(Map.of("question", "同步交互"))))));
        var request = new com.openjiuwen.service.spec.dto.ServeRequest();
        request.setConversationId("sync-" + UUID.randomUUID());
        request.setMessages(List.of(Map.of("role", "user", "content", launch())));
        request.setStream(false);
        Map<String, Object> result = Json.object(handler.query(request).getResult());
        Map<String, Object> interruption = Json.object(result.get("_interrupt"));
        String external = String.valueOf(interruption.get("toolCallId"));
        assertThat(external).startsWith(com.moaagent.agent.execution.local.LocalDelegationIds.PREFIX);
        assertThat(com.moaagent.agent.execution.local.LocalDelegationIds.incoming(external, "response").getValue())
                .isEqualTo(Map.of(com.moaagent.agent.execution.local.LocalDelegationIds.CHILD_CALL, "sync-ask",
                        "answer", "response"));
        ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("compute", "call_mcp", operation("compute", "B")));
        request.setMessages(List.of(Map.of("role", "user", "content", "response")));
        request.setMetadata(Map.of("runtime.remoteToolResults", Map.of(external, "response")));
        String completed = Json.write(handler.query(request).getResult());
        assertThat(completed).doesNotContain("_interrupt", "FAILED");
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
        org.mockito.Mockito.verify(scripts).run(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyMap(),
                org.mockito.ArgumentMatchers.any());
        var recorded = interactions.events.stream().filter(event -> request.getConversationId()
                .equals(event.identity().conversationId())).toList();
        assertThat(recorded.stream().filter(event -> event.direction()
                == ConversationInteraction.Direction.USER_TO_AGENT)).extracting(ConversationInteraction::content)
                .containsExactly(launch(), "response");
        assertThat(recorded).filteredOn(event -> "interrupt_start".equals(event.event())).hasSize(1);
        var answer = recorded.get(recorded.size() - 1);
        assertThat(Json.object(answer.content())).containsEntry("protocol", "native_skill_v1")
                .containsEntry("success", true);
        assertThat(completed).contains(Json.write(answer.content()));
    }

    @Test
    void confirmedCancellationIsVisibleAndEndsParentAsCancelled() {
        ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("cancel", "cancel_skill", "{}"),
                ScriptedModelFactory.text("不应再次请求模型"));
        String conversation = "cancel-" + UUID.randomUUID();
        assertThat(post(conversation, launch())).contains("是否取消当前任务", "interrupt_start");
        int beforeResume = ScriptedModelFactory.calls();
        String cancelled = post(conversation, "确认");
        assertThat(cancelled).contains("final_answer_chunk", "已取消当前任务", "已完成的业务不会自动撤销",
                "todo_end", "CANCELLED")
                .doesNotContain("FAILED", "MODEL_ENDED_WITHOUT_VERIFIED_RESULT");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(beforeResume);
    }

    @Test
    void multipleRemoteCallsAndConfirmationStayInsideSameLocalExecution() {
        successProcessor();
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"),
                new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            ScriptedModelFactory.reset(
                    ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", "B")),
                    ScriptedModelFactory.toolCall("confirm", "confirm_action", operation("reserve", "B")),
                    ScriptedModelFactory.toolCall("reserve", "call_versatile", operation("reserve", "B")));
            String conversation = "confirm-" + UUID.randomUUID();
            String confirmation = post(conversation, launch());
            assertThat(confirmation).contains("确认执行", "interrupt_start").doesNotContain("PRIVATE_RAW_ANSWER");
            assertThat(downstream.seenQueries()).hasSize(1);
            String completed = post(conversation, "确认");
            assertThat(completed).contains("SUCCEEDED", "公开完成话术")
                    .doesNotContain("PRIVATE_RAW_ANSWER", "FAILED", "scripted model turns exhausted");
            assertThat(downstream.seenQueries()).hasSize(2);
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    @Test
    void failedProcessorFailsParentInsteadOfReenteringRouting() {
        org.mockito.Mockito.when(scripts.run(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers
                .anyString(),
                org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any())).thenReturn(Map
                        .of("success", false));
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", "C")));
            String failed = post("failure-" + UUID.randomUUID(), launch());
            assertThat(failed).contains("todo_end", "FAILED", "BUSINESS_EXECUTION_FAILED", "result_processor")
                    .doesNotContain("SUCCEEDED", "PRIVATE_RAW_ANSWER");
            assertThat(downstream.seenQueries()).hasSize(1);
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    @Test
    @Disabled("Release quarantine (PR #999): deep_agent_result exposes internal Skill inputs; "
            + "restore after output projection is fixed")
    void slowPlanWaitsForSkillAndResumesStageExecution() {
        successProcessor();
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            ScriptedModelFactory.reset(
                    ScriptedModelFactory.toolCall("plan", "stage_plan",
                            "{\"tasks\":[{\"query\":\"分阶段执行\",\"candidate_ids\":[\"cap.skill.demo\"]}]}"),
                    ScriptedModelFactory.toolCall("bind", "stage_bind_next", "{}"),
                    ScriptedModelFactory.toolCall("freeze", "stage_finalize", "{}"),
                    ScriptedModelFactory.toolCall("execute", "stage_execute_next", "{}"),
                    ScriptedModelFactory.toolCall("ask", "ask_user", Json.write(Map.of("questions", List.of(Map
                            .of("question", "慢路径参数"))))),
                    ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", "B")),
                    // read 为非终止操作；经授权的 compute 结束 Skill 后，由主 Agent 总结阶段结果。
                    ScriptedModelFactory.toolCall("complete", "call_mcp", operation("compute", "B")),
                    ScriptedModelFactory.text("分阶段执行完成"));
            String conversation = "slow-" + UUID.randomUUID();
            assertThat(post(conversation, "分阶段执行")).contains("慢路径参数").doesNotContain("SUCCEEDED");
            assertThat(post(conversation, "B")).contains("todo_end", "SUCCEEDED", "公开完成话术")
                    .doesNotContain("PRIVATE_RAW_ANSWER", "FAILED", "MISSING_SKILL_OUTCOME",
                            "scripted model turns exhausted");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    @Test
    void remoteIntentSwitchPropagatesThroughLocalSkillAndDomainMoa() {
        successProcessor();
        String signal = Json.write(Map.of("type", "versatile_handoff_not_in_scope", "query", "预订火车票"));
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior(signal));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", "B")));
            String blocked = post("switch-" + UUID.randomUUID(), launch());
            assertThat(blocked).contains("versatile_handoff_not_in_scope", "预订火车票", "SUSPENDED")
                    .doesNotContain("SUCCEEDED", "INTENT_SWITCH_REJECTED");
            assertThat(downstream.seenQueries()).hasSize(1);
            org.mockito.Mockito.verifyNoInteractions(scripts);
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
    }

    @Test
    void askUserAnswerCanTriggerModelSwitchAndPropagateToParent() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("ask-switch", "ask_user", Json.write(Map.of("questions", List.of(
                        Map.of("question", "请输入办理参数"))))),
                ScriptedModelFactory.toolCall("switch", "switch_intent", "{}"));
        String conversation = "ask-switch-" + UUID.randomUUID();
        assertThat(post(conversation, launch())).contains("请输入办理参数");
        String output = post(conversation, "预订火车票");
        assertThat(output).contains("versatile_handoff_not_in_scope", "预订火车票", "SUSPENDED")
                .doesNotContain("SUCCEEDED");
        org.mockito.Mockito.verifyNoInteractions(scripts);
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    void twoWaitingConversationsKeepIndependentCheckpoints() {
        successProcessor();
        var downstream = StubVersatileHandler.of(new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"),
                new StubVersatileHandler.Behavior("PRIVATE_RAW_ANSWER"));
        try (var server = StubVersatileApplication.start(downstream)) {
            register(server.getEnvironment().getProperty("local.server.port", Integer.class));
            String first = "first-" + UUID.randomUUID();
            String second = "second-" + UUID.randomUUID();
            ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("ask", "ask_user",
                    Json.write(Map.of("questions", List.of(Map.of("question", "第一会话参数"))))));
            assertThat(post(first, launch())).contains("第一会话参数");
            ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("ask", "ask_user",
                    Json.write(Map.of("questions", List.of(Map.of("question", "第二会话参数"))))));
            assertThat(post(second, launch())).contains("第二会话参数");
            for (String conversation : List.of(second, first)) {
                ScriptedModelFactory.reset(
                        ScriptedModelFactory.toolCall("read", "call_versatile", operation("read", conversation)),
                        ScriptedModelFactory.toolCall("compute", "call_mcp", operation("compute", conversation)));
                assertThat(post(conversation, "继续")).contains("SUCCEEDED")
                        .doesNotContain("PRIVATE_RAW_ANSWER", "FAILED", "scripted model turns exhausted");
                assertThat(ScriptedModelFactory.exhausted()).isTrue();
            }
            assertThat(Json.object(downstream.seenQueries().get(0))).containsEntry("query", second);
            assertThat(Json.object(downstream.seenQueries().get(1))).containsEntry("query", first);
        }
    }

    @Test
    void scriptOnlySkillCompletesLocallyAndNextExecutionUsesFreshState() {
        successProcessor();
        String conversation = "script-" + UUID.randomUUID();
        for (String expectedTodo : List.of("v1-todo-1", "v2-todo-1")) {
            ScriptedModelFactory.reset(ScriptedModelFactory.toolCall("compute", "call_mcp", operation("compute", "A")));
            assertThat(post(conversation, launch())).contains("SUCCEEDED", expectedTodo, "公开完成话术")
                    .doesNotContain("a2a_delegate_local", "PRIVATE_RAW_ANSWER");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        }
        org.mockito.Mockito.verify(scripts, org.mockito.Mockito.times(2)).run(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.argThat(input ->
                        Json.object(input.get("results")).isEmpty() && Integer.valueOf(0).equals(input
                                .get("revision"))),
                org.mockito.ArgumentMatchers.any());
    }

    private void successProcessor() {
        org.mockito.Mockito.when(scripts.run(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers
                .anyString(),
                org.mockito.ArgumentMatchers.anyMap(), org.mockito.ArgumentMatchers.any())).thenReturn(Map
                        .of("success", true,
                        "data", Map.of("value", "SAFE_RESULT"), "message", "公开完成话术"));
    }

    private void register(int port) {
        String url = "http://127.0.0.1:" + port + "/a2a";
        registry.register("test-domain", AgentCard.builder().name("test-domain").description("test")
                .provider(new AgentProvider("", "")).version("1.0")
                .capabilities(new AgentCapabilities(false, true, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                .skills(List.of(AgentSkill.builder().id("test").name("test").description("test").tags(List.of())
                        .build()))
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url, null, "1.0"))).url(url)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build(), 30, true);
    }

    private static String launch() {
        return Json.write(Map.of("query", "执行演示", "intent", "cap.skill.demo"));
    }
    private static String operation(String operation, String value) {
        return Json.write(Map.of("operation", operation, "arguments", Map.of("value", value)));
    }

    private String post(String conversation, String query) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM));
        headers.set("X-Test-Metadata", "request-marker");
        var response = rest.postForEntity("/v1/test/agents/moa-agent/conversations/" + conversation,
                new HttpEntity<>(Map.of("input", Map.of("query", query), "stream", true, "test_marker",
                        "request-marker"), headers), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        return response.getBody();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean
        StageFlowIT.InteractionFixture interactions() {
            return new StageFlowIT.InteractionFixture();
        }
        @Primary
        @Bean
        CandidatePack skillCandidates() {
            return new CandidatePack(List.of(new CandidateCard("cap.skill.demo", "演示", "演示", List.of(), List
                    .of(), "skill-agent",
                    "演示入口", CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL)));
        }
        @Primary
        @Bean
        TaskCardinalityAnalysis single() {
            return input -> input.query().contains("分阶段") ? TaskCardinality.MULTIPLE : TaskCardinality.SINGLE;
        }
        @Primary
        @Bean
        com.moaagent.agent.routing.recognition.IntentRecognition recall(CandidatePack pack) {
            return (query, session) -> query.query().contains("火车票") ? List.of()
                    : java.util.List.copyOf(pack.cards());
        }
        @Primary
        @Bean
        NativeSkillProperties nativeTestProperties() throws Exception {
            Path root = Path.of("target/native-http-assets").toAbsolutePath();
            Files.createDirectories(root.resolve("entry"));
            Files.writeString(root.resolve("entry/SKILL.md"),
                    "---\nname: entry\ndescription: test\n---\nRead and ask.");
            Files.writeString(root.resolve("process.py"), "processor");
            var read = new SkillOperation(SkillOperation.Type.A2A, "读取业务", "test-domain", "固定意图", "{value}",
                    null, "process.py", NativeSkillIT.schema(), NativeSkillIT.schema(),
                    Map.of("marker", "/body/test_marker"), false, false, 2);
            var reserve = new SkillOperation(SkillOperation.Type.A2A, "执行业务", "test-domain", "固定意图",
                    "{value}", null,
                    "process.py", NativeSkillIT.schema(), NativeSkillIT.schema(), Map.of(), true, true, 2);
            var compute = new SkillOperation(SkillOperation.Type.SCRIPT, "脚本计算", null, null, null, null,
                    "process.py", NativeSkillIT.schema(), NativeSkillIT.schema(), Map.of(), false, true, 2);
            return new NativeSkillProperties("skill-agent", "target/native-http-workspace", root.toString(),
                    "entry", 20, 30,
                    Map.of("read", read, "reserve", reserve, "compute", compute), "default", Map.of());
        }
    }
}
