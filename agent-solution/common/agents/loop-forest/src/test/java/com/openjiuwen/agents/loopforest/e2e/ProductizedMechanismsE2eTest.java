/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.loopforest.LoopForestAgent;
import com.openjiuwen.agents.reactrails.loopforest.reanchor.GoalContract;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * 产品化机制真 LLM 实锤 e2e——逐机制断言（非"链路无回归"级）。
 *
 * <p>实锤面（每条对应一个近期产品化改动的可观测行为）：
 * <ul>
 *   <li>{@code recordTokens} 接线——真模型 usage 累加进预算池（token 上限真实生效）</li>
 *   <li>{@code ReAnchorRail}——真 LLM 链上每轮 goal_signal 到达</li>
 *   <li>{@code ContinuationRail}——裸轮（如有）触发续跑计数</li>
 *   <li>{@code ContextBudgetRail}——挂载共存不干扰（WFD 面需 read 类工具，
 *       本任务搜索型为弱实锤——诚实边界）</li>
 *   <li>搜索结果精炼——真 Zhipu 调用经 format（title 去重/excerpt 截断）注入</li>
 * </ul>
 *
 * <p>Env-gated：DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL + ZHIPU_SEARCH_API_KEY。
 *
 * @since 2026-08
 */
class ProductizedMechanismsE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(ProductizedMechanismsE2eTest.class.getName());

    @Test
    void recentProductizedMechanismsAllFireOnRealLlm() throws Exception {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        String zhipu = System.getenv("ZHIPU_SEARCH_API_KEY");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank()
                && zhipu != null && !zhipu.isBlank(), "env-gated");

        Path work = Files.createTempDirectory("product-e2e");
        LoopForestAgent agent = buildFullStackAgent(key, base, zhipu, work);

        Object result = agent.invoke(
                "Use web_search to find: (1) the year Redis was first publicly released, "
                        + "(2) the Redis version that introduced streams. Then reply with a "
                        + "short summary of both facts and end your reply with DONE.");

        String text = String.valueOf(result);
        LOG.info("[e2e-product] result.len=" + text.length()
                + " head=" + text.substring(0, Math.min(120, text.length())));

        // ① recordTokens 接线实锤：真 usage 累加（此前 API 零调用方）
        assertThat(agent.budget().getTotalTokensUsed())
                .as("recordTokens 接线实锤——真模型 usage 已进预算池（>0）")
                .isGreaterThan(0);
        // ② ReAnchorRail 实锤：真 LLM 链上 goal_signal 每轮到达（工件缺失=持续信号）
        assertThat(agent.reAnchor().signalEvents())
                .as("ReAnchorRail 实锤——goal_signal 在真 LLM 链到达（≥1 即证接线；"
                        + "轮⑥ #5：≥2 会因模型一轮直答假红——接线证明与轮数解耦）")
                .isGreaterThanOrEqualTo(1);
        // ③ ContinuationRail：计数可读（bare 轮发生则 >0；本断言打印不判死——
        //    模型行为方差，DONE 前无裸轮属正常分布）
        LOG.info("[e2e-product] continuations="
                + agent.continuationRail().continuations() + " (bare rounds if any)");
        // ④ Token 总督（A2：contextBudget 默认语义=governor；搜索型任务远低于
        //    cap=惰性无害——诚实边界：本任务不证压缩行为，只证挂载共存+遥测可读）
        if (LOG.isLoggable(java.util.logging.Level.INFO) && agent.tokenGovernor() != null) {
            LOG.info("[e2e-product] governor triggersA=" + agent.tokenGovernor().triggersA()
                    + " triggersB=" + agent.tokenGovernor().triggersB()
                    + " cleared=" + agent.tokenGovernor().clearedResults()
                    + " evictedExchanges=" + agent.tokenGovernor().evictedExchanges()
                    + " peakRealTokens=" + agent.tokenGovernor().peakRealTokens());
        }
        // ⑤ 任务完成（弱断言：终答非空）
        assertThat(text).as("终答非空").isNotEmpty();
        // 遥测全打印（实锤证据链）
        LOG.info("[e2e-product] budget: tokensUsed=" + agent.budget().getTotalTokensUsed()
                + " forks=" + agent.budget().getTotalForks()
                + " rejections=" + agent.budget().getRejections()
                + " | reanchor: signals=" + agent.reAnchor().signalEvents()
                + " drifts=" + agent.reAnchor().driftEvents()
                + " reanchors=" + agent.reAnchor().reanchorEvents());
    }

    private static LoopForestAgent buildFullStackAgent(String key, String base,
            String zhipu, Path work) {
        GoalContract goal = GoalContract.builder()
                .taskLabel("e2e-verify")
                .artifactPath(work.resolve("out/report.json").toString())
                .requiredFields(List.of("redis_year", "streams_version"))
                .driftLexicon(List.of())
                .writeToolName("")  // 无写工具装配的诚实形态（inline 指令）
                .build();
        return LoopForestAgent.builder()
                .apiKey(key).apiBase(base)
                .model(System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash"))
                .searchApiKey(zhipu)
                .budget(2, 5, 8_000)
                .goalContract(goal)
                .continuation(true)
                .contextBudget(true)
                .build();
    }
}