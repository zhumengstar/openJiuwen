/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * P0-2 第五图纸（cross_validation）编译与调度判据——宏展开为 DAG 的结构正确性。
 */
class CrossValidationBlueprintTest {
    private static final class EchoExecutor implements SubAgentExecutor {
        private final List<String> subGoals;
        private final String memberId;
        private final String output;

        EchoExecutor(List<String> subGoals, String memberId, String output) {
            this.subGoals = subGoals;
            this.memberId = memberId;
            this.output = output;
        }

        @Override
        public String execute(final String userInput, final String subGoal) {
            subGoals.add(memberId + "<<" + subGoal);
            return output;
        }
    }

    @Test
    void compilesToDagWithoutReview() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: cv-basic
                  type: cross_validation
                  perspectives:
                    - {id: risk, instruction: 风险视角}
                    - {id: efficiency, instruction: 效率视角}
                  auditor: {id: judge, instruction: 复查并综合}
                """);

        assertThat(spec.type()).as("交叉验证编译为 DAG").isEqualTo(BlueprintType.DAG);
        assertThat(spec.steps()).extracting(StepSpec::id).containsExactly("p_risk", "p_efficiency", "audit");
        assertThat(auditStep(spec).dependsOn()).containsExactlyInAnyOrder("p_risk", "p_efficiency");
        List<List<StepSpec>> layers = BlueprintScheduler.layering(spec);
        assertThat(layers).hasSize(2);
        assertThat(layers.get(0)).extracting(StepSpec::id).containsExactlyInAnyOrder("p_risk", "p_efficiency");
        assertThat(layers.get(1)).extracting(StepSpec::id).containsExactly("audit");
    }

    @Test
    void compilesToDagWithReviewRoundExcludingOwnPerspective() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: cv-review
                  type: cross_validation
                  review: true
                  perspectives:
                    - {id: risk, instruction: 风险视角}
                    - {id: efficiency, instruction: 效率视角}
                    - {id: feasibility, instruction: 可行性视角}
                  auditor: {id: judge, instruction: 复查并综合}
                """);

        assertThat(spec.members()).extracting(MemberSpec::id)
                .contains("risk", "efficiency", "feasibility", "review_risk", "review_efficiency",
                        "review_feasibility", "judge");
        StepSpec reviewRisk = step(spec, "r_risk");
        assertThat(reviewRisk.member()).isEqualTo("review_risk");
        assertThat(reviewRisk.dependsOn()).as("互审只看别人的结论").containsExactlyInAnyOrder("p_efficiency",
                "p_feasibility");
        assertThat(auditStep(spec).dependsOn()).containsExactlyInAnyOrder("p_risk", "p_efficiency", "p_feasibility",
                "r_risk", "r_efficiency", "r_feasibility");
        assertThat(BlueprintScheduler.layering(spec)).hasSize(3);
    }

    @Test
    void auditorReceivesAllPerspectiveOutputs() {
        List<String> subGoals = Collections.synchronizedList(new ArrayList<>());
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("risk", new EchoExecutor(subGoals, "risk", "RISK-9"));
        bindings.put("efficiency", new EchoExecutor(subGoals, "efficiency", "EFF-8"));
        bindings.put("judge", new EchoExecutor(subGoals, "judge", "FINAL"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: cv-run
                  type: cross_validation
                  perspectives:
                    - {id: risk, instruction: 风险}
                    - {id: efficiency, instruction: 效率}
                  auditor: {id: judge, instruction: 综合}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 2)) {
            result = scheduler.execute(spec, bindings, "问题");
        }

        String judgeSubGoal = subGoals.stream().filter(s -> s.startsWith("judge<<")).findFirst().orElseThrow();
        assertThat(judgeSubGoal).contains("RISK-9").contains("EFF-8");
        assertThat(result.finalOutputText()).contains("FINAL");
        assertThat(result.stepOutcomes()).extracting(StepOutcome::stepId)
                .containsExactlyInAnyOrder("p_risk", "p_efficiency", "audit");
    }

    @Test
    void auditorReceivesReviewOutputsWhenReviewEnabled() {
        // 汇聚义务的完整闭环:互审开启时,审计输入必须同时含视角产物与互审产物
        // (评审发现:此前只有无互审图纸的双视角断言,互审产物那一半无执行级背书)。
        List<String> subGoals = Collections.synchronizedList(new ArrayList<>());
        Map<String, SubAgentExecutor> bindings = new LinkedHashMap<>();
        bindings.put("risk", new EchoExecutor(subGoals, "risk", "RISK-9"));
        bindings.put("efficiency", new EchoExecutor(subGoals, "efficiency", "EFF-8"));
        bindings.put("review_risk", new EchoExecutor(subGoals, "review_risk", "REV-RISK-1"));
        bindings.put("review_efficiency", new EchoExecutor(subGoals, "review_efficiency", "REV-EFF-2"));
        bindings.put("judge", new EchoExecutor(subGoals, "judge", "FINAL"));
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: cv-run-review
                  type: cross_validation
                  review: true
                  perspectives:
                    - {id: risk, instruction: 风险}
                    - {id: efficiency, instruction: 效率}
                  auditor: {id: judge, instruction: 综合}
                """);

        BlueprintResult result;
        try (BlueprintScheduler scheduler = new BlueprintScheduler(new TraceForest(), 4)) {
            result = scheduler.execute(spec, bindings, "问题");
        }

        String judgeSubGoal = subGoals.stream().filter(s -> s.startsWith("judge<<")).findFirst().orElseThrow();
        assertThat(judgeSubGoal).contains("RISK-9").contains("EFF-8")
                .contains("REV-RISK-1").contains("REV-EFF-2");
        assertThat(result.finalOutputText()).contains("FINAL");
    }

    @Test
    void singlePerspectiveFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-lonely
                  type: cross_validation
                  perspectives: [{id: only, instruction: 孤视角}]
                  auditor: {id: judge, instruction: 综合}
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("at least 2 perspectives");
    }

    @Test
    void missingAuditorFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-noaudit
                  type: cross_validation
                  perspectives: [{id: a, instruction: 甲}, {id: b, instruction: 乙}]
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("auditor");
    }

    @Test
    void reviewMemberIdCollisionFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-collide
                  type: cross_validation
                  review: true
                  perspectives: [{id: a, instruction: 甲}, {id: review_a, instruction: 乙}]
                  auditor: {id: judge, instruction: 综合}
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("duplicate member id=review_a");
    }

    @Test
    void reviewNonBooleanScalarFailsFast() {
        // 转测评审(#32 V3):review 写错形态(映射/非布尔标量)属图纸作者笔误,
        // 与 skip_if 同哲学——装载期 fail-fast,不静默降级为不启用
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-review-map
                  type: cross_validation
                  review: {enabled: true}
                  perspectives: [{id: a, instruction: 甲}, {id: b, instruction: 乙}]
                  auditor: {id: judge, instruction: 综合}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("review must be a boolean scalar");
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-review-str
                  type: cross_validation
                  review: enabled
                  perspectives: [{id: a, instruction: 甲}, {id: b, instruction: 乙}]
                  auditor: {id: judge, instruction: 综合}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("review must be a boolean scalar");
    }

    @Test
    void crossValidationWithStepsFailsFast() {
        // 转测评审(#32 D1):steps 由 perspectives/auditor 展开,作者声明即写错,拒绝
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cv-steps
                  type: cross_validation
                  perspectives: [{id: a, instruction: 甲}, {id: b, instruction: 乙}]
                  auditor: {id: judge, instruction: 综合}
                  steps:
                    - {id: s1, member: a}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("must not declare 'steps'");
    }

    private static StepSpec auditStep(final BlueprintSpec spec) {
        return step(spec, "audit");
    }

    private static StepSpec step(final BlueprintSpec spec, final String id) {
        return spec.steps().stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("step not found: " + id));
    }
}
