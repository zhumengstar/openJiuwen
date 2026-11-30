/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.smartresearch.e2e;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.smartresearch.SmartResearch;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.file.Path;

/**
 * SmartResearch real-LLM e2e — proves the data channel (real LLM in the loop), not just the
 * mock control flow. Mirrors the honesty split from the PEV reference: mock tests carry the
 * hard control-flow assertions; this e2e is soft-observe (real LLM, no brittle content assertions),
 * gated by {@link #envPresent()}.
 *
 * <p>Env required: {@code OPENJIUWEN_API_KEY} / {@code OPENJIUWEN_BASE_URL} /
 * {@code OPENJIUWEN_MODEL} (BigModel GLM, OpenAI-compatible) + {@code ZHIPU_SEARCH_API_KEY} (Zhipu search).
 * Skipped via {@link org.junit.jupiter.api.Assumptions#assumeTrue} when absent.
 *
 * <p>Test strategy:
 * <ol>
 *   <li>Create a simple research task</li>
 *   <li>Run SmartResearch with real LLM</li>
 *   <li>Verify report.md is generated</li>
 *   <li>Verify report has basic structure (sections, citations)</li>
 *   <li>Soft-observe: no brittle content assertions (real LLM output varies)</li>
 * </ol>
 */
// 进程级共享状态（LoopForestSuite.install → ResourceMgr 工具表）：@ResourceLock 在同一 JVM 内跨类互斥
// （JUnit 原生）。本类不加 @Execution(SAME_THREAD)——@ResourceLock 单独足够，且 SAME_THREAD 会把
// 本类后代强制串行。
@ResourceLock("smartresearch.process-global-tool-registry")
class SmartResearchRealLlmE2eTest {
    private static boolean envPresent() {
        String zhipuKey = System.getenv("ZHIPU_SEARCH_API_KEY");
        return LlmClient.envPresent() && zhipuKey != null && !zhipuKey.isBlank();
    }

    @Test
    void smartResearchRunsRealLlmTaskEndToEndDataChannelProven() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
                "env 缺失（OPENJIUWEN_*/ZHIPU_SEARCH_API_KEY），跳过 real-LLM e2e");
        Path workDir = E2eTestSupport.newWorkDir("sr-realllm");

        // Simple research task
        String topic = "可再生能源技术";

        // Build SmartResearch using Builder pattern（keep-on-failure）
        SmartResearch research = SmartResearch.builder()
                .apiKey(System.getenv("OPENJIUWEN_API_KEY"))
                .apiBase(System.getenv("OPENJIUWEN_BASE_URL"))
                .model(System.getenv().getOrDefault("OPENJIUWEN_MODEL", "glm-5.2"))
                .searchApiKey(System.getenv("ZHIPU_SEARCH_API_KEY"))
                .work(workDir)
                .build();

        String content = research.research(topic);

        // Soft-observe assertions (real LLM e2e, no brittle content assertions)
        assertThat(content).isNotNull().isNotEmpty();
        assertThat(content.length()).isGreaterThan(100); // At least some content

        // Verify report has sections (soft-observe: just check structure exists)
        assertThat(content).containsPattern("\\d+\\.\\s+\\w+"); // Numbered sections

        // Verify report has citations (soft-observe: just check citations exist)
        assertThat(content).containsPattern("\\[\\d+\\]"); // Citation markers

        // Verify workspace has expected files
        assertThat(workDir.resolve("out/notes.md")).exists();
        assertThat(workDir.resolve("out/rpt1.md")).exists();
        E2eTestSupport.cleanupOnSuccess(workDir);
    }

    @Test
    void smartResearchHandlesMinimalTask() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(envPresent(),
            "OPENJIUWEN_API_KEY / ZHIPU_SEARCH_API_KEY 未设置，跳过真 LLM e2e");

        // Minimal task
        String topic = "人工智能";

        Path minimalDir = E2eTestSupport.newWorkDir("sr-realllm-minimal");

        SmartResearch research = SmartResearch.builder()
                .apiKey(System.getenv("OPENJIUWEN_API_KEY"))
                .apiBase(System.getenv("OPENJIUWEN_BASE_URL"))
                .model(System.getenv().getOrDefault("OPENJIUWEN_MODEL", "glm-5.2"))
                .searchApiKey(System.getenv("ZHIPU_SEARCH_API_KEY"))
                .work(minimalDir)
                .build();

        String content2 = research.research(topic);

        // Soft-observe: just verify it completes without error（返回全文而非路径）
        assertThat(content2).isNotNull().isNotEmpty();
        assertThat(minimalDir.resolve("out/rpt1.md")).exists();
        E2eTestSupport.cleanupOnSuccess(minimalDir);
    }
}