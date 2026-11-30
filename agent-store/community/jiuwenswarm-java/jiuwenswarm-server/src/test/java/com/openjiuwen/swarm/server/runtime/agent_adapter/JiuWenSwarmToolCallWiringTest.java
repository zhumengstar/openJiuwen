/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end smoke test for the tool-call wiring
 * (Phases 2.7.1 + 2.7.2 + 2.7.3).
 *
 * <p>This test exercises the full
 * {@code createInstance} assembly used by Web / TUI / E2A without contacting a
 * real model provider. Runtime stream behavior is covered with a fake
 * {@code ServeOrchestrator} in {@link JiuWenSwarmDeepAdapterTest}.</p>
 */
class JiuWenSwarmToolCallWiringTest {

    private static Map<String, Object> dummyConfig() {
        // dummy key — the model client validates non-empty but
        // the actual call will fail with a 401 from the
        // upstream provider. The wire-up itself is what this
        // test exercises.
        Map<String, Object> cfg = new HashMap<>();
        cfg.put("api_key", "test-dummy-key-not-real");
        cfg.put("model_name", "gpt-4o-mini");
        cfg.put("api_base", "https://api.openai.com/v1");
        cfg.put("verify_ssl", false);
        return cfg;
    }

    @Test
    @DisplayName("createInstance assembles local tools without provider I/O")
    void deepModeAssemblyIsOffline() throws Exception {
        JiuWenSwarmDeepAdapter adapter = new JiuWenSwarmDeepAdapter();
        assertThat(adapter.instance).isNull();

        // 1. createInstance assembles a real DeepAgent via
        //    SwarmAgentFactory.build(...) — Phase 2.7.1.
        CompletableFuture<Void> init = adapter.createInstance(
                dummyConfig(), "agent", null);
        init.get(30, TimeUnit.SECONDS);
        assertThat(adapter.instance).isNotNull();
        assertThat(adapter.instance.getClass().getSimpleName())
                .isEqualTo("DeepAgent");
        List<String> tools = adapter.buildTools(dummyConfig(), "agent").stream()
                .filter(com.openjiuwen.core.foundation.tool.Tool.class::isInstance)
                .map(com.openjiuwen.core.foundation.tool.Tool.class::cast)
                .map(tool -> tool.getCard().getName())
                .toList();
        assertThat(tools).contains("echo", "read_file");
        adapter.close();
    }

    @Test
    @DisplayName("JiuwenSwarmCodeAdapter createInstance adds code-mode rails")
    void codeModeEndToEndCreateInstance() throws Exception {
        JiuwenSwarmCodeAdapter codeAdapter = new JiuwenSwarmCodeAdapter();
        assertThat(codeAdapter.instance).isNull();

        CompletableFuture<Void> init = codeAdapter.createInstance(
                dummyConfig(), "code", "normal");
        init.get(30, TimeUnit.SECONDS);
        assertThat(codeAdapter.instance).isNotNull();
        // Mode was set by the base createInstance; the override
        // also set lastMode to "code" via the inherited path.
        assertThat(codeAdapter.lastMode).isEqualTo("code");
        assertThat(codeAdapter.buildAgentRails()).contains(
                "LspRail", "ProjectMemoryRail", "CodingMemoryRail", "MemoryForbiddenRail",
                "StructuredAskUserRail", "CodeAgentModeRail", "CodeTaskPlanningRail",
                "PlanApprovalInterruptRail", "CodeConfirmInterruptRail");
        assertThat(codeAdapter.buildConfiguredSubagents())
                .containsExactly("explore_agent", "plan_agent");
        codeAdapter.close();
    }
}
