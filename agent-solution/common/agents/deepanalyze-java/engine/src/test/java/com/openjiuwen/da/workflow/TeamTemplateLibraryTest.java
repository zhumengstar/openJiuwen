/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.orchestration.BlueprintLoader;
import com.openjiuwen.agents.orchestration.BlueprintSpec;
import com.openjiuwen.agents.orchestration.BlueprintType;
import com.openjiuwen.agents.orchestration.DynamicTeamTemplates;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 模板库资产门（P1-2）——九套原版模板的装载/映射/结构判据。
 *
 * <p>映射口径（原版 TeamMode → 蓝图）：pipeline→PIPELINE；graph→DAG；
 * council+crossReview→cross_validation(编译为 DAG)+review；parallel→动态
 * generator。静态八套 YAML + 动态两形态，合计对齐原版九套。</p>
 */
class TeamTemplateLibraryTest {
    private static final String[] STATIC_TEMPLATES = {"research-pipeline", "multi-perspective-council",
        "parallel-research", "comprehensive-analysis", "parallel-deep-retrieval", "comprehensive-deep-analysis",
        "generic-parallel-retrieval", "zero-hallucination"};

    @Test
    void allStaticTemplatesLoad() throws IOException {
        for (String name : STATIC_TEMPLATES) {
            java.util.Optional<String> yaml = WorkflowRunTool.loadTemplate(name);
            assertThat(yaml).as("template asset exists: " + name).isPresent();
            BlueprintSpec spec = BlueprintLoader.load(yaml.orElseThrow());
            assertThat(spec.members()).as(name + " members").isNotEmpty();
        }
    }

    @Test
    void modeMappingMatchesOriginalTeamModes() throws IOException {
        assertThat(load("research-pipeline").type()).isEqualTo(BlueprintType.PIPELINE);
        assertThat(load("comprehensive-analysis").type()).as("原版 graph 的链式形态=PIPELINE")
                .isEqualTo(BlueprintType.PIPELINE);
        assertThat(load("parallel-research").type()).isEqualTo(BlueprintType.DAG);
        assertThat(load("parallel-deep-retrieval").type()).isEqualTo(BlueprintType.DAG);
        assertThat(load("comprehensive-deep-analysis").type()).isEqualTo(BlueprintType.DAG);
        assertThat(load("generic-parallel-retrieval").type()).isEqualTo(BlueprintType.DAG);
        assertThat(load("zero-hallucination").type()).isEqualTo(BlueprintType.DAG);
        BlueprintSpec council = load("multi-perspective-council");
        assertThat(council.type()).as("council+crossReview 编译为 DAG").isEqualTo(BlueprintType.DAG);
        assertThat(council.steps()).extracting(s -> s.id())
                .contains("p_risk", "p_efficiency", "p_feasibility", "r_risk", "r_efficiency", "r_feasibility",
                        "audit");
    }

    @Test
    void councilTemplateCarriesOriginalPerspectiveRoles() throws IOException {
        BlueprintSpec council = load("multi-perspective-council");
        assertThat(council.members()).extracting(m -> m.id())
                .contains("risk", "efficiency", "feasibility", "review_risk", "review_efficiency",
                        "review_feasibility", "chief-analyst");
    }

    @Test
    void dynamicCrossKbComparisonGeneratesPerKbSearchersAndComparator() {
        BlueprintSpec spec = DynamicTeamTemplates.crossKbComparison(List.of("kb-甲", "kb-b"));

        assertThat(spec.type()).isEqualTo(BlueprintType.DAG);
        assertThat(spec.members()).extracting(m -> m.id())
                .containsExactly("searcher-1", "searcher-2", "comparator");
        assertThat(spec.steps()).extracting(s -> s.id()).containsExactly("search-1", "search-2", "compare");
        assertThat(step(spec, "compare").dependsOn()).containsExactlyInAnyOrder("search-1", "search-2");
        assertThat(spec.members().get(0).instruction()).as("真实 kbId 进指令").contains("kb-甲");
    }

    @Test
    void dynamicZeroHallucinationAddsValidateAndCitationReport() {
        BlueprintSpec spec = DynamicTeamTemplates.zeroHallucination(List.of("kb1", "kb2"));

        assertThat(spec.members()).extracting(m -> m.id())
                .contains("searcher-1", "searcher-2", "cross-validator", "citation-reporter");
        assertThat(step(spec, "validate").dependsOn()).containsExactlyInAnyOrder("search-1", "search-2");
        assertThat(step(spec, "report").dependsOn()).containsExactly("validate");
    }

    @Test
    void dynamicTemplatesRejectEmptyKbList() {
        assertThatThrownBy(() -> DynamicTeamTemplates.crossKbComparison(List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static BlueprintSpec load(final String name) throws IOException {
        try (InputStream in = WorkflowRunTool.class
                .getResourceAsStream("/workflow-templates/" + name + ".yaml")) {
            assertThat(in).as(name).isNotNull();
            return BlueprintLoader.load(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static com.openjiuwen.agents.orchestration.StepSpec step(final BlueprintSpec spec, final String id) {
        return spec.steps().stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new AssertionError("step not found: " + id));
    }
}
