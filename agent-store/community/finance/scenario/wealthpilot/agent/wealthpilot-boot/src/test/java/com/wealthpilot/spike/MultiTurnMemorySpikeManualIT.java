/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.spike;

import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 一次性探针（Phase 3 spike #3，风险 d）：L1 多轮上下文连续性决策 gate。
 *
 * <p>同一 agent、同一 conversation_id 跑两轮（每轮 new DeepAgentSession，对齐 Python
 * runtime.stream_chat 语义）：第 1 轮告知暗号，第 2 轮追问暗号。用 DumpRail 的
 * beforeModelCall messages 快照检查第 2 轮发往模型的 messages 是否含第 1 轮历史
 * ——即 inputs.conversation_id 是否接通 SDK 长记忆。</p>
 *
 * <p>结论二选一：历史出现 → history-injection=never；未出现 → always（DB 历史前置兜底）。</p>
 *
 * <p>激活方式（需真实网关 env；MCP 非必需但保持注册以对齐生产形态）：</p>
 * <pre>
 * set -a && source /c/code/WealthPilot-java/.env && set +a
 * mvn -q -pl wealthpilot-boot -am test -Dtest=MultiTurnMemorySpikeManualIT \
 * -Dsurefire.failIfNoSpecifiedTests=false "-Djunit.jupiter.conditions.deactivate=*"
 * </pre>
 */
@Disabled("一次性探针：需真实 LLM 网关 env，仅手动激活")
class MultiTurnMemorySpikeManualIT {
    private static final Logger log = LoggerFactory.getLogger(MultiTurnMemorySpikeManualIT.class);

    private static final String SYSTEM_PROMPT =
            "你是探针助手。按用户指令回复，不要调用任何工具，回复尽量简短。";

    private static Model model;

    @BeforeAll
    static void setup() {
        SpikeSupport.assumeGateway();
        model = SpikeSupport.buildMainModel();
        McpServerConfig mcp = SpikeSupport.customerMcpConfig();
        try {
            SpikeSupport.registerMcp(mcp);
        } catch (RuntimeException e) {
            log.info("[SPIKE][l1] MCP 注册失败（本探针不依赖工具调用，继续）: {}", e.toString());
        }
    }

    @Test
    @Timeout(900)
    void secondRound_seesFirstRoundHistory() {
        String conversationId = "spike-l1-" + System.currentTimeMillis();
        DumpRail rail = new DumpRail("l1", DumpRail.Mode.PASS, "n/a");
        DeepAgent agent = SpikeSupport.agent(model, SYSTEM_PROMPT, List.of(rail), List.of(), null, null);

        List<String> r1 = SpikeSupport.runRound(agent, conversationId, conversationId,
                "请记住暗号：紫罗兰42。只需回复「已记住暗号」。", "l1-r1");
        int snapshotsAfterR1 = rail.messageSnapshots.size();

        List<String> r2 = SpikeSupport.runRound(agent, conversationId, conversationId,
                "我刚才告诉你的暗号是什么？只回复暗号本身。", "l1-r2");

        // 第 2 轮的模型请求快照（第 snapshotsAfterR1 条起）
        List<String> r2Snapshots = rail.messageSnapshots.subList(
                Math.min(snapshotsAfterR1, rail.messageSnapshots.size()), rail.messageSnapshots.size());
        boolean historyInRequest = r2Snapshots.stream().anyMatch(s -> s.contains("紫罗兰"));
        boolean answerHasCipher = r2.stream().anyMatch(c -> c.contains("紫罗兰"));

        log.info("[SPIKE][l1] VERDICT conversationId={} r1Chunks={} r2Chunks={} "
                        + "r2ModelRequestSnapshots={} historyInModelRequest={} answerContainsCipher={}",
                conversationId, r1.size(), r2.size(), r2Snapshots.size(),
                historyInRequest, answerHasCipher);
        for (int i = 0; i < r2Snapshots.size(); i++) {
            log.info("[SPIKE][l1] R2 model request #{} messages:{}", i + 1, r2Snapshots.get(i));
        }

        assertThat(r1).isNotEmpty();
        assertThat(r2).isNotEmpty();
        agent.close();
    }
}
