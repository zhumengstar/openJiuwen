/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 图纸装载校验测试——fail-fast 五错 + 两型推导。
 */
@Tag("smoke")
class BlueprintLoaderTest {
    @Test
    void validPipelineLoadsInOrder() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: research-pipeline
                  type: pipeline
                  members:
                    - {id: searcher, instruction: 检索}
                    - {id: writer, instruction: 写报告}
                  steps:
                    - {id: s1, member: searcher}
                    - {id: s2, member: writer, skip_if: DEPS_INCONCLUSIVE}
                """);

        assertThat(spec.id()).isEqualTo("research-pipeline");
        assertThat(spec.type()).isEqualTo(BlueprintType.PIPELINE);
        assertThat(spec.steps()).extracting(StepSpec::id).containsExactly("s1", "s2");
        assertThat(spec.steps().get(1).skipIf()).isEqualTo(SkipPolicy.DEPS_INCONCLUSIVE);
        assertThat(spec.steps().get(0).skipIf()).isEqualTo(SkipPolicy.NEVER);
    }

    @Test
    void parallelDerivesStepsFromMembers() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: fan-out
                  type: parallel
                  members:
                    - {id: a, instruction: 甲}
                    - {id: b, instruction: 乙}
                """);

        assertThat(spec.steps()).extracting(StepSpec::member).containsExactly("a", "b");
    }

    @Test
    void singleDerivesStepFromOnlyMember() {
        BlueprintSpec spec = BlueprintLoader.load("""
                blueprint:
                  id: solo
                  type: single
                  members:
                    - {id: only, instruction: 直跑}
                """);

        assertThat(spec.steps()).hasSize(1);
        assertThat(spec.steps().get(0).member()).isEqualTo("only");
    }

    @Test
    void unknownTypeFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: x
                  type: circle
                  members: [{id: a, instruction: i}]
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("unknown blueprint.type=circle");
    }

    @Test
    void dagCycleFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: cyclic
                  type: dag
                  members: [{id: a, instruction: i}, {id: b, instruction: j}]
                  steps:
                    - {id: s1, member: a, depends_on: [s2]}
                    - {id: s2, member: b, depends_on: [s1]}
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("cycle");
    }

    @Test
    void stepReferencingUndeclaredMemberFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: bad-ref
                  type: pipeline
                  members: [{id: a, instruction: i}]
                  steps:
                    - {id: s1, member: ghost}
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("undeclared member=ghost");
    }

    @Test
    void parallelWithStepsFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: mixed
                  type: parallel
                  members: [{id: a, instruction: i}]
                  steps:
                    - {id: s1, member: a}
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("parallel");
    }

    @Test
    void singleWithTwoMembersFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: duo
                  type: single
                  members: [{id: a, instruction: i}, {id: b, instruction: j}]
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("exactly one member");
    }

    @Test
    void singleStepWithDependsOnFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: solo-ghost
                  type: single
                  members: [{id: only, instruction: i}]
                  steps:
                    - {id: s1, member: only, depends_on: [ghost]}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("single step must not declare depends_on");
    }

    @Test
    void duplicateMemberIdFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: dup
                  type: parallel
                  members: [{id: a, instruction: i}, {id: a, instruction: j}]
                """)).isInstanceOf(BlueprintException.class).hasMessageContaining("duplicate member id=a");
    }

    @Test
    void missingBlueprintMappingFailsFast() {
        assertThatThrownBy(() -> BlueprintLoader.load("steps: []"))
                .isInstanceOf(BlueprintException.class).hasMessageContaining("blueprint");
    }

    @Test
    void dagGhostDependencyFailsFast() {
        // 转测评审(#31)补专属断言:DAG depends_on 引用未声明步骤
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: dag-ghost
                  type: dag
                  members: [{id: a, instruction: i}, {id: b, instruction: j}]
                  steps:
                    - {id: s1, member: a}
                    - {id: s2, member: b, depends_on: [ghost]}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("depends_on unknown step=ghost");
    }

    @Test
    void dagSelfLoopFailsFast() {
        // 转测评审(#31)补专属断言:DAG depends_on 含自身
        assertThatThrownBy(() -> BlueprintLoader.load("""
                blueprint:
                  id: dag-self
                  type: dag
                  members: [{id: a, instruction: i}]
                  steps:
                    - {id: s1, member: a, depends_on: [s1]}
                """)).isInstanceOf(BlueprintException.class)
                .hasMessageContaining("s1");
    }
}
