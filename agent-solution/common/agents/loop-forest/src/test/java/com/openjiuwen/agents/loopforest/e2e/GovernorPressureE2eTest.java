/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.loopforest.LoopForestAgent;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 总督压力 e2e——真实 LLM 上下文增长触发级联 A/B，验证任务在治理下仍完成
 * （产品核心声明：清内容不丢结构、逐出保配对、调用记录可数）。
 *
 * <p>压力构造（自包含，不依赖 part-2 语料）：test 本地工具每调用返回 ~5.7KB
 * 文本；任务要求串行取 8 节（每轮一调用——给后馈式留出反应轮，这是设计靶区的
 * 稳态增长形态；单轮并发全取属 A8 单轮增长形态，非本测试对象）再报不同节数——
 * 上下文自然增长越线，总督在真实 usage 反馈后清旧结果/逐出旧交换组。
 *
 * <p>断言（预注册）：
 * <ol>
 *   <li>完成性：终答报出 8（治理不清调用记录——模型可数）</li>
 *   <li>真实触发：triggersA + triggersB ≥ 1（真实 inputTokens 越线）</li>
 *   <li>真实动作：clearedResults + evictedExchanges ≥ 1（级联非空转）</li>
 *   <li>峰值有界：peakRealTokens ≤ 5×cap（瞬态超调余量——后馈式冷启峰
 *       实测可至 3.2×cap，5× 是防回归下界非精确帽）</li>
 * </ol>
 *
 * <p>Env-gated：DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL；GLH_TOK_CAP（缺省 12_000）。
 *
 * @since 2026-09
 */
class GovernorPressureE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(GovernorPressureE2eTest.class.getName());

    /** 逐节取文工具——每次调用返回 ~5.7KB 段文本（压力源，自包含）。 */
    static final class FetchSectionTool extends Tool {
        FetchSectionTool() {
            super(ToolCard.builder()
                    .id("fetch_section")
                    .name("fetch_section")
                    .description("Fetch one report section by number (1-8)."
                            + " Returns the full section text.")
                    .inputParams(Map.of(
                            "type", "object",
                            "properties", Map.of(
                                    "section", Map.of(
                                            "type", "integer",
                                            "description", "section number 1-8")),
                            "required", List.of("section")))
                    .build());
        }

        @Override
        public Object invoke(Map<String, Object> args, Map<String, Object> kwargs) {
            int n;
            try {
                n = Integer.parseInt(String.valueOf(args.get("section")).trim());
            } catch (NumberFormatException e) {
                return Map.of("error", "section must be an integer 1-8");
            }
            if (n < 1 || n > 8) {
                return Map.of("error", "section out of range: " + n);
            }
            String filler = ("SECTION " + n + " CONTENT. ").repeat(220);
            return Map.of("section", n, "text", filler);
        }

        @Override
        public java.util.Iterator<Object> stream(Map<String, Object> args,
                Map<String, Object> kwargs) {
            return List.of((Object) invoke(args, kwargs)).iterator();
        }
    }

    @Test
    void governorCascadeFiresAndTaskStillCompletes() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank(), "env-gated");
        long cap = Long.parseLong(
                System.getenv().getOrDefault("GLH_TOK_CAP", "12000").trim());

        LoopForestAgent agent = LoopForestAgent.builder()
                .apiKey(key).apiBase(base)
                .model(System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash"))
                .extraTool(new FetchSectionTool())
                .contextBudget(true)
                .governorCapTokens(cap)
                .build();

        long t0 = System.currentTimeMillis();
        Object result = agent.invoke("Use fetch_section to fetch sections 1 through 8,"
                + " strictly one call per turn (wait for each result before the next),"
                + " never re-fetching a section you already have. Then reply with exactly"
                + " the number of DISTINCT sections you fetched.");
        long elapsedMs = System.currentTimeMillis() - t0;
        String text = String.valueOf(result);
        var gov = agent.tokenGovernor();
        LOG.info("[governor-pressure] cap=" + cap + " elapsed_ms=" + elapsedMs
                + " triggersA=" + gov.triggersA() + " triggersB=" + gov.triggersB()
                + " cleared=" + gov.clearedResults() + " evicted=" + gov.evictedExchanges()
                + " peak=" + gov.peakRealTokens()
                + " result=" + text.substring(0, Math.min(60, text.length())));

        assertThat(text).as("任务在治理下完成——终答报出节数").contains("8");
        assertThat(gov.triggersA() + gov.triggersB())
                .as("真实 inputTokens 越线触发级联").isGreaterThanOrEqualTo(1);
        assertThat(gov.clearedResults() + gov.evictedExchanges())
                .as("级联非空转（清内容/逐出至少发生一次）").isGreaterThanOrEqualTo(1);
        assertThat(gov.peakRealTokens())
                .as("峰值有界（≤5×cap——瞬态超调余量，非精确帽）")
                .isLessThanOrEqualTo(5 * cap);
    }
}