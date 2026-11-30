/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.work.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.harness.schema.AgentMode;
import com.openjiuwen.swarm.agents.harness.code.rails.CodeAgentModeRail;
import com.openjiuwen.swarm.agents.harness.work.prompt.WorkPlanPrompts;

import java.util.Set;

/**
 * Work profile plan-mode rail.
 *
 * <p>The mechanical parts of plan mode (enter/exit, plan file, read-only
 * whitelist, switch_mode interception, no-false-restore-after-reject) are
 * identical to the code profile, so we reuse {@link CodeAgentModeRail}'s
 * implementation and only swap the constructor parameters:
 * <ul>
 *   <li>Tool whitelist → work-scenario read-only set (no code sub-agents).</li>
 *   <li>Prompts → generic work version, no explore_agent / plan_agent references.</li>
 * </ul>
 *
 * <p>Additionally, non-plan mode hides {@code switch_mode} — the work plan
 * switch is controlled by the user in the UI and written into session state
 * by the server, so the tool should not appear for TUI / IM / cron work agents.
 *
 * <p>Translation of {@code WorkAgentModeRail} from
 * {@code jiuwenswarm/agents/harness/work/rails/work_agent_mode_rail.py}.
 */
public class WorkAgentModeRail extends CodeAgentModeRail {

    /**
     * Extra tools hidden in normal (non-plan) mode.
     *
     * <p>This rail is always-on (see {@code _build_agent_rails}), and
     * {@code AgentModeRail.init} registers {@code switch_mode},
     * {@code enter_plan_mode}, and {@code exit_plan_mode}. The parent hides the
     * latter two in non-plan mode, and filters by the plan whitelist in plan
     * mode (which doesn't include {@code switch_mode}). The only remaining gap
     * is {@code switch_mode} in non-plan mode — without hiding it, TUI / IM /
     * cron work agents would get an extra tool that could switch into plan mode
     * on its own.
     */
    private static final Set<String> HIDDEN_IN_NORMAL_EXTRA = Set.of("switch_mode");

    /**
     * Create a work-mode agent rail with default settings.
     *
     * @param language prompt language ("cn" or "en")
     */
    public WorkAgentModeRail(String language) {
        this(language, null, null);
    }

    /**
     * Create a work-mode agent rail with custom overrides.
     *
     * @param language              prompt language ("cn" or "en")
     * @param allowedToolsOverride  override the default work plan tool whitelist
     * @param exitPlanNotification  override the exit-plan notification text
     */
    public WorkAgentModeRail(String language, java.util.List<String> allowedToolsOverride,
            String exitPlanNotification) {
        super(allowedToolsOverride != null && !allowedToolsOverride.isEmpty()
                ? Set.copyOf(allowedToolsOverride)
                : Set.copyOf(WorkPlanPrompts.WORK_PLAN_ALLOWED_TOOLS));
        this.language = language != null ? language : "cn";
        this.planModeAttachmentNote = WorkPlanPrompts.workPlanModeSystemNote(this.language);
        this.enterPlanInstructions = WorkPlanPrompts.workEnterPlanInstructions(this.language);
        this.exitPlanNotificationOverride = exitPlanNotification != null && !exitPlanNotification.isBlank()
                ? exitPlanNotification
                : WorkPlanPrompts.workExitPlanNotification(this.language);
    }

    private final String language;
    private final String planModeAttachmentNote;
    private final String enterPlanInstructions;
    private final String exitPlanNotificationOverride;

    /**
     * In addition to the parent's filtering, hide {@code switch_mode} in non-plan mode.
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        super.beforeModelCall(ctx);

        DeepAgent deepAgent = getOwnerFromBase();
        if (deepAgent == null) {
            return;
        }
        if (deepAgent.getCurrentMode() == AgentMode.PLAN) {
            return;
        }
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        if (inputs.getTools() == null || inputs.getTools().isEmpty()) {
            return;
        }
        java.util.List<Object> visible = new java.util.ArrayList<>();
        for (Object toolObj : inputs.getTools()) {
            if (toolObj instanceof com.openjiuwen.core.foundation.tool.schema.ToolInfo tool
                    && tool.getName() != null && HIDDEN_IN_NORMAL_EXTRA.contains(tool.getName())) {
                continue;
            }
            visible.add(toolObj);
        }
        inputs.setTools(visible);
    }

    /**
     * Access the parent class's {@code owner} field via reflection.
     */
    private DeepAgent getOwnerFromBase() {
        try {
            java.lang.reflect.Field field = com.openjiuwen.harness.rails.AgentModeRail.class.getDeclaredField("owner");
            field.setAccessible(true);
            Object value = field.get(this);
            return value instanceof DeepAgent deepAgent ? deepAgent : null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
