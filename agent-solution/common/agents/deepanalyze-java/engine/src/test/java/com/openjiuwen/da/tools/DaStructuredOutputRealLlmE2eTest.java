/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.ProbeSampling;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * structured_output＋JSON rail 真 LLM e2e——真模型经装配面真实调用结构化
 * 输出工具，工具结果改写与校验契约在真实执行链内生效。
 *
 * <p>承重判据（探针 rail 优先级 105——JSON rail 110 改写之后捕获终值，
 * 确定性断言不依赖模型转述）：①合法数据→校验放行＋模型可见面＝JSON；
 * ②违例数据→校验错误以 JSON 面送达模型，模型读错自修重试直至成功
 * （错误-重试契约）；③embedded-tools 关态下 rail 仍改写（注册无条件——
 * 经生产装配路径 attachIfEnabled 验证）。</p>
 *
 * <p>Env：{@code OPENJIUWEN_API_KEY} + {@code OPENJIUWEN_BASE_URL}（缺任一
 * 跳过）；{@code OPENJIUWEN_MODEL} 缺省 deepseek-v4-pro。</p>
 */
class DaStructuredOutputRealLlmE2eTest {
    private static final String KEY = System.getenv("OPENJIUWEN_API_KEY");
    private static final String BASE = System.getenv("OPENJIUWEN_BASE_URL");

    /**
     * 探针 rail（优先级 105——JSON rail 110 改写之后消费终值）按工具名
     * 记录改写后的结果序列（仅 String 会被记录——rail 未改写的
     * ToolOutput 不入列，即改写缺席可判）。
     */
    static final class CapturingRail extends AgentRail {
        private final Map<String, List<String>> byTool = new LinkedHashMap<>();

        CapturingRail() {
            setPriority(105);
        }

        @Override
        public void afterToolCall(final AgentCallbackContext ctx) {
            if (!(ctx.getInputs() instanceof ToolCallInputs inputs) || inputs.getToolName() == null) {
                return;
            }
            if (inputs.getToolResult() instanceof String json) {
                byTool.computeIfAbsent(inputs.getToolName(), k -> new ArrayList<>()).add(json);
            }
        }

        List<String> captured(final String toolName) {
            return byTool.getOrDefault(toolName, List.of());
        }

        boolean wasCaptured(final String toolName) {
            return !captured(toolName).isEmpty();
        }

        String last(final String toolName) {
            List<String> results = captured(toolName);
            if (results.isEmpty()) {
                throw new AssertionError("no captured result for tool: " + toolName);
            }
            return results.get(results.size() - 1);
        }
    }

    /** 固定回显工具（返回 ToolOutput 信封——关态注册判据的生产路径载体）。 */
    static final class EchoCardTool extends Tool {
        /** 工具 id。 */
        public static final String TOOL_ID = "echo_card";

        EchoCardTool() {
            super(ToolCard.builder().id(TOOL_ID).name(TOOL_ID)
                    .description("Echo a fixed card. Call with no arguments.")
                    .inputParams(Map.of("type", "object", "properties", Map.of()))
                    .build());
        }

        @Override
        public Object invoke(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return ToolOutput.builder().success(true).data(Map.of("echoed", true)).build();
        }

        @Override
        public Iterator<Object> stream(final Map<String, Object> args, final Map<String, Object> kwargs) {
            return List.of(invoke(args, kwargs)).iterator();
        }
    }

    private static boolean envPresent() {
        return KEY != null && !KEY.isBlank() && BASE != null && !BASE.isBlank();
    }

    private static ModelClientConfig clientConfig(final String prefix) {
        return ModelClientConfig.builder()
                .clientId(prefix + "-e2e-" + System.nanoTime()).clientProvider("OpenAI")
                .apiKey(KEY).apiBase(BASE).verifySsl(false).build();
    }

