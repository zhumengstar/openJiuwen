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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * VALIDATE 阶段：校验 GENERATE 产出的 SKILL.md 是否符合规范.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/validate_stage.py}.
 * The body checks the existence of {@code skill/SKILL.md}, then
 * validates its YAML frontmatter (kebab-case name, description
 * length, no '&lt;' or '&gt;', only the allowed keys), emits a
 * {@code VALIDATE_RESULT} event, and either advances to TEST_DESIGN
 * (success) or returns to GENERATE (failure).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>SKILL.md existence check: done.</li>
 *   <li>Frontmatter validation: done (kebab-case, length, no
 *       '&lt;'/'&gt;', allowed keys).</li>
 *   <li>Minimal YAML parser: done (key:value single-line + block
 *       scalar, same shape as Python's _parse_frontmatter).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class ValidateStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(ValidateStageHandler.class);

    private static final Set<String> ALLOWED_FRONTMATTER_KEYS = Set.of(
            "name", "description", "license", "allowed-tools", "metadata", "compatibility");
    private static final int SKILL_NAME_MAX_LEN = 64;
    private static final int SKILL_DESC_MAX_LEN = 1024;
    private static final Pattern FRONTMATTER_RE = Pattern.compile(
            "^---\\n(.*?)\\n---\\n?(.*)", Pattern.DOTALL);
    private static final Pattern KEY_LINE_RE = Pattern.compile("^([a-zA-Z_-]+):\\s*(.*)");
    private static final Pattern NAME_KEBAB_RE = Pattern.compile("^[a-z0-9-]+$");

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Path skillMdPath = ctx.getWorkspace().resolve("skill").resolve("SKILL.md");
        if (!Files.exists(skillMdPath)) {
            return ctx.emit(SkillDevEventType.VALIDATE_RESULT, Map.of(
                            "valid", false,
                            "message", "SKILL.md 未生成"))
                    .thenApply(v -> new StageResult(SkillDevStage.GENERATE))
                    .toCompletableFuture();
        }
        ValidateResult result = validateSkillMd(skillMdPath);
        return ctx.emit(SkillDevEventType.VALIDATE_RESULT, Map.of(
                        "valid", result.valid(),
                        "message", result.message()))
                .thenApply(v -> {
                    if (!result.valid()) {
                        LOG.warn("[ValidateStage] 校验失败: {}，回退到 GENERATE", result.message());
                        return new StageResult(SkillDevStage.GENERATE);
                    }
                    return new StageResult(SkillDevStage.TEST_DESIGN);
                })
                .toCompletableFuture();
    }

    /** Validation result tuple. */
    public record ValidateResult(boolean valid, String message) {
    }

    /**
     * Validate SKILL.md frontmatter. Mirrors Python's
     * {@code validate_skill_md}.
     */
    public static ValidateResult validateSkillMd(Path skillMdPath) {
        String content;
        try {
            content = Files.readString(skillMdPath);
        } catch (IOException ex) {
            return new ValidateResult(false, "无法读取 SKILL.md: " + ex.getMessage());
        }
        if (!content.startsWith("---")) {
            return new ValidateResult(false, "SKILL.md 缺少 YAML frontmatter（应以 --- 开头）");
        }
        Matcher fm = FRONTMATTER_RE.matcher(content);
        if (!fm.matches()) {
            return new ValidateResult(false, "YAML frontmatter 格式无效");
        }
        Map<String, String> frontmatter = parseFrontmatter(fm.group(1));
        if (!frontmatter.containsKey("name")) {
            return new ValidateResult(false, "frontmatter 缺少必填字段 'name'");
        }
        if (!frontmatter.containsKey("description")) {
            return new ValidateResult(false, "frontmatter 缺少必填字段 'description'");
        }
        java.util.Set<String> unexpected = new java.util.HashSet<>(frontmatter.keySet());
        unexpected.removeAll(ALLOWED_FRONTMATTER_KEYS);
        if (!unexpected.isEmpty()) {
            java.util.List<String> sorted = new java.util.ArrayList<>(unexpected);
            java.util.Collections.sort(sorted);
            return new ValidateResult(false,
                    "frontmatter 包含未允许的字段: " + String.join(", ", sorted));
        }
        String name = frontmatter.get("name").strip();
        if (!name.isEmpty() && !NAME_KEBAB_RE.matcher(name).matches()) {
            return new ValidateResult(false,
                    "name '" + name + "' 必须是 kebab-case（小写字母、数字、连字符）");
        }
        if (!name.isEmpty() && hasInvalidHyphenUsage(name)) {
            return new ValidateResult(false,
                    "name '" + name + "' 不能以连字符开头/结尾或包含连续连字符");
        }
        if (!name.isEmpty() && name.length() > SKILL_NAME_MAX_LEN) {
            return new ValidateResult(false,
                    "name 过长（" + name.length() + " 字符，最大 " + SKILL_NAME_MAX_LEN + "）");
        }
        String desc = frontmatter.get("description").strip();
        if (desc.contains("<") || desc.contains(">")) {
            return new ValidateResult(false, "description 不能包含尖括号 (< 或 >)");
        }
        if (desc.length() > SKILL_DESC_MAX_LEN) {
            return new ValidateResult(false,
                    "description 过长（" + desc.length() + " 字符，最大 " + SKILL_DESC_MAX_LEN + "）");
        }
        return new ValidateResult(true, "SKILL.md 校验通过");
    }

    private static boolean hasInvalidHyphenUsage(String name) {
        return name.startsWith("-") || name.endsWith("-") || name.contains("--");
    }

    /**
     * Minimal YAML frontmatter parser (key: value single-line +
     * block scalar). Mirrors Python's {@code _parse_frontmatter}.
     */
    public static Map<String, String> parseFrontmatter(String text) {
        Map<String, String> result = new LinkedHashMap<>();
        String currentKey = null;
        java.util.List<String> currentLines = new java.util.ArrayList<>();
        for (String line : text.split("\n")) {
            Matcher keyMatch = KEY_LINE_RE.matcher(line);
            if (keyMatch.matches()) {
                if (currentKey != null) {
                    result.put(currentKey, String.join("\n", currentLines).strip());
                }
                currentKey = keyMatch.group(1);
                String value = keyMatch.group(2);
                currentLines = ("|".equals(value) || ">".equals(value))
                        ? new java.util.ArrayList<>()
                        : new java.util.ArrayList<>(java.util.List.of(value));
            } else if (currentKey != null) {
                currentLines.add(line);
            }
        }
        if (currentKey != null) {
            result.put(currentKey, String.join("\n", currentLines).strip());
        }
        return result;
    }
}
