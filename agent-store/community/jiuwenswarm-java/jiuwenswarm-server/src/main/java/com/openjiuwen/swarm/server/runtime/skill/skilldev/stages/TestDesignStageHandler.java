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
import java.util.stream.Stream;

/**
 * TEST_DESIGN 阶段：调用 test-design agent 设计测试用例.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/test_design_stage.py}.
 * The body reads every file under the {@code skill/} directory,
 * invokes the test-design agent to produce an evals JSON object
 * matching the official evals.json schema, persists it to
 * {@code evals/evals.json}, and advances to TEST_RUN.</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Skill-file reader: done (mirrors _read_skill_files).</li>
 *   <li>Agent invocation: deferred (matches Python's "待实现" path);
 *       returns an empty evals dict with a warning.</li>
 *   <li>Evals JSON persistence: directory created; JSON write
 *       deferred until ObjectMapper is wired (warning logged).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class TestDesignStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(TestDesignStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        Path skillDir = ctx.getWorkspace().resolve("skill");
        Path evalsDir = ctx.getWorkspace().resolve("evals");
        return ctx.emit(SkillDevEventType.PROGRESS, Map.of("message", "正在设计测试用例..."))
                .thenCompose(v -> designEvalsAsync(ctx, readSkillFiles(skillDir)))
                .thenCompose(evals -> {
                    ctx.getState().setEvals(evals);
                    return ctx.emit(SkillDevEventType.PROGRESS, Map.of(
                                    "message", "已设计 "
                                            + countEvals(evals)
                                            + " 个测试用例"))
                            .thenApply(v -> persistEvals(evalsDir, evals));
                })
                .thenApply(v -> new StageResult(SkillDevStage.TEST_RUN))
                .toCompletableFuture();
    }

    /**
     * Read every file under {@code skill/} and concatenate them
     * with a header per file. Mirrors Python's
     * {@code _read_skill_files}.
     */
    private String readSkillFiles(Path skillDir) {
        if (!Files.isDirectory(skillDir)) {
            return "";
        }
        StringBuilder parts = new StringBuilder();
        try (Stream<Path> walk = Files.walk(skillDir)) {
            List<Path> files = new ArrayList<>();
            walk.filter(Files::isRegularFile).forEach(files::add);
            files.sort((a, b) -> a.toString().compareTo(b.toString()));
            for (Path filePath : files) {
                String rel = skillDir.relativize(filePath).toString();
                try {
                    String content = Files.readString(filePath, StandardCharsets.UTF_8);
                    parts.append("=== ").append(rel).append(" ===\n")
                            .append(content).append("\n\n");
                } catch (IOException ex) {
                    LOG.warn("[TestDesignStage] 读取文件失败: path={} error={}",
                            rel, ex.getMessage());
                }
            }
        } catch (IOException ex) {
            LOG.warn("[TestDesignStage] 遍历 skill 目录失败: {}", ex.getMessage());
        }
        return parts.toString();
    }

    /**
     * Call the test-design agent. Mirrors Python's
     * {@code _design_evals}.
     *
     * <p>The actual LLM call is deferred (matches Python's
     * "待实现" path); returns an empty evals dict with a
     * warning so the pipeline state machine keeps its shape
     * and the downstream TEST_RUN stage can still operate on
     * the (empty) eval list.</p>
     */
    private CompletionStage<Map<String, Object>> designEvalsAsync(
            SkillDevContext ctx, String skillContent) {
        // 待实现: 实际接入 create_stage_agent("test_designer",
        //            TEST_DESIGN_SYSTEM_PROMPT + skill_content)
        // 返回 evals dict (skill_name + evals: [...])
        LOG.warn("[TestDesignStage] test-design agent 尚未接入，返回空 evals");
        Map<String, Object> placeholder = new LinkedHashMap<>();
        placeholder.put("skill_name", planSkillName(ctx));
        placeholder.put("evals", new ArrayList<>());
        return CompletableFuture.completedFuture(placeholder);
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

    private int countEvals(Map<String, Object> evals) {
        Object list = evals.get("evals");
        if (list instanceof List<?> l) {
            return l.size();
        }
        return 0;
    }

    /**
     * Ensure the evals directory exists and persist the evals dict
     * to {@code evals/evals.json} as pretty-printed JSON (via the
     * in-package {@link com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter}
     * stand-in until ObjectMapper is wired). Mirrors Python's
     * inline write_text(json.dumps(...)) call.
     */
    private Void persistEvals(Path evalsDir, Map<String, Object> evals) {
        try {
            Files.createDirectories(evalsDir);
            Path evalsFile = evalsDir.resolve("evals.json");
            Files.writeString(evalsFile,
                    com.openjiuwen.swarm.server.runtime.skill.skilldev.JsonWriter.toJsonPretty(evals),
                    StandardCharsets.UTF_8);
        } catch (IOException ex) {
            LOG.warn("[TestDesignStage] 写 evals.json 失败: {}", ex.getMessage());
        }
        return null;
    }
}