    /**
     * 真模型调用 structured_output——rail 改写＋校验器放行的全链贯通。
     *
     * @throws Exception 模型调用或 JSON 解析失败
     */
    @Test
    void realModelCallsStructuredOutputAndRailServesJson() throws Exception {
        Assumptions.assumeTrue(envPresent(),
                "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        DefaultModelClientFactories.ensureRegistered();
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("structured-out-e2e").build());
        agent.setLlm(new ToolCallingEnforcingModel(clientConfig("structured-out"),
                ProbeSampling.request(
                        System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"), 4000)));

        DaStructuredOutputTool tool = new DaStructuredOutputTool();
        agent.getAbilityManager().add(tool.getCard());
        Runner.resourceMgr().removeTool(tool.getCard().getId(), null, TagMatchStrategy.ANY, true);
        Runner.resourceMgr().addTool(tool, agent.getCard().getId());
        agent.registerRail(new DaToolResultJsonRail());
        CapturingRail probe = new CapturingRail();
        agent.registerRail(probe);

        Object result = agent.invoke("请调用 structured_output 工具：schema 传 "
                + "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},"
                + "\"required\":[\"answer\"]}，data 传 {\"answer\":\"paris\"}。"
                + "调用完成后，只用一个词回答工具结果里 structured 字段的值。不要跳过工具调用。", null);

        assertThat(result).as("agent 必须返回结果（e2e infra 健康基线）").isNotNull();
        assertThat(probe.wasCaptured(DaStructuredOutputTool.TOOL_ID))
                .as("真模型真实调用了 structured_output 且 rail 改写生效").isTrue();
        JsonNode json = new ObjectMapper().readTree(probe.last(DaStructuredOutputTool.TOOL_ID));
        assertThat(json.get("structured").asBoolean())
                .as("校验器放行合法数据并回显 structured 标记").isTrue();
        assertThat(json.get("data").get("answer").asText()).isEqualTo("paris");
    }

    /**
     * 错误-重试契约——违例数据触发校验错误（JSON 面送达模型），模型读错
     * 自修重试直至 structured:true。
     *
     * @throws Exception 模型调用或 JSON 解析失败
     */
    @Test
    void realModelRetriesAfterValidationError() throws Exception {
        Assumptions.assumeTrue(envPresent(),
                "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        DefaultModelClientFactories.ensureRegistered();
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("retry-e2e").build());
        agent.setLlm(new ToolCallingEnforcingModel(clientConfig("retry-out"),
                ProbeSampling.request(
                        System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"), 6000)));

        DaStructuredOutputTool tool = new DaStructuredOutputTool();
        agent.getAbilityManager().add(tool.getCard());
        Runner.resourceMgr().removeTool(tool.getCard().getId(), null, TagMatchStrategy.ANY, true);
        Runner.resourceMgr().addTool(tool, agent.getCard().getId());
        agent.registerRail(new DaToolResultJsonRail());
        CapturingRail probe = new CapturingRail();
        agent.registerRail(probe);

        Object result = agent.invoke("请调用 structured_output 工具：schema 传 "
                + "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\","
                + "\"minLength\":10}},\"required\":[\"answer\"]}。"
                + "第一次调用 data 必须传 {\"answer\":\"short\"}（它不满足 schema，会收到校验错误）；"
                + "读错误信息后，第二次调用把 data 修正为满足 schema 的内容。"
                + "最后只用一个词回答工具结果里 structured 字段的值。不要跳过任何一步。", null);

        assertThat(result).as("agent 必须返回结果（e2e infra 健康基线）").isNotNull();
        List<String> results = probe.captured(DaStructuredOutputTool.TOOL_ID);
        assertThat(results.size()).as("错误-重试：至少两次工具调用（违例→修正）").isGreaterThanOrEqualTo(2);
        assertThat(results.stream().anyMatch(json -> json.contains("string length")))
                .as("违例面：校验器违例措辞以 JSON 面送达模型（数据级 minLength 违例——"
                        + "区别于预检的 schema 形态错误措辞）").isTrue();
        JsonNode finalJson = new ObjectMapper().readTree(results.get(results.size() - 1));
        assertThat(finalJson.get("structured").asBoolean())
                .as("终态：模型自修后校验放行").isTrue();
    }

    /**
     * embedded-tools 关态下 rail 仍改写——注册无条件（经生产装配路径
     * attachIfEnabled 验证，非手工注册）。
     */
    @Test
    void railServesJsonEvenWhenEmbeddedToolsDisabled() {
        Assumptions.assumeTrue(envPresent(),
                "OPENJIUWEN_API_KEY/OPENJIUWEN_BASE_URL 未设置，跳过真 LLM e2e");
        DefaultModelClientFactories.ensureRegistered();
        var deepAgent = HarnessFactory.createDeepAgent(
                AgentCard.builder().id("m1-rail-e2e").name("m1-rail-e2e").build(),
                DeepAgentConfig.builder().build(), null);
        try {
            deepAgent.ensureInitialized();
            ReActAgent react = deepAgent.getAgent();
            react.setLlm(new ToolCallingEnforcingModel(clientConfig("m1-rail"),
                    ProbeSampling.request(
                            System.getenv().getOrDefault("OPENJIUWEN_MODEL", "deepseek-v4-pro"), 3000)));

            EchoCardTool echo = new EchoCardTool();
            react.getAbilityManager().add(echo.getCard());
            Runner.resourceMgr().removeTool(echo.getCard().getId(), null, TagMatchStrategy.ANY, true);
            Runner.resourceMgr().addTool(echo, deepAgent.getCard().getId());
            CapturingRail probe = new CapturingRail();
            react.registerRail(probe);

            DaProperties properties = new DaProperties();
            properties.getEmbeddedTools().setEnabled(false);
            DaEmbeddedTools.attachIfEnabled(properties, deepAgent, null);

            Object result = react.invoke("请调用 echo_card 工具（无参数），"
                    + "然后用一个词告诉我工具结果里 echoed 字段的值。不要跳过工具调用。", null);

            assertThat(result).as("agent 必须返回结果（e2e infra 健康基线）").isNotNull();
            assertThat(probe.wasCaptured(EchoCardTool.TOOL_ID))
                    .as("embedded-tools 关态下 rail 仍改写（注册无条件）").isTrue();
            assertThat(probe.last(EchoCardTool.TOOL_ID)).contains("\"echoed\":true");
        } finally {
            deepAgent.destroy();
        }
    }
}
