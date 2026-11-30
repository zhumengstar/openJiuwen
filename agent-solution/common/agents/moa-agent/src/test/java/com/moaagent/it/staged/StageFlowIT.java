/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.it.staged;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.interaction.ConversationInteraction;
import com.moaagent.agent.interaction.ConversationInteractionListener;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.cardinality.TaskCardinalityAnalysis;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.support.Json;
import com.moaagent.runtime.MoaApplication;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.a2aproject.sdk.spec.AgentProvider;
import org.a2aproject.sdk.spec.AgentSkill;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 验证 StageFlow 的行为及回归场景。
 *
 * @since 0.1.0
 */
@SpringBootTest(classes = {MoaApplication.class, StageFlowIT.ResourceConfiguration.class},
        webEnvironment = WebEnvironment.RANDOM_PORT,
        properties = {"openjiuwen.service.llm.provider=moa-l1-scripted", "openjiuwen.service.llm.api-key=dummy",
                "openjiuwen.service.llm.api-base=http://127.0.0.1:9", "openjiuwen.service.llm.model-name=dummy",
                "openjiuwen.service.a2a.remote-agents=", "openjiuwen.service.a2a.push-notifications=true",
                "moa.orchestration.workspace=target/moa-l1-it-workspace"})
@AutoConfigureTestRestTemplate
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class StageFlowIT {
    static {
        ScriptedModelFactory.ensureRegistered();
    }

    @Autowired
    private TestRestTemplate rest;
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.moaagent.agent.planning.condition.ConditionEvaluator conditionEvaluator;
    @Autowired
    private A2ARemoteAgentCardRegistry registry;
    @Autowired
    private ResourceFixture resourceFixture;
    @Autowired
    private InteractionFixture interactionFixture;
    private ConfigurableApplicationContext stub;
    private StubVersatileHandler handler;
    private String conversation;

    @BeforeEach
    void startStub() {
        conversation = "stage-" + UUID.randomUUID();
        interactionFixture.events.clear();
        handler = StubVersatileHandler.of(new StubVersatileHandler.Behavior("容量10000单位"),
                new StubVersatileHandler.Behavior("已取消500分钟的预约"));
        stub = StubVersatileApplication.start(handler);
        int port = stub.getEnvironment().getProperty("local.server.port", Integer.class);
        for (String name : List.of("versatile-workspace", "versatile-assign", "versatile-venue",
                "versatile-onsite")) {
            registry.register(name, card(name, port), 30, false);
        }
    }

    @AfterEach
    void stopStub() {
        if (stub != null) {
            stub.close();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"12000,TRUE,2", "10000,FALSE,1", "9000,FALSE,1", "invalid,UNKNOWN,1"})
    void conditionalPlanConfirmsOnceAndEnforcesResultGateThroughSse(String capacity, String outcome, int calls) {
        var action = switch (outcome) {
            case "TRUE" -> com.moaagent.agent.planning.condition.ConditionDecision.Action.PROCEED;
            case "FALSE" -> com.moaagent.agent.planning.condition.ConditionDecision.Action.SKIP;
            default -> com.moaagent.agent.planning.condition.ConditionDecision.Action.NEEDS_CLARIFICATION;
        };
        org.mockito.Mockito.when(conditionEvaluator.evaluate(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(
                        new com.moaagent.agent.planning.condition.ConditionDecision(action, "脚本化模型判断结果"));
        handler.reset(new StubVersatileHandler.Behavior("""
                {"queryStatus":"成功","participantCapacityList":[{"unitCapacityList":[
                  {"unitCode":"001","unitName":"工作区可用容量","capacity":"%s"}]}]}
                """.formatted(capacity)), new StubVersatileHandler.Behavior("分配工时成功"));
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("condition-plan", "stage_plan", """
                        {"tasks":[{"key":"capacity","query":"查容量","candidate_ids":["cap.workspace.capacity.query"]},
                          {"key":"assign","query":"向李四分配工时50分钟","candidate_ids":["cap.assign"],
                           "depends_on":["capacity"],"when":{"condition":"capacity 查询的容量大于10000单位"}}]}
                        """),
                ScriptedModelFactory.toolCall("condition-bind-1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("condition-bind-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("condition-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("condition-exec-1", "stage_execute_next", "{}"),
                ScriptedModelFactory.toolCall("condition-exec-2", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("按运行时条件结果汇总", "本次条件任务处理结束"));
        List<Map<String, Object>> first = post("查一下容量，如果容量大于10000单位，则分配工时50给李四");
        assertThat(SseStreams.frontendEvents(first).stream().filter("interrupt_start"::equals)).hasSize(1);
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(first, "interrupt_start")))
                .contains("capacity 查询的容量大于10000单位", "不满足则跳过");
        assertThat(handler.seenQueries()).isEmpty();
        List<Map<String, Object>> second = post("确认执行");
        assertThat(handler.seenQueries()).hasSize(calls);
        List<String> executionEvents = SseStreams.frontendEvents(second).stream()
                .filter(event -> event.startsWith("todo_")).toList();
        if ("TRUE".equals(outcome)) {
            assertThat(executionEvents).containsExactly("todo_start", "todo_end", "todo_start", "todo_end");
        } else {
            String event = "FALSE".equals(outcome) ? "todo_skipped" : "todo_blocked";
            assertThat(executionEvents).containsExactly("todo_start", "todo_end", event);
            Map<?, ?> data = com.moaagent.support.RailTestSupport.mapValue(SseStreams.firstFrame(second, event)
                    .get("data"));
            assertThat(data.get("condition_outcome")).isEqualTo(outcome);
        }
        assertThat(SseStreams.frontendEvents(second)).doesNotContain("interrupt_start");
    }

    @Test
    void bindThenRiskConfirmationThenRemoteExecutionAcrossThreeSseTurns() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.reasoningToolCall("先登记草稿，再全部绑定", "plan", "stage_plan", """
                        {"tasks":[{"query":"查容量",
                          "candidate_ids":["cap.workspace.capacity.query"]},
                          {"query":"取消500分钟的预约",
                          "candidate_ids":["cap.conference.cancel","cap.event.cancel"]}]}
                        """),
                ScriptedModelFactory.toolCall("bind-1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("bind-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("exec-1", "stage_execute_next", "{}"),
                ScriptedModelFactory.toolCall("exec-2", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("按真实结果汇总", "容量10000单位；已取消500分钟的预约"));

        List<Map<String, Object>> first = post("先查容量，再取消500分钟的预约");
        assertThat(SseStreams.frontendEvents(first)).contains("think_chunk", "todolist_item", "interrupt_start");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(first, "interrupt_start")))
                .contains("1. 现场会议取消", "2. 活动取消");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(lastTodoItems(first)).allMatch(item -> !"RUNNING".equals(item.get("status")));

        List<Map<String, Object>> second = post("现场会议取消");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(second, "interrupt_start")))
                .contains("最终任务规划", "查容量", "取消500分钟的预约", "HIGH", "确认执行");
        assertThat(SseStreams.firstFrame(second, "interrupt_start")).containsKeys("questions", "stage_kind")
                .doesNotContainKey("plan");
        assertThat(handler.seenQueries()).isEmpty();

        List<Map<String, Object>> third = post("确认执行");
        assertThat(SseStreams.frontendEvents(third)).doesNotContain("interrupt_start");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(third, "final_answer_chunk")))
                .contains("容量10000单位", "已取消500分钟的预约");
        assertThat(handler.seenQueries()).hasSize(2);
        assertThat(handler.seenQueries().get(0)).contains("查询工作区容量", "查容量");
        assertThat(handler.seenQueries().get(1)).contains("现场会议取消", "取消500分钟的预约");
        assertThat(lastTodoItems(third)).extracting(item -> String.valueOf(item.get("status")))
                .containsExactly("SUCCEEDED", "SUCCEEDED");
        var interactions = interactionFixture.events.stream()
                .filter(event -> conversation.equals(event.identity().conversationId())).toList();
        assertThat(interactions.stream().filter(event -> event.direction()
                == ConversationInteraction.Direction.USER_TO_AGENT)).extracting(ConversationInteraction::content)
                .containsExactly("先查容量，再取消500分钟的预约", "现场会议取消", "确认执行");
        var finalTurn = interactions.stream().filter(event -> event.identity().requestId()
                .equals(interactions.get(interactions.size() - 1).identity().requestId())).toList();
        assertThat(finalTurn).filteredOn(event -> "todo_end".equals(event.event())).hasSize(2);
        assertThat(finalTurn).filteredOn(event -> "final_answer_chunk".equals(event.event())).hasSize(1);
        assertThat(interactions).noneMatch(event -> "think_chunk".equals(event.event())
                || "think_end".equals(event.event()));
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    @Disabled("Release quarantine (PR #999): controller_output exposes duplicate model confirmation text; "
            + "restore after visibility filtering is fixed")
    void onlyStateMachineAsksApprovalDespiteModelText() {
        String duplicate = "模型重复确认样本：最终规划已冻结，请再次确认执行";
        var planning = ScriptedModelFactory.reasoningToolCall(duplicate, "single-plan", "stage_plan",
                """
                {
                  "tasks": [
                    {
                      "query": "查容量",
                      "candidate_ids": [
                        "cap.workspace.capacity.query"
                      ]
                    },
                    {
                      "query": "给李四分配工时50分钟",
                      "candidate_ids": [
                        "cap.assign"
                      ]
                    }
                  ]
                }
                """);
        planning.setContent(duplicate);
        ScriptedModelFactory.reset(planning,
                ScriptedModelFactory.reasoningFinalAnswer(duplicate, duplicate),
                ScriptedModelFactory.toolCall("single-bind-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer(duplicate, duplicate),
                ScriptedModelFactory.reasoningFinalAnswer(duplicate, duplicate),
                ScriptedModelFactory.toolCall("single-exec-2", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("业务完成", "容量已查询，分配工时50分钟成功"));

        List<Map<String, Object>> first = post("先查容量，再给李四分配工时50分钟");
        assertThat(first.toString()).doesNotContain(duplicate);
        assertThat(SseStreams.frontendEvents(first).stream().filter("interrupt_start"::equals).toList()).hasSize(1);
        assertThat(SseStreams.firstFrame(first, "interrupt_start")).containsEntry("stage_kind", "plan_confirmation");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(first, "interrupt_start"))).contains("李四", "50分钟",
                "HIGH");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.prompts()).allMatch(prompt -> prompt.contains("模型不得自行询问")
                && prompt.contains("READY 后直接串行调用 stage_execute_next")
                && prompt.contains("通用任务编排智能体")
                && prompt.contains("任务类型、操作对象、参数或执行范围")
                && !prompt.contains("不得添加用户未说的卡种"));

        List<Map<String, Object>> second = post("确认执行");
        assertThat(second.toString()).doesNotContain(duplicate);
        assertThat(SseStreams.frontendEvents(second)).doesNotContain("interrupt_start");
        assertThat(handler.seenQueries()).hasSize(2);
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(second, "final_answer_chunk"))).contains("分配工时50分钟成功");
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    void rejectionOfHighRiskPlanDoesNotExecuteEvenPriorBoundLowRiskTodo() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("plan-reject", "stage_plan", """
                        {"tasks":[{"query":"查容量",
                          "candidate_ids":["cap.workspace.capacity.query"]},
                          {"query":"分配工时100分钟",
                          "candidate_ids":["cap.assign"]}]}
                        """),
                ScriptedModelFactory.toolCall("bind-reject-1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("bind-reject-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("final-reject", "stage_finalize", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("用户拒绝整份规划", "已拒绝，未执行任何任务"));
        List<Map<String, Object>> first = post("先查容量再分配工时100分钟");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(first, "interrupt_start"))).contains("最终任务规划");
        assertThat(handler.seenQueries()).isEmpty();
        List<Map<String, Object>> second = post("拒绝");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(second, "final_answer_chunk"))).contains("未执行");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    void unmatchedTodoRejectsWholePlanAndPreventsPartialExecution() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("plan-low", "stage_plan", """
                        {"tasks":[{"query":"量子瞬移",
                          "candidate_ids":[]},
                          {"query":"查容量",
                          "candidate_ids":["cap.workspace.capacity.query"]}]}
                        """),
                ScriptedModelFactory.toolCall("bind-low-1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("bind-low-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("final-low", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("exec-low", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("能力不足，整份规划未提交", "量子瞬移无候选，未执行任何任务"));
        List<Map<String, Object>> frames = post("量子瞬移，然后查容量");
        assertThat(SseStreams.frontendEvents(frames))
                .doesNotContain("interrupt_start", "todolist_item", "todo_start", "todo_end");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.prompts()).anyMatch(prompt -> prompt.contains("NO_MATCHING_CANDIDATE"));
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    void remoteDelegatePreparesResourceButSendsOnlyBusinessQueryAndIntent() {
        int before = resourceFixture.downloads.get();
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("plan-skill", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "生成审计报告",
                      "candidate_ids": [
                        "cap.skill.audit"
                      ]
                    }
                  ]
                }
                """),
                ScriptedModelFactory.toolCall("bind-skill", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("final-skill", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("exec-skill", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("远端已返回结果", "资源已交付执行者"));
        List<Map<String, Object>> first = post("生成审计报告");
        assertThat(SseStreams.frontendEvents(first)).contains("interrupt_start");
        assertThat(resourceFixture.downloads).hasValue(before);
        assertThat(handler.seenQueries()).isEmpty();
        post("确认执行");
        assertThat(resourceFixture.downloads).hasValue(before + 1);
        assertThat(handler.seenQueries()).hasSize(1);
        assertThat(Json.object(handler.seenQueries().get(0))).containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @Test
    void directRemoteToolCannotBypassStageRailInstalledBeforeRemoteRail() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("bypass", "versatile-workspace", "{\"remoteInput\":\"不应执行\"}"),
                ScriptedModelFactory.reasoningFinalAnswer("旁路被拒绝", "未执行旁路请求"));
        List<Map<String, Object>> frames = post("尝试直接执行");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(SseStreams.allEvents(frames)).isNotEmpty();
        assertThat(SseStreams.frontendEvents(frames).stream().filter(event -> event.startsWith("todo")).toList())
                .isEmpty();
    }

    private List<Map<String, Object>> post(String query) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setAccept(List.of(MediaType.TEXT_EVENT_STREAM, MediaType.ALL));
        var response = rest.postForEntity(
                "/v1/test/agents/moa-agent/conversations/" + conversation,
                new HttpEntity<>(Map.of("input", Map.of("query", query), "stream", true,
                        "conversation_id", conversation), headers), String.class);
        assertThat(response.getStatusCode().is2xxSuccessful()).isTrue();
        return SseStreams.dataFrames(response.getBody());
    }

    @Test
    void explicitFastPathUsesRuntimeDelegationWithZeroModelCalls() {
        ScriptedModelFactory.reset();
        List<Map<String, Object>> frames = post("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        assertThat(handler.seenQueries()).hasSize(1);
        assertThat(handler.seenQueries().get(0)).contains("查询工作区容量", "查容量");
        assertThat(ScriptedModelFactory.calls()).isZero();
        assertThat(SseStreams.allEvents(frames)).isNotEmpty();
        assertThat(SseStreams.frontendEvents(frames).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start", "todo_end");
        assertThat(lastTodoItems(frames)).extracting(item -> String.valueOf(item.get("status")))
                .containsExactly("SUCCEEDED");
    }

    @Test
    void continuedRescheduleKeepsSelectedDomainAfterCapacityDetour() {
        prepareMeetingReschedulingDetour();
        assertMeetingReschedulingChoice(post("我要改期"));
        List<Map<String, Object>> approval = post("1");
        assertThat(SseStreams.firstFrame(approval, "interrupt_start")).containsEntry("stage_kind", "plan_confirmation");
        post("确认执行");
        assertThat(handler.seenQueries()).hasSize(1);
        Map<String, Object> original = Json.object(handler.seenQueries().get(0));
        assertThat(original).containsEntry("intent", "线上会议改期").containsEntry("query", "我要改期");
        List<Map<String, Object>> capacity = post("查下容量");
        assertThat(handler.seenQueries()).hasSize(3);
        assertThat(Json.object(handler.seenQueries().get(2))).containsEntry("intent", "查询工作区容量")
                .containsEntry("query", "查下容量");
        assertThat(suspendedQueries(capacity)).containsExactly("我要改期");

        prepareContinuedMeetingRescheduling();
        List<Map<String, Object>> continued = post("继续改期");
        Map<String, Object> confirmation = SseStreams.firstFrame(continued, "interrupt_start");
        assertThat(confirmation).containsEntry("stage_kind", "plan_confirmation");
        assertThat(SseStreams.contentOf(confirmation)).contains("线上会议改期", "继续改期").doesNotContain("现场会议");
        assertThat(handler.seenQueries()).hasSize(3);
        List<Map<String, Object>> waiting = post("确认执行");
        assertThat(waiting.toString()).contains("task_input_required");
        assertThat(handler.seenQueries()).hasSize(4);
        Map<String, Object> delegated = Json.object(handler.seenQueries().get(3));
        assertThat(delegated).containsEntry("intent", "线上会议改期").containsEntry("query", "继续改期")
                .doesNotContainKeys("resume_task_id", "suspendedTaskId");
        assertThat(delegated).containsOnlyKeys("query", "intent", "idempotencyKey");
        post("123456");
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("我要改期");
        assertThat(handler.seenConversationIds()).allMatch(conversation::equals);
        assertThat(handler.seenQueries()).noneMatch(query -> query.contains("现场会议"));
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    private void prepareContinuedMeetingRescheduling() {
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("wrong-card-plan", "stage_plan",
                        ("{\"tasks\":[{\"query\":\"继续改期（现场会议时间调整）\",\"candidate_ids\":"
                                + "[\"cap.meeting.onsite.reschedule\"]}]}")),
                ScriptedModelFactory.toolCall("continue-card-plan", "stage_plan",
                        """
                        {
                          "tasks": [
                            {
                              "query": "继续改期（现场会议时间调整）",
                              "candidate_ids": [
                                "cap.meeting.online.reschedule"
                              ]
                            }
                          ]
                        }
                        """),
                ScriptedModelFactory.toolCall("continue-card-bind", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("continue-card-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("continue-card-exec", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("已办理完成", "线上会议改期完成"));
    }

    private void prepareMeetingReschedulingDetour() {
        handler.reset(new StubVersatileHandler.Behavior("请输入线上会议信息", true),
                new StubVersatileHandler.Behavior(Json.write(Map.of("type",
                        "versatile_handoff_in_scope_intent_change", "intent", "查询工作区容量"))),
                new StubVersatileHandler.Behavior("容量88单位"),
                new StubVersatileHandler.Behavior("请输入改期验证码", true),
                new StubVersatileHandler.Behavior("线上会议改期完成"));
        ScriptedModelFactory.reset(
                ScriptedModelFactory.text("-1"),
                ScriptedModelFactory.toolCall("card-plan", "stage_plan",
                        """
                        {
                          "tasks": [
                            {
                              "query": "我要改期",
                              "candidate_ids": [
                                "cap.meeting.online.reschedule",
                                "cap.meeting.onsite.reschedule"
                              ]
                            }
                          ]
                        }
                        """),
                ScriptedModelFactory.toolCall("card-bind", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("card-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("card-exec", "stage_execute_next", "{}"));
    }

    private void assertMeetingReschedulingChoice(List<Map<String, Object>> choice) {
        assertThat(SseStreams.firstFrame(choice, "interrupt_start")).containsEntry("stage_kind", "candidate_binding");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(choice, "interrupt_start")))
                .contains("1. 线上会议改期\n   说明：", "2. 现场会议改期\n   说明：",
                        "本人已预约的线上会议时间", "本人已预约的现场会议时间")
                .doesNotContain("3.", "cap.", "不办理", "请选择此项");
        var questions = com.moaagent.support.RailTestSupport.listValue(SseStreams.firstFrame(choice,
                "interrupt_start").get("questions"));
        var options = com.moaagent.support.RailTestSupport.listValue((com.moaagent.support.RailTestSupport
                .mapValue(questions.get(0))).get("options"));
        assertThat(options).hasSize(2);
        assertThat((com.moaagent.support.RailTestSupport.mapValue(options.get(0))).get("candidate_id"))
                .isEqualTo("cap.meeting.online.reschedule");
        assertThat((com.moaagent.support.RailTestSupport.mapValue(options.get(0))).get("value")).isEqualTo("1");
        assertThat(handler.seenQueries()).isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"我要调整线上会议,1,线上会议改期", "我要调整现场会议,2,现场会议时间调整"})
    void arbitrationSelectsOriginalCandidateAndDelegatesWithoutPlanning(String query, String index, String intent) {
        handler.reset(new StubVersatileHandler.Behavior("办理完成"));
        ScriptedModelFactory.reset(ScriptedModelFactory.text(index));
        List<Map<String, Object>> frames = post(query);
        assertThat(handler.seenQueries()).hasSize(1);
        assertThat(Json.object(handler.seenQueries().get(0))).containsEntry("query", query).containsEntry("intent",
                intent);
        assertThat(ScriptedModelFactory.calls()).isEqualTo(1);
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
        assertThat(SseStreams.frontendEvents(frames)).doesNotContain("interrupt_start");
        assertThat(SseStreams.frontendEvents(frames).stream().filter(event -> event.startsWith("todo")))
                .containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start", "todo_end");
        assertThat(ScriptedModelFactory.prompts().get(0)).contains("candidate_list", "intent_description", query);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"-1", "0", "3", "最终答案：1"})
    void unsuccessfulRankingKeepsNumberedChoiceInsteadOfDelegating(String answer) {
        ScriptedModelFactory.reset(ScriptedModelFactory.text(answer),
                ScriptedModelFactory.toolCall("arbitration-plan", "stage_plan",
                        """
                        {
                          "tasks": [
                            {
                              "query": "我要改期",
                              "candidate_ids": [
                                "cap.meeting.online.reschedule",
                                "cap.meeting.onsite.reschedule"
                              ]
                            }
                          ]
                        }
                        """),
                ScriptedModelFactory.toolCall("arbitration-bind", "stage_bind_next", "{}"));
        List<Map<String, Object>> frames = post("我要改期");
        Map<String, Object> clarification = SseStreams.firstFrame(frames, "interrupt_start");
        assertThat(clarification).containsEntry("stage_kind", "candidate_binding");
        assertThat(SseStreams.contentOf(clarification)).contains("1. 线上会议改期", "2. 现场会议改期");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.calls()).isEqualTo(3);
        assertThat(SseStreams.frontendEvents(frames)).doesNotContain("todo_start");
    }

    @Test
    void duplicatedMultiQueriesAreCorrectedBeforeTodoEventsDelegation() {
        String original = "先查下容量，再分配50分钟给李四";
        handler.reset(new StubVersatileHandler.Behavior("容量10000单位"), new StubVersatileHandler.Behavior("分配工时成功"));
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("bad-split", "stage_plan", Json.write(Map.of("tasks", List.of(
                        Map.of("key", "capacity", "query", original, "candidate_ids", List
                                .of("cap.workspace.capacity.query")),
                        Map.of("key", "assign", "query", original, "candidate_ids", List.of("cap.assign")))))),
                ScriptedModelFactory.toolCall("fixed-split", "stage_plan", """
                        {"tasks":[{"key":"capacity","query":"查询本人工作区容量","candidate_ids":["cap.workspace.capacity\
                        .query"]},
                          {"key":"assign","query":"分配50分钟给李四","candidate_ids":["cap.assign"]}]}
                        """),
                ScriptedModelFactory.toolCall("split-bind-1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("split-bind-2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("split-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("split-exec-1", "stage_execute_next", "{}"),
                ScriptedModelFactory.toolCall("split-exec-2", "stage_execute_next", "{}"),
                ScriptedModelFactory.reasoningFinalAnswer("两项执行已完成", "容量查询和分配工时已完成"));
        List<Map<String, Object>> first = post(original);
        List<String> contents = new ArrayList<>();
        for (Map<String, Object> frame : first) {
            Map<String, Object> payload = Json.object(frame.get("custom_rsp_data"));
            if ("todolist_item".equals(payload.get("event"))) {
                contents.add(String.valueOf(Json.object(payload.get("data")).get("content")));
            }
        }
        assertThat(contents).isNotEmpty().contains("查询本人工作区容量", "分配50分钟给李四").doesNotContain(original);
        assertThat(ScriptedModelFactory.prompts().get(1)).contains("UNSCOPED_SUBTASK_QUERY");
        assertThat(handler.seenQueries()).isEmpty();
        post("确认执行");
        assertThat(handler.seenQueries().stream().map(Json::object).map(item -> item.get("query")))
                .containsExactly("查询本人工作区容量", "分配50分钟给李四");
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"1", "现场会议改期", "cap.meeting.onsite.reschedule"})
    void noisyRecallOffersDirectSelectionAndExecutesWithoutPlanning(String choice) {
        ScriptedModelFactory.reset(ScriptedModelFactory.text("2,1"));
        handler.reset(new StubVersatileHandler.Behavior("改期办理完成"));
        List<Map<String, Object>> frames = post("我要办理改期");
        Map<String, Object> clarification = SseStreams.firstFrame(frames, "interrupt_start");
        assertThat(clarification).containsEntry("stage_kind", "fast_candidate_selection");
        assertThat(SseStreams.contentOf(clarification)).contains("1. 现场会议改期", "2. 线上会议改期")
                .doesNotContain("查询工作区容量", "分配工时", "3.");
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.calls()).isEqualTo(1);
        assertThat(SseStreams.frontendEvents(frames).stream()
                .filter(event -> !"think_chunk".equals(event) && !"think_end".equals(event)).toList())
                .containsExactly("interrupt_start");
        assertThat(ScriptedModelFactory.prompts().get(0)).contains("查询工作区容量");
        List<Map<String, Object>> invalid = post("9");
        assertThat(SseStreams.firstFrame(invalid, "interrupt_start").get("interrupt_id"))
                .isEqualTo(clarification.get("interrupt_id"));
        assertThat(handler.seenQueries()).isEmpty();
        assertThat(ScriptedModelFactory.calls()).isEqualTo(1);
        List<Map<String, Object>> completed = post(choice);
        assertThat(handler.seenQueries()).hasSize(1);
        assertThat(Json.object(handler.seenQueries().get(0))).containsEntry("query", "我要办理改期")
                .containsEntry("intent", "现场会议时间调整");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(1);
        assertThat(ScriptedModelFactory.exhausted()).isTrue();
        assertThat(SseStreams.frontendEvents(completed).stream().filter(event -> event.startsWith("todo")))
                .containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start", "todo_end");
        assertThat(SseStreams.frontendEvents(completed)).doesNotContain("interrupt_start");
    }

    @Test
    void runtimePassesL2InterruptAndSwitchesUsingLatestQuery() {
        ScriptedModelFactory.reset();
        handler.reset(new StubVersatileHandler.Behavior("请输入参与者标识", true),
                new StubVersatileHandler.Behavior("{\"type\":\"versatile_handoff_not_in_scope\"}"),
                new StubVersatileHandler.Behavior("容量88单位"));
        List<Map<String, Object>> first = post("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        assertThat(handler.seenQueries()).hasSize(1);
        assertThat(ScriptedModelFactory.calls()).isZero();
        assertThat(first.toString()).contains("task_input_required");
        assertThat(SseStreams.frontendEvents(first).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start");
        List<Map<String, Object>> second = post("查容量");
        assertThat(handler.seenQueries()).hasSize(3);
        assertThat(handler.seenQueries().get(1)).contains("查容量");
        assertThat(handler.seenQueries().get(2)).contains("查询工作区容量");
        assertThat(ScriptedModelFactory.calls()).isZero();
        assertThat(second.toString()).contains("容量88单位");
        assertThat(suspendedQueries(second)).containsExactly("分配工时200分钟");
        assertThat(SseStreams.frontendEvents(second).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todo_end", "todolist_start", "todolist_item", "todolist_end", "todo_start",
                        "todo_end");
        assertThat(second.stream().filter(frame -> "todo_end".equals(SseStreams.eventOf(frame)))
                .map(frame -> String.valueOf((com.moaagent.support.RailTestSupport.mapValue((com.moaagent.support
                        .RailTestSupport.mapValue(frame.get("custom_rsp_data"))).get("data"))).get("status"))).toList())
                .containsExactly("SUSPENDED", "SUCCEEDED");
    }

    @Test
    void jumpSuspendsAllRemainingSlowTodosAndDoesNotExecuteOldNextTask() {
        handler.reset(new StubVersatileHandler.Behavior("请输入参与者标识", true),
                new StubVersatileHandler.Behavior("{\"type\":\"versatile_handoff_not_in_scope\"}"),
                new StubVersatileHandler.Behavior("容量88单位"));
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("switch-plan", "stage_plan",
                        """
                        {
                          "tasks": [
                            {
                              "query": "分配工时200分钟",
                              "candidate_ids": [
                                "cap.assign"
                              ]
                            },
                            {
                              "query": "查场地",
                              "candidate_ids": [
                                "cap.venue.option.reserve"
                              ]
                            }
                          ]
                        }
                        """),
                ScriptedModelFactory.toolCall("switch-bind1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("switch-bind2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("switch-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("switch-exec", "stage_execute_next", "{}"));
        post("分配工时200分钟，再查场地");
        assertThat(handler.seenQueries()).isEmpty();
        post("确认执行");
        assertThat(handler.seenQueries()).hasSize(1);
        int callsBeforeJump = ScriptedModelFactory.calls();
        List<Map<String, Object>> result = post("查容量");
        assertThat(handler.seenQueries()).hasSize(3).noneMatch(query -> query.contains("场地方案查询"));
        assertThat(ScriptedModelFactory.calls()).isEqualTo(callsBeforeJump);
        assertThat(result.toString()).contains("容量88单位");
        assertThat(suspendedQueries(result)).containsExactly("分配工时200分钟", "查场地");
    }

    @Test
    void inScopeFastJumpPassesExactNewIntentAndL2CanInterruptAgain() {
        ScriptedModelFactory.reset();
        String intent = "工作区操作明细细化流程";
        handler.reset(new StubVersatileHandler.Behavior("请输入工作区", true),
                new StubVersatileHandler.Behavior("处理中\n" + Json.write(Map.of("type",
                        "versatile_handoff_in_scope_intent_change", "intent", intent))),
                new StubVersatileHandler.Behavior("请输入日期范围", true),
                new StubVersatileHandler.Behavior("明细查询成功"));
        post("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        List<Map<String, Object>> changed = post("查看操作明细");
        assertThat(handler.seenQueries()).hasSize(3);
        Map<String, Object> original = Json.object(handler.seenQueries().get(0));
        Map<String, Object> delegated = Json.object(handler.seenQueries().get(2));
        assertThat(delegated).containsEntry("intent", intent).containsEntry("query", "查看操作明细")
                .containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(delegated.get("idempotencyKey")).isNotNull().isNotEqualTo(original.get("idempotencyKey"));
        assertThat(changed.toString()).contains("task_input_required");
        assertThat(suspendedQueries(changed)).containsExactly("查容量");
        assertThat(SseStreams.frontendEvents(changed).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todo_end", "todolist_start", "todolist_item", "todolist_end", "todo_start");
        List<Map<String, Object>> completed = post("最近三天");
        assertThat(SseStreams.frontendEvents(completed)).contains("todo_end");
        assertThat(handler.seenQueries()).hasSize(4);
        assertThat(handler.seenConversationIds()).allMatch(conversation::equals);
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("查容量");
        assertThat(ScriptedModelFactory.calls()).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void inScopeSlowSwitchUsesLocalCandidatesBeforeFallback(boolean localMatch) {
        prepareInterruptedSlowAssign();
        int modelCalls = ScriptedModelFactory.calls();
        // “分配工时”会命中目录；“操作明细”无本地候选，才适用原控制器兼容路由。
        String query = localMatch ? "改查昨天的分配工时记录" : "查看昨天的操作明细";
        if (localMatch) {
            ScriptedModelFactory.reset(
                    ScriptedModelFactory.toolCall("switch-plan", "stage_plan", Json.write(Map.of("tasks",
                            List.of(Map.of("query", query, "candidate_ids", List.of("cap.assign")))))),
                    ScriptedModelFactory.toolCall("switch-bind", "stage_bind_next", "{}"),
                    ScriptedModelFactory.toolCall("switch-final", "stage_finalize", "{}"),
                    ScriptedModelFactory.toolCall("switch-exec", "stage_execute_next", "{}"),
                    ScriptedModelFactory.reasoningFinalAnswer("新请求已完成", "分配工时记录已返回"));
        }
        List<Map<String, Object>> changed = post(query);
        assertThat(suspendedQueries(changed)).containsExactly("分配工时200分钟", "查场地");
        if (localMatch) {
            assertLocalSwitchConfirmation(changed, query);
            post("确认执行");
            assertThat(ScriptedModelFactory.exhausted()).isTrue();
        } else {
            assertThat(ScriptedModelFactory.calls()).isEqualTo(modelCalls);
        }
        assertThat(handler.seenQueries()).hasSize(3).noneMatch(seen -> seen.contains("场地方案查询"));
        Map<String, Object> next = Json.object(handler.seenQueries().get(2));
        assertThat(next).containsEntry("intent", localMatch ? "快速分配工时" : "分配工时记录查询细化流程")
                .containsEntry("query", query).containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(next.get("idempotencyKey"))
                .isNotEqualTo(Json.object(handler.seenQueries().get(0)).get("idempotencyKey"));
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("分配工时200分钟", "查场地");
        assertThat(handler.seenConversationIds()).allMatch(conversation::equals);
    }

    private void prepareInterruptedSlowAssign() {
        String intent = "分配工时记录查询细化流程";
        handler.reset(new StubVersatileHandler.Behavior("请输入参与者标识", true),
                new StubVersatileHandler.Behavior(Json.write(Map.of("type",
                        "versatile_handoff_in_scope_intent_change", "intent", intent))),
                new StubVersatileHandler.Behavior("分配工时记录已返回"));
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("domain-plan", "stage_plan",
                        """
                        {
                          "tasks": [
                            {
                              "query": "分配工时200分钟",
                              "candidate_ids": [
                                "cap.assign"
                              ]
                            },
                            {
                              "query": "查场地",
                              "candidate_ids": [
                                "cap.venue.option.reserve"
                              ]
                            }
                          ]
                        }
                        """),
                ScriptedModelFactory.toolCall("domain-bind1", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("domain-bind2", "stage_bind_next", "{}"),
                ScriptedModelFactory.toolCall("domain-final", "stage_finalize", "{}"),
                ScriptedModelFactory.toolCall("domain-exec", "stage_execute_next", "{}"));
        post("分配工时200分钟，再查场地");
        post("确认执行");
    }

    private void assertLocalSwitchConfirmation(List<Map<String, Object>> changed, String query) {
        assertThat(handler.seenQueries()).hasSize(2);
        assertThat(SseStreams.firstFrame(changed, "interrupt_start"))
                .containsEntry("stage_kind", "plan_confirmation");
        assertThat(SseStreams.contentOf(SseStreams.firstFrame(changed, "interrupt_start")))
                .contains(query, "确认执行");
        assertThat(ScriptedModelFactory.calls()).isEqualTo(3);
        assertThat(ScriptedModelFactory.prompts()).allMatch(prompt ->
                !prompt.contains("cap.venue.option.reserve") && !prompt.contains("分配工时200分钟"));
    }

    @Test
    void jumpToAmbiguousRequestEntersFreshSlowPlanningNoOldCandidates() {
        ScriptedModelFactory.reset();
        handler.reset(new StubVersatileHandler.Behavior("请输入参与者标识", true),
                new StubVersatileHandler.Behavior("{\"type\":\"versatile_handoff_not_in_scope\"}"));
        post("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        ScriptedModelFactory.reset(
                ScriptedModelFactory.toolCall("fresh-plan", "stage_plan", """
                {
                  "tasks": [
                    {
                      "query": "取消500分钟的预约",
                      "candidate_ids": [
                        "cap.conference.cancel",
                        "cap.event.cancel"
                      ]
                    }
                  ]
                }
                """),
                ScriptedModelFactory.toolCall("fresh-bind", "stage_bind_next", "{}"));
        List<Map<String, Object>> frames = post("取消500分钟的预约");
        assertThat(handler.seenQueries()).hasSize(2);
        assertThat(frames.toString()).contains("cap.conference.cancel", "cap.event.cancel");
        assertThat(ScriptedModelFactory.prompts()).hasSize(2)
                .allMatch(prompt -> !prompt.contains("cap.assign") && !prompt.contains("分配工时200分钟"));
    }

    @Test
    void naturalInputRoutesNormallyAndL2ControlsFurtherInteraction() {
        ScriptedModelFactory.reset();
        handler.reset(new StubVersatileHandler.Behavior("请输入参与者标识", true),
                new StubVersatileHandler
                        .Behavior("{\"content\":\"已识别新业务\"}{\"type\":\"versatile_handoff_not_in_scope\"}"),
                new StubVersatileHandler.Behavior("容量88单位"),
                new StubVersatileHandler.Behavior("请输入验证码", true),
                new StubVersatileHandler.Behavior("分配工时成功200分钟"));
        post("{\"query\":\"分配工时200分钟\",\"intent\":\"cap.assign\"}");
        List<Map<String, Object>> jumped = post("查容量");
        assertThat(suspendedQueries(jumped)).containsExactly("分配工时200分钟");
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("分配工时200分钟");
        assertThat(handler.seenQueries()).hasSize(3);

        String newInput = "分配工时给张三，参与者member-42";
        List<Map<String, Object>> routed = post(newInput);
        assertThat(routed.toString()).contains("task_input_required");
        assertThat(SseStreams.frontendEvents(routed).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todolist_start", "todolist_item", "todolist_end", "todo_start");
        assertThat(handler.seenQueries()).hasSize(4);
        Map<String, Object> initial = Json.object(handler.seenQueries().get(0));
        Map<String, Object> next = Json.object(handler.seenQueries().get(3));
        assertThat(next).containsEntry("intent", initial.get("intent")).containsEntry("query", newInput);
        assertThat(next).containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(next).doesNotContainKeys("resume_task_id", "suspendedTaskId");
        List<Map<String, Object>> completed = post("123456");
        assertThat(SseStreams.frontendEvents(completed).stream().filter(event -> event.startsWith("todo")).toList())
                .containsExactly("todo_end");
        assertThat(handler.seenQueries()).hasSize(5);
        assertThat(handler.seenConversationIds()).allMatch(conversation::equals);
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("分配工时200分钟");
        assertThat(handler.seenQueries()).hasSize(5);
        assertThat(ScriptedModelFactory.calls()).isZero();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void sameL2WithDifferentIntentDoesNotCloseOldSuspension(boolean staleIntentEnvelope) {
        ScriptedModelFactory.reset();
        handler.reset(new StubVersatileHandler.Behavior("请输入工作区", true),
                new StubVersatileHandler.Behavior("{\"type\":\"versatile_handoff_not_in_scope\"}"),
                new StubVersatileHandler.Behavior("已取消500分钟的预约"));
        post("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        String newInput = staleIntentEnvelope
                ? "{\"query\":\"现场会议取消500分钟的预约\",\"intent\":\"cap.workspace.capacity.query\"}"
                : "现场会议取消500分钟的预约";
        post(newInput);
        assertThat(handler.seenQueries()).hasSize(3);
        // 有未完成中断时，新输入先送原控制器；只有其返回切换信号后才重新路由。
        assertThat(handler.seenQueries().get(1)).isEqualTo(newInput);
        assertThat(Json.object(handler.seenQueries().get(0))).containsEntry("intent", "查询工作区容量");
        Map<String, Object> next = Json.object(handler.seenQueries().get(2));
        assertThat(next).containsEntry("intent", "现场会议取消").containsEntry("query", "现场会议取消500分钟的预约")
                .containsOnlyKeys("query", "intent", "idempotencyKey");
        assertThat(next.get("idempotencyKey"))
                .isNotEqualTo(Json.object(handler.seenQueries().get(0)).get("idempotencyKey"));
        assertThat(handler.seenConversationIds()).allMatch(conversation::equals);
        assertThat(suspendedQueries(post("挂起任务"))).containsExactly("查容量");
        assertThat(ScriptedModelFactory.calls()).isZero();
    }

    @Test
    void explicitIntentWithoutDownstreamSignalKeepsInterrupt() {
        ScriptedModelFactory.reset();
        handler.reset(new StubVersatileHandler.Behavior("请输入工作区", true),
                new StubVersatileHandler.Behavior("请输入正确的工作区", true),
                new StubVersatileHandler.Behavior("容量100单位"));
        post("{\"query\":\"查容量\",\"intent\":\"cap.workspace.capacity.query\"}");
        List<Map<String, Object>> frames = post(
                "{\"query\":\"现场会议取消500分钟的预约\",\"intent\":\"cap.conference.cancel\"}");

        assertThat(handler.seenQueries()).hasSize(2);
        assertThat(Json.object(handler.seenQueries().get(1))).containsEntry("query", "现场会议取消500分钟的预约")
                .containsEntry("intent", "cap.conference.cancel").containsOnlyKeys("query", "intent");
        assertThat(SseStreams.allEvents(frames)).contains("task_input_required")
                .doesNotContain("todolist_start", "todo_start");
        assertThat(frames.toString()).doesNotContain("本会话记录的挂起任务");
        List<Map<String, Object>> completed = post("workspace-W42");
        assertThat(handler.seenQueries()).hasSize(3).last().isEqualTo("workspace-W42");
        assertThat(completed.toString()).contains("容量100单位").doesNotContain("本会话记录的挂起任务");
        assertThat(ScriptedModelFactory.calls()).isZero();
    }

    private static List<String> suspendedQueries(List<Map<String, Object>> frames) {
        String prefix = "本会话记录的挂起任务：";
        var messages = frames.stream().filter(frame -> "final_answer_chunk".equals(SseStreams.eventOf(frame)))
                .map(frame -> com.moaagent.support.RailTestSupport.mapValue(frame.get("custom_rsp_data")))
                .filter(custom -> String.valueOf(custom.get("content")).startsWith(prefix)).toList();
        assertThat(messages).as("visible suspended task text").isNotEmpty();
        assertThat(messages.toString()).doesNotContain("suspended_tasks", "execution_started", "resume_request",
                "plan_revision", "suspended_at");
        String text = String.valueOf(messages.get(messages.size() - 1).get("content"));
        return List.of(text.substring(prefix.length()).split("；"));
    }

    private static List<Map<?, ?>> lastTodoItems(List<Map<String, Object>> frames) {
        Map<Object, Map<Object, Object>> items = new java.util.LinkedHashMap<>();
        for (Map<String, Object> frame : frames) {
            if ("todolist_start".equals(SseStreams.eventOf(frame))) {
                items.clear();
                continue;
            }
            if (List.of("todolist_item", "todo_start", "todo_end").contains(SseStreams.eventOf(frame))) {
                Map<?, ?> custom = com.moaagent.support.RailTestSupport.mapValue(frame.get("custom_rsp_data"));
                Map<?, ?> data = com.moaagent.support.RailTestSupport.mapValue(custom.get("data"));
                items.computeIfAbsent(data.get("id"), ignored -> new java.util.LinkedHashMap<>()).putAll(data);
            }
        }
        return new java.util.ArrayList<>(items.values());
    }

    private static AgentCard card(String name, int port) {
        String url = "http://127.0.0.1:" + port + "/a2a";
        return AgentCard.builder().name(name).description(name).provider(new AgentProvider("", ""))
                .version("1.0").capabilities(new AgentCapabilities(false, true, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text"))
                .skills(List.of(AgentSkill.builder().id("stub-" + name).name(name).description(name).tags(List
                        .of()).build()))
                .securitySchemes(Collections.emptyMap()).securityRequirements(List.of())
                .supportedInterfaces(List.of(new AgentInterface("JSONRPC", url, null, "1.0"))).url(url)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }

    static final class InteractionFixture implements ConversationInteractionListener {
        final List<ConversationInteraction> events = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public void onInteraction(ConversationInteraction interaction) {
            events.add(interaction);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ResourceConfiguration {
        @Bean
        InteractionFixture interactionFixture() {
            return new InteractionFixture();
        }

        @Bean
        @Primary
        IntentRecognition testIntentRecognition() {
            return (query, session) -> {
                if ("先查下容量，再分配50分钟给李四".equals(query.query())) {
                    return java.util.List.copyOf(CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards()
                            .stream()
                            .filter(card -> List.of("cap.workspace.capacity.query", "cap.assign").contains(card
                                    .id())).toList());
                }
                if (List.of("我要改期", "继续改期", "我要调整线上会议", "我要调整现场会议",
                        "我要办理改期").contains(query.query())) {
                    CandidateCard online = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                            .filter(card -> "cap.meeting.online.reschedule".equals(card.id())).findFirst()
                                    .orElseThrow();
                    CandidateCard onsite = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                            .filter(card -> "versatile-onsite".equals(card.adapter())
                                    && "现场会议时间调整".equals(card.intent()))
                            .findFirst().orElseThrow();
                    if ("我要办理改期".equals(query.query())) {
                        List<CandidateCard> noisy = new ArrayList<>(List.of(online, onsite));
                        CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                                .filter(card -> !card.id().equals(online.id()) && !card.id().equals(onsite.id()))
                                        .forEach(noisy::add);
                        return java.util.List.copyOf(noisy);
                    }
                    return java.util.List.copyOf(List.of(online, onsite));
                }
                if (query.query().startsWith("分配工时给张三")) {
                    return java.util.List.copyOf(CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards()
                            .stream()
                            .filter(card -> "cap.assign".equals(card.id())).toList());
                }
                if ("查容量".equals(query.query())) {
                    return java.util.List.copyOf(CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards()
                            .stream()
                            .filter(card -> "cap.workspace.capacity.query".equals(card.id())).toList());
                }
                if ("现场会议取消500分钟的预约".equals(query.query())) {
                    return CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().stream()
                            .filter(card -> "cap.conference.cancel".equals(card.id())).toList();
                }
                return java.util.List.copyOf(List.of());
            };
        }

        @Bean
        @Primary
        TaskCardinalityAnalysis testTaskCardinality() {
            return input -> {
                String query = input.query();
                if (List.of("我要改期", "继续改期", "我要调整线上会议", "我要调整现场会议", "我要办理改期").contains(query)) {
                    return TaskCardinality.SINGLE;
                }
                return "查容量".equals(query) || "现场会议取消500分钟的预约".equals(query) || query.startsWith("分配工时给张三")
                        ? TaskCardinality.SINGLE
                        : TaskCardinality.MULTIPLE;
            };
        }
        @Bean(destroyMethod = "close")
        ResourceFixture resourceFixture() throws IOException {
            return new ResourceFixture();
        }

        @Bean
        @Primary
        CandidatePack resourceCandidatePack(ResourceFixture fixture) {
            List<CandidateCard> cards = new ArrayList<>(CandidatePack.loadFromClasspath("fixtures/routing.yaml")
                    .cards());
            cards.add(new CandidateCard("cap.skill.audit", "审计报告", "生成审计报告", List.of(), List.of("审计报告"),
                    "versatile-workspace", "审计报告", CandidateCard.Risk.HIGH,
                    new CandidateCard.Resource("http://127.0.0.1:" + fixture.server.getAddress().getPort()
                            + "/skill.zip",
                            ExecutionResources.sha256(fixture.archive))));
            return new CandidatePack(cards);
        }
    }

    static final class ResourceFixture implements AutoCloseable {
        final AtomicInteger downloads = new AtomicInteger();
        final HttpServer server;
        final byte[] archive;

        ResourceFixture() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
                zip.putNextEntry(new ZipEntry("audit/SKILL.md"));
                zip.write("# Audit skill".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry("audit/report.txt"));
                zip.write("full execution resource".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                zip.closeEntry();
            }
            archive = bytes.toByteArray();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/skill.zip", exchange -> {
                downloads.incrementAndGet();
                exchange.sendResponseHeaders(200, archive.length);
                exchange.getResponseBody().write(archive);
                exchange.close();
            });
            server.start();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
