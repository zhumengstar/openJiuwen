/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.workflow;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.orchestration.BlueprintResult;
import com.openjiuwen.agents.orchestration.BlueprintSpec;
import com.openjiuwen.agents.orchestration.BlueprintLoader;
import com.openjiuwen.da.config.DaProperties;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * 模板库真机 e2e——非 pipeline 形态的模板经生产成员工厂真机执行（补强项：
 * research-pipeline 已有宿主全链真机；此处补 DAG 形态模板）。
 *
 * <p>场景：并行深度检索（双检索员并行→汇总员）——标记词 MARK-SEM/MARK-EXACT
 * 由各检索员产出、汇总员复述双标记，证 DAG 模板的三成员依赖与汇聚真实工作。</p>
 *
 * <p>Env：{@code OPENJIUWEN_API_KEY} + {@code OPENJIUWEN_BASE_URL}（缺任一跳过）。</p>
 */
class TeamTemplateRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    @Test
    void parallelDeepRetrievalTemplateRunsRealAgents() throws IOException {
        Assumptions.assumeTrue(KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank(),
                "OPENJIUWEN_API_KEY/BASE_URL 未设置，跳过真 LLM e2e");
        String yaml;
        try (InputStream in = getClass().getResourceAsStream("/workflow-templates/parallel-deep-retrieval.yaml")) {
            assertThat(in).isNotNull();
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        // 场景化改写成员指令（模板保持原样资产；真机场景注入标记词探针）
        BlueprintSpec spec = BlueprintLoader.load(yamlWithProbes(yaml));
        DaProperties properties = new DaProperties();
        properties.getModel().getModel().put("model",
                System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"));
        properties.getModel().getBackend().put("client_provider", "openai");
        properties.getModel().getBackend().put("api_key", KEY);
        properties.getModel().getBackend().put("base_url", BASE);
        DaWorkflowRunner runner = new DaWorkflowRunner(
                DaWorkflowRunner.defaultMemberFactory(properties), 2);

        BlueprintResult result = runner.run(spec == null ? yaml : yamlWithProbes(yaml), "并行检索真机场景").result();

        assertThat(result.stepOutcomes()).extracting(o -> o.stepId())
                .containsExactlyInAnyOrder("semantic", "exact", "summary");
        assertThat(result.outcomes().get("semantic").outputText()).as("语义检索员真产物").isPresent();
        assertThat(result.outcomes().get("exact").outputText()).as("精确检索员真产物").isPresent();
        assertThat(result.finalOutputText()).as("汇总员真产物").isPresent();
        assertThat(result.finalOutputText().orElseThrow()).as("DAG 汇聚：双路标记都到汇总员")
                .contains("MARK-SEM").contains("MARK-EXACT");
    }

    private static String yamlWithProbes(final String original) {
        return original
                .replace("作为语义检索员，用语义检索收集证据",
                        "只输出一行，内容恰好是 MARK-SEM，不要输出其它任何字符")
                .replace("作为精确检索员，用精确匹配收集证据",
                        "只输出一行，内容恰好是 MARK-EXACT，不要输出其它任何字符")
                .replace("作为汇总分析师，合并双路证据并给出结论",
                        "把上游产物(upstream outputs 段)里的全部标记词原样抄写一遍，不要添加任何别的字");
    }
}
