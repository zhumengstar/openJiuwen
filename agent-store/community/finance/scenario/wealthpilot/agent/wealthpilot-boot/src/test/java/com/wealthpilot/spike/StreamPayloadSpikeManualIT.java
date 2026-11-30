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

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 一次性探针（Phase 3 spike #2 + 风险 j）：ReActAgent 流事件 payload 键名与技能段注入。
 *
 * <p>真实跑一轮带工具调用的对话，记录每种 chunk type 的实际 payload JSON
 * （llm_output / llm_reasoning / tool_call / tool_result / message / llm_usage …），
 * 锁定 AgentEventMapper 的精确取值路径；并分别以 skillDirectories 与 skills 两种配置
 * 建 agent，dump beforeModelCall 的 system 消息验证技能段是否注入（风险 j）。</p>
 *
 * <p>激活方式（需真实网关 env + 3101 MCP server 已启动）：</p>
 * <pre>
 * set -a && source /c/code/WealthPilot-java/.env && set +a
 * mvn -q -pl wealthpilot-boot -am test -Dtest=StreamPayloadSpikeManualIT \
 * -Dsurefire.failIfNoSpecifiedTests=false "-Djunit.jupiter.conditions.deactivate=*"
 * </pre>
 */
@Disabled("一次性探针：需真实 LLM 网关 env 与 3101 MCP server，仅手动激活")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StreamPayloadSpikeManualIT {
    private static final Logger log = LoggerFactory.getLogger(StreamPayloadSpikeManualIT.class);

    private static final String SYSTEM_PROMPT = """
            你是探针助手。收到指令后必须立即调用指令中指定的工具，不要询问、不要编造结果。\
            拿到工具结果后用一句话回复摘要。""";

    private static Model model;
    private static McpServerConfig mcp;

    @BeforeAll
    static void setup() {
        SpikeSupport.assumeGateway();
        model = SpikeSupport.buildMainModel();
        mcp = SpikeSupport.customerMcpConfig();
        SpikeSupport.registerMcp(mcp);
    }

    @Test
    @Order(1)
    @Timeout(600)
    void dumpAllChunkPayloads_withToolCall() {
        DumpRail rail = new DumpRail("payload", DumpRail.Mode.PASS, "n/a");
        DeepAgent agent = SpikeSupport.agent(model, SYSTEM_PROMPT, List.of(rail), List.of(mcp),
                null, null);
        List<String> chunks = SpikeSupport.runRound(agent, "spike-payload", "spike-payload",
                "请立即调用 wealth_assistant_customer_detail 工具，参数 customerId=1，然后回复结果摘要。",
                "payload");

        Set<String> types = new LinkedHashSet<>();
        for (String c : chunks) {
            int i = c.indexOf("type=");
            if (i >= 0) {
                int end = c.indexOf(' ', i);
                types.add(end > i ? c.substring(i + 5, end) : c.substring(i + 5));
            }
        }
        log.info("[SPIKE][payload] VERDICT observed chunk types={}", types);
        assertThat(types).as("一轮带工具调用的对话至少应观测到这些 type").contains("tool_call", "tool_result");
        agent.close();
    }

    @Test
    @Order(2)
    @Timeout(600)
    void skillDirectories_injectsSkillPromptSection() {
        DumpRail rail = new DumpRail("skills-dir", DumpRail.Mode.PASS, "n/a");
        DeepAgent agent = SpikeSupport.agent(model, SYSTEM_PROMPT, List.of(rail), List.of(mcp),
                List.of(SpikeSupport.env("SPIKE_SKILLS_DIR", "../skills")),
                null);
        SpikeSupport.runRound(agent, "spike-skills-dir", "spike-skills-dir",
                "请只回复：ok（不要调用任何工具）。", "skills-dir");

        String sys = rail.firstSystemContent;
        log.info("[SPIKE][skills-dir] VERDICT systemPrompt.len={} contains技能={} containsSKILL={} containswealth={}",
                sys == null ? -1 : sys.length(),
                sys != null && sys.contains("技能"),
                sys != null && sys.contains("SKILL"),
                sys != null && sys.contains("wealth"));
        log.info("[SPIKE][skills-dir] systemPrompt.head={}", SpikeSupport.truncate(sys, 2500));
        agent.close();
    }

    @Test
    @Order(3)
    @Timeout(600)
    void skillsConfig_injectsSkillPromptSection() {
        // Python 基线用的是 create_deep_agent(skills=[dir])（runtime.py get_pair）；
        // 计划用 skillDirectories——两个键都验，取「system prompt 出现技能段」的那个。
        DumpRail rail = new DumpRail("skills-kw", DumpRail.Mode.PASS, "n/a");
        DeepAgent agent = SpikeSupport.agent(model, SYSTEM_PROMPT, List.of(rail), List.of(mcp),
                null,
                List.of(SpikeSupport.env("SPIKE_SKILLS_DIR", "../skills")));
        SpikeSupport.runRound(agent, "spike-skills-kw", "spike-skills-kw",
                "请只回复：ok（不要调用任何工具）。", "skills-kw");

        String sys = rail.firstSystemContent;
        log.info("[SPIKE][skills-kw] VERDICT systemPrompt.len={} contains技能={} containsSKILL={} containswealth={}",
                sys == null ? -1 : sys.length(),
                sys != null && sys.contains("技能"),
                sys != null && sys.contains("SKILL"),
                sys != null && sys.contains("wealth"));
        log.info("[SPIKE][skills-kw] systemPrompt.head={}", SpikeSupport.truncate(sys, 2500));
        agent.close();
    }
}
