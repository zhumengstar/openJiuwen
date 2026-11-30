/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * TEST_RUN 阶段：并行执行 with_skill / baseline 两组子 Agent.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/test_run_stage.py}.
 * The body creates an {@code evals/iteration-N/} directory, runs
 * each eval case twice (with_skill vs baseline), emits
 * {@code TEST_PROGRESS} events as it goes, and advances to
 * EVALUATE.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Iteration directory creation: done.</li>
 *   <li>Per-case directories (with_skill + baseline): done.</li>
 *   <li>eval_metadata.json / result.json / timing.json placeholders:
 *       done (matches Python's "待实现" placeholder writes).</li>
 *   <li>Real subagent runner: deferred (matches Python's
 *       "待实现: 接入 SkillDevTestRunner" path).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class TestRunStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TestRunStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Map<String, Object> evals = ctx.getState().evals();
        if (evals == null || !(evals.get("evals") instanceof List<?> evalCasesObj)
                || ((List<?>) evals.get("evals")).isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "TEST_RUN 阶段缺少测试用例，请先完成 TEST_DESIGN 阶段"));
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> evalCases = (List<Map<String, Object>>) evals.get("evals");

        int iteration = ctx.getState().iteration();
        Path iterDir = ctx.getWorkspace().resolve("evals").resolve("iteration-" + iteration);
        try {
            Files.createDirectories(iterDir);
        } catch (IOException ex) {
            LOG.warn("[TestRunStage] 创建 iteration 目录失败: {}", ex.getMessage());
        }
        int totalTasks = evalCases.size() * 2;  // with_skill + baseline

        return ctx.emit(SkillDevEventType.TEST_PROGRESS, Map.of(
                        "total", totalTasks,
                        "completed", 0,
                        "message", "开始执行 " + evalCases.size() + " 个测试用例..."))
                .thenCompose(v -> runAllEvals(ctx, evalCases, iterDir))
                .thenCompose(results -> ctx.emit(SkillDevEventType.TEST_PROGRESS, Map.of(
                                "total", totalTasks,
                                "completed", totalTasks,
                                "message", "测试执行完成"))
                        .thenApply(v -> results))
                .thenApply(v -> new StageResult(SkillDevStage.EVALUATE))
                .toCompletableFuture();
    }

    /**
     * Run every eval case sequentially with placeholder writes.
     * Mirrors Python's {@code _run_all_evals}. The real subagent
     * dispatch is deferred; for now we create the per-case
     * directory tree + placeholder JSON files.
     */
    private CompletionStage<List<Map<String, Object>>> runAllEvals(
            SkillDevContext ctx, List<Map<String, Object>> evalCases, Path iterDir) {
        return CompletableFuture.supplyAsync(() -> {
            List<Map<String, Object>> results = new ArrayList<>();
            for (Map<String, Object> evalCase : evalCases) {
                String evalName = caseName(evalCase);
                Path caseDir = iterDir.resolve(evalName);
                writeCasePlaceholders(ctx, caseDir, evalCase, evalName);
                results.add(Map.of("eval_id", evalCase.getOrDefault("id", 0),
                        "status", "placeholder"));
            }
            // 待实现: 实际接入 SkillDevTestRunner，并行 (with_skill, baseline)
            LOG.warn("[TestRunStage] _run_all_evals 尚未实现，写入占位结果");
            return results;
        });
    }

    private String caseName(Map<String, Object> evalCase) {
        Object name = evalCase.get("name");
        if (name != null && !String.valueOf(name).isEmpty()) {
            return String.valueOf(name);
        }
        Object id = evalCase.get("id");
        return "eval-" + (id == null ? "0" : String.valueOf(id));
    }

    private void writeCasePlaceholders(SkillDevContext ctx, Path caseDir,
                                       Map<String, Object> evalCase, String evalName) {
        try {
            Files.createDirectories(caseDir.resolve("with_skill"));
            Files.createDirectories(caseDir.resolve("baseline"));
        } catch (IOException ex) {
            LOG.warn("[TestRunStage] 创建 case 目录失败: path={} error={}",
                    caseDir, ex.getMessage());
            return;
        }
        // eval_metadata.json (manual JSON to avoid ObjectMapper dependency)
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("eval_id", evalCase.getOrDefault("id", 0));
        meta.put("eval_name", evalName);
        meta.put("prompt", evalCase.getOrDefault("prompt", ""));
        meta.put("assertions", evalCase.getOrDefault("expectations",
                evalCase.getOrDefault("assertions", List.of())));
        try {
            Files.writeString(caseDir.resolve("eval_metadata.json"),
                    JsonWriter.toJson(meta), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOG.warn("[TestRunStage] 写 eval_metadata.json 失败: {}", ex.getMessage());
        }
        // result.json + timing.json per config
        for (String config : new String[]{"with_skill", "baseline"}) {
            Path configDir = caseDir.resolve(config);
            try {
                Files.writeString(configDir.resolve("result.json"),
                        "{\"status\": \"待实现\", \"output\": \"待实现\"}",
                        StandardCharsets.UTF_8);
                Map<String, Object> timing = new LinkedHashMap<>();
                timing.put("total_tokens", 0);
                timing.put("duration_ms", 0);
                timing.put("total_duration_seconds", 0.0);
                Files.writeString(configDir.resolve("timing.json"),
                        JsonWriter.toJson(timing), StandardCharsets.UTF_8);
            } catch (IOException ex) {
                LOG.warn("[TestRunStage] 写 {}/ 文件失败: error={}",
                        config, ex.getMessage());
            }
        }
        // Emit a TEST_PROGRESS event per case (mirrors Python's per-case emit)
        ctx.emit(SkillDevEventType.TEST_PROGRESS,
                Map.of("message", "已完成（占位）：" + evalName));
    }
}
