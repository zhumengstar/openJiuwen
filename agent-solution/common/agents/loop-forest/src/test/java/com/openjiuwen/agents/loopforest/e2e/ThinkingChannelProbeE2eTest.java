/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * 思考开关通道验证（e2e 矩阵首闸）——证明 {@code LLM_THINKING} 环境注入
 * （ToolCallingEnforcingModel.withThinkingKwargs → kwargs → 请求体）真实上线。
 *
 * <p>通道为现成基建（agent-core-ext-react-rails，MR 外）；值域：
 * thinking-on/off（deepseek 形态）｜qwen-on/off（qwen 形态）。
 *
 * <p>判别器：选「与 provider 默认相反」的配置才有判别力——透传失效时行为
 * 回落默认、断言必红：
 * <ul>
 *   <li>deepseek-v4-flash / qwen3.8-flash（默认思考开）+ xx-off → 断言无 reasoningContent</li>
 *   <li>qwen-plus-latest（默认思考关）+ qwen-on → 断言有 reasoningContent</li>
 *   <li>与默认同向的格子无判别力 → 只断言终答到达（弱格，日志注明）</li>
 * </ul>
 *
 * <p>Env-gated：DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL + LLM_THINKING（矩阵内必设）。
 * 直连模型栈（同 RunIdentityProbe 形态）锁定引擎通道；直连栈与产品装配共用
 * 同一 ToolCallingEnforcingModel 包装层——通道一致。
 *
 * @since 2026-09
 */
class ThinkingChannelProbeE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(ThinkingChannelProbeE2eTest.class.getName());

    /** 捕获 assistant 消息的 reasoningContent 存在性。 */
    static final class ReasoningCaptureRail extends AgentRail {
        volatile boolean sawReasoning;

        @Override
        public void afterModelCall(AgentCallbackContext ctx) {
            if (ctx.getInputs() instanceof ModelCallInputs mi
                    && mi.getResponse() instanceof AssistantMessage am) {
                String rc = am.getReasoningContent();
                sawReasoning = sawReasoning || (rc != null && !rc.isBlank());
            }
        }
    }

    @Test
    void thinkingToggleReachesWireViaKwargsInjection() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        String thinking = System.getenv("LLM_THINKING");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank()
                && thinking != null && !thinking.isBlank(),
                "Requires DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL + LLM_THINKING");

        String model = System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash");
        boolean wantOn = thinking.trim().endsWith("-on");
        boolean modelDefaultsOn = !model.startsWith("qwen-plus");

        ReasoningCaptureRail probe = new ReasoningCaptureRail();
        DefaultModelClientFactories.ensureRegistered();
        ReActAgent host = new ReActAgent(AgentCard.builder().name("thinking-probe").build());
        ModelClientConfig cli = ModelClientConfig.builder()
                .clientId("thinking-probe-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(key).apiBase(base).verifySsl(true)
                .timeout(300)
                .build();
        ModelRequestConfig req = ModelRequestConfig.builder()
                .modelName(model)
                .temperature(0.1)
                .topP(0.95)
                .maxTokens(4000)
                .build();
        host.setLlm(new ToolCallingEnforcingModel(cli, req));
        host.registerRail(probe);

        Object result = host.invoke("Reply with exactly: CHANNEL-OK", null);
        String text = String.valueOf(result);
        LOG.info("[thinking-probe] model=" + model + " LLM_THINKING=" + thinking
                + " sawReasoning=" + probe.sawReasoning
                + " result=" + text.substring(0, Math.min(40, text.length())));

        // 弱格先立底：通道可用性（终答到达）
        assertThat(text).contains("CHANNEL-OK");

        if (wantOn != modelDefaultsOn) {
            // 强判别格：配置与 provider 默认相反——通道失效则回落默认、断言必红
            if (wantOn) {
                assertThat(probe.sawReasoning)
                        .as("%s 默认思考关，%s 应产生 reasoningContent（无则注入未上线）",
                                model, thinking)
                        .isTrue();
            } else {
                assertThat(probe.sawReasoning)
                        .as("%s 默认思考开，%s 应无 reasoningContent（有则注入未上线）",
                                model, thinking)
                        .isFalse();
            }
        } else {
            LOG.info("[thinking-probe] same-direction cell (default=" + modelDefaultsOn
                    + ", config=" + wantOn + ") - no discriminating power,"
                    + " final-answer assertion only");
        }
    }
}