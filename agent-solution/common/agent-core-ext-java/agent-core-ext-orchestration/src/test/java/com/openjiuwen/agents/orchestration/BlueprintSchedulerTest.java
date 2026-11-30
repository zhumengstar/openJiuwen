/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;

/**
 * 调度器判据场景（设计稿 §6 场景 1-5）——伪成员注入、无模型依赖、结果确定性。
 */
class BlueprintSchedulerTest {
    private static final class RecordingExecutor implements SubAgentExecutor {
        private final List<String> calls;
        private final String memberId;
        private final String output;

        RecordingExecutor(List<String> calls, String memberId, String output) {
            this.calls = calls;
            this.memberId = memberId;
            this.output = output;
        }

        @Override
        public String execute(final String userInput, final String subGoal) {
            calls.add(memberId + "|" + subGoal);
            return output;
        }
    }

    @Test
    void pipelineRunsInOrderAndHandsOffUpstreamOutput() {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("searcher", new RecordingExecutor(calls, "searcher", "evidence-1"));
        bindings.put("writer", new RecordingExecutor(calls, "writer", "report-1"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: p
                  type: pipeline
                  members:
                    - {id: searcher, instruction: 检索}
                    - {id: writer, instruction: 写报告}
                  steps:
                    - {id: s1, member: searcher}
                    - {id: s2, member: writer}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 2)) {
            result = scheduler.execute(spec, bindings, "user-input");
        }

        assertThat(result.stepOutcomes()).extracting(StepOutcome::stepId).containsExactly("s1", "s2");
        assertThat(calls.get(0)).startsWith("searcher|检索");
        assertThat(calls.get(1)).startsWith("writer|写报告").contains("evidence-1");
        assertThat(result.finalOutputText()).contains("report-1");
        assertThat(result.outcomes().get("s1").branchId()).isNotBlank();
    }

    @Test
    void dagDiamondPlacesDependentAfterBothBranches() {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("a", new RecordingExecutor(calls, "a", "a-out"));
        bindings.put("b", new RecordingExecutor(calls, "b", "b-out"));
        bindings.put("c", new RecordingExecutor(calls, "c", "c-out"));
        bindings.put("d", new RecordingExecutor(calls, "d", "d-out"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: diamond
                  type: dag
                  members:
                    - {id: a, instruction: 甲}
                    - {id: b, instruction: 乙}
                    - {id: c, instruction: 丙}
                    - {id: d, instruction: 丁}
                  steps:
                    - {id: s1, member: a}
                    - {id: s2, member: b, depends_on: [s1]}
                    - {id: s3, member: c, depends_on: [s1]}
                    - {id: s4, member: d, depends_on: [s2, s3]}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 4)) {
            result = scheduler.execute(spec, bindings, "u");
        }

        List<String> order = result.stepOutcomes().stream().map(StepOutcome::stepId).toList();
        assertThat(order.indexOf("s1")).isLessThan(order.indexOf("s2"));
        assertThat(order.indexOf("s1")).isLessThan(order.indexOf("s3"));
        assertThat(order.indexOf("s2")).isLessThan(order.indexOf("s4"));
        assertThat(order.indexOf("s3")).isLessThan(order.indexOf("s4"));
        assertThat(calls.stream().filter(c -> c.startsWith("d|")).findFirst().orElseThrow())
                .contains("b-out").contains("c-out");
    }

    @Test
    void parallelRunsAllAndRegistersInDeclarationOrder() {
        List<String> calls = Collections.synchronizedList(new ArrayList<>());
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("a", new RecordingExecutor(calls, "a", "1"));
        bindings.put("b", new RecordingExecutor(calls, "b", "2"));
        bindings.put("c", new RecordingExecutor(calls, "c", "3"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: fan
                  type: parallel
                  members:
                    - {id: a, instruction: 甲}
                    - {id: b, instruction: 乙}
                    - {id: c, instruction: 丙}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 3)) {
            result = scheduler.execute(spec, bindings, "u");
        }

        assertThat(result.stepOutcomes()).extracting(StepOutcome::memberId).containsExactly("a", "b", "c");
        assertThat(calls).hasSize(3);
    }

    @Test
    void singleRunsDirectly() {
        Map<String, SubAgentExecutor> bindings =
                Map.of("only", new RecordingExecutor(new ArrayList<>(), "only", "solo-out"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: solo
                  type: single
                  members: [{id: only, instruction: 直跑}]
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1)) {
            result = scheduler.execute(spec, bindings, "u");
        }

        assertThat(result.finalOutputText()).contains("solo-out");
        assertThat(result.stepOutcomes()).hasSize(1);
    }

    @Test
    void inconclusiveUpstreamSkipsDependentStep() {
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("a", new RecordingExecutor(new ArrayList<>(), "a", "   "));
        bindings.put("b", new RecordingExecutor(new ArrayList<>(), "b", "never-runs"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: skip-chain
                  type: dag
                  members:
                    - {id: a, instruction: 甲}
                    - {id: b, instruction: 乙}
                  steps:
                    - {id: s1, member: a}
                    - {id: s2, member: b, depends_on: [s1], skip_if: DEPS_INCONCLUSIVE}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 2)) {
            result = scheduler.execute(spec, bindings, "u");
        }

        StepOutcome skipped = result.outcomes().get("s2");
        assertThat(skipped.skipped()).isTrue();
        assertThat(skipped.outputText()).isEmpty();
        assertThat(skipped.branchId()).isNotBlank();
        assertThat(result.outcomes().get("s1").skipped()).isFalse();
        assertThat(result.finalOutputText()).isEmpty();
    }

    @Test
    void missingBindingFailsFastBeforeAnyExecution() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: gap
                  type: single
                  members: [{id: only, instruction: i}]
                """);

        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 1)) {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> scheduler.execute(spec, Map.of(), "u"))
                    .isInstanceOf(BlueprintException.class).hasMessageContaining("member=only");
        }
    }
}
