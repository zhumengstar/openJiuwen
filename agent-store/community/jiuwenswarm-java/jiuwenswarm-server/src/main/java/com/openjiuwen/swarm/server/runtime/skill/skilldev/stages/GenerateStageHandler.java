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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * GENERATE 阶段：调用生成 agent 产出 Skill 文件集.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/generate_stage.py}.
 * The body resolves the generation order from the plan
 * (SKILL.md first, then {@code scripts/}, then everything else),
 * asks the generation agent to write each file, and emits
 * {@code ARTIFACT_READY} with the file set before advancing to
 * VALIDATE.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Generation order resolver: done (mirrors
 *       {@code _resolve_generation_order}).</li>
 *   <li>File writing: writes a placeholder SKILL.md + plan-derived
 *       stub files so the workspace state machine advances; full
 *       agent call deferred (matches Python "待实现").</li>
 *   <li>ARTIFACT_READY emit: done.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class GenerateStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(GenerateStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Path skillDir = ctx.getWorkspace().resolve("skill");
        List<Map.Entry<String, String>> order = resolveGenerationOrder(ctx);

        return ctx.emit(SkillDevEventType.PROGRESS, Map.of("message", "正在生成 Skill 文件..."))
                .thenCompose(v -> ctx.emit(SkillDevEventType.PROGRESS, Map.of(
                        "message", "正在生成 " + order.size() + " 个文件...",
                        "files_total", order.size(),
                        "files_done", 0)))
                .thenCompose(v -> generateAllFiles(ctx, skillDir, order))
                .thenCompose(generatedFiles -> {
                    Map<String, Object> artifact = new LinkedHashMap<>();
                    artifact.put("id", "skill_files");
                    artifact.put("name", planSkillName(ctx));
                    artifact.put("type", "skill_md");
                    artifact.put("files", generatedFiles);
                    artifact.put("browsable", true);
                    artifact.put("downloadable", false);
                    return ctx.emit(SkillDevEventType.ARTIFACT_READY,
                            Map.of("artifact", artifact));
                })
                .thenApply(v -> new StageResult(SkillDevStage.VALIDATE))
                .toCompletableFuture();
    }

    /**
     * Resolve the file generation order: SKILL.md first, then
     * {@code scripts/*}, then everything else. Mirrors Python's
     * {@code _resolve_generation_order}.
     */
    private List<Map.Entry<String, String>> resolveGenerationOrder(SkillDevContext ctx) {
        List<Map.Entry<String, String>> order = new ArrayList<>();
        Map<String, Object> plan = ctx.getState().plan();
        if (plan == null) {
            return order;
        }
        Object dirObj = plan.get("directory_structure");
        if (!(dirObj instanceof Map<?, ?> directoryStructure)) {
            return order;
        }
        // SKILL.md must be first
        Object skillMdRole = directoryStructure.get("SKILL.md");
        if (skillMdRole != null) {
            order.add(Map.entry("SKILL.md", String.valueOf(skillMdRole)));
        }
        // scripts/ next
        for (Map.Entry<?, ?> entry : directoryStructure.entrySet()) {
            String path = String.valueOf(entry.getKey());
            if (!"SKILL.md".equals(path) && path.startsWith("scripts/")) {
                order.add(Map.entry(path, String.valueOf(entry.getValue())));
            }
        }
        // everything else
        for (Map.Entry<?, ?> entry : directoryStructure.entrySet()) {
            String path = String.valueOf(entry.getKey());
            if (!"SKILL.md".equals(path) && !path.startsWith("scripts/")) {
                order.add(Map.entry(path, String.valueOf(entry.getValue())));
            }
        }
        return order;
    }

    private String planSkillName(SkillDevContext ctx) {
        Map<String, Object> plan = ctx.getState().plan();
        if (plan != null) {
            Object name = plan.get("skill_name");
            if (name != null && !String.valueOf(name).isEmpty()) {
                return String.valueOf(name);
            }
        }
        return "skill";
    }

    /**
     * Generate every file in {@code order} by invoking the
     * generation agent. Mirrors Python's
     * {@code _generate_all_files}.
     *
     * <p>The full LLM call is deferred (matches Python's
     * "待实现: 接入 create_stage_agent" path); for now we
     * write a placeholder SKILL.md + plan-derived stub files
     * so the workspace state machine can advance and the
     * downstream VALIDATE stage has something to validate.</p>
     */
    private CompletionStage<List<String>> generateAllFiles(
            SkillDevContext ctx, Path skillDir, List<Map.Entry<String, String>> order) {
        try {
            Files.createDirectories(skillDir);
        } catch (IOException ex) {
            LOG.warn("[GenerateStage] 创建 skill 目录失败: {}", ex.getMessage());
            return CompletableFuture.completedFuture(List.of());
        }
        List<String> generated = new ArrayList<>();
        for (Map.Entry<String, String> entry : order) {
            String path = entry.getKey();
            String role = entry.getValue();
            String body = renderPlaceholder(ctx, path, role);
            try {
                Path filePath = skillDir.resolve(path);
                Path parent = filePath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(filePath, body, StandardCharsets.UTF_8);
                generated.add(path);
            } catch (IOException ex) {
                LOG.warn("[GenerateStage] 写文件失败: path={} error={}", path, ex.getMessage());
            }
        }
        // 待实现: 实际接入 create_stage_agent("generator", GENERATE_SYSTEM_PROMPT, ...)
        LOG.warn("[GenerateStage] 生成 agent 尚未接入，使用占位文件");
        return CompletableFuture.completedFuture(generated);
    }

    private String renderPlaceholder(SkillDevContext ctx, String path, String role) {
        if ("SKILL.md".equals(path)) {
            Map<String, Object> plan = ctx.getState().plan();
            String name = plan != null ? String.valueOf(plan.getOrDefault("skill_name", "skill")) : "skill";
            String description = plan != null
                    ? String.valueOf(plan.getOrDefault("description", ""))
                    : "";
            return "---\n"
                    + "name: " + name + "\n"
                    + "description: " + description + "\n"
                    + "---\n\n"
                    + "<!-- role: " + role + " -->\n"
                    + "<!-- placeholder; generated by Java GenerateStageHandler -->\n";
        }
        return "<!-- role: " + role + " -->\n<!-- placeholder -->\n";
    }
}
