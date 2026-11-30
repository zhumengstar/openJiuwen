/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.interrupt;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Interrupt helpers for DeepAgent.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.rails.interrupt.interrupt_helpers}.
 *
 * <p>Provides utilities for converting interrupt payloads to frontend format
 * and building permission rails.
 *
 * <p><b>Deferred dependencies:</b> The following modules are referenced by the
 * Python original but not yet translated to Java — they are stubbed:
 * <ul>
 *   <li>{@code jiuwenswarm.agents.harness.code.prompt.plan_approval} (Phase 5)</li>
 *   <li>{@code jiuwenswarm.agents.harness.code.rails.code_plan_approval_interrupt_rail} (Phase 5)</li>
 *   <li>{@code jiuwenswarm.agents.harness.code.rails.code_confirm_interrupt_rail} (Phase 5)</li>
 *   <li>{@code jiuwenswarm.common.e2a.acp.acp_tool_updates} (Phase 3/4)</li>
 *   <li>{@code openjiuwen.harness.rails.security.tool_security_rail.PermissionInterruptRail}</li>
 *   <li>{@code openjiuwen.harness.security.host.*} / {@code openjiuwen.harness.security.models.*}</li>
 * </ul>
 */
public final class InterruptHelpers {

    private static final Logger LOG = LoggerFactory.getLogger(InterruptHelpers.class);

    // Schema names ----------------------------------------------------------
    public static final String SKILL_EVOLUTION_APPROVAL_SCHEMA = "openjiuwen.skill_evolution_approval.v1";
    public static final String EVOLUTION_INTERRUPT_SOURCE = "evolution_interrupt";
    public static final String LEGACY_SKILL_EVOLUTION_APPROVAL_SOURCE = "skill_evolution_approval";

    public static final Set<String> INTERRUPT_RESUME_SOURCES = Set.of(
            "permission_interrupt",
            "confirm_interrupt",
            "ask_user_interrupt",
            EVOLUTION_INTERRUPT_SOURCE
    );

    public static final Set<String> EVOLUTION_INTERRUPT_METADATA_SOURCES = Set.of(
            EVOLUTION_INTERRUPT_SOURCE,
            LEGACY_SKILL_EVOLUTION_APPROVAL_SOURCE
    );

    /** Tool kinds that map to approval kinds for skill evolution interrupts. */
    public static final Map<String, String> SKILL_EVOLUTION_APPROVAL_TOOL_KINDS = Map.of(
            "evolve_skill_experiences", "evolve",
            "simplify_skill_experiences", "simplify"
    );

    private static final List<String> PERMISSION_INTERRUPT_MARKERS = List.of(
            "需要授权才能执行",
            "requires permission",
            "Permission denied",
            "安全风险评估"
    );

    /** Tools that use ConfirmInterruptRail (rather than PermissionInterruptRail). */
    private static final Set<String> CONFIRM_INTERRUPT_TOOLS = Set.of("switch_mode", "exit_plan_mode");

    private InterruptHelpers() {
    }

    // ---------------------------------------------------------------------
    // Resume-payload detection
    // ---------------------------------------------------------------------

    /**
     * Return {@code true} when {@code params} carries an interrupt-resume payload.
     *
     * @param params the resume parameters
     * @return {@code true} if the payload is an interrupt resume
     */
    public static boolean hasInterruptResumePayload(Object params) {
        if (!(params instanceof Map)) {
            return false;
        }
        Map<?, ?> p = (Map<?, ?>) params;
        Object reqId = p.get("request_id");
        if (reqId == null || reqId.toString().trim().isEmpty()) {
            return false;
        }
        Object answers = p.get("answers");
        return answers instanceof List && !((List<?>) answers).isEmpty();
    }

    /**
     * Return {@code true} when {@code params} is a recognised interrupt-resume payload.
     *
     * @param params the resume parameters
     * @return {@code true} if the payload is a recognised interrupt resume
     */
    public static boolean isInterruptResumePayload(Object params) {
        if (!hasInterruptResumePayload(params)) {
            return false;
        }
        Map<?, ?> p = (Map<?, ?>) params;
        String source = stringOr(p.get("source"));
        if (INTERRUPT_RESUME_SOURCES.contains(source)) {
            return true;
        }
        if (!source.equals(LEGACY_SKILL_EVOLUTION_APPROVAL_SOURCE)) {
            return false;
        }
        Object evolutionMeta = p.get("evolution_meta");
        if (!(evolutionMeta instanceof Map)) {
            return false;
        }
        Object transport = ((Map<?, ?>) evolutionMeta).get("approval_transport");
        return "interrupt".equals(transport);
    }

