/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;
import com.openjiuwen.da.config.DaProperties;
import com.openjiuwen.harness.factory.HarnessFactory;
import com.openjiuwen.harness.schema.config.DeepAgentConfig;
import com.openjiuwen.harness.tools.ToolOutput;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 内嵌工具装配面离线判据——不依赖真模型，经 agent 回调派发面直发
 * AFTER_TOOL_CALL，锁死装配路径的注册契约（真 LLM 面由
 * DaStructuredOutputRealLlmE2eTest 承载；execute(ToolCall) 直驱不经 rail
 * 消费链，不适合作载体）。
 */
class DaEmbeddedToolsAssemblyTest {
    /**
     * embedded-tools 关态下 rail 仍注册并改写——工具结果 JSON 化的注册
     * 无条件性（选区＝全部 ToolOutput 生产者）离线可判：经生产装配路径
     * attachIfEnabled（关态）后向 agent 直发一次 AFTER_TOOL_CALL，断言
     * 已注册的 rail 把 ToolOutput 改写为 JSON（注册回退则无人应答）。
     */
    @Test
    void railRewritesToolResultOfflineWhenEmbeddedToolsDisabled() {
        var deepAgent = HarnessFactory.createDeepAgent(
                AgentCard.builder().id("assembly-offline").name("assembly-offline").build(),
                DeepAgentConfig.builder().build(), null);
        try {
            deepAgent.ensureInitialized();
            ReActAgent react = deepAgent.getAgent();

            DaStructuredOutputTool tool = new DaStructuredOutputTool();
            react.getAbilityManager().add(tool.getCard());
            Runner.resourceMgr().removeTool(tool.getCard().getId(), null, TagMatchStrategy.ANY, true);
            Runner.resourceMgr().addTool(tool, deepAgent.getCard().getId());

            DaProperties properties = new DaProperties();
            properties.getEmbeddedTools().setEnabled(false);
            DaEmbeddedTools.attachIfEnabled(properties, deepAgent, null);

            ToolCall call = new ToolCall();
            call.setId("offline-1");
            call.setName(DaStructuredOutputTool.TOOL_ID);
            ToolCallInputs inputs = new ToolCallInputs();
            inputs.setToolCall(call);
            inputs.setToolName(DaStructuredOutputTool.TOOL_ID);
            inputs.setToolResult(ToolOutput.builder().success(true)
                    .data(Map.of("structured", true)).build());
            AgentCallbackContext ctx = AgentCallbackContext.builder().build();
            ctx.setInputs(inputs);

            react.fireCallbackEvent(AgentCallbackEvent.AFTER_TOOL_CALL, ctx);

            assertThat(inputs.getToolResult())
                    .as("embedded-tools 关态下 rail 仍注册并改写（注册无条件）")
                    .isInstanceOf(String.class);
            assertThat(String.valueOf(inputs.getToolResult())).contains("\"structured\":true");
        } finally {
            deepAgent.destroy();
        }
    }
}
