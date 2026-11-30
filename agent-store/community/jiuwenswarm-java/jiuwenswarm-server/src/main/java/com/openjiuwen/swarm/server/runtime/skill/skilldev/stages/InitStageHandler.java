/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev.stages;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevContext;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevStage;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevTaskModeResolver;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.StageHandler;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * INIT 阶段：解析请求参数，准备工作区.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/init_stage.py}.
 * Body: (1) determine task mode from input, (2) parse uploaded
 * resource files (base64 → bytes → text), (3) parse existing skill
 * package for modify/upgrade scenarios, (4) hand off to PLAN stage.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Mode determination: done (via {@code SkillDevTaskModeResolver}).</li>
 *   <li>Resource text extraction: .txt / .md only; .docx / .pdf / .zip
 *       return empty string with a warning (matches Python's
 *       "待实现" / unsupported-format path).</li>
 *   <li>Existing-skill extraction: returns null with a warning
 *       (matches Python's "尚未实现" path).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class InitStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(InitStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        // 判断任务模式（同步）
        ctx.getState().setMode(
                SkillDevTaskModeResolver.determineTaskMode(ctx.getState().input()));
        LOG.info("[InitStage] task_id={} mode={}",
                ctx.getTaskId(), ctx.getState().mode().modeName());
        // 工作区已由 Pipeline 的 ensure_local 创建，此处直接使用
        Path resourcesDir = ctx.getWorkspace().resolve("resources");
        Path skillDir = ctx.getWorkspace().resolve("skill");

        return ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在初始化工作区..."))
                .thenCompose(v -> extractResourcesAsync(ctx, resourcesDir))
                .thenCompose(referenceTexts -> {
                    ctx.getState().setReferenceTexts(referenceTexts);
                    return extractExistingSkillAsync(ctx, skillDir);
                })
                .thenCompose(existingSkillMd -> {
                    ctx.getState().setExistingSkillMd(existingSkillMd);
                    return ctx.emit(SkillDevEventType.PROGRESS,
                            Map.of("message", "初始化完成，准备生成开发计划"));
                })
                .thenApply(v -> new StageResult(SkillDevStage.PLAN))
                .toCompletableFuture();
    }

    private CompletionStage<List<String>> extractResourcesAsync(
            SkillDevContext ctx, Path destDir) {
        Object resourcesObj = ctx.getState().input().get("resources");
        if (!(resourcesObj instanceof List<?> resources) || resources.isEmpty()) {
            return CompletableFuture.completedFuture(new ArrayList<>());
        }
        return ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在解析 " + resources.size() + " 个资源文件..."))
                .thenApply(v -> {
                    List<String> texts = new ArrayList<>();
                    try {
                        Files.createDirectories(destDir);
                    } catch (IOException ex) {
                        LOG.warn("[InitStage] 创建 resources 目录失败: {}", ex.getMessage());
                        return texts;
                    }
                    for (Object resObj : resources) {
                        if (!(resObj instanceof Map<?, ?> res)) {
                            continue;
                        }
                        Object nameObj = res.get("name");
                        Object contentB64Obj = res.get("content_base64");
                        String name = nameObj == null ? "unknown" : String.valueOf(nameObj);
                        String contentB64 = contentB64Obj == null ? "" : String.valueOf(contentB64Obj);
                        try {
                            byte[] raw = Base64.getDecoder().decode(contentB64);
                            Path filePath = destDir.resolve(name);
                            Files.write(filePath, raw);
                            String text = parseFileToText(filePath);
                            if (text != null && !text.isEmpty()) {
                                texts.add(text);
                            }
                        } catch (Exception exc) {
                            LOG.warn("[InitStage] 资源文件解析失败: name={} error={}",
                                    name, exc.getMessage());
                        }
                    }
                    return texts;
                });
    }

    /**
     * Parse a single file into plain text. Mirrors Python's
     * {@code _parse_file_to_text}. Only {@code .txt} and {@code .md}
     * are supported; all other formats return an empty string with
     * a warning.
     */
    private String parseFileToText(Path filePath) {
        String name = filePath.getFileName().toString();
        int dot = name.lastIndexOf('.');
        if (dot < 0) {
            return "";
        }
        String suffix = name.substring(dot).toLowerCase(java.util.Locale.ROOT);
        if (suffix.equals(".txt") || suffix.equals(".md")) {
            try {
                return Files.readString(filePath);
            } catch (IOException ex) {
                LOG.warn("[InitStage] 读取文本文件失败: path={} error={}",
                        filePath, ex.getMessage());
                return "";
            }
        }
        LOG.warn("[InitStage] 暂不支持的文件格式: {}", suffix);
        return "";
    }

    /**
     * Extract SKILL.md from an existing skill package. Mirrors Python's
     * {@code _extract_existing_skill}. Returns null with a warning
     * for now (matches Python's "尚未实现" path; full zip extraction
     * is a follow-up).
     */
    private CompletionStage<String> extractExistingSkillAsync(
            SkillDevContext ctx, Path destDir) {
        Object existing = ctx.getState().input().get("existing_skill");
        if (existing == null) {
            return CompletableFuture.completedFuture(null);
        }
        return ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在解析已有 Skill 包..."))
                .thenApply(v -> {
                    LOG.warn("[InitStage] _extract_existing_skill 尚未实现");
                    return null;
                });
    }
}