    // ---------------------------------------------------------------------
    // Permission rail construction
    // ---------------------------------------------------------------------

    /**
     * Build the openjiuwen PermissionInterruptRail for tool permission checks.
     *
     * <p><b>Deferred:</b> The openjiuwen host / PermissionInterruptRail types
     * are not yet available in agent-core-java; this method always returns
     * {@code null} with a warning log. When the Java equivalents are published,
     * wire them here following the Python original.
     *
     * @param config    agent config containing a {@code permissions} section
     * @param llm       LLM instance for risk assessment (may be {@code null})
     * @param modelName model name for risk assessment (may be {@code null})
     * @return a PermissionInterruptRail instance, or {@code null} if disabled/unavailable
     */
    public static Object buildPermissionRail(Map<String, Object> config, Object llm, String modelName) {
        // TODO(agent-core-java): wire openjiuwen.harness.rails.security.tool_security_rail.PermissionInterruptRail
        //  and openjiuwen.harness.security.host.ToolPermissionHost once available.
        Map<String, Object> permissionConfig = config == null
                ? Collections.emptyMap()
                : (Map<String, Object>) config.getOrDefault("permissions", Collections.emptyMap());
        boolean enabled = booleanOr(permissionConfig.get("enabled"), false);
        LOG.warn("[InterruptHelpers] buildPermissionRail: enabled={} but PermissionInterruptRail is not wired yet (returns null)", enabled);
        return null;
    }

    // ---------------------------------------------------------------------
    // Ask-user interrupt detection
    // ---------------------------------------------------------------------

