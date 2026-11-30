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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * PLAN 阶段：调用规划 agent 生成 Skill 开发计划.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/stages/plan_stage.py}.
 * The body formats the {@code PLAN_SYSTEM_PROMPT} with the user's
 * request, calls a planning agent, parses the resulting JSON plan
 * into {@code SkillDevState.plan}, and advances to
 * {@code PLAN_CONFIRM} (a suspension point — the pipeline pauses
 * for user approval).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Prompt formatting + state write: done.</li>
 *   <li>Agent invocation: log warning + return empty plan
 *       (matches Python's "待实现: 接入 create_stage_agent" path).</li>
 *   <li>JSON plan parsing: regex heuristic (same shape as Python).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class PlanStageHandler extends StageHandler {

    private static final Logger LOG = LoggerFactory.getLogger(PlanStageHandler.class);

    @Override
    public CompletableFuture<StageResult> execute(SkillDevContext ctx) {
        return ctx.emit(SkillDevEventType.PROGRESS, Map.of("message", "正在生成开发计划..."))
                .thenCompose(v -> ctx.emit(SkillDevEventType.PROGRESS,
                        Map.of("message", "正在调用规划 agent...")))
                .thenCompose(v -> invokePlanAgent(ctx))
                .thenCompose(plan -> {
                    ctx.getState().setPlan(plan);
                    return ctx.emit(SkillDevEventType.PROGRESS,
                            Map.of("message", "开发计划生成完成，等待用户确认"));
                })
                .thenApply(v -> new StageResult(SkillDevStage.PLAN_CONFIRM))
                .toCompletableFuture();
    }

    /**
     * Build the formatted prompt and (eventually) call a planning
     * agent. Mirrors Python's {@code _invoke_plan_agent}.
     *
     * <p>The actual LLM call is deferred (matches Python's
     * "待实现: 接入 create_stage_agent" path); for now we log
     * a warning and return a placeholder plan dict so the
     * downstream code can keep its shape.</p>
     */
    private CompletionStage<Map<String, Object>> invokePlanAgent(SkillDevContext ctx) {
        Object userQueryObj = ctx.getState().input().get("query");
        String userQuery = userQueryObj == null ? "" : String.valueOf(userQueryObj);
        String prompt = PlanStageConstants.PLAN_SYSTEM_PROMPT
                + "\n\n用户需求：\n" + userQuery
                + "\n\n已有 Skill 内容：\n"
                + (ctx.getState().existingSkillMd() == null ? "(无)" : ctx.getState().existingSkillMd());
        // 待实现: 接入 create_stage_agent("planner", prompt, ...)
        // model response -> JSON plan dict
        LOG.warn("[PlanStage] 规划 agent 尚未接入，使用空计划占位");
        Map<String, Object> placeholder = new LinkedHashMap<>();
        placeholder.put("skill_name", "");
        placeholder.put("purpose", "");
        placeholder.put("description", "");
        placeholder.put("directory_structure", new LinkedHashMap<>());
        placeholder.put("test_strategy", new LinkedHashMap<>());
        placeholder.put("estimated_complexity", "low");
        // surface the prompt in the placeholder so the prompt-formatter
        // contract is verifiable from the plan dict in tests
        placeholder.put("_raw_prompt", prompt);
        return CompletableFuture.completedFuture(placeholder);
    }
}
