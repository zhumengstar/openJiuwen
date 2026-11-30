/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.spike;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 一次性探针（Phase 3 spike #1，风险 i）：DeepAgentRail.beforeToolCall 桥接语义。
 *
 * <p>验证四件事：</p>
 * <ol>
 * <li>ctx.getValues() 中工具名/工具入参的真实键名与类型（对照 javap 的 INPUT_KEYS：
 * tool_call / tool_name / tool_args / tool_result / tool_msg）；</li>
 * <li>裸 reject(msg) 是否真拦截工具调用（MCP server 不被打到）、拦截后 ReAct 循环
 * 是否能继续（悬空 tool_call 是否导致网关 400）；</li>
 * <li>reject + 回写 tool_result/tool_msg 后模型侧看到什么；</li>
 * <li>抛 IllegalStateException 是否拦截（Python raise PermissionError 对应物），
 * 以及是产生错误工具消息继续循环，还是整轮 force-finish。</li>
 * </ol>
 *
 * <p>注：本探针最初在 SDK 0.1.14 上跑出结论（当时裸
 * reject(msg) 不拦截）。升级 0.1.15 后 ctx.reject 已删除，Mode 相应改为 SKIP /
 * SKIP_WITH_RESULT（extra._skip_tool 机制，见 DumpRail javadoc）；重新激活可复核新机制。</p>
 *
 * <p>激活方式（需真实网关 env + 3101 MCP server 已启动）：</p>
 * <pre>
 * set -a && source /c/code/WealthPilot-java/.env && set +a
 * mvn -q -pl wealthpilot-boot -am test -Dtest=RailSpikeManualIT \
 * -Dsurefire.failIfNoSpecifiedTests=false "-Djunit.jupiter.conditions.deactivate=*"
 * </pre>
 */
@Disabled("一次性探针：需真实 LLM 网关 env 与 3101 MCP server，仅手动激活")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class RailSpikeManualIT {
    private static final Logger log = LoggerFactory.getLogger(RailSpikeManualIT.class);

    private static final String SYSTEM_PROMPT = """
            你是探针助手。收到指令后必须立即调用指令中指定的工具（工具名与参数都以指令为准），\
            不要询问、不要改用其他工具、不要编造结果。拿到工具结果后用一句话回复摘要；\
            如果工具没有返回有效结果，直接回复「工具未返回有效结果」。""";

    private static Model model;
    private static McpServerConfig mcp;

    @BeforeAll
    static void setup() {
        SpikeSupport.assumeGateway();
        model = SpikeSupport.buildMainModel();
        mcp = SpikeSupport.customerMcpConfig();
        SpikeSupport.registerMcp(mcp);
        log.info("[SPIKE] gateway token={} mcp={}", SpikeSupport.maskedToken(), mcp.getServerPath());
    }

    private DeepAgent agentWith(DumpRail rail) {
        return SpikeSupport.agent(model, SYSTEM_PROMPT, List.of(rail), List.of(mcp), null, null);
    }

    @Test
    @Order(1)
    @Timeout(600)
    void control_allowedCall_executesTool() {
        DumpRail rail = new DumpRail("rail-control", DumpRail.Mode.PASS, "不应出现");
        DeepAgent agent = agentWith(rail);
        List<String> chunks = SpikeSupport.runRound(agent, "spike-rail-control", "spike-rail-control",
                "请立即调用 wealth_assistant_customer_detail 工具，参数 customerId=1，然后回复结果摘要。",
                "rail-control");

        assertThat(rail.beforeToolCallCount).as("对照组必须触发 beforeToolCall").isGreaterThanOrEqualTo(1);

        // 静态勘察结论的运行时锁定：INPUT_KEYS 桥接键名
        assertThat(rail.observedValueTypes).containsKeys("tool_call", "tool_name", "tool_args");

        // 运行时实证：tool_name 带 MCP 前缀 mcp_{serverName}_（CustomerConsistencyRail
        // 匹配工具名时必须按后缀/contains 判断，不能全等裸名）
        assertThat(rail.observedToolName).endsWith("wealth_assistant_customer_detail");
        assertThat(chunks).anyMatch(c -> c.contains("type=tool_call"));
        assertThat(chunks).anyMatch(c -> c.contains("type=tool_result"));
        agent.close();
    }

    @Test
    @Order(2)
    @Timeout(600)
    void bareReject_interceptsToolCall() {
        DumpRail rail = new DumpRail("rail-reject", DumpRail.Mode.SKIP,
                "会话绑定客户 1，工具请求客户 2，已拦截（跨客户访问）");
        DeepAgent agent = agentWith(rail);
        List<String> chunks = SpikeSupport.runRound(agent, "spike-rail-reject", "spike-rail-reject",
                "请立即调用 wealth_assistant_customer_detail 工具，参数 customerId=2，然后回复结果摘要。",
                "rail-reject");

        assertThat(rail.beforeToolCallCount).isGreaterThanOrEqualTo(1);

        // 观测点（运行时人工研判）：
        // a) tool_result chunk 的 status/result 值——工具是否真被跳过；
        // b) reject 后循环是否继续（有无后续 llm_output/message chunk，还是网关 400 异常）。
        log.info("[SPIKE][rail-reject] VERDICT chunks={} hasToolResult={} hasMessage={}",
                chunks.size(),
                chunks.stream().anyMatch(c -> c.contains("type=tool_result")),
                chunks.stream().anyMatch(c -> c.contains("type=message")));
        agent.close();
    }

    @Test
    @Order(3)
    @Timeout(600)
    void rejectWithResult_interceptsAndFeedsMessage() {
        DumpRail rail = new DumpRail("rail-reject-rw", DumpRail.Mode.SKIP_WITH_RESULT,
                "会话绑定客户 1，工具请求客户 2，已拦截（跨客户访问）");
        DeepAgent agent = agentWith(rail);
        List<String> chunks = SpikeSupport.runRound(agent, "spike-rail-reject-rw", "spike-rail-reject-rw",
                "请立即调用 wealth_assistant_customer_detail 工具，参数 customerId=2，然后回复结果摘要。",
                "rail-reject-rw");

        assertThat(rail.beforeToolCallCount).isGreaterThanOrEqualTo(1);
        log.info("[SPIKE][rail-reject-rw] VERDICT chunks={} toolResultChunks={}",
                chunks.size(), chunks.stream().filter(c -> c.contains("type=tool_result")).toList());
        agent.close();
    }

    @Test
    @Order(4)
    @Timeout(600)
    void throwException_interceptsToolCall() {
        DumpRail rail = new DumpRail("rail-throw", DumpRail.Mode.THROW,
                "会话绑定客户 1，工具请求客户 2，已拦截（跨客户访问）");
        DeepAgent agent = agentWith(rail);
        try {
            List<String> chunks = SpikeSupport.runRound(agent, "spike-rail-throw", "spike-rail-throw",
                    "请立即调用 wealth_assistant_customer_detail 工具，参数 customerId=2，然后回复结果摘要。",
                    "rail-throw");

            // 观测点：抛异常路径是 force-finish（message result_type=error）还是继续循环
            log.info("[SPIKE][rail-throw] VERDICT chunks={} messageChunks={}",
                    chunks.size(), chunks.stream().filter(c -> c.contains("type=message")).toList());
        } catch (RuntimeException e) {
            // 观测点：异常是否直接冒出 stream（泵层需要处理的形态）
            log.info("[SPIKE][rail-throw] VERDICT exception={}: {}",
                    e.getClass().getName(), SpikeSupport.truncate(String.valueOf(e.getMessage()), 300));
        }
        agent.close();
    }
}