    /**
     * Read a named field from a value object (POJO via reflection or {@link Map}).
     *
     * @param valueObj  the value object
     * @param fieldName the field name
     * @param def       the default value
     * @return the field value, or {@code def}
     */
    private static Object readValueField(Object valueObj, String fieldName, Object def) {
        if (valueObj == null) {
            return def;
        }
        try {
            var f = valueObj.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            Object v = f.get(valueObj);
            return v != null ? v : def;
        } catch (NoSuchFieldException | IllegalAccessException e) {
            // fall through to map path
        }
        if (valueObj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) valueObj;
            Object v = m.get(fieldName);
            return v != null ? v : def;
        }
        return def;
    }

    /**
     * Normalise raw tool arguments to a {@link Map} (parsing JSON strings when needed).
     *
     * @param raw the raw arguments
     * @return a parsed map, or {@code null}
     */
    private static Map<String, Object> normalizeToolArgs(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) raw;
            return m;
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            if (s.isEmpty()) {
                return null;
            }
            try {
                Object parsed = Json.parseMap(s);
                return parsed instanceof Map ? (Map<String, Object>) parsed : null;
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Return {@code true} when the value object represents an {@code ask_user} interrupt.
     *
     * @param valueObj the interrupt value object
     * @return {@code true} if the value is an ask-user interrupt
     */
    private static boolean isAskUserInterruptValue(Object valueObj) {
        String toolName = stringOr(readValueField(valueObj, "tool_name", ""));
        if (!toolName.isEmpty()) {
            return "ask_user".equals(toolName);
        }
        // Legacy payloads may not carry tool_name — use structural fallbacks.
        if (hasField(valueObj, "payload_schema") && hasField(valueObj, "questions")) {
            return true;
        }
        if (valueObj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) valueObj;
            if (m.containsKey("payload_schema") && m.containsKey("questions")) {
                return true;
            }
        }
        Map<String, Object> toolArgs = normalizeToolArgs(readValueField(valueObj, "tool_args", null));
        if (toolArgs != null) {
            String query = stringOr(toolArgs.get("query"));
            if (!query.isEmpty() && !toolArgs.containsKey("questions")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Build a free-text ask_user question when no structured options are present.
     *
     * @param valueObj the interrupt value object
     * @return a question map, or {@code null}
     */
    private static Map<String, Object> buildPlainAskUserQuestion(Object valueObj) {
        if (!isAskUserInterruptValue(valueObj)) {
            return null;
        }
        if (extractQuestionsFromValue(valueObj) != null) {
            return null;
        }
        String query = "";
        Map<String, Object> toolArgs = normalizeToolArgs(readValueField(valueObj, "tool_args", null));
        if (toolArgs != null) {
            query = stringOr(toolArgs.get("query"));
        }
        if (query.isEmpty()) {
            query = stringOr(readValueField(valueObj, "message", ""));
        }
        if (query.isEmpty()) {
            query = stringOr(readValueField(valueObj, "question", ""));
        }
        if (query.isEmpty()) {
            return null;
        }
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("question", query);
        q.put("header", "Question");
        q.put("options", Collections.emptyList());
        q.put("multi_select", false);
        return q;
    }

    // ---------------------------------------------------------------------
    // Interrupt source resolution
    // ---------------------------------------------------------------------

    /**
     * Read {@code (tool_name, message, tool_args)} from an interrupt value object.
     *
     * @param valueObj the value object
     * @return a three-element list {@code [toolName, message, toolArgs]}
     */
    private static List<Object> readInterruptFields(Object valueObj) {
        String toolName = stringOr(readValueField(valueObj, "tool_name", ""));
        String message = stringOr(readValueField(valueObj, "message", ""));
        if (message.isEmpty()) {
            message = stringOr(readValueField(valueObj, "question", ""));
        }
        Map<String, Object> toolArgs = normalizeToolArgs(readValueField(valueObj, "tool_args", null));
        if (valueObj instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) valueObj;
            if (toolName.isEmpty()) {
                toolName = stringOr(m.get("tool_name"));
            }
            if (message.isEmpty()) {
                Object msg = m.get("message");
                if (msg == null || msg.toString().isEmpty()) {
                    msg = m.get("question");
                }
                message = stringOr(msg);
            }
            if (toolArgs == null) {
                toolArgs = normalizeToolArgs(m.get("tool_args"));
            }
        }
        return List.of(toolName, message, toolArgs);
    }

    /**
     * Heuristic: does this message text originate from the PermissionInterruptRail?
     *
     * @param message  the interrupt message
     * @param toolName the tool name
     * @return {@code true} if the message is a permission interrupt
     */
    private static boolean isPermissionInterruptMessage(String message, String toolName) {
        String normalized = message.trim();
        for (String marker : PERMISSION_INTERRUPT_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        if (normalized.startsWith("**工具 `") || normalized.startsWith("**Tool `")) {
            return true;
        }
        if (!toolName.isEmpty() && !CONFIRM_INTERRUPT_TOOLS.contains(toolName)) {
            return true;
        }
        if (normalized.isEmpty() || normalized.equals("Please approve or reject?")) {
            return !CONFIRM_INTERRUPT_TOOLS.contains(toolName);
        }
        return false;
    }

    private static final Pattern PLAN_PATH_RE = Pattern.compile("\\*\\*Plan file:\\*\\* `([^`]+)`");
    private static final Pattern PLAN_SLUG_RE = Pattern.compile("\\*\\*Plan id:\\*\\* `([^`]+)`");

    /**
     * Parse {@code (plan_path, plan_slug)} from an interrupt message.
     *
     * @param message the interrupt message
     * @return a two-element list {@code [planPath, planSlug]}
     */
    private static List<String> parsePlanMetadataFromMessage(String message) {
        String planPath = "";
        String planSlug = "";
        Matcher pm = PLAN_PATH_RE.matcher(message);
        if (pm.find()) {
            planPath = pm.group(1).trim();
        }
        Matcher sm = PLAN_SLUG_RE.matcher(message);
        if (sm.find()) {
            planSlug = sm.group(1).trim();
        }
        return List.of(planPath, planSlug);
    }

    /**
     * Resolve the interrupt source from the tool name and message.
     *
     * @param toolName the tool name
     * @param message  the interrupt message
     * @return {@code "permission_interrupt"} or {@code "confirm_interrupt"}
     */
    private static String resolveInterruptSource(String toolName, String message) {
        return isPermissionInterruptMessage(message, toolName)
                ? "permission_interrupt"
                : "confirm_interrupt";
    }

    // ---------------------------------------------------------------------
    // Conversion to frontend ask_user_question payload
    // ---------------------------------------------------------------------

    /**
     * Convert a list of interaction state-outputs to a frontend
     * {@code chat.ask_user_question} payload.
     *
     * <p>Each interaction may be an {@code InteractionOutput}-like object or a
     * {@link Map}. Nested lists are flattened.
     *
     * @param stateOutputs the state output list
     * @return the frontend payload, or {@code null} when nothing applies
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> convertInteractionsToAskUserQuestion(List<Object> stateOutputs) {
        if (stateOutputs == null || stateOutputs.isEmpty()) {
            return null;
        }
        List<Object> interactions = flattenInteractions(stateOutputs);
        if (interactions.isEmpty()) {
            return null;
        }

        // Pass 1: structured ask_user questions
        for (Object interaction : interactions) {
            Object[] parts = extractInteractionParts(interaction);
            String requestId = (String) parts[0];
            Object valueObj = parts[1];
            if (requestId.isEmpty()) {
                continue;
            }
            List<Object> questionsRaw = extractQuestionsFromValue(valueObj);
            if (questionsRaw == null) {
                continue;
            }
            List<Map<String, Object>> questions = buildMultiQuestions(questionsRaw);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "chat.ask_user_question");
            payload.put("request_id", requestId);
            payload.put("questions", questions);
            payload.put("source", "ask_user_interrupt");
            return payload;
        }

        // Pass 2: plain ask_user (no structured options)
        for (Object interaction : interactions) {
            Object[] parts = extractInteractionParts(interaction);
            String requestId = (String) parts[0];
            Object valueObj = parts[1];
            if (requestId.isEmpty()) {
                continue;
            }
            Map<String, Object> plainQuestion = buildPlainAskUserQuestion(valueObj);
            if (plainQuestion != null) {
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("event_type", "chat.ask_user_question");
                payload.put("request_id", requestId);
                payload.put("questions", List.of(plainQuestion));
                payload.put("source", "ask_user_interrupt");
                return payload;
            }
        }

        // Pass 3: generic permission/confirm extraction
        for (Object interaction : interactions) {
            Object[] parts = extractInteractionParts(interaction);
            String requestId = (String) parts[0];
            Object valueObj = parts[1];
            if (requestId.isEmpty()) {
                continue;
            }
            Map<String, Object> questionData = extractQuestionFromInteraction(interaction);
            if (questionData == null) {
                continue;
            }
            List<Object> fields = readInterruptFields(valueObj);
            String toolName = (String) fields.get(0);
            String message = (String) fields.get(1);
            String source = resolveInterruptSource(toolName, message);

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_type", "chat.ask_user_question");
            payload.put("request_id", requestId);
            payload.put("questions", List.of(questionData));
            payload.put("source", source);

            // Plan-approval enrichment — TODO: code_plan_approval_interrupt_rail is Phase 5.
            //  For now, skip the plan-approval specific branching. The generic path
            //  (question + options) still reaches the frontend.
            String planPath = stringOr(questionData.get("plan_path"));
            String planSlug = stringOr(questionData.get("plan_slug"));
            if (!planPath.isEmpty()) {
                payload.put("plan_path", planPath);
            }
            if (!planSlug.isEmpty()) {
                payload.put("plan_slug", planSlug);
            }
            Map<String, Object> structuredApproval = classifyStructuredApproval(valueObj, questionData);
            if (structuredApproval != null) {
                payload.putAll(structuredApproval);
            }
            return payload;
        }
        return null;
    }

    /**
     * Flatten nested interaction lists.
     *
     * @param stateOutputs the raw state outputs
     * @return a flat list of interaction objects
     */
    private static List<Object> flattenInteractions(List<Object> stateOutputs) {
        List<Object> out = new ArrayList<>();
        for (Object item : stateOutputs) {
            if (item instanceof List) {
                out.addAll(flattenInteractions((List<Object>) item));
            } else {
                out.add(item);
            }
        }
        return out;
    }

    /**
     * Extract {@code (request_id, value)} from an interaction object.
     *
     * @param interaction the interaction
     * @return a two-element array {@code [requestId, valueObj]}
     */
    private static Object[] extractInteractionParts(Object interaction) {
        if (interaction == null) {
            return new Object[]{"", null};
        }
        // Try object path (has id + value attributes)
        Object id = null;
        Object value = null;
        try {
            var idField = interaction.getClass().getDeclaredField("id");
            idField.setAccessible(true);
            id = idField.get(interaction);
            var valueField = interaction.getClass().getDeclaredField("value");
            valueField.setAccessible(true);
            value = valueField.get(interaction);
        } catch (NoSuchFieldException | IllegalAccessException e) {
            // fall through to map path
        }
        if (id == null && interaction instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) interaction;
            Object idVal = m.get("id");
            id = idVal != null ? idVal : "";
            Object valueVal = m.get("value");
            value = valueVal != null ? valueVal : Collections.emptyMap();
        }
        if (id == null) {
            return new Object[]{"", null};
        }
        return new Object[]{id.toString().trim(), value};
    }

    /**
     * Extract a non-empty questions list from an interrupt value object.
     *
     * @param valueObj the value object
     * @return the questions list, or {@code null} if not an ask-user interrupt
     */
    @SuppressWarnings("unchecked")
    private static List<Object> extractQuestionsFromValue(Object valueObj) {
        // 1. Direct questions attribute on value_obj
        Object qs = readValueField(valueObj, "questions", null);
        if (qs instanceof List && !((List<Object>) qs).isEmpty()) {
            return (List<Object>) qs;
        }
        if (valueObj instanceof Map) {
            Object q = ((Map<?, ?>) valueObj).get("questions");
            if (q instanceof List && !((List<Object>) q).isEmpty()) {
                return (List<Object>) q;
            }
        }
        // 2. Questions embedded in tool_args (StructuredAskUserRail path)
        Object toolArgsRaw = readValueField(valueObj, "tool_args", null);
        if (toolArgsRaw != null) {
            Object parsed = toolArgsRaw;
            if (parsed instanceof String) {
                try {
                    parsed = Json.parseMap((String) parsed);
                } catch (Exception e) {
                    parsed = null;
                }
            }
            if (parsed instanceof Map) {
                Object q = ((Map<?, ?>) parsed).get("questions");
                if (q instanceof List && !((List<Object>) q).isEmpty()) {
                    return (List<Object>) q;
                }
            }
        }
        return null;
    }

    /**
     * Build the frontend {@code PendingQuestionItem} list from questions data.
     *
     * <p>Each question with options gets an extra "Other" entry for custom input;
     * questions without options produce an empty options list (free-text mode).
     *
     * @param questionsData the raw questions
     * @return the frontend question list
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> buildMultiQuestions(List<Object> questionsData) {
        List<Map<String, Object>> questions = new ArrayList<>();
        for (Object qObj : questionsData) {
            if (!(qObj instanceof Map)) {
                continue;
            }
            Map<String, Object> q = (Map<String, Object>) qObj;
            Object rawOptions = q.getOrDefault("options", Collections.emptyList());
            List<Object> optionList = rawOptions instanceof List ? (List<Object>) rawOptions : Collections.emptyList();
            List<Map<String, Object>> options = new ArrayList<>();
            if (!optionList.isEmpty()) {
                for (Object opt : optionList) {
                    if (opt instanceof Map) {
                        options.add(normalizeQuestionOption((Map<String, Object>) opt));
                    }
                }
                Map<String, Object> other = new LinkedHashMap<>();
                other.put("label", "Other");
                other.put("description", "Custom input");
                options.add(other);
            }
            Map<String, Object> questionPayload = new LinkedHashMap<>();
            questionPayload.put("question", q.get("question"));
            questionPayload.put("header", stringOr(q.getOrDefault("header", "Question")));
            questionPayload.put("options", options);
            questionPayload.put("multi_select", booleanOr(q.getOrDefault("multi_select", false), false));
            questions.add(questionPayload);
        }
        return questions;
    }

    /**
     * Normalise a single option dict to the frontend shape.
     *
     * @param option the raw option
     * @return the normalised option
     */
    private static Map<String, Object> normalizeQuestionOption(Map<String, Object> option) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("label", stringOr(option.getOrDefault("label", option.getOrDefault("value", ""))).trim());
        normalized.put("description", stringOr(option.getOrDefault("description", "")).trim());
        Object value = option.get("value");
        if (value instanceof String && !((String) value).isEmpty()) {
            normalized.put("value", value);
        }
        Object preview = option.get("preview");
        if (preview instanceof String && !((String) preview).trim().isEmpty()) {
            normalized.put("preview", preview);
        }
        return normalized;
    }

    /**
     * Extract the UI options list from a value object.
     *
     * @param valueObj the value object
     * @return a list of option maps
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> extractUiOptions(Object valueObj) {
        Object options = readValueField(valueObj, "ui_options", null);
        if (options == null && valueObj instanceof Map) {
            options = ((Map<?, ?>) valueObj).get("ui_options");
        }
        if (!(options instanceof List)) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : (List<Object>) options) {
            if (item instanceof Map) {
                result.add((Map<String, Object>) item);
            }
        }
        return result;
    }

    /**
     * Extract the tool name from a value object.
     *
     * @param valueObj the value object
     * @return the tool name, or empty string
     */
    private static String extractToolName(Object valueObj) {
        return stringOr(readValueField(valueObj, "tool_name", ""));
    }

    /**
     * Extract the metadata map from a value object.
     *
     * @param valueObj the value object
     * @return a non-null metadata map
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractInterruptMetadata(Object valueObj) {
        Object metadata = readValueField(valueObj, "metadata", null);
        if (metadata == null && valueObj instanceof Map) {
            metadata = ((Map<?, ?>) valueObj).get("metadata");
        }
        return metadata instanceof Map ? new LinkedHashMap<>((Map<String, Object>) metadata) : new LinkedHashMap<>();
    }

    private static List<Map<String, String>> defaultInterruptOptions() {
        List<Map<String, String>> options = new ArrayList<>();
        Map<String, String> o1 = new LinkedHashMap<>();
        o1.put("label", "本次允许");
        o1.put("description", "仅本次授权执行");
        options.add(o1);
        Map<String, String> o2 = new LinkedHashMap<>();
        o2.put("label", "会话内记住");
        o2.put("description", "本次会话内自动放行同类操作");
        options.add(o2);
        Map<String, String> o3 = new LinkedHashMap<>();
        o3.put("label", "永久记住");
        o3.put("description", "写回磁盘，所有会话均自动放行");
        options.add(o3);
        Map<String, String> o4 = new LinkedHashMap<>();
        o4.put("label", "拒绝");
        o4.put("description", "拒绝执行此工具");
        options.add(o4);
        return options;
    }

    /**
     * Build the options list from ui_options, falling back to defaults.
     *
     * @param valueObj the value object
     * @param source   the interrupt source
     * @param toolName the tool name
     * @param message  the interrupt message
     * @return the options list
     */
    private static List<Map<String, Object>> questionOptionsFromUiOptions(
            Object valueObj, String source, String toolName, String message) {
        List<Map<String, Object>> options = new ArrayList<>();
        for (Map<String, Object> opt : extractUiOptions(valueObj)) {
            Map<String, Object> normalized = normalizeQuestionOption(opt);
            if (!stringOr(normalized.get("label")).isEmpty()) {
                options.add(normalized);
            }
        }
        if (!options.isEmpty()) {
            return options;
        }
        // TODO(Phase 5): plan_approval_interrupt_options() when code_plan_approval_interrupt_rail is translated.
        //  For now, fall back to default options.
        List<Map<String, String>> defaults = defaultInterruptOptions();
        for (Map<String, String> d : defaults) {
            options.add(new LinkedHashMap<>(d));
        }
        return options;
    }

    /**
     * Classify a structured approval payload from interrupt metadata.
     *
     * @param valueObj     the value object
     * @param questionData the question data (unused — kept for signature parity)
     * @return a structured approval map, or {@code null}
     */
    private static Map<String, Object> classifyStructuredApproval(Object valueObj, Map<String, Object> questionData) {
        Map<String, Object> metadata = extractInterruptMetadata(valueObj);
        String source = stringOr(metadata.get("source"));
        String interruptKind = stringOr(metadata.get("interrupt_kind"));
        String toolName = extractToolName(valueObj);

        boolean isEvolutionInterrupt = EVOLUTION_INTERRUPT_METADATA_SOURCES.contains(source)
                || interruptKind.equals(LEGACY_SKILL_EVOLUTION_APPROVAL_SOURCE);
        if (!isEvolutionInterrupt && !SKILL_EVOLUTION_APPROVAL_TOOL_KINDS.containsKey(toolName)) {
            return null;
        }
        String approvalKind = stringOr(metadata.get("approval_kind"));
        if (!approvalKind.equals("evolve") && !approvalKind.equals("simplify")) {
            approvalKind = SKILL_EVOLUTION_APPROVAL_TOOL_KINDS.getOrDefault(toolName, "evolve");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", EVOLUTION_INTERRUPT_SOURCE);
        payload.put("approval_kind", approvalKind);
        String evolutionContext = stringOr(metadata.get("evolution_context"));
        if (evolutionContext.equals("agent") || evolutionContext.equals("team")) {
            payload.put("evolution_context", evolutionContext);
        }
        return payload;
    }

    /**
     * Extract question info from a single interaction payload.
     *
     * @param payload the interaction payload
     * @return a question format map for the frontend, or {@code null}
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> extractQuestionFromInteraction(Object payload) {
        if (payload == null) {
            return null;
        }
        Object valueObj;
        if (hasField(payload, "value")) {
            valueObj = readValueField(payload, "value", null);
        } else if (payload instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) payload;
            Object v = m.get("value");
            valueObj = v != null ? v : payload;
        } else {
            return null;
        }
        List<Object> fields = readInterruptFields(valueObj);
        String toolName = (String) fields.get(0);
        String message = (String) fields.get(1);
        Map<String, Object> toolArgs = (Map<String, Object>) fields.get(2);

        String source = resolveInterruptSource(toolName, message);
        String trimmed = message.trim();
        boolean genericConfirm = trimmed.isEmpty() || trimmed.equals("Please approve or reject?");
        boolean needsMessage = message.isEmpty() || (source.equals("confirm_interrupt") && genericConfirm);
        if (!toolName.isEmpty() && needsMessage) {
            if (source.equals("confirm_interrupt")) {
                // TODO(Phase 5): build_confirm_interrupt_message from code_confirm_interrupt_rail
                message = "工具 `" + toolName + "` 需要授权才能执行";
            } else if (message.isEmpty()) {
                message = "工具 `" + toolName + "` 需要授权才能执行";
            }
        }
        // TODO(Phase 5): plan_approval_interrupt_options() when code_plan_approval_interrupt_rail is translated.
        String header;
        if (source.equals("confirm_interrupt")) {
            header = toolName.isEmpty() ? "操作确认" : "操作确认: " + toolName;
        } else {
            header = toolName.isEmpty() ? "权限审批" : "权限审批: " + toolName;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("question", message);
        result.put("header", header);
        result.put("options", questionOptionsFromUiOptions(valueObj, source, toolName, message));
        result.put("multi_select", false);
        return result;
    }

    // ---------------------------------------------------------------------
    // Reflection helpers
    // ---------------------------------------------------------------------

    private static boolean hasField(Object obj, String fieldName) {
        if (obj == null) {
            return false;
        }
        try {
            obj.getClass().getDeclaredField(fieldName);
            return true;
        } catch (NoSuchFieldException e) {
            return obj instanceof Map && ((Map<?, ?>) obj).containsKey(fieldName);
        }
    }

    private static String stringOr(Object value) {
        return value == null ? "" : value.toString().trim();
    }

    private static String stringOr(Object value, String def) {
        String s = value == null ? "" : value.toString().trim();
        return s.isEmpty() ? def : s;
    }

    private static boolean booleanOr(Object value, boolean def) {
        if (value == null) {
            return def;
        }
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            String s = ((String) value).trim().toLowerCase();
            return s.equals("true") || s.equals("1") || s.equals("yes") || s.equals("on");
        }
        return def;
    }
}
