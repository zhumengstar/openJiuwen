/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.enforcing.ToolCallingEnforcingModel;
import com.openjiuwen.core.foundation.llm.modelclients.DefaultModelClientFactories;
import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.foundation.llm.schema.ModelRequestConfig;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * S3-P4 首件 Q1 探针——run_kind/is_follow_up 白名单键到达性实证（裸宿主直证）。
 *
 * <p>预注册 v1.1 §5 开放决策 Q1（同 session 第二任务清理时机）的裁决依据：
 * 候选方案 c 依赖 agent-core copyInvokeExtra 白名单四键在 rail 的 ctx.getExtra()
 * 可读。裸 ReActAgent + 探针 rail 直证（不经 LoopForestAgent 门面——探针对象是
 * agent-core 链路本身）：
 * <ul>
 *   <li>Map invoke 携带 run_kind/is_follow_up/conversation_id → rail 可见（方案 c 可行）</li>
 *   <li>String invoke（物理到不了白名单拷贝——bug#13 同源）→ rail 不可见
 *       （边界确认：String 路径 run 身份只能落 sessionId 兜底）</li>
 * </ul>
 *
 * <p>Env-gated：DEEPSEEK_API_KEY + DEEPSEEK_BASE_URL（真 LLM 各一发）。
 *
 * @since 2026-08
 */
class RunIdentityProbeE2eTest {
    private static final java.util.logging.Logger LOG =
            java.util.logging.Logger.getLogger(RunIdentityProbeE2eTest.class.getName());

    /** 探针 rail：记录各回调相位可见的白名单键快照。 */
    static final class ExtraProbeRail extends AgentRail {
        final Map<String, Map<String, Object>> observations = new ConcurrentHashMap<>();

        private void observe(String phase, AgentCallbackContext ctx) {
            Map<String, Object> extra = ctx.getExtra();
            Map<String, Object> snapshot = new HashMap<>();
            if (extra != null) {
                for (String k : new String[] {"run_kind", "is_follow_up", "run_context",
                        "loop_queues", "conversation_id"}) {
                    if (extra.containsKey(k)) {
                        snapshot.put(k, extra.get(k));
                    }
                }
            }
            observations.put(phase, snapshot);
        }

        @Override
        public void beforeInvoke(AgentCallbackContext ctx) {
            observe("beforeInvoke", ctx);
        }

        @Override
        public void beforeModelCall(AgentCallbackContext ctx) {
            observe(observations.containsKey("beforeModelCall#1")
                    ? "beforeModelCall#n" : "beforeModelCall#1", ctx);
        }
    }

    private static ReActAgent probedHost(ExtraProbeRail probe) {
        DefaultModelClientFactories.ensureRegistered();
        ReActAgent host = new ReActAgent(AgentCard.builder().name("q1-probe").build());
        ModelClientConfig cli = ModelClientConfig.builder()
                .clientId("q1-probe-" + System.nanoTime())
                .clientProvider("OpenAI")
                .apiKey(System.getenv("DEEPSEEK_API_KEY"))
                .apiBase(System.getenv("DEEPSEEK_BASE_URL"))
                .verifySsl(true)
                .timeout(300)
                .build();
        ModelRequestConfig req = ModelRequestConfig.builder()
                .modelName(System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash"))
                .temperature(0.1)
                .topP(0.95)
                .maxTokens(4000)
                .build();
        host.setLlm(new ToolCallingEnforcingModel(cli, req));
        host.registerRail(probe);
        return host;
    }

    @Test
    void mapInvokeExposesWhitelistKeysToRails() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank(), "env-gated");

        ExtraProbeRail probe = new ExtraProbeRail();
        ReActAgent host = probedHost(probe);
        Map<String, Object> inputs = new HashMap<>();
        inputs.put("query", "Reply with exactly: PROBE-OK");
        inputs.put("run_kind", "outer_loop");
        inputs.put("is_follow_up", Boolean.TRUE);
        inputs.put("conversation_id", "probe-session-1");
        Object result = host.invoke(inputs, null);

