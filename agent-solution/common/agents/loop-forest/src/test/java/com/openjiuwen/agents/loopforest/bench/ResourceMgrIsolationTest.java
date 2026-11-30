/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * resourceMgr 工具实例隔离的回归测试（S2-X2 bugged3 根因锁定）。
 *
 * <p>agent-core 0.1.15 的 resourceMgr 同 key 注册从替换变为
 * already-exist/first-wins——多 run 共享 JVM 时 run2+ 错绑 run1 的工具实例
 * （artifactDir 指旧 work，写入全落 run1 的 work、判分读空目录）。
 * registerBenchTool 的 remove-先行保证全局表始终持有当前 run 的实例。
 */
class ResourceMgrIsolationTest {
    /**
     * 二次注册（不同 work 的同名工具）后：全局表持有第二实例，且其写入
     * 落第二 work 的 out/——跨 run 错绑的端到端行为断言。
     *
     * @param work1 工作目录
     * @param work2 工作目录
     * @throws Exception if the operation fails
     */
    @Test
    void secondRegistrationRebindsGlobalInstanceToCurrentWork(
            @TempDir Path work1, @TempDir Path work2) throws Exception {
        ReActAgent agent1 = new ReActAgent(AgentCard.builder().name("iso-1").build());
        ReActAgent agent2 = new ReActAgent(AgentCard.builder().name("iso-2").build());
        WriteArtifactTool t1 = new WriteArtifactTool(work1);
        WriteArtifactTool t2 = new WriteArtifactTool(work2);

        V2BenchE2eTest.registerBenchTool(agent1, t1);
        V2BenchE2eTest.registerBenchTool(agent2, t2);

        var rm = com.openjiuwen.core.runner.Runner.resourceMgr();
        Object bound = rm.getTool("write_artifact");
        assertThat(bound).isSameAs(t2);

        // 行为级断言：当前实例的写入落 work2（bugged3 形态是落 work1）
        if (!(bound instanceof Tool)) {
            return;
        }
        Tool tool = (Tool) bound;
        Object r = tool.invoke(Map.of("path", "out/probe.json",
                "content", Map.of("probe", 1)), Map.of());
        assertThat(((Map<?, ?>) r).get("path")).isEqualTo("out/probe.json");
        assertThat(Files.exists(work2.resolve("out/probe.json")))
                .as("写入须落当前 run 的 work（bugged3：错落 run1 的 work）")
                .isTrue();
        assertThat(Files.exists(work1.resolve("out/probe.json")))
                .as("run1 的 work 不应被写入")
                .isFalse();
    }
}