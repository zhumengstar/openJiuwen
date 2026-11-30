/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.planning;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.planning.condition.ConditionDecision;
import com.moaagent.agent.planning.condition.ConditionDecision.Action;
import com.moaagent.agent.planning.condition.ConditionEvaluator;
import com.moaagent.agent.planning.StagePlan.Status;
import com.moaagent.agent.planning.StagePlan.Todo;
import com.moaagent.agent.support.Json;
import com.moaagent.support.IntentTestSession;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.List;
import java.util.Map;

/**
 * 验证自然语言条件的依赖校验、缓存及失败关闭行为。
 *
 * @since 0.1.0
 */
class TaskConditionsTest {
    private final Todo source = source();
    private final IntentTestSession session = new IntentTestSession("conditions");

    @Test
    void evaluatesOnlyExplicitDependenciesWithoutOutputs() {
        Todo target = target();
        Todo unrelated = source();
        unrelated.setKey("unrelated");
        unrelated.setResult("private unrelated result");
        ConditionDecision decision = TaskConditions.evaluate(target, List.of(source, unrelated), "原始需求",
                (request, currentSession) -> {
                    assertThat(currentSession).isSameAs(session);
                    assertThat(request.originalRequest()).isEqualTo("原始需求");
                    assertThat(request.taskQuery()).isEqualTo("执行后续任务");
                    assertThat(request.condition()).isEqualTo("前序结果满足用户条件");
                    assertThat(request.dependencies()).hasSize(1);
                    assertThat(request.dependencies().get(0).result()).isEqualTo("纯文本业务结果");
                    return new ConditionDecision(Action.PROCEED, "有明确依据");
                }, session);
        assertThat(decision.decision()).isEqualTo(Action.PROCEED);
        assertThat(source.getBinding().outputs()).isEmpty();
    }

