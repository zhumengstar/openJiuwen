/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.support.Json;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 OperationCompletion 的行为与回归场景。
 *
 * @since 0.1.0
 */
class OperationCompletionTest {
    @Test
    void snapshotsBusinessDataAndMetadataWithoutMutableSession() {
        var workspace = new HashMap<String, Object>(Map.of("capacity", 2000));
        var entries = new ArrayList<Object>(List.of(workspace));
        var metadata = new HashMap<String, Object>(Map.of("customer", "customer-1"));
        var result = new HashMap<String, Object>(Map.of("success", true, "version", 1, "summary", workspace));
        var completion = new OperationCompletion(
                new OperationCompletion.Identity("session:todo", "session:todo:call:query", "session:todo", "todo"),
                new OperationCompletion.Operation("query", OperationCompletion.Source.SKILL_SCRIPT),
                new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED,
                        Map.of("entries", entries), result), metadata);
        workspace.put("capacity", -1);
        entries.clear();
        result.put("version", 2);
        metadata.put("customer", "customer-2");
        assertThat(completion.eventId()).isEqualTo("session:todo:call:query:operation:completed");
        assertThat(completion.identity().todoId()).isEqualTo("todo");
        assertThat(completion.metadata()).containsEntry("customer", "customer-1");
        assertThat(completion.result().output()).isEqualTo(Map.of("entries", List.of(Map.of("capacity", 2000))));
        assertThat(completion.result().receipt()).containsEntry("summary", Map.of("capacity", 2000));
        assertThat(completion.answer()).isEqualTo(Map.of("capacity", 2000));
        assertThatThrownBy(() -> completion.result().receipt().clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> completion.metadata().clear()).isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((Map<?, ?>) completion.result().receipt().get("summary")).clear())
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> ((List<?>) ((Map<?, ?>) completion.result().output()).get("entries")).clear())
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void serializedIdentityUsesLocalTodoIdInsteadOfA2ATaskId() {
        var completion = new OperationCompletion(
                new OperationCompletion.Identity("execution", "invocation", null, "local-todo"),
                new OperationCompletion.Operation("query", OperationCompletion.Source.DIRECT_A2A),
                new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED, "answer", Map.of()),
                        Map.of());
        var serialized = Json.MAPPER.valueToTree(completion);
        assertThat(serialized.size()).isEqualTo(4);
        assertThat(serialized.path("identity").path("todoId").asText()).isEqualTo("local-todo");
        assertThat(serialized.path("identity").has("taskId")).isFalse();
        assertThat(serialized.path("operation").path("name").asText()).isEqualTo("query");
        assertThat(serialized.path("operation").path("source").asText()).isEqualTo("DIRECT_A2A");
        assertThat(serialized.path("result").path("status").asText()).isEqualTo("SUCCEEDED");
        assertThat(serialized.path("result").path("output").asText()).isEqualTo("answer");
        assertThat(serialized.has("metadata")).isTrue();
        assertThat(Json.MAPPER.convertValue(serialized, OperationCompletion.class)).isEqualTo(completion);
    }

    @Test
    void directAnswerPreservesPayloadTypeForEveryTerminalStatus() {
        for (var status : OperationCompletion.ExecutionStatus.values()) {
            for (Object payload : List.of("answer", "{\"capacity\":100}", 100, true,
                    List.of("entry"), Map.of("capacity", 100))) {
                var completion = new OperationCompletion(
                        new OperationCompletion.Identity("execution", "invocation", null, "todo"),
                        new OperationCompletion.Operation("query", OperationCompletion.Source.DIRECT_A2A),
                        new OperationCompletion.Result(status, payload, Map.of("summary", "not-the-direct-answer")),
                                Map.of());
                assertThat(completion.answer()).isEqualTo(payload).isSameAs(completion.result().output());
            }
        }
    }

    @Test
    void directAnswerCanBeNullWithoutFallingBackToReceipt() {
        var completion = new OperationCompletion(
                new OperationCompletion.Identity("execution", "invocation", null, "todo"),
                new OperationCompletion.Operation("query", OperationCompletion.Source.DIRECT_A2A),
                new OperationCompletion.Result(OperationCompletion.ExecutionStatus.FAILED, null, Map.of("status",
                        "FAILED")), Map.of());
        assertThat(completion.answer()).isNull();
    }

    @Test
    void skillAnswerUsesImmutablePublicSummaryForBothExecutionSources() {
        for (var source : List.of(OperationCompletion.Source.SKILL_SCRIPT, OperationCompletion.Source.SKILL_A2A)) {
            var completion = new OperationCompletion(
                    new OperationCompletion.Identity("execution", "invocation", "parent", "todo"),
                    new OperationCompletion.Operation("query", source),
                    new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED,
                            Map.of("private", "PRIVATE_DATA"), Map.of("summary", Map.of("capacity", 100))), Map.of());
            assertThat(completion.answer()).isEqualTo(Map.of("capacity", 100));
            assertThatThrownBy(() -> ((Map<?, ?>) completion.answer()).clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Test
    void skillAnswerFallsBackToReceiptWithoutExposingPrivateOutput() {
        for (var source : List.of(OperationCompletion.Source.SKILL_SCRIPT, OperationCompletion.Source.SKILL_A2A)) {
            var completion = new OperationCompletion(
                    new OperationCompletion.Identity("execution", "invocation", "parent", "todo"),
                    new OperationCompletion.Operation("query", source),
                    new OperationCompletion.Result(OperationCompletion.ExecutionStatus.FAILED,
                            Map.of("private", "PRIVATE_DATA"), Map.of("success", false, "reason", "FAILED")), Map.of());
            assertThat(completion.answer()).isSameAs(completion.result().receipt())
                    .isEqualTo(Map.of("success", false, "reason", "FAILED"));
            assertThatThrownBy(() -> ((Map<?, ?>) completion.answer()).clear())
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }
    @Test
    void eventRequiresAllGroups() {
        var identity = new OperationCompletion.Identity("execution", "invocation", null, "todo");
        var operation = new OperationCompletion.Operation("query", OperationCompletion.Source.SKILL_SCRIPT);
        var result = new OperationCompletion.Result(OperationCompletion.ExecutionStatus.SUCCEEDED, null, Map.of());
        assertThatThrownBy(() -> new OperationCompletion(null, operation, result, Map.of()))
                .isInstanceOf(NullPointerException.class).hasMessage("identity");
        assertThatThrownBy(() -> new OperationCompletion(identity, null, result, Map.of()))
                .isInstanceOf(NullPointerException.class).hasMessage("operation");
        assertThatThrownBy(() -> new OperationCompletion(identity, operation, null, Map.of()))
                .isInstanceOf(NullPointerException.class).hasMessage("result");
    }

    @Test
    void groupsValidateTheirOwnRequiredFields() {
        for (String invalid : new String[] {null, "", " "}) {
            assertThatThrownBy(() -> new OperationCompletion.Identity(invalid, "invocation", null, "todo"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OperationCompletion.Identity("execution", invalid, null, "todo"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OperationCompletion.Identity("execution", "invocation", null, invalid))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new OperationCompletion.Operation(invalid,
                    OperationCompletion.Source.SKILL_SCRIPT))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new OperationCompletion.Operation("query", null))
                .isInstanceOf(NullPointerException.class).hasMessage("source");
        assertThatThrownBy(() -> new OperationCompletion.Result(null, null, Map.of()))
                .isInstanceOf(NullPointerException.class).hasMessage("status");
    }
}