        LOG.info("[q1-probe] map result=" + String.valueOf(result)
                .substring(0, Math.min(60, String.valueOf(result).length())));
        Map<String, Object> atInvoke = probe.observations.get("beforeInvoke");
        Map<String, Object> atModel = probe.observations.get("beforeModelCall#1");
        LOG.info("[q1-probe] beforeInvoke extra keys=" + atInvoke);
        LOG.info("[q1-probe] beforeModelCall extra keys=" + atModel);
        // 核心断言：Map 分支白名单键到达 rail（方案 c 的可行性证据）
        assertThat(atModel)
                .as("run_kind 经 copyInvokeExtra 白名单到达 rail（Q1 方案 c 依据）")
                .containsKey("run_kind");
        assertThat(atModel).as("is_follow_up 同链路到达").containsKey("is_follow_up");
        assertThat(String.valueOf(result)).contains("PROBE-OK");
    }

    @Test
    void stringInvokeDoesNotExposeWhitelistKeys() {
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank(), "env-gated");

        ExtraProbeRail probe = new ExtraProbeRail();
        ReActAgent host = probedHost(probe);
        Object result = host.invoke("Reply with exactly: PROBE-STR", null);

        LOG.info("[q1-probe] string result=" + String.valueOf(result)
                .substring(0, Math.min(60, String.valueOf(result).length())));
        Map<String, Object> atModel = probe.observations.get("beforeModelCall#1");
        LOG.info("[q1-probe] string-path beforeModelCall extra keys=" + atModel);
        // 边界确认：String 分支物理到不了白名单拷贝（bug#13 同源）——run 身份兜底=sessionId
        assertThat(atModel)
                .as("String 路径无白名单键（边界确认——run 身份只能落 sessionId 兜底）")
                .doesNotContainKeys("run_kind", "is_follow_up");
        assertThat(String.valueOf(result)).contains("PROBE-STR");
    }

    @Test
    void forkSpontaneityProbe() {
        // P4-2 探针 A：S-δ 前提——模型对 fork_subtask 的自发调用率
        // （受控注入的 executor 只有被模型调用才执行——自发率决定 S-δ 形态）
        String key = System.getenv("DEEPSEEK_API_KEY");
        String base = System.getenv("DEEPSEEK_BASE_URL");
        Assumptions.assumeTrue(key != null && !key.isBlank()
                && base != null && !base.isBlank(), "env-gated");
        java.util.concurrent.atomic.AtomicInteger forkCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        java.util.List<String> goals = java.util.Collections.synchronizedList(
                new java.util.ArrayList<>());
        com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor counting =
                (userInput, subGoal) -> {
                    forkCalls.incrementAndGet();
                    goals.add(String.valueOf(subGoal));
                    return "explored: " + subGoal + " — this combination satisfies all constraints";
                };
        com.openjiuwen.agents.loopforest.LoopForestAgent agent =
                com.openjiuwen.agents.loopforest.LoopForestAgent.builder()
                        .apiKey(key).apiBase(base)
                        .model(System.getenv().getOrDefault("GLH_MODEL", "deepseek-v4-flash"))
                        .executor(counting)
                        .build();
        Object result = agent.invoke(
                "Explore the candidate combinations for a three-role assembly task. "
                        + "You have a fork_subtask tool — use it to explore different "
                        + "candidate combinations in parallel branches, then summarize "
                        + "which combination is best. End with DONE.");
        if (LOG.isLoggable(java.util.logging.Level.INFO)) {
            LOG.info("[fork-probe] forks=" + forkCalls.get() + " goals=" + goals
                    + " result.len=" + String.valueOf(result).length());
        }
        // 不判死自发率（行为方差）——观测为主，断言只锁"链路不炸"
        assertThat(String.valueOf(result)).isNotEmpty();
    }
}