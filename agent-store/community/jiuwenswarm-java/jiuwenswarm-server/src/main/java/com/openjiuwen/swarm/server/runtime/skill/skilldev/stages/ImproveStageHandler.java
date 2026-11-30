/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.stream.Stream;

/**
 * IMPROVE 阶段：根据用户反馈改进 Skill.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/improve_stage.py}.
 * The body reads the latest feedback + eval report, invokes the
 * improve agent (with file_read / file_write tools) to revise the
 * Skill files, increments the iteration counter, and loops back
 * to TEST_RUN.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Iteration loop: done (counter increment, return to TEST_RUN).</li>
 *   <li>Improve agent: deferred (matches Python's
 *       "待实现: 接入 create_stage_agent" path).</li>
 *   <li>Skill-file reader: done (reuses the same walk as
 *       TestDesignStageHandler).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class ImproveStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ImproveStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        if (ctx.getState().feedbackHistory() == null
                || ctx.getState().feedbackHistory().isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "IMPROVE 阶段缺少反馈历史，请先完成 REVIEW 阶段"));
        }
        java.util.Map<String, Object> latestFeedbackEntry =
                ctx.getState().feedbackHistory()
                        .get(ctx.getState().feedbackHistory().size() - 1);
        Object feedbackObj = latestFeedbackEntry != null
                ? latestFeedbackEntry.get("feedback") : null;
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> latestFeedback = feedbackObj instanceof java.util.Map
                ? (java.util.Map<String, Object>) feedbackObj
                : java.util.Map.of();
        String report;
        java.util.Map<String, Object> evalResults = ctx.getState().evalResults();
        if (evalResults != null) {
            Object r = evalResults.get("report");
            report = r != null ? String.valueOf(r) : "";
        } else {
            report = "";
        }
        int newIteration = ctx.getState().iteration() + 1;
        return ctx.emit(SkillDevEventType.PROGRESS, Map.of(
                        "message", "正在根据反馈进行第 " + newIteration + " 轮改进..."))
                .thenCompose(v -> runImproveAgent(ctx, latestFeedback, report))
                .thenCompose(v -> {
                    ctx.getState().setIteration(newIteration);
                    return ctx.emit(SkillDevEventType.PROGRESS, Map.of(
                            "message", "改进完成，开始第 " + newIteration + " 轮测试"));
                })
                .thenApply(v -> new StageResult(SkillDevStage.TEST_RUN))
                .toCompletableFuture();
    }

    /**
     * Invoke the improve agent (with file_read / file_write tools)
     * to revise the Skill files. Mirrors Python's
     * {@code _run_improve_agent}.
     *
     * <p>The LLM call is deferred (matches Python's "待实现"
     * path); logs a warning and returns. The Skill files are not
     * modified in this round.</p>
     */
    private CompletionStage<Void> runImproveAgent(
            SkillDevContext ctx,
            java.util.Map<String, Object> feedback,
            String report) {
        // 待实现: 接入 create_stage_agent("improve", IMPROVE_SYSTEM_PROMPT, ...)
        // with tools = ["file_read", "file_write"], max_iterations = 25
        LOG.warn("[ImproveStage] _run_improve_agent 尚未实现，跳过改进");
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Read every file under {@code skill/} and concatenate them
     * with a header per file. Mirrors Python's
     * {@code _read_skill_files}.
     */
    @SuppressWarnings("unused")
    private String readSkillFiles(Path skillDir) {
        if (!Files.isDirectory(skillDir)) {
            return "";
        }
        StringBuilder parts = new StringBuilder();
        try (Stream<Path> walk = Files.walk(skillDir)) {
            java.util.List<Path> files = new java.util.ArrayList<>();
            walk.filter(Files::isRegularFile).forEach(files::add);
            files.sort((a, b) -> a.toString().compareTo(b.toString()));
            for (Path filePath : files) {
                String rel = skillDir.relativize(filePath).toString();
                try {
                    String content = Files.readString(filePath, StandardCharsets.UTF_8);
                    parts.append("=== ").append(rel).append(" ===\n")
                            .append(content).append("\n\n");
                } catch (IOException ex) {
                    LOG.warn("[ImproveStage] 读取文件失败: path={} error={}",
                            rel, ex.getMessage());
                }
            }
        } catch (IOException ex) {
            LOG.warn("[ImproveStage] 遍历 skill 目录失败: {}", ex.getMessage());
        }
        return parts.toString();
    }
}
