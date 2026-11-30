/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch;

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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * thinking on/off 对照的<b>操纵检验</b>（manipulation check）——证明自变量真的被施加了。
 *
 * <p><b>为什么必须有这个测试</b>：该矩阵把 thinking on/off 当唯一自变量，
 * 但「设了 {@code thinkingBudget(0)}」不等于「厂商真的关掉了思考」。若
 * {@code deepseek-flash} 忽略 {@code thinking.type}（或该 id 恒开思考），
 * on/off 两格实际是<b>同一格跑了两遍</b>，而全部工件断言
 * （报告非空 / 长度 / 落盘）照样全绿——这正是本仓 javadoc 反复警告的
 * 「静默销毁对照且照样全绿」。
 *
 * <p>判别器复用 {@code ThinkingChannelProbeE2eTest} 的形态：直连模型栈 +
 * {@link ReasoningCaptureRail} 捕获 {@code reasoningContent} 的存在性。
 * <b>关键</b>：请求配置必须由 {@link SmartResearch#requestConfigFor} 产出——
 * 这样本测试同时是那个方言映射（qwen 用 {@code enable_thinking}、其余用
 * {@code thinking.type}）的接线承重测试，而不是另写一套参数去测另一件事。
 *
 * <p>断言按<b>厂商默认方向</b>分臂，只断言<b>可证</b>的那一臂（两臂都写死会造假红）：
 * <ul>
 *   <li>默认思考<b>开</b>（当前两格模型）：判别臂是 off。若 on 档<b>也</b>看不到
 *       reasoning → 判别器对该通路是盲的（非流式路径可能不回传），
 *       「开关是否生效」<b>不可判定</b> → 诚实 abort；若 on 看得见而 off
 *       <b>仍</b>看得见 → 关不掉的硬证据 → RED</li>
 *   <li>默认思考<b>关</b>：判别臂是 on——「开不了」即 RED（两个候选因都意味着
 *       该模型上对照未经证实，故不静默放过）</li>
 * </ul>
 *
 * <p>包位置说明：放在 {@code com.openjiuwen.agents.smartresearch}（而非 e2e 子包）
 * 是为了直呼包私有的 {@code requestConfigFor}——测的就是生产映射本身。
 *
 * <p><b>Env</b>：{@code DEEPSEEK_API_KEY} / {@code BAILIAN_API_KEY}；可选
 * {@code BAILIAN_BASE_URL}。缺 key 的格 skip。
 *
 * @since 2026-09-20
 */
public class SmartResearchThinkingDialectProbeTest {
    /**
     * 真会注入 thinking 的 {@code LLM_THINKING} 取值集——单一真源。
     *
     * <p>必须与 {@code ToolCallingEnforcingModel} 的实际分派保持一致；
     * 该处行为若变更，本集须同步（否则守卫会漏或误报）。
     */
    public static final java.util.Set<String> THINKING_OVERRIDING_VALUES =
            java.util.Set.of("thinking-on", "thinking-off", "qwen-on", "qwen-off");

    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(SmartResearchThinkingDialectProbeTest.class.getName());

    /**
     * 环境里存在<b>会真的注入 thinking</b> 的 {@code LLM_THINKING} 取值时 fail-fast，一格都不跑。
     *
     * <p>理由：{@code ToolCallingEnforcingModel.withThinkingKwargs} 在<b>调用时</b>读该环境变量并把
     * thinking 塞进 <b>kwargs</b>，而 {@code BaseModelClient.buildRequestParams} 的合并顺序是
     * extraFields（先）→ kwargs（后）⇒ <b>kwargs 覆盖本测试要验的 extraFields</b>。
     * 后果两者都坏：{@code *-on} 时两档都被强制开 → off 档仍见 reasoning → 本测试 RED，
     * 却把病因归给「厂商关不掉 thinking」；{@code *-off} 时两档都被强制关 → on 档盲 →
     * abort → skip。**本测试的全部意义就是证明开关生效，环境变量一来它就整体失效。**
     *
     * <p><b>判别集必须精确到「真会注入的取值」</b>：
     * 源码实测（{@code ToolCallingEnforcingModel}）<b>只有</b>
     * {@code thinking-on} / {@code thinking-off} / {@code qwen-on} / {@code qwen-off} 四个值会注入；
     * {@code null} / 空串 / {@code none} 按实现是<b>明确不注入</b>（withThinkingKwargs 的 null/空串/none 早返回），
     * 任何无关取值（如本仓其它矩阵惯用的 {@code glm-off}）同样不注入。
     * 若这里写成 {@code isNull()} 一刀切，这些<b>无害</b>取值会造成<b>假 RED</b>，
     * 而 runner 把该失败读成 exit 5「thinking 开关在该模型上红」⇒ <b>把「环境变量存在」误诊为「开关失效」</b>。
     */
    @org.junit.jupiter.api.BeforeAll
    static void ambientThinkingMustNotOverride() {
        String ambient = System.getenv("LLM_THINKING");
        assertThat(ambient != null && THINKING_OVERRIDING_VALUES.contains(ambient))
                .as("LLM_THINKING=%s 会经 kwargs 覆盖 requestConfigFor 的 extraFields，"
                        + "本探针的 on/off 对照整体失效（且会把病因误报给厂商）——须先 unset；"
                        + "无害取值（none/空串/glm-off 等）不注入，不应误报", ambient)
                .isFalse();
    }

    /**
     * 捕获 assistant 消息的 {@code reasoningContent} 存在性。
     */
    static final class ReasoningCaptureRail extends AgentRail {
        /** 是否见过非空 reasoningContent。 */
        volatile boolean sawReasoning;

        @Override
        public void afterModelCall(final AgentCallbackContext ctx) {
            if (ctx.getInputs() instanceof ModelCallInputs mi
                    && mi.getResponse() instanceof AssistantMessage am) {
                String rc = am.getReasoningContent();
                sawReasoning = sawReasoning || (rc != null && !rc.isBlank());
            }
        }
    }

    /**
     * 对每个实验模型做 on/off 两次极短调用，在<b>与厂商默认相反的那一臂</b>上判定。
     *
     * <p>为什么必须按默认方向分臂：透传失效的表现是「回落到厂商默认」。
     * 若模型默认思考<b>开</b>，则判别臂是 <b>off</b>——「关不掉」可证；
     * 若默认<b>关</b>，判别臂是 <b>on</b>——「开不了」可证。
     * 只写 off 臂的话，默认关的模型上「开关被忽略」会落进 abort/skip
     * （runner 只 WARN），<b>恰好把它要抓的失效模式降级成静默</b>。
     *
     * @param model 模型名（与 thinking on/off 对照矩阵同源）
     * @param defaultsOn 该模型厂商默认是否思考开（决定哪一臂有判别力）
     */
    @ParameterizedTest(name = "{0}: thinking on/off 必须有判别力（默认{1}）")
    @CsvSource({"deepseek-flash, true", "qwen3.8-flash, true"})
    void thinkingToggleHasDiscriminatingPower(final String model, final boolean defaultsOn) {
        boolean isQwen = model.toLowerCase(java.util.Locale.ROOT).contains("qwen");
        String keyEnv = isQwen ? "BAILIAN_API_KEY" : "DEEPSEEK_API_KEY";
        String key = System.getenv(keyEnv);
        Assumptions.assumeTrue(key != null && !key.isBlank(), keyEnv + " 未设置，跳过 " + model);
        String base = isQwen
                ? com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.envOr("BAILIAN_BASE_URL",
                        com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.DEFAULT_BAILIAN_BASE_URL)
                : com.openjiuwen.agents.smartresearch.e2e.E2eTestSupport.DEEPSEEK_BASE_URL;

        ProbeResult on = probe(model, key, base, 1000);
        ProbeResult off = probe(model, key, base, 0);

        // 观测行先于一切断言（4-lens round-P69b）：断言红时两臂的 sawReasoning 读数
        // 已落日志——2026-09-26 094558 矩阵的 ds 组红曾把判别臂观测一并丢失。
        LOG.info("🔎 " + model + ": reasoning on=" + on.sawReasoning()
                + " off=" + off.sawReasoning() + " defaultsOn=" + defaultsOn
                + " | answerArrived on=" + answerArrived(on)
                + " off=" + answerArrived(off));

        // 弱格先立底：**通道可用**——判据是「终答应答到达」（非空且非 String.valueOf(null)
        // 的 "null" 字面占位）。不检查字面回显（4-lens round-P69b：2026-09-26 矩阵 ds 组
        // on 臂答 CHANNEL-index——answer 已到达、通道无恙，字面断言却红，把「测通道」
        // 错执成「测服从」；通道承重与服从性承重是两件事，
        // 后者不是本探针的自变量）。
        assertThat(answerArrived(on))
                .as("%s on 档终答应到达（弱格先立底：通道可用）", model)
                .isTrue();
        assertThat(answerArrived(off))
                .as("%s off 档终答应到达（弱格先立底：通道可用）", model)
                .isTrue();

        if (defaultsOn) {
            // 弱格先立底：若 on 档也看不到 reasoning，则本判别器对该模型/该通路是盲的
            // （如非流式路径不回传 reasoningContent），此时「开关是否生效」<b>不可判定</b>——
            // 诚实 abort 并写明，绝不据此判 on/off 有效或无效（那是假承重）。
            Assumptions.assumeTrue(on.sawReasoning(),
                    model + " 的 on 档也未观测到 reasoningContent：本判别器无法观测该模型的思考通道，"
                            + "「开关是否生效」不可判定（非「开关失效」）——需改流式判别器，"
                            + "在此之前 on/off 对照在该模型上<b>未经操纵检验</b>");

            // 强判别格：判别器在 on 档确实看得见思考，则 off 档若仍看得见，
            // 就是「关不掉」的硬证据——on/off 两格实为同一格跑两遍，而
            // 工件断言（报告非空/长度/落盘）照样全绿。
            assertThat(off.sawReasoning())
                    .as("%s 的 thinking 关不掉：thinkingBudget(0) 后仍现 reasoningContent"
                            + "——该模型的 on/off 对照不成立（两格同源），"
                            + "而工件断言照样全绿", model)
                    .isFalse();
        } else {
            // 默认关的模型：判别臂在 on 档。此处 off 档「看不见」是默认行为，
            // 不能当尺子可用性证明（盲判别器也会看不见），故只作前提说明。
            Assumptions.assumeTrue(!off.sawReasoning(),
                    model + " 默认思考关，但 off 档竟观测到 reasoningContent——"
                            + "判别器读数与模型默认矛盾，无法据此判定（先查判别器）");

            // 「开不了」＝开关（或方言）失效。注意此处 RED 有两个候选因：
            // ① 开关真的没生效；② 本判别器看不见该通路的思考。两者都意味着
            // 「本模型上 on/off 对照未经证实」，故都要报出来而非静默放过。
            assertThat(on.sawReasoning())
                    .as("%s 默认思考关，thinkingBudget>0 后仍未见 reasoningContent"
                            + "——① 开关/方言未生效，或 ② 本判别器看不见该通路；"
                            + "两者都意味着 on/off 对照在该模型上未经证实", model)
                    .isTrue();
        }
    }

    /**
     * 单次探测：用 {@link SmartResearch#requestConfigFor} 产出请求配置（测的就是生产映射）。
     *
     * @param model 模型名
     * @param key API key
     * @param base 端点
     * @param budget thinking 预算（&gt;0 开 / 0 关）
     * @return 探测结果
     */
    private static ProbeResult probe(final String model, final String key,
            final String base, final int budget) {
        ReasoningCaptureRail rail = new ReasoningCaptureRail();
        DefaultModelClientFactories.ensureRegistered();
        ReActAgent host = new ReActAgent(AgentCard.builder().name("thinking-dialect-probe").build());
        ModelClientConfig cli = ModelClientConfig.builder()
                .clientId("thinking-dialect-probe-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(key).apiBase(base).verifySsl(true)
                .timeout(300)
                .build();
        ModelRequestConfig req = SmartResearch.requestConfigFor(model, budget);
        host.setLlm(new ToolCallingEnforcingModel(cli, req));
        host.registerRail(rail);

        Object result = host.invoke("Reply with exactly: CHANNEL-OK", null);
        return new ProbeResult(String.valueOf(result), rail.sawReasoning);
    }

    /**
     * 探测结果。
     *
     * @param answer 终答文本（{@code String.valueOf(原始结果)}——注意 null 会物化为
     *               四字符面值 {@code "null"}，判「到达」须用 {@link #answerArrived}）
     * @param sawReasoning 是否出现非空 reasoningContent
     */
    private record ProbeResult(String answer, boolean sawReasoning) {
    }

    /**
     * 终答应答是否真的到达：非空白且不是 {@code String.valueOf(null)} 的字面占位。
     *
     * @param p 探测结果
     * @return 到达为 true
     */
    private static boolean answerArrived(final ProbeResult p) {
        return p.answer() != null && !p.answer().isBlank()
                && !"null".equals(p.answer());
    }
}