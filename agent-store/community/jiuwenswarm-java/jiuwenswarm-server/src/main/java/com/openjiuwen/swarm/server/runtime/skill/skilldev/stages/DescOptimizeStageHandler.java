/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler;

import java.util.Map;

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
 * DESC_OPTIMIZE 阶段：优化 SKILL.md 的 description 以提高触发准确率.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/desc_optimize_stage.py}.
 * The body has five sub-steps:
 *   1. parse SKILL.md frontmatter (reuses ValidateStageHandler's
 *      parseFrontmatter helper).
 *   2. generate trigger eval queries (deferred; placeholder list).
 *   3. train / test split (real slicing at HOLDOUT_RATIO = 0.4).
 *   4. optimization loop (deferred; placeholder history).
 *   5. apply best description back to SKILL.md (text replace).
 * Emits DESC_OPT_READY with the result; advances to COMPLETED.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Frontmatter parsing: done (reuses ValidateStageHandler helper).</li>
 *   <li>Train/test split: done (real slicing).</li>
 *   <li>Trigger-query generation: deferred (placeholder list with
 *       warning; matches Python "待实现").</li>
 *   <li>Optimization loop: deferred (placeholder single-iteration
 *       history; matches Python "待实现").</li>
 *   <li>Description apply: done (regex text replace).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class DescOptimizeStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(DescOptimizeStageHandler.class);

    private static final int MAX_ITERATIONS = 5;
    private static final double HOLDOUT_RATIO = 0.4;

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Path skillMd = ctx.getWorkspace().resolve("skill").resolve("SKILL.md");
        if (!Files.exists(skillMd)) {
            return ctx.emit(SkillDevEventType.PROGRESS,
                            Map.of("message", "未找到 SKILL.md，跳过描述优化"))
                    .thenApply(v -> new StageResult(SkillDevStage.COMPLETED))
                    .toCompletableFuture();
        }
        FrontmatterParseResult parse = parseSkillFrontmatter(skillMd);
        if (parse.skillName().isEmpty()) {
            return ctx.emit(SkillDevEventType.PROGRESS,
                            Map.of("message", "SKILL.md 缺少 name 字段，跳过描述优化"))
                    .thenApply(v -> new StageResult(SkillDevStage.COMPLETED))
                    .toCompletableFuture();
        }
        return ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在生成触发测试查询集..."))
                .thenCompose(v -> generateTriggerQueriesAsync(ctx, parse.skillName(),
                        parse.description()))
                .thenCompose(queries -> {
                    SplitSet split = splitEvalSet(queries, HOLDOUT_RATIO);
                    return ctx.emit(SkillDevEventType.PROGRESS, Map.of(
                                    "message", "开始描述优化循环（train="
                                            + split.train.size() + ", test="
                                            + split.test.size() + "）"))
                            .thenApply(x -> split);
                })
                .thenCompose(split -> runOptimizationLoopAsync(ctx,
                        new OptimizationLoopInput(parse.skillName(), parse.body(),
                                parse.description(), split.train, split.test)))
                .thenCompose(loopResult -> {
                    String bestDesc = loopResult.bestDescription();
                    if (!bestDesc.isEmpty() && !bestDesc.equals(parse.description())) {
                        applyDescription(skillMd, parse.description(), bestDesc);
                    }
                    Map<String, Object> result = buildResult(parse.description(),
                            bestDesc, loopResult.history());
                    ctx.getState().setDescOptimizeResult(result);
                    return ctx.emit(SkillDevEventType.DESC_OPT_READY, result)
                            .thenApply(v -> new StageResult(SkillDevStage.COMPLETED));
                })
                .toCompletableFuture();
    }

    /**
     * Parse SKILL.md into (skill_name, description, body). Mirrors
     * Python's {@code parse_skill_frontmatter}.
     */
    private FrontmatterParseResult parseSkillFrontmatter(Path skillMd) {
        try {
            String content = Files.readString(skillMd);
            int fmEnd = content.indexOf("\n---\n", 4);
            String frontmatterText = fmEnd > 0 ? content.substring(4, fmEnd)
                    : content.substring(4);
            String body = fmEnd > 0 ? content.substring(fmEnd + 5) : "";
            Map<String, String> fm = ValidateStageHandler.parseFrontmatter(frontmatterText);
            return new FrontmatterParseResult(
                    fm.getOrDefault("name", ""),
                    fm.getOrDefault("description", ""),
                    body);
        } catch (IOException ex) {
            LOG.warn("[DescOptimize] 读 SKILL.md 失败: {}", ex.getMessage());
            return new FrontmatterParseResult("", "", "");
        }
    }

    /**
     * Generate the trigger eval query set. Mirrors Python's
     * {@code _generate_trigger_queries}. The agent call is deferred
     * (matches Python's "待实现" path); returns an empty query
     * list with a warning so the downstream split/loop can still
     * operate.
     */
    private CompletionStage<List<Map<String, Object>>> generateTriggerQueriesAsync(
            SkillDevContext ctx, String skillName, String description) {
        // 待实现: 实际接入 create_stage_agent("trigger_query_generator",
        //   TRIGGER_QUERY_GEN_PROMPT, ...) -> 20 TriggerEvalQuery dicts
        LOG.warn("[DescOptimize] trigger-query agent 尚未接入，返回空集");
        return CompletableFuture.completedFuture(new ArrayList<>());
    }

    /** Split the query set into train + test at the given ratio. */
    private SplitSet splitEvalSet(List<Map<String, Object>> queries, double holdoutRatio) {
        if (queries == null || queries.isEmpty()) {
            return new SplitSet(List.of(), List.of());
        }
        int total = queries.size();
        int testSize = Math.max(1, (int) Math.round(total * holdoutRatio));
        int trainSize = total - testSize;
        List<Map<String, Object>> train = new ArrayList<>(queries.subList(0, trainSize));
        List<Map<String, Object>> test = new ArrayList<>(
                queries.subList(trainSize, total));
        return new SplitSet(train, test);
    }

    /**
     * Run the optimization loop. Mirrors Python's
     * {@code _optimization_loop}. The per-iteration agent calls
     * are deferred (matches Python's "待实现" path); returns a
     * placeholder single-iteration history with the current
     * description as the best (no change), and best_description
     * set to the current description.
     */
    private CompletionStage<OptimizationLoopResult> runOptimizationLoopAsync(
            SkillDevContext ctx, OptimizationLoopInput input) {
        // 待实现: 实际迭代 improve_description + evaluate_description
        // 每个 iteration: IMPROVE_DESC_PROMPT -> evaluate on train_set
        // 直到 train 全部通过或达到 MAX_ITERATIONS
        LOG.warn("[DescOptimize] optimization loop 尚未接入，使用单 iteration 占位");
        return CompletableFuture.completedFuture(new OptimizationLoopResult(
                input.currentDesc(), List.of()));
    }

    /**
     * Replace the original description in SKILL.md with the
     * optimized one. Mirrors Python's {@code _apply_description}.
     */
    private void applyDescription(Path skillMd, String originalDesc, String newDesc) {
        try {
            String content = Files.readString(skillMd);
            String replaced = content.replace("description: " + originalDesc,
                    "description: " + newDesc);
            Files.writeString(skillMd, replaced, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOG.warn("[DescOptimize] 写回 description 失败: {}", ex.getMessage());
        }
    }

    private Map<String, Object> buildResult(String originalDesc, String bestDesc,
                                            List<Map<String, Object>> history) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("original_description", originalDesc);
        result.put("best_description", bestDesc);
        String bestScore = "N/A";
        if (!history.isEmpty()) {
            Map<String, Object> bestIter = history.get(0);
            Object testPassed = bestIter.get("test_passed");
            if (testPassed != null) {
                bestScore = testPassed + "/"
                        + bestIter.getOrDefault("test_total", "?");
            } else {
                bestScore = bestIter.getOrDefault("train_passed", "N/A")
                        + "/" + bestIter.getOrDefault("train_total", "?");
            }
        }
        result.put("best_score", bestScore);
        result.put("iterations_run", history.size());
        result.put("history", history);
        return result;
    }

    // -- self-contained records (Python's @dataclass equivalents) -----

    /** Result of parseSkillFrontmatter. */
    public record FrontmatterParseResult(String skillName, String description, String body) {
    }

    /** Train / test split result. */
    public record SplitSet(List<Map<String, Object>> train, List<Map<String, Object>> test) {
    }

    /** Optimization loop input. Mirrors Python's
     * {@code _OptimizationLoopInput}. */
    public record OptimizationLoopInput(String skillName, String skillBody,
                                         String currentDesc,
                                         List<Map<String, Object>> trainSet,
                                         List<Map<String, Object>> testSet) {
    }

    /** Optimization loop result. Mirrors Python's
     * {@code (best_desc, history)} tuple. */
    public record OptimizationLoopResult(String bestDescription,
                                          List<Map<String, Object>> history) {
    }
}
