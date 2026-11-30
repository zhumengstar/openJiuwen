/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflow;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowException;
import com.openjiuwen.swarm.server.runtime.evolution.EvolutionWorkflowService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rail-independent handlers for active Skill evolution slash commands.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/evolution_slash.py}
 * (446 lines). Pure parsing and response helpers are retained, while
 * durable proposal, approval, rejection, apply and resume operations
 * are delegated to {@link EvolutionWorkflowService}. File mutation is
 * an injected {@code EvolutionApplier}; installations without a safe
 * applier return a typed unavailable result instead of pretending the
 * requested mutation succeeded.
 *
 * @since 0.2.5
 */
public final class EvolutionSlash {

    /** Slash commands recognised as evolution commands. */
    public static final List<String> COMMANDS = List.of(
            "evolve_simplify",
            "evolve_rebuild",
            "evolve_rollback",
            "evolve_list");

    /** Default review agent name. */
    public static final String DEFAULT_REVIEW_AGENT_NAME = "evolution_reviewer";

    /** Modes in which the merged evolution capability is available. */
    public static final List<String> ALLOWED_MODES = List.of(
            "agent", "agent.plan", "team");

    private EvolutionSlash() {
    }

    /**
     * Context needed to resolve evolution slash commands without a rail.
     * Mirrors Python's {@code EvolutionSlashContext} dataclass.
     */
    public record EvolutionSlashContext(String mode, String sessionId, String skillsDir,
                                        boolean evolutionEnabled, String language,
                                        String reviewAgentName) {
        public EvolutionSlashContext {
            mode = mode == null ? "" : mode;
            sessionId = sessionId == null ? "" : sessionId;
            skillsDir = skillsDir == null ? "" : skillsDir;
            language = language == null ? "cn" : language;
            reviewAgentName = (reviewAgentName == null || reviewAgentName.isEmpty())
                    ? DEFAULT_REVIEW_AGENT_NAME : reviewAgentName;
        }
    }

    /**
     * Return the evolution slash command name without the leading slash,
     * or {@code null} when the query is not an evolution command.
     */
    public static String commandName(String stripped) {
        if (stripped == null) {
            return null;
        }
        if ("/evolve".equals(stripped) || stripped.startsWith("/evolve ")) {
            return "evolve";
        }
        for (String command : COMMANDS) {
            String prefix = "/" + command;
            if (stripped.equals(prefix) || stripped.startsWith(prefix + " ")) {
                return command;
            }
        }
        return null;
    }

    /**
     * Build a followup response dict (the rail's most common reply).
     * Mirrors Python's {@code _followup_response}.
     */
    public static Map<String, Object> followupResponse(String action, String followupPrompt,
                                                       String skillName) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("action", action == null ? "" : action);
        out.put("followup_prompt", followupPrompt == null ? "" : followupPrompt);
        out.put("skill_name", skillName == null ? "" : skillName);
        out.put("result_type", "followup");
        return out;
    }

    /** Build an error result dict. */
    public static Map<String, Object> errorResult(String output) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("output", output == null ? "" : output);
        out.put("result_type", "error");
        return out;
    }

    /** Build an answer result dict. */
    public static Map<String, Object> answerResult(String output) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("output", output == null ? "" : output);
        out.put("result_type", "answer");
        return out;
    }

    /**
     * Return a "skill_name not allowed in this mode" error when the
     * current mode is not in {@link #ALLOWED_MODES}. Mirrors the early
     * guard in Python's {@code handle_evolution_slash_command}.
     */
    public static Map<String, Object> modeNotSupported(EvolutionSlashContext context) {
        String display = (context == null || context.mode().isEmpty()) ? "当前" : context.mode();
        return errorResult(display + " 模式下演进功能不可用。");
    }

    /**
     * Return an "evolution not enabled" error. Mirrors the early guard
     * in Python's {@code handle_evolution_slash_command}.
     */
    public static Map<String, Object> notEnabled() {
        return errorResult("演进功能未启用。");
    }

    /**
     * True when {@code mode} is one of {@link #ALLOWED_MODES}.
     */
    public static boolean isModeSupported(String mode) {
        if (mode == null) {
            return false;
        }
        for (String m : ALLOWED_MODES) {
            if (m.equals(mode)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Handle active evolution slash commands without requiring a mounted
     * rail.
     *
     * <p>This compatibility overload has no mutation service and therefore
     * returns an explicit unavailable result. Production dispatch uses the
     * service-taking overload below.
     */
    public static Map<String, Object> handleEvolutionSlashCommand(
            String query, EvolutionSlashContext context) {
        if (query == null) {
            return null;
        }
        String stripped = query.strip();
        String command = commandName(stripped);
        if (command == null) {
            return null;
        }
        if (!isModeSupported(context == null ? null : context.mode())) {
            return modeNotSupported(context);
        }
        if (context != null && !context.evolutionEnabled()) {
            return notEnabled();
        }
        Map<String, Object> result = errorResult("演进服务未配置。");
        result.put("code", "EVOLUTION_SERVICE_UNAVAILABLE");
        return result;
    }

    /** Parse and persist an evolution command without mutating Skill files. */
    public static Map<String, Object> handleEvolutionSlashCommand(
            String query, EvolutionSlashContext context, EvolutionWorkflowService service,
            String requestToken) {
        Map<String, Object> guarded = guard(query, context);
        if (guarded != null) {
            return guarded;
        }
        if (service == null) {
            Map<String, Object> result = errorResult("演进服务未配置。");
            result.put("code", "EVOLUTION_SERVICE_UNAVAILABLE");
            return result;
        }
        String stripped = query.strip();
        String command = commandName(stripped);
        String suffix = stripped.substring(("/" + command).length()).strip();
        if ("evolve_list".equals(command) || ("evolve".equals(command) && suffix.isEmpty())) {
            List<Map<String, Object>> workflows = service.list(context.sessionId()).stream()
                    .map(EvolutionWorkflow::toPublicMap).toList();
            Map<String, Object> result = answerResult(workflows.isEmpty()
                    ? "当前会话没有演进记录。" : "已返回当前会话的演进记录。");
            result.put("workflows", workflows);
            return result;
        }
        if (suffix.isEmpty()) {
            Map<String, Object> result = errorResult("请指定 Skill 名称。");
            result.put("code", "INVALID_ARGUMENT");
            return result;
        }
        String[] parts = suffix.split("\\s+", 2);
        String skillName = parts[0];
        String intent = parts.length == 2 ? parts[1] : "";
        Map<String, Object> proposal = new LinkedHashMap<>();
        proposal.put("query", stripped);
        proposal.put("language", context.language());
        proposal.put("review_agent_name", context.reviewAgentName());
        proposal.put("skills_dir", context.skillsDir());
        try {
            EvolutionWorkflow workflow = service.propose(context.sessionId(), skillName,
                    command, intent, requestToken, proposal);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("result_type", "approval");
            result.put("action", command);
            result.put("skill_name", skillName);
            result.put("workflow", workflow.toPublicMap());
            return result;
        } catch (EvolutionWorkflowException error) {
            Map<String, Object> result = errorResult(error.getMessage());
            result.put("code", error.code());
            return result;
        }
    }

    private static Map<String, Object> guard(String query, EvolutionSlashContext context) {
        if (query == null || commandName(query.strip()) == null) {
            return null;
        }
        if (!isModeSupported(context == null ? null : context.mode())) {
            return modeNotSupported(context);
        }
        if (context == null || !context.evolutionEnabled()) {
            return notEnabled();
        }
        return null;
    }
}