    @Test
    void cachesEveryOutcomeAcrossSerializationAndRejectsChangedInput() throws Exception {
        for (Action action : Action.values()) {
            Todo target = target();
            AtomicInteger calls = new AtomicInteger();
            ConditionEvaluator evaluator = (request, currentSession) -> {
                calls.incrementAndGet();
                return new ConditionDecision(action, "依据");
            };
            TaskConditions.evaluate(target, List.of(source), "请求", evaluator, session);
            Todo restored = new com.fasterxml.jackson.databind.ObjectMapper().readValue(Json.write(target), Todo.class);
            assertThat(TaskConditions.evaluate(restored, List.of(source), "请求", evaluator, session).decision())
                    .isEqualTo(action);
            assertThat(calls).hasValue(1);
            assertThat(TaskConditions.evaluate(restored, List.of(source), "修改后的请求", evaluator, session).reason())
                    .isEqualTo("CONDITION_INPUT_CHANGED");
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void dependenciesAreCheckedBeforeCallingModel() {
        ConditionEvaluator never = (request, currentSession) -> {
            throw new AssertionError("not called");
        };
        source.setStatus(Status.SKIPPED);
        assertThat(TaskConditions.evaluate(target(), List.of(source), "请求", never, session).decision())
                .isEqualTo(Action.SKIP);
        for (Status status : List.of(Status.FAILED, Status.RUNNING, Status.SUSPENDED, Status.BLOCKED,
                Status.CANCELLED)) {
            source.setStatus(status);
            assertThat(TaskConditions.evaluate(target(), List.of(source), "请求", never, session).decision())
                    .isEqualTo(Action.NEEDS_CLARIFICATION);
        }
        source.setStatus(Status.SUCCEEDED);
        source.setResult("");
        assertThat(TaskConditions.evaluate(target(), List.of(source), "请求", never, session).reason())
                .isEqualTo("DEPENDENCY_RESULT_MISSING");
        Todo target = target();
        target.setWhen(Map.of());
        assertThat(TaskConditions.evaluate(target, List.of(source), "请求", never, session).decision())
                .isEqualTo(Action.PROCEED);
    }

    @Test
    void invalidOrLegacyConditionsCannotReachModel() {
        List<Map<String, Object>> invalid = List.of(
                Map.of("when", Map.of("condition", "需要结果")),
                Map.of("depends_on", List.of("later")),
                Map.of("depends_on", List.of("source", "source")),
                Map.of("key", "source"),
                Map.of("depends_on", List.of("source"), "when", Map.of("op", "GT")),
                Map.of("depends_on", List.of("source"), "when", Map.of("condition", " ")),
                Map.of("depends_on", List.of("source"), "when", Map.of("condition", "x".repeat(4001))),
                Map.of("depends_on", List.of("source"), "when", Map.of("condition", "条件", "script", "unsafe")));
        for (Map<String, Object> input : invalid) {
            assertThatThrownBy(() -> TaskConditions.configure(new Todo(), input, List.of(source)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        Todo legacy = target();
        legacy.setWhen(Map.of("op", "GT"));
        legacy.setConditionEvaluation(new ConditionDecision(Action.PROCEED, "旧判定"));
        assertThat(TaskConditions.evaluate(legacy, List.of(source), "请求", (request, currentSession) -> {
            throw new AssertionError("not called");
        }, session).reason()).isEqualTo("INVALID_CONDITION_CONTRACT");
    }

    @Test
    void nullAndExceptionNeverAuthorizeExecution() {
        assertThat(TaskConditions.evaluate(target(), List.of(source), "请求",
                (request, currentSession) -> null, session)
                .decision()).isEqualTo(Action.NEEDS_CLARIFICATION);
        assertThat(TaskConditions.evaluate(target(), List.of(source), "请求", (request, currentSession) -> {
            throw new IllegalStateException("secret");
        }, session).reason()).isEqualTo("EVALUATOR_UNAVAILABLE");
    }

    @Test
    void arbitraryEvaluatorFailuresAreBlockedAndCached() {
        List<ConditionEvaluator> failures = List.of(
                (request, currentSession) -> {
                    throw new IllegalStateException("failure");
                },
                (request, currentSession) -> {
                    throw new java.util.ConcurrentModificationException("failure");
                },
                (request, currentSession) -> {
                    throw new NullPointerException("failure");
                });
        for (ConditionEvaluator failure : failures) {
            Todo todo = target();
            AtomicInteger calls = new AtomicInteger();
            ConditionEvaluator evaluator = (request, currentSession) -> {
                calls.incrementAndGet();
                return failure.evaluate(request, currentSession);
            };
            ConditionDecision first = TaskConditions.evaluate(todo, List.of(source), "请求", evaluator, session);
            assertThat(first.decision()).isEqualTo(Action.NEEDS_CLARIFICATION);
            assertThat(first.reason()).isEqualTo("EVALUATOR_UNAVAILABLE");
            assertThat(TaskConditions.evaluate(todo, List.of(source), "请求", evaluator, session)).isEqualTo(first);
            assertThat(calls).hasValue(1);
        }
    }

    @Test
    void rejectedEvaluatorInputIsBlockedAndCached() {
        Todo todo = target();
        AtomicInteger calls = new AtomicInteger();
        ConditionEvaluator evaluator = (request, currentSession) -> {
            calls.incrementAndGet();
            throw new IllegalArgumentException("PRIVATE_INPUT");
        };
        ConditionDecision first = TaskConditions.evaluate(todo, List.of(source), "请求", evaluator, session);
        assertThat(first.decision()).isEqualTo(Action.NEEDS_CLARIFICATION);
        assertThat(first.reason()).isEqualTo("EVALUATOR_INVALID_INPUT");
        assertThat(TaskConditions.evaluate(todo, List.of(source), "请求", evaluator, session)).isEqualTo(first);
        assertThat(calls).hasValue(1);
    }

    private Todo target() {
        Todo target = new Todo();
        target.setQuery("执行后续任务");
        TaskConditions.configure(target, Map.of("key", "target", "depends_on", List.of("source"),
                "when", Map.of("condition", "前序结果满足用户条件")), List.of(source));
        TaskConditions.validateBindings(target, List.of(source));
        return target;
    }

    private static Todo source() {
        Todo source = new Todo();
        source.setKey("source");
        source.setQuery("获取业务信息");
        source.setStatus(Status.SUCCEEDED);
        source.setResult("纯文本业务结果");
        source.setBinding(CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().get(0));
        return source;
    }
}
