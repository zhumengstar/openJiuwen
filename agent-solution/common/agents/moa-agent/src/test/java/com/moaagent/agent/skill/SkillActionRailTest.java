/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.execution.OperationCompletion;
import com.moaagent.agent.execution.OperationCompletionContext;
import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestInputs;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 验证 SkillActionRail 的行为及回归场景。
 *
 * @since 0.1.0
 */
@ExtendWith(OutputCaptureExtension.class)
class SkillActionRailTest {
    @TempDir
    Path root;
    private AgentSessionApi session;
    private SkillAssets assets;
    private SkillActionRail rail;
    private final List<Map<String, Object>> invocations = new ArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        Files.createDirectories(root.resolve("entry"));
        Files.writeString(root.resolve("entry/SKILL.md"), "---\nname: entry\ndescription: test\n---\nentry");
        Files.writeString(root.resolve("process.py"), "process");
        assets = new SkillAssets(root.toString(), "entry");
        session = AgentSessions.create("test-" + java.util.UUID.randomUUID(), Map.of(),
                AgentCard.builder().id("native-test").build(), List.of());
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setParentId("parent");
        state.setQuery("query");
        state.save(session);
        rail = new SkillActionRail(assets, Map.of("read", binding(false), "write", binding(true)), (scope, source,
                input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "safe"));
        });
    }

    @Test
    void skillStateIsOptionalAndReadsExistingCheckpointShape() {
        AgentSessionApi empty = org.mockito.Mockito.mock(AgentSessionApi.class);
        assertThat(SkillSession.load(empty)).isEmpty();
        org.mockito.Mockito.when(empty.getState(SkillSession.KEY)).thenReturn("""
                {"executionId":"old-execution","parentId":"todo-1","query":"test","state":"ACTIVE",
                 "revision":3,"results":{"read":{"value":"saved"}},"resultVersions":{"read":3}}
                """);
        SkillSession restored = SkillSession.load(empty).orElseThrow();
        assertThat(restored.getExecutionId()).isEqualTo("old-execution");
        assertThat(restored.getResultVersions()).containsEntry("read", 3);
        assertThat(restored.getResults()).containsEntry("read", Map.of("value", "saved"));
        assertThat(Json.object(Json.write(restored))).containsOnlyKeys("executionId", "parentId", "query", "state",
                "taskDisplayName", "revision", "resultPolicyVersion", "results", "modelResults", "resultVersions",
                "calls", "approvals", "pending",
                "receipts", "outcome", "responseMetadata");
    }

    @Test
    void confirmedCancelShowsFeedbackAndKeepsCompletedResults(CapturedOutput output) {
        var events = new ArrayList<Object>();
        session = org.mockito.Mockito.spy(session);
        org.mockito.Mockito.doAnswer(invocation -> {
            events.add(invocation.getArgument(0));
            return null;
        })
                .when(session).writeStream(org.mockito.ArgumentMatchers.any());
        var state = SkillSession.load(session).orElseThrow();
        state.getResults().put("completed", Map.of("value", "done"));
        state.getApprovals().put("write", "approval");
        state.save(session);
        var question = interrupt("cancel", "cancel_skill", Map.of());
        assertThat(question.getRequest().getMessage()).contains("是否取消当前任务", "不会自动撤销");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("ACTIVE");
        events.clear();
        assertThat(call("cancel", "cancel_skill", Map.of(), "确认")).contains("cancelled", "USER_CANCELLED");
        state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("CANCELLED");
        assertThat(state.getApprovals()).isEmpty();
        assertThat(state.getPending()).isEmpty();
        assertThat(state.getResults()).containsKey("completed");
        assertThat(events).hasSize(1);
        var payload = Json.object((org.junit.jupiter.api.Assertions.assertInstanceOf(com.openjiuwen.core.session
                .stream.OutputSchema.class, events.get(0))).getPayload());
        assertThat(payload).containsOnlyKeys("event", "content")
                .containsEntry("event", "final_answer_chunk");
        assertThat(String.valueOf(payload.get("content"))).contains("已取消当前任务", "不会自动撤销");
        assertThat(invocations).isEmpty();
        assertThat(output).contains("action=finish status=cancelled success=false");
    }

    @Test
    void rejectedCancellationKeepsSkillActive() {
        interrupt("cancel", "cancel_skill", Map.of());
        assertThat(Json.object(call("cancel", "cancel_skill", Map.of(), "拒绝"))).containsEntry("cancelled", false);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("ACTIVE");
        assertThat(invocations).isEmpty();
    }

    @Test
    void assetsAreFrozenAndOutsidePathsAreDenied() throws Exception {
        Files.writeString(root.resolve("entry/SKILL.md"), "changed");
        assertThat(assets.entry()).endsWith("entry");
        assertThat(assets.read("entry/SKILL.md")).isEqualTo(assets.entry());
        assertThatThrownBy(() -> assets.read("../secret.md")).isInstanceOf(IllegalArgumentException.class);
        assertThat(call("read", "read_file", Map.of("file_path", "process.py"), null)).contains("false");
    }

    @Test
    void controlToolsDoNotFallThroughToBusinessExecution() {
        assertThat(call("read-doc", "read_file", Map.of("file_path", "entry/SKILL.md"), null))
                .isEqualTo(assets.entry());
        Map<String, Object> results = Json.object(call("results", "skill_results", Map.of(), null));
        assertThat(results).containsOnlyKeys("revision", "results")
                .containsEntry("revision", 0).containsEntry("results", Map.of());
        SkillSession state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("ACTIVE");
        assertThat(state.getCalls()).isEmpty();
        assertThat(state.getPending()).isEmpty();
        assertThat(invocations).isEmpty();
    }

    @Test
    void confirmationBindsExactArgumentsAndIsConsumedOnce() {
        assertThat(call("bad", "call_versatile", args("write", "A"), null)).contains("false");
        interrupt("approval", "confirm_action", args("write", "A"));
        assertThat(call("approval", "confirm_action", args("write", "A"), "确认")).contains("true");
        assertThat(call("changed", "call_versatile", args("write", "B"), null)).contains("false");
        interrupt("approval2", "confirm_action", args("write", "A"));
        call("approval2", "confirm_action", args("write", "A"), "确认");
        var delegated = interrupt("execute", "call_versatile", args("write", "A"));
        assertThat(delegated.getRequest().getMessage()).contains("固定意图");
        assertThat(call("execute", "call_versatile", args("write", "A"), "raw-private-result")).contains("summary")
                .doesNotContain("raw-private-result", "safe");
        call("execute", "call_versatile", args("write", "A"), "duplicate");
        assertThat(invocations).hasSize(1);
        assertThat(call("new", "call_versatile", args("write", "A"), null)).contains("false");
        assertThat(SkillSession.load(session).orElseThrow().getPending()).isEmpty();
    }

    @Test
    void a2aExecutionKeyIsStableForCheckpointReplayAndSeparateForNewCalls() {
        var checkpoint = SkillSession.load(session).orElseThrow();
        var original = interrupt("read-1", "call_versatile", args("read", "A")).getRequest();
        assertThat(Json.object(original.getMessage())).containsOnlyKeys("query", "intent", "idempotencyKey")
                .containsEntry("idempotencyKey", "execution:read-1:read");
        checkpoint.save(session);
        var retry = interrupt("read-1", "call_versatile", args("read", "A")).getRequest();
        assertThat(Json.object(retry.getMessage())).isEqualTo(Json.object(original.getMessage()));
        checkpoint.save(session);
        var newCall = interrupt("read-2", "call_versatile", args("read", "A")).getRequest();
        assertThat(Json.object(newCall.getMessage())).containsEntry("idempotencyKey", "execution:read-2:read");
        checkpoint.setExecutionId("other-execution");
        checkpoint.save(session);
        var newExecution = interrupt("read-1", "call_versatile", args("read", "A")).getRequest();
        assertThat(Json.object(newExecution.getMessage()))
                .containsEntry("idempotencyKey", "other-execution:read-1:read");
        assertThat(invocations).isEmpty();
    }

    @Test
    void resultChangesInvalidateExistingConfirmation() {
        interrupt("approval", "confirm_action", args("write", "A"));
        call("approval", "confirm_action", args("write", "A"), "确认");
        interrupt("read", "call_versatile", args("read", "A"));
        call("read", "call_versatile", args("read", "A"), "result");
        assertThat(call("write", "call_versatile", args("write", "A"), null)).contains("false");
        assertThat(SkillSession.load(session).orElseThrow().getApprovals()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"确认", "确认执行", "是", " 确认执行 ", "好", "好的", "确定", "同意", "ok", "OK", "Ok",
            "yes", "YES"})
    void explicitApprovalAliasesAuthorizeOnlyConfirmedArguments(String response) {
        var question = interrupt("approval", "confirm_action", args("write", "A"));
        assertThat(question.getRequest().getMessage()).contains("确认执行", "请回复“确认”或“拒绝”。")
                .doesNotContain("好的", "ok", "参数：{");
        assertThat(question.getRequest().getPayloadSchema()).isEqualTo(Map.of("type", "string"));
        assertThat(Json.object(call("approval", "confirm_action", args("write", "A"), response)))
                .containsEntry("approved", true);
        assertThat(call("changed", "call_versatile", args("write", "B"), null)).contains("false");
        interrupt("approval2", "confirm_action", args("write", "A"));
        call("approval2", "confirm_action", args("write", "A"), response);
        interrupt("execute", "call_versatile", args("write", "A"));
        assertThat(invocations).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"拒绝", "否", "不是", "不确认", "不要确认执行", "确认执行吗", "确认但改成200分钟",
            "不好", "好的但是先别执行", "ok?", "not ok", ""})
    void ambiguousOrNegativeRepliesDoNotAuthorizeExecution(String response) {
        interrupt("approval", "confirm_action", args("write", "A"));
        assertThat(Json.object(call("approval", "confirm_action", args("write", "A"), response)))
                .containsEntry("approved", false);
        assertThat(call("execute", "call_versatile", args("write", "A"), null)).contains("false");
        assertThat(invocations).isEmpty();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"确认,true", "拒绝,false", "确认但改成200分钟,false"})
    void a2aEnvelopeConfirmationUsesOnlyQueryAndKeepsApprovalRules(String query, boolean approved) {
        interrupt("approval", "confirm_action", args("write", "A"));
        String response = Json.write(Map.of("query", query, "intent", "确认"));
        assertThat(Json.object(call("approval", "confirm_action", args("write", "A"), response)))
                .containsEntry("approved", approved);
        if (approved) {
            interrupt("execute", "call_versatile", args("write", "A"));
        } else {
            assertThat(call("execute", "call_versatile", args("write", "A"), null)).contains("false");
        }
        assertThat(invocations).isEmpty();
    }

    @Test
    void structuredApprovalObjectStillCannotAuthorizeSkillExecution() {
        interrupt("approval", "confirm_action", args("write", "A"));
        assertThat(Json.object(call("approval", "confirm_action", args("write", "A"), Map.of("approved", true))))
                .containsEntry("approved", false);
        assertThat(call("execute", "call_versatile", args("write", "A"), null)).contains("false");
    }

    @ParameterizedTest
    @ValueSource(strings = {"确认执行", "是", "好的", "OK", "yes"})
    void cancellationAcceptsExplicitApprovalAliases(String response) {
        interrupt("cancel", "cancel_skill", Map.of());
        assertThat(call("cancel", "cancel_skill", Map.of(), response)).contains("cancelled", "USER_CANCELLED");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("CANCELLED");
        assertThat(invocations).isEmpty();
    }

    @Test
    void a2aEnvelopeCancellationAcceptsConfirmation() {
        interrupt("cancel", "cancel_skill", Map.of());
        String response = Json.write(Map.of("query", "确认", "intent", ""));
        assertThat(call("cancel", "cancel_skill", Map.of(), response)).contains("cancelled", "USER_CANCELLED");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("CANCELLED");
        assertThat(invocations).isEmpty();
    }

    @Test
    void intentSwitchStopsWithoutCallingProcessorOrNewIntent() {
        var completions = new ArrayList<OperationCompletion>();
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "safe"));
        }, List.of((completion, context) -> completions.add(completion)));
        interrupt("read", "call_versatile", args("read", "A"));
        String result = call("read", "call_versatile", args("read", "A"),
                Map.of("type", "versatile_handoff_in_scope_intent_change", "intent", "另一个意图"));
        assertThat(result).contains("suspended", "false", "versatile_handoff_in_scope_intent_change");
        assertThat(invocations).isEmpty();
        assertThat(SkillSession.load(session).orElseThrow().getPending()).isEmpty();
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("SUSPENDED");
        assertThat(completions).isEmpty();
        assertThatThrownBy(() -> call("read", "call_versatile", args("read", "A"), "replayed response"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(completions).isEmpty();
    }

    @Test
    void domainSkillPropagatesSwitchWithoutProcessingOrRecordingSuccess() {
        var completions = new ArrayList<OperationCompletion>();
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "safe"));
        }, List.of((completion, context) -> completions.add(completion)));
        interrupt("read", "call_versatile", args("read", "A"));
        String result = call("read", "call_versatile", args("read", "A"), Map.of(
                "type", "versatile_handoff_in_scope_intent_change", "intent", "另一个意图",
                "user_query", "我要查询配额容量"));
        assertThat(com.moaagent.agent.continuation.IntentSwitch.detected(result)).isTrue();
        assertThat(com.moaagent.agent.continuation.IntentSwitch.intent(result)).isEqualTo("另一个意图");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("SUSPENDED");
        assertThat(SkillSession.load(session).orElseThrow().getApprovals()).isEmpty();
        assertThat(invocations).isEmpty();
        assertThat(completions).isEmpty();
    }

    @Test
    void freeTextDuringSkillConfirmationIsNotApprovedOrRouted() {
        var fresh = AgentSessions.create("confirm-switch-" + java.util.UUID.randomUUID(), Map.of(
                "runtime.request_context", Json.write(Map.of("messages", List.of(
                        Map.of("role", "user", "content", "我要预订火车票"))))),
                AgentCard.builder().id("native-test").build(), List.of());
        SkillSession.load(session).orElseThrow().save(fresh);
        session = fresh;
        interrupt("confirm-switch", "confirm_action", args("write", "A"));
        String result = call("confirm-switch", "confirm_action", args("write", "A"), "我要预订火车票");
        assertThat(Json.object(result)).containsEntry("approved", false);
        assertThat(com.moaagent.agent.continuation.IntentSwitch.detected(result)).isFalse();
        SkillSession state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("ACTIVE");
        assertThat(state.getPending()).isEmpty();
        assertThat(state.getApprovals()).isEmpty();
        assertThat(invocations).isEmpty();
    }

    @Test
    void failedProcessorCannotBecomeSuccessfulTask() {
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) -> Map
                .of("success", true, "data", Map.of("extra", "invalid")));
        interrupt("read", "call_versatile", args("read", "A"));
        assertThat(call("read", "call_versatile", args("read", "A"), "result"))
                .contains("BUSINESS_EXECUTION_FAILED", "result_schema");
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("FAILED");
    }

    @Test
    void nativeSuggestionsSavedAfterProcessorNotScripts() {
        var nativeMetadata = Map.of("leadOut", Map.of("items", List.of(Map.of("capabilityId", "cap.next"))));
        var envs = Map.<String, Object>of("runtime.remote_response_metadata", Map.of("read", nativeMetadata));
        var fresh = AgentSessions.create("metadata-" + java.util.UUID.randomUUID(), envs,
                AgentCard.builder().id("native-test").build(), List.of());
        SkillSession.load(session).orElseThrow().save(fresh);
        session = fresh;
        interrupt("read", "call_versatile", args("read", "A"));
        String answer = call("read", "call_versatile", args("read", "A"), "业务成功");
        assertThat(Json.write(SkillSession.load(session).orElseThrow().getResponseMetadata())).contains("cap.next");
        assertThat(answer).doesNotContain("leadOut", "cap.next");
        assertThat(Json.write(invocations)).doesNotContain("leadOut", "cap.next");
    }

    @Test
    void failedProcessorDoesNotSaveNativeSuggestions() {
        var metadata = Map.of("leadOut", Map.of("items", List.of(Map.of("capabilityId", "cap.next"))));
        var fresh = AgentSessions.create("metadata-failure-" + java.util.UUID.randomUUID(),
                Map.of("runtime.remote_response_metadata", Map.of("read", metadata)),
                AgentCard.builder().id("native-test").build(), List.of());
        SkillSession.load(session).orElseThrow().save(fresh);
        session = fresh;
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) ->
                Map.of("success", false));
        interrupt("read", "call_versatile", args("read", "A"));
        call("read", "call_versatile", args("read", "A"), "业务失败");
        assertThat(SkillSession.load(session).orElseThrow().getResponseMetadata()).isEmpty();
    }

    @Test
    void scriptsReceiveDeploymentBindingsForExactOperationAndStageOnly() {
        var before = Map.of("SERVICE_POLICY", new com.moaagent.agent.skill.environment
                .ScriptEnvironmentBinding("service.policy", true));
        var result = Map.of("SERVICE_TOKEN", new com.moaagent.agent.skill.environment
                .ScriptEnvironmentBinding("service.token", true));
        var bindings = new com.moaagent.agent.skill.environment.ScriptEnvironmentBindings(before, result);
        var operation = new SkillOperation(SkillOperation.Type.A2A, "读取", "domain", "固定意图", "{value}",
                "process.py", "process.py", schema(), schema(), Map.of(), false, false, 3, bindings);
        var contexts = new ArrayList<com.moaagent.agent.skill.environment.ScriptEnvironmentContext>();
        var inputs = new ArrayList<Map<String, Object>>();
        SkillScriptRunner scripts = new SkillScriptRunner() {
            @Override
            public Map<String, Object> run(AgentSessionApi scope, String source, Map<String, Object> input) {
                throw new AssertionError("Must supply operation and phase");
            }
            @Override
            public Map<String, Object> run(AgentSessionApi scope, String source, Map<String, Object> input,
                    com.moaagent.agent.skill.environment.ScriptEnvironmentContext context) {
                contexts.add(context);
                inputs.add(input);
                return context.stage() == com.moaagent.agent.skill.environment.ScriptEnvironmentContext.Stage
                        .BEFORE_SCRIPT
                        ? Map.of("allow", true) : Map.of("success", true, "data", Map.of("value", "safe"));
            }
        };
        rail = new SkillActionRail(assets, Map.of("read", operation), scripts);
        assertThat(call("spoof", "call_versatile", Map.of("operation", "read", "arguments", Map.of("value", "A"),
                "script-environment", Map.of("SERVICE_TOKEN", "forged")), null)).contains("false");
        assertThat(contexts).isEmpty();
        interrupt("read", "call_versatile", args("read", "A"));
        call("read", "call_versatile", args("read", "A"), "business-response");
        assertThat(contexts).hasSize(2).allSatisfy(context -> assertThat(context.operation()).isEqualTo("read"));
        assertThat(contexts.get(0)).isEqualTo(bindings.context("read", com.moaagent.agent.skill.environment
                .ScriptEnvironmentContext.Stage.BEFORE_SCRIPT));
        assertThat(contexts.get(1)).isEqualTo(bindings.context("read", com.moaagent.agent.skill.environment
                .ScriptEnvironmentContext.Stage.RESULT_SCRIPT));
        assertThat(Json.write(inputs)).doesNotContain("SERVICE_TOKEN", "SERVICE_POLICY", "service.token",
                "script-environment");
        assertThat(Json.write(SkillSession.load(session).orElseThrow())).doesNotContain("SERVICE_TOKEN",
                "SERVICE_POLICY",
                "service.token");
    }

    @Test
    void notifiesBusinessWhenSkillA2AResponseArrives() {
        AtomicReference<OperationCompletion> observed = new AtomicReference<>();
        AtomicReference<OperationCompletionContext> observedContext = new AtomicReference<>();
        SkillOperation operation = new SkillOperation(SkillOperation.Type.A2A, "操作", "domain", "固定意图",
                "{value}", null, "process.py", schema(), schema(), Map.of(), false, false, 3, null,
                Map.of(), Map.of(), false, null, schema());
        rail = new SkillActionRail(assets, Map.of("read", operation), (scope, source, input) -> Map.of(
                "success", true, "data", Map.of("value", "PRIVATE_RESULT"),
                "model_data", Map.of("value", "PUBLIC_RESULT")), List.of((event, context) -> {
                    observed.set(event);
                    observedContext.set(context);
                }));
        interrupt("read", "call_versatile", args("read", "A"));
        assertThat(call("read", "call_versatile", args("read", "A"), "PRIVATE_REMOTE_RESPONSE"))
                .contains("PUBLIC_RESULT").doesNotContain("PRIVATE_REMOTE_RESPONSE", "PRIVATE_RESULT");
        assertThat(observed).hasValueSatisfying(event -> {
            assertThat(event.result().output()).isEqualTo(Map.of("value", "PRIVATE_RESULT"));
            assertThat(event.result().receipt()).containsEntry("summary", Map.of("value", "PUBLIC_RESULT"));
            assertThat(event.answer()).isEqualTo(Map.of("value", "PUBLIC_RESULT"));
        });
        assertThat(observedContext.get().session()).isSameAs(session);
        assertThat(observedContext.get().query()).isEqualTo("操作");
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid_input", "unavailable", "unexpected"})
    void listenerFailureStillProcessesAndPersistsResult(String failureKind, CapturedOutput output) {
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "safe"));
        }, List.of((event, context) -> {
            switch (failureKind) {
                case "invalid_input" -> throw new IllegalArgumentException("PRIVATE_LISTENER_FAILURE");
                case "unavailable" -> throw new IllegalStateException("PRIVATE_LISTENER_FAILURE");
                default -> throw new java.util.ConcurrentModificationException("PRIVATE_LISTENER_FAILURE");
            }
        }));
        interrupt("read", "call_versatile", args("read", "A"));
        assertThat(call("read", "call_versatile", args("read", "A"), "business-response"))
                .contains("success");
        assertThat(invocations).hasSize(1);
        assertThat(SkillSession.load(session).orElseThrow().getResults())
                .containsEntry("read", Map.of("value", "safe"));
        assertThat(output).contains("action=completion_listener_failed")
                .doesNotContain("PRIVATE_LISTENER_FAILURE");
    }

    @Test
    void missingTemplateParameterFailsBeforeDelegationWithSpecificStage(CapturedOutput output) {
        var operation = new SkillOperation(SkillOperation.Type.A2A, "推荐", "domain", "固定意图", "{missing}", null,
                "process.py", schema(), schema(), Map.of(), false, false, 3);
        rail = new SkillActionRail(assets, Map.of("recommend", operation), (scope, source, input) -> {
            throw new AssertionError("must not run result script before delegation");
        });
        assertThat(call("recommend", "call_versatile", args("recommend", "PRIVATE_QUERY"), null))
                .contains("BUSINESS_EXECUTION_FAILED", "prepare_delegate", "recommend").doesNotContain("PRIVATE_QUERY");
        assertThat(output).contains("stage=prepare_delegate", "action=reject")
                .doesNotContain("stage=delegate_requested", "PRIVATE_QUERY");
    }

    @Test
    void beforeScriptFailureDoesNotRequestDelegation(CapturedOutput output) {
        var operation = new SkillOperation(SkillOperation.Type.A2A, "推荐", "domain", "固定意图", "{value}",
                "process.py",
                "process.py", schema(), schema(), Map.of(), false, false, 3);
        rail = new SkillActionRail(assets, Map.of("recommend", operation), (scope, source, input) -> Map.of("allow",
                false, "error", "PRECONDITION_FAILED"));
        call("recommend", "call_versatile", args("recommend", "PRIVATE_QUERY"), null);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("ACTIVE");
        assertThat(SkillSession.load(session).orElseThrow().getPending()).isEmpty();
        assertThat(output).contains("stage=before_script", "processorCode=PRECONDITION_FAILED")
                .doesNotContain("stage=delegate_requested", "action=start", "PRIVATE_QUERY");
    }

    @Test
    void delegateReturnsBeforeProcessorRejectsAndLogsNoBusinessContent(CapturedOutput output) {
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) ->
                Map.of("success", false, "error", "MISSING_OR_AMBIGUOUS_RESULT", "message",
                        "PRIVATE_PROCESSOR_MESSAGE"));
        var interrupted = interrupt("read", "call_versatile", args("read", "PRIVATE_QUERY"));
        assertThat(interrupted.getRequest().getExtraFields()).containsEntry("_interrupt_kind", "a2a_delegate")
                .containsEntry("agentName", "domain");
        String failed = call("read", "call_versatile", args("read", "PRIVATE_QUERY"), "PRIVATE_RAW_RESULT");
        assertThat(failed).contains("BUSINESS_EXECUTION_FAILED", "result_processor", "read")
                .doesNotContain("PRIVATE", "MISSING_OR_AMBIGUOUS_RESULT");
        assertThat(output).contains("stage=delegate_requested", "stage=delegate_returned", "stage=result_processor",
                "processorCode=MISSING_OR_AMBIGUOUS_RESULT").doesNotContain("PRIVATE_QUERY", "PRIVATE_RAW_RESULT",
                        "PRIVATE_PROCESSOR_MESSAGE");
    }

    @Test
    void sandboxExceptionIsDistinctFromRejectedBusinessResult(CapturedOutput output) {
        rail = new SkillActionRail(assets, Map.of("read", binding(false)), (scope, source, input) -> {
            throw new IllegalStateException("PRIVATE_SANDBOX_ERROR");
        });
        interrupt("read", "call_versatile", args("read", "PRIVATE_QUERY"));
        assertThat(call("read", "call_versatile", args("read", "PRIVATE_QUERY"), "PRIVATE_RAW_RESULT"))
                .contains("result_script").doesNotContain("PRIVATE");
        assertThat(output).contains("stage=result_script", "errorType=IllegalStateException")
                .doesNotContain("PRIVATE_SANDBOX_ERROR");
    }

    @Test
    void metadataIsInjectedOnlyIntoScriptInput() {
        session = AgentSessions.create("metadata-test", Map.of("runtime.request_context", Json.write(Map
                .of("metadata",
                Map.of("headers", Map.of("authorization", "secret", "unused", "hidden"))))),
                AgentCard.builder().id("metadata-skill").build(), List.of());
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setParentId("parent");
        state.save(session);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "script", null, null, null, null, "process.py",
                schema(), schema(), Map.of("token", "/headers/authorization"), false, false, 2);
        rail = new SkillActionRail(assets, Map.of("script", operation), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "public"));
        });
        assertThat(call("script", "call_mcp", args("script", "A"), null)).contains("summary").doesNotContain("public")
                .doesNotContain("secret", "hidden");
        assertThat(invocations.get(0).get("metadata")).isEqualTo(Map.of("token", "secret"));
        assertThat(Json.write(SkillSession.load(session).orElseThrow())).doesNotContain("secret", "hidden");
    }

    @Test
    void metadataBindingParsesRuntimeBodyAndRejectsReservedFields() {
        session = AgentSessions.create("metadata-body", Map.of("runtime.request_context", Json.write(Map.of(
                "metadata", Map.of("body", "{\"marker\":\"secret\"}", "runtime.private", "hidden")))),
                AgentCard.builder().id("metadata-body").build(), List.of());
        var state = new SkillSession();
        state.setExecutionId("execution");
        state.setParentId("parent");
        state.save(session);
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "script", null, null, null, null, "process.py",
                schema(), schema(), Map.of("marker", "/body/marker"), false, false, 2);
        rail = new SkillActionRail(assets, Map.of("script", operation), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "public"));
        });
        assertThat(call("body", "call_mcp", args("script", "A"), null)).contains("summary").doesNotContain("public")
                .doesNotContain("secret", "hidden");
        assertThat(invocations.get(0).get("metadata")).isEqualTo(Map.of("marker", "secret"));
        var forbidden = new SkillOperation(SkillOperation.Type.SCRIPT, "script", null, null, null, null, "process.py",
                schema(), schema(), Map.of("reserved", "/runtime.private"), false, false, 2);
        rail = new SkillActionRail(assets, Map.of("script", forbidden), (scope, source, input) -> {
            throw new AssertionError("reserved metadata must not reach scripts");
        });
        String rejected = call("reserved", "call_mcp", args("script", "A"), null);
        assertThat(Json.object(rejected)).containsEntry("success", false).containsEntry("status", "failed");
        assertThat(Json.object(Json.object(rejected).get("data")))
                .containsEntry("reason", "MISSING_TRUSTED_REQUEST_PARAMETER");
        assertThat(rejected).doesNotContain("hidden", "secret");
        assertThat(invocations).hasSize(1);
    }

    @Test
    void missingMetadataFinishesWithoutRetryingOrPublishingSuccess(CapturedOutput output) {
        var completions = new ArrayList<OperationCompletion>();
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "script", null, null, null, null,
                "process.py", schema(), schema(), Map.of("userName", "/body/custom_data/inputs/user_name"),
                false, true, 3);
        rail = new SkillActionRail(assets, Map.of("script", operation), (scope, source, input) -> {
            throw new AssertionError("Missing identity must not execute a script");
        }, List.of((completion, context) -> completions.add(completion)));
        String failed = call("first", "call_mcp", args("script", "A"), null);
        var state = SkillSession.load(session).orElseThrow();
        assertThat(state.getState()).isEqualTo("FAILED");
        assertThat(Json.object(state.getOutcome().get("data")))
                .containsEntry("reason", "MISSING_TRUSTED_REQUEST_PARAMETER")
                .containsEntry("stage", "prepare_input");
        assertThat(call("queued", "call_mcp", args("script", "A"), null)).isEqualTo(failed);
        assertThat(completions).isEmpty();
        assertThat(output).contains("action=missing_metadata", "binding=userName",
                "pointer=/body/custom_data/inputs/user_name");
    }

    @Test
    void queuedToolAfterTerminalSuccessReturnsSavedOutcome() {
        var completions = new ArrayList<OperationCompletion>();
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "script", null, null, null, null,
                "process.py", schema(), schema(), Map.of(), false, true, 3);
        rail = new SkillActionRail(assets, Map.of("script", operation), (scope, source, input) -> {
            invocations.add(input);
            return Map.of("success", true, "data", Map.of("value", "safe"));
        }, List.of((completion, context) -> completions.add(completion)));
        String completed = call("first", "call_mcp", args("script", "A"), null);
        assertThat(call("queued", "call_mcp", args("script", "B"), null)).isEqualTo(completed);
        assertThat(SkillSession.load(session).orElseThrow().getState()).isEqualTo("SUCCESS");
        assertThat(invocations).hasSize(1);
        assertThat(completions).hasSize(1);
    }

    @Test
    void l1DelegationRequiresExplicitAdapterAuthorizationAndKeepsIntent() throws Exception {
        var card = new CandidateCard("cap.skill.test", "test", "test", List.of(), List.of(), "skill-agent", "入口意图",
                CandidateCard.Risk.LOW, null, CandidateCard.Kind.SKILL);
        var resources = new ExecutionResources(root);
        assertThat(new ExecutionEngine(resources).supports(card)).isFalse();
        var delegate = org.mockito.Mockito.mock(com.moaagent.agent.execution.LocalAgentDelegate.class);
        var engine = new ExecutionEngine(resources, "skill-agent", delegate);
        var request = engine.prepareLocal(card, "query", "session", "todo", 1);
        assertThat(request.agentId()).isEqualTo("skill-agent");
        assertThat(request.intent()).isEqualTo("入口意图");
        assertThat(request.todoId()).isEqualTo("todo");
        assertThat(request.executionId()).isEqualTo("session:todo");
        assertThat(Json.object(engine.normalizeResult(card, Map.of("output", Map.of("protocol", "native_skill_v1",
                "success", false, "status", "blocked"))))).containsEntry("success", false).containsEntry("status",
                        "blocked");
        assertThat(Json.object(engine.normalizeResult(card, "untyped result"))).containsEntry("success", false)
                .containsEntry("error", "MISSING_SKILL_OUTCOME");
        assertThatThrownBy(() -> new ExecutionEngine(resources, "other", delegate).prepareLocal(card, "query",
                "session", "todo", 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(SkillOperation.Type.class)
    void completionsAreTransportIndependentImmutableAndNotReplayed(SkillOperation.Type type) {
        var completions = new ArrayList<OperationCompletion>();
        var operation = new SkillOperation(type, "操作", "domain", "intent", "{value}", null,
                "process.py", schema(), schema(), Map.of(), false, false, 3);
        rail = new SkillActionRail(assets, Map.of("read", operation), (scope, source, input) ->
                Map.of("success", true, "data", Map.of("value", "safe")),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                List.of((completion, context) -> {
                    throw new IllegalStateException("unavailable");
                },
                        (completion, context) -> completions.add(completion)));
        String tool = type == SkillOperation.Type.A2A ? "call_versatile" : "call_mcp";
        if (type == SkillOperation.Type.A2A) {
            interrupt("complete", tool, args("read", "A"));
            assertThat(completions).isEmpty();
        }
        Object response = type == SkillOperation.Type.A2A ? "remote result" : null;
        call("complete", tool, args("read", "A"), response);
        call("complete", tool, args("read", "A"), response);
        assertThat(completions).hasSize(1);
        var completion = completions.get(0);
        assertThat(completion.eventId()).isEqualTo("execution:complete:read:operation:completed");
        assertThat(completion.identity().invocationId()).isEqualTo("execution:complete:read");
        assertThat(completion.identity().parentInvocationId()).isEqualTo("execution");
        assertThat(completion.identity().todoId()).isEqualTo("parent");
        assertThat(completion.operation().source()).isEqualTo(type == SkillOperation.Type.A2A
                ? OperationCompletion.Source.SKILL_A2A : OperationCompletion.Source.SKILL_SCRIPT);
        assertThat(completion.result().output()).isEqualTo(Map.of("value", "safe"));
        assertThatThrownBy(() -> ((Map<?, ?>) completion.result().output()).clear())
                .isInstanceOf(UnsupportedOperationException.class);
        if (type == SkillOperation.Type.A2A) {
            interrupt("another", tool, args("read", "A"));
        }
        call("another", tool, args("read", "A"), response);
        assertThat(completions).hasSize(2);
        assertThat(completions).extracting(OperationCompletion::eventId).doesNotHaveDuplicates();
    }

    @Test
    void invalidArgumentsAndUnapprovedCallsDoNotPublishCompletions() {
        var completions = new ArrayList<OperationCompletion>();
        rail = new SkillActionRail(assets, Map.of("read", binding(false), "write", binding(true)),
                (scope, source, input) -> {
                    invocations.add(input);
                    return Map.of("success", true, "data", Map.of("value", "safe"));
                }, List.of((completion, context) -> completions.add(completion)));
        assertThat(call("invalid", "call_versatile", Map.of("operation", "read", "arguments", Map.of()), null))
                .contains("false");
        assertThat(call("unapproved", "call_versatile", args("write", "A"), null)).contains("false");
        assertThat(completions).isEmpty();
        assertThat(invocations).isEmpty();
    }

    @Test
    void schemaFailurePublishesFailedCompletionWithoutUnvalidatedOutput() {
        var completions = new ArrayList<OperationCompletion>();
        var operation = new SkillOperation(SkillOperation.Type.SCRIPT, "操作", null, null, null, null,
                "process.py", schema(), schema(), Map.of(), false, false, 3);
        rail = new SkillActionRail(assets, Map.of("read", operation), (scope, source, input) ->
                Map.of("success", true, "data", Map.of("wrong", "shape")),
                        com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                List.of((completion, context) -> completions.add(completion)));
        assertThat(call("invalid", "call_mcp", args("read", "A"), null)).contains("false");
        assertThat(completions).singleElement().satisfies(completion -> {
            assertThat(completion.result().status()).isEqualTo(OperationCompletion.ExecutionStatus.FAILED);
            assertThat(completion.result().output()).isNull();
        });
    }

    private ToolInterruptException interrupt(String id, String tool, Map<String, Object> args) {
        return assertThrows(ToolInterruptException.class, () -> call(id, tool, args, null));
    }

    private String call(String id, String tool, Map<String, Object> args, Object response) {
        String encoded = Json.write(args);
        var toolCall = ToolCall.builder().id(id).name(tool).arguments(encoded).build();
        var inputs = TestInputs.tool(toolCall, tool, encoded, null, null);
        var extra = new HashMap<String, Object>();
        if (response != null) {
            extra.put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(id, response));
        }
        rail.beforeToolCall(AgentCallbackContext.builder().session(session).inputs(inputs).extra(extra).build());
        return String.valueOf(inputs.getToolResult());
    }

    private static Map<String, Object> args(String name, String value) {
        return Map.of("operation", name, "arguments", Map.of("value", value));
    }
    private static Map<String, Object> schema() {
        return Map.of("type", "object", "properties", Map.of("value", Map.of("type", "string")), "required", List
                .of("value"), "additionalProperties", false);
    }
    private static SkillOperation binding(boolean high) {
        return new SkillOperation(SkillOperation.Type.A2A, "操作", "domain", "固定意图", "{value}", null,
                "process.py", schema(), schema(), Map.of(), high, false, 3);
    }
}
