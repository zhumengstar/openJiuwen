/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.symphony;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.AbilityExecutionError;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Manage Symphony guidance, candidate injection, and viewed Skills.
 *
 * <p>Translates {@code jiuwenswarm/agents/harness/common/rails/symphony/orchestration_rail.py}.
 *
 * <p>Responsibilities:
 * <ol>
 *   <li>{@code beforeModelCall}: remove graph-building tools after a timeout and
 *   sync the Symphony orchestration guidance prompt section.
 *   <li>{@code beforeToolCall}: inject shortlisted candidate skill ids into the
 *   {@code symphony_compose_graph} tool call.
 *   <li>{@code afterToolCall}: terminate structured graph-build timeouts and
 *   remember successfully viewed Skills.
 *   <li>{@code onToolException}: turn the outer AbilityManager timeout into the
 *   same terminal result.
 * </ol>
 *
 * <p>{@link SystemPromptBuilder} is resolved from the agent via reflection, the
 * same way the sibling rails ({@code AvatarPromptRail}, {@code ProjectMemoryRail})
 * do it. The Python {@code load_symphony_config} lives in the not-yet-translated
 * {@code jiuwenswarm.symphony.config} module, so orchestration-enablement is
 * stubbed (it logs a warning and returns {@code false}) until that module exists.
 *
 * @since 0.2.5
 */
public class SymphonyOrchestrationRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(SymphonyOrchestrationRail.class);

    /** Rail priority — mirrors the Python {@code priority = 98}. */
    private static final int PRIORITY = 98;

    static final String SECTION_NAME = "symphony_orchestration";
    static final int SECTION_PRIORITY = 42;
    static final String COMPOSE_TOOL_NAME = "symphony_compose_graph";

    private static final String SHORTLIST_EXTRA_KEY = "symphony_candidate_skill_ids";
    private static final String GRAPH_BUILD_TIMEOUT_EXTRA_KEY = "symphony_graph_build_timeout";

    private static final Set<String> GRAPH_TOOL_NAMES = Set.of(
            "symphony_compose_graph",
            "symphony_refresh_graph");

    private static final Pattern ABILITY_MANAGER_TIMEOUT_PATTERN = Pattern.compile(
            "Tool '([^']+)' timed out after ([0-9]+(?:\\.[0-9]+)?)s");

    private static final Map<String, String> MANUAL_GRAPH_BUILD_CONTENT = Map.of(
            "cn",
            "技能较多时，技能图谱构建时间可能较长，本次会话内构建已超时。请前往「我的技能」>「技能图谱」，"
                    + "点击「增量构建」并等待构建完成；完成后请重新发送任务。为避免再次超时，本轮不会重复调用图谱构建。",
            "en",
            "With many skills, building the Skill Graph can take a while and timed out in this session. "
                    + "Go to My Skills > Skill Graph, click Incremental Build, and wait for it to finish; "
                    + "then resend your task. To avoid another timeout, this round will not call the "
                    + "graph-building tools again.");

    /** Either a config base map, a supplier of one, or {@code null}. */
    private final Object configBaseProvider;
    private SystemPromptBuilder systemPromptBuilder;

    /**
     * Create an orchestration rail.
     *
     * @param configBaseProvider either a {@code Map<String,Object>} config base,
     *                            a {@code Supplier<Map<String,Object>>} returning
     *                            one (or {@code null}), or {@code null}
     */
    public SymphonyOrchestrationRail(Object configBaseProvider) {
        this.configBaseProvider = configBaseProvider;
    }

    /** Create an orchestration rail with no config base. */
    public SymphonyOrchestrationRail() {
        this(null);
    }

    // ── Lifecycle ───────────────────────────────────────────────────────

    @Override
    public int priority() {
        return PRIORITY;
    }

    /** Grab a reference to the agent's {@code systemPromptBuilder} via reflection. */
    @Override
    public void init(Object agent) {
        this.systemPromptBuilder = resolveBuilder(agent);
    }

    /** Remove the injected section and release the builder reference. */
    @Override
    public void uninit(Object agent) {
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection(SECTION_NAME);
        }
        systemPromptBuilder = null;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        removeGraphToolsAfterTimeout(ctx);
        syncOrchestrationGuidance(ctx);
    }

    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        injectShortlistedCandidates(ctx);
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        terminateStructuredGraphBuildTimeout(ctx);
        rememberSuccessfulSkillView(ctx);
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        // Turn the outer AbilityManager timeout into the same terminal result.
        if (!isGraphToolCall(ctx) || !isOuterGraphTimeout(ctx)) {
            return;
        }
        terminateGraphBuildTimeout(ctx, outerTimeoutPayload(ctx));
    }

    // ── Orchestration guidance prompt ────────────────────────────────────

    private void syncOrchestrationGuidance(AgentCallbackContext ctx) {
        SystemPromptBuilder builder = systemPromptBuilder;
        if (builder == null) {
            return;
        }
        if (!hasComposeTool(ctx) || !orchestrationEnabled()) {
            builder.removeSection(SECTION_NAME);
            return;
        }

        String language = builder.getLanguage() != null ? builder.getLanguage() : "cn";
        if (language == null || language.isEmpty()) {
            language = "cn";
        }
        builder.addSection(new PromptSection(
                SECTION_NAME,
                Map.of(language, buildOrchestrationGuidance()),
                SECTION_PRIORITY));
    }

    // ── Candidate injection ──────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void injectShortlistedCandidates(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs)) {
            return;
        }
        if (!COMPOSE_TOOL_NAME.equals(toolName(inputs))) {
            return;
        }

        Map<String, Object> args = toolArgs(inputs);
        if (args.containsKey("candidate_skill_ids")) {
            return;
        }
        List<String> shortlisted = shortlistedSkillIds(ctx);
        if (shortlisted.isEmpty()) {
            return;
        }

        args.put("candidate_skill_ids", shortlisted);
        inputs.setToolArgs(args);
        ToolCall toolCall = (ToolCall) inputs.getToolCall();
        if (toolCall != null) {
            // ToolCall.getArguments() is a JSON string in Java agent-core; keep
            // it in sync with the parsed args the same way the Python original
            // assigns tool_call.arguments = args.
            try {
                toolCall.setArguments(Json.stringify(args));
            } catch (Exception e) {
                LOG.debug("[SymphonyOrchestrationRail] failed to sync tool_call arguments: {}", e.toString());
            }
        }
    }

    // ── Graph-build timeout handling ─────────────────────────────────────

    private void terminateStructuredGraphBuildTimeout(AgentCallbackContext ctx) {
        if (!isGraphToolCall(ctx)) {
            return;
        }
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs)) {
            return;
        }
        Object result = inputs.getToolResult();
        if (!(result instanceof Map<?, ?> rawMap)) {
            return;
        }
        if (!"graph_build_timeout".equals(rawMap.get("reason"))) {
            return;
        }
        Object directDisplay = rawMap.get("direct_display");
        Object followupAction = rawMap.get("followup_action");
        if (Boolean.TRUE.equals(directDisplay)
                && "manual_graph_build".equals(followupAction)) {
            return;
        }
        Map<String, Object> resultCopy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : rawMap.entrySet()) {
            resultCopy.put(String.valueOf(e.getKey()), e.getValue());
        }
        terminateGraphBuildTimeout(ctx, resultCopy);
    }

    @SuppressWarnings("unchecked")
    private void terminateGraphBuildTimeout(AgentCallbackContext ctx, Map<String, Object> result) {
        Map<String, Object> payload = new LinkedHashMap<>(result);
        payload.put("success", false);
        payload.put("reason", "graph_build_timeout");
        payload.put("timed_out", true);
        payload.put("retryable", false);
        payload.put("direct_display", true);
        payload.put("continue_after_display", false);
        payload.put("followup_action", "manual_graph_build");
        payload.put("content", manualGraphBuildContent());

        Object inputsObj = ctx.getInputs();
        if (inputsObj instanceof ToolCallInputs inputs) {
            inputs.setToolResult(payload);
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(GRAPH_BUILD_TIMEOUT_EXTRA_KEY, true);
        }
        // Python: ctx.request_force_finish({"output": payload["content"], "result_type": "answer"})
        Map<String, Object> finishPayload = new LinkedHashMap<>();
        finishPayload.put("output", payload.get("content"));
        finishPayload.put("result_type", "answer");
        ctx.requestForceFinish(finishPayload);
    }

    @SuppressWarnings("unchecked")
    private void removeGraphToolsAfterTimeout(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null || !Boolean.TRUE.equals(extra.get(GRAPH_BUILD_TIMEOUT_EXTRA_KEY))) {
            return;
        }
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ModelCallInputs inputs)) {
            return;
        }
        if (inputs.getTools() == null) {
            return;
        }
        List<ToolInfo> filtered = new ArrayList<>();
        for (Object toolObj : inputs.getTools()) {
            if (toolObj instanceof ToolInfo tool && !GRAPH_TOOL_NAMES.contains(modelToolName(tool))) {
                filtered.add(tool);
            }
        }
        inputs.setTools(new ArrayList<>(filtered));
    }

    private String manualGraphBuildContent() {
        String language = systemPromptBuilder != null ? systemPromptBuilder.getLanguage() : null;
        if (language == null || language.isEmpty()) {
            language = "cn";
        }
        return "en".equals(language)
                ? MANUAL_GRAPH_BUILD_CONTENT.get("en")
                : MANUAL_GRAPH_BUILD_CONTENT.get("cn");
    }

    static boolean isGraphToolCall(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        return inputsObj instanceof ToolCallInputs inputs
                && GRAPH_TOOL_NAMES.contains(toolName(inputs));
    }

    @SuppressWarnings("unchecked")
    boolean isOuterGraphTimeout(AgentCallbackContext ctx) {
        Exception exception = ctx.getException();
        if (!(exception instanceof AbilityExecutionError abilityError)) {
            return false;
        }
        Throwable cause = abilityError.getCause();
        if (!(cause instanceof TimeoutException)) {
            return false;
        }
        Matcher matcher = ABILITY_MANAGER_TIMEOUT_PATTERN.matcher(exceptionMessage(abilityError));
        if (!matcher.matches()) {
            return false;
        }
        String timedOutTool = matcher.group(1);
        Object inputsObj = ctx.getInputs();
        return inputsObj instanceof ToolCallInputs inputs && timedOutTool.equals(toolName(inputs));
    }

    private static String exceptionMessage(AbilityExecutionError exception) {
        Object toolMessage = exception.getToolMessage();
        Object content = null;
        if (toolMessage != null) {
            try {
                var method = toolMessage.getClass().getMethod("getContent");
                content = method.invoke(toolMessage);
            } catch (Exception e) {
                content = null;
            }
        }
        return content instanceof String s ? s.strip() : "";
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> outerTimeoutPayload(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        String toolName = inputsObj instanceof ToolCallInputs inputs ? toolName(inputs) : "";
        String operation = COMPOSE_TOOL_NAME.equals(toolName) ? "plan" : "refresh_graph";
        AbilityExecutionError exception = (AbilityExecutionError) ctx.getException();
        String message = exceptionMessage(exception);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", false);
        payload.put("reason", "graph_build_timeout");
        payload.put("timed_out", true);
        payload.put("retryable", false);
        payload.put("operation", operation);
        payload.put("detail", message);

        Matcher matcher = ABILITY_MANAGER_TIMEOUT_PATTERN.matcher(message);
        if (matcher.matches()) {
            payload.put("timeout_s", Double.parseDouble(matcher.group(2)));
        }
        return payload;
    }

    // ── Remember viewed skills ───────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private void rememberSuccessfulSkillView(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        if (!(inputsObj instanceof ToolCallInputs inputs)) {
            return;
        }
        if (!isSkillTool(toolName(inputs))) {
            return;
        }
        if (ctx.getException() != null) {
            return;
        }
        if (toolResultFailed(inputs.getToolResult())) {
            return;
        }

        Map<String, Object> args = toolArgs(inputs);
        Object skillNameRaw = args.get("skill_name");
        if (skillNameRaw == null) {
            skillNameRaw = args.get("skillName");
        }
        String skillName = skillNameRaw == null ? "" : String.valueOf(skillNameRaw).strip();
        if (skillName.isEmpty()) {
            return;
        }
        List<String> shortlisted = shortlistedSkillIds(ctx);
        if (!shortlisted.contains(skillName)) {
            shortlisted.add(skillName);
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put(SHORTLIST_EXTRA_KEY, shortlisted);
        }
    }

    // ── Orchestration enabled (stubbed until symphony config is translated) ──

    /**
     * Determine whether Symphony orchestration is enabled.
     *
     * <p>The Python original calls {@code load_symphony_config} from
     * {@code jiuwenswarm.symphony.config}, which is not translated yet. This is
     * a stub that logs a warning and returns {@code false}; once the config
     * module is translated, replace the body with the real lookup.
     *
     * @return {@code true} if orchestration is enabled (always {@code false} for now)
     */
    private boolean orchestrationEnabled() {
        // TODO(symphony-java): translate jiuwenswarm.symphony.config and wire
        // loadSymphonyConfig(resolveConfigBase()).enabled here. Until then,
        // disable orchestration so the guidance section is never injected.
        Object configBase = resolveConfigBase();
        LOG.warn("[SymphonyOrchestrationRail] load_symphony_config not yet translated "
                + "(configBase={}); orchestration disabled", configBase);
        return false;
    }

    // ── Prompt text (verbatim from Python) ───────────────────────────────

    private static String buildOrchestrationGuidance() {
        return """
## Skill Orchestration Contract

Before executing Skills or answering, you MUST call `symphony_compose_graph`
with the original user task as `query` when ANY of these conditions is true:

1. The user explicitly requests using, selecting, combining, or orchestrating
   Skills, including requests that mention skill(s) or 技能.
2. The task requires two or more specialized capabilities or an ordered
   toolchain.
3. You have identified, inspected, selected, invoked, or recommended any
   installed Skill for the task.

Calling `skill_branch_explore` creates a mandatory orchestration follow-up. After
calling it, select only the few Skills relevant to the original user task and
call `symphony_compose_graph` before executing any Skill or returning a final
answer. Pass the selected Skills' exact identifiers or names as
`candidate_skill_ids`; never pass every Skill returned by exploration. If no
candidate can be selected confidently, still call `symphony_compose_graph`
with the original query and omit `candidate_skill_ids`.

Do not choose the execution chain yourself; the orchestration tool determines
Skill ordering and graph composition. After it returns, present its returned
`content` directly to the user. If the orchestration tool reports missing
inputs, ask for those inputs.

If the orchestration tool reports no suitable candidates, a missing capability,
or caveats that point to a Skill gap, use `search_skill` to discover external
Skills. When installing a discovered Skill is appropriate, call
`install_skill`; after a successful install, call `symphony_refresh_graph` and
then call `symphony_compose_graph` again with the original user task.

If either graph tool returns `graph_build_timeout` or `manual_graph_build`, do
not call `symphony_compose_graph` or `symphony_refresh_graph` again in the
current round. Tell the user to build the graph manually instead.

Skip skill orchestration only when none of the three trigger conditions is true
and `skill_branch_explore` was not called in the current round.
""";
    }

    // ── Tool-input helpers ────────────────────────────────────────────────

    private static String toolName(ToolCallInputs inputs) {
        String name = inputs.getToolName();
        if (name == null || name.isEmpty()) {
            ToolCall toolCall = (ToolCall) inputs.getToolCall();
            if (toolCall != null) {
                name = toolCall.getName();
            }
        }
        return name == null ? "" : name.strip();
    }

    private static boolean isSkillTool(String name) {
        return name == null ? false : name.strip().toLowerCase().equals("skill_tool");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> toolArgs(ToolCallInputs inputs) {
        Object toolArgs = inputs.getToolArgs();
        if (toolArgs instanceof Map<?, ?> m) {
            return new LinkedHashMap<>((Map<String, Object>) m);
        }
        if (toolArgs instanceof String s && !s.isBlank()) {
            try {
                return Json.parseMap(s);
            } catch (Exception e) {
                LOG.debug("[SymphonyOrchestrationRail] failed to parse tool_args JSON: {}", e.toString());
            }
        }
        ToolCall toolCall = (ToolCall) inputs.getToolCall();
        if (toolCall != null) {
            String rawArguments = toolCall.getArguments();
            if (rawArguments != null && !rawArguments.isBlank()) {
                try {
                    return Json.parseMap(rawArguments);
                } catch (Exception e) {
                    LOG.debug("[SymphonyOrchestrationRail] failed to parse tool_call.arguments: {}",
                            e.toString());
                }
            }
        }
        return new LinkedHashMap<>();
    }

    private static boolean toolResultFailed(Object result) {
        if (!(result instanceof Map<?, ?> m)) {
            return false;
        }
        if (Boolean.FALSE.equals(m.get("success"))) {
            return true;
        }
        Object status = m.get("status");
        String statusStr = status == null ? "" : String.valueOf(status).strip().toLowerCase();
        return "error".equals(statusStr);
    }

    @SuppressWarnings("unchecked")
    private static List<String> shortlistedSkillIds(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra == null) {
            return new ArrayList<>();
        }
        Object values = extra.get(SHORTLIST_EXTRA_KEY);
        if (!(values instanceof List<?> list)) {
            return new ArrayList<>();
        }
        List<String> result = new ArrayList<>();
        for (Object value : list) {
            String s = value == null ? "" : String.valueOf(value).strip();
            if (!s.isEmpty()) {
                result.add(s);
            }
        }
        return result;
    }

    private boolean hasComposeTool(AgentCallbackContext ctx) {
        Object inputsObj = ctx.getInputs();
        List<?> tools = null;
        if (inputsObj instanceof ModelCallInputs inputs) {
            tools = inputs.getTools();
        }
        if (tools == null || tools.isEmpty()) {
            return false;
        }
        for (Object tool : tools) {
            if (COMPOSE_TOOL_NAME.equals(modelToolName(tool))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Extract the model-tool name from a tool descriptor.
     *
     * <p>The Python original handles dicts with a {@code function.name} /
     * {@code name} / {@code card.name} shape. In Java agent-core a model tool is
     * a {@link ToolInfo} with a direct {@code getName()}; the dict/POJO fallbacks
     * are kept for parity with any plain-map tool descriptors.
     */
    @SuppressWarnings("unchecked")
    private static String modelToolName(Object tool) {
        if (tool == null) {
            return "";
        }
        if (tool instanceof ToolInfo toolInfo) {
            return toolInfo.getName() == null ? "" : toolInfo.getName();
        }
        if (tool instanceof Map<?, ?> map) {
            Object function = map.get("function");
            if (function instanceof Map<?, ?> funcMap) {
                Object name = funcMap.get("name");
                return name == null ? "" : String.valueOf(name);
            }
            Object name = map.get("name");
            return name == null ? "" : String.valueOf(name);
        }
        // Reflection fallbacks for POJOs that mirror the OpenAI tool shape.
        Object function = getAttribute(tool, "function");
        if (function instanceof Map<?, ?> funcMap) {
            Object name = funcMap.get("name");
            if (name != null) {
                return String.valueOf(name);
            }
        }
        Object functionName = getAttribute(function, "name");
        if (functionName != null) {
            return String.valueOf(functionName);
        }
        Object name = getAttribute(tool, "name");
        if (name != null) {
            return String.valueOf(name);
        }
        Object card = getAttribute(tool, "card");
        Object cardName = getAttribute(card, "name");
        return cardName == null ? "" : String.valueOf(cardName);
    }

    // ── Config base resolution ───────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Object resolveConfigBase() {
        if (configBaseProvider instanceof Supplier<?>) {
            Object result = ((Supplier<?>) configBaseProvider).get();
            return result;
        }
        if (configBaseProvider instanceof Function<?, ?>) {
            // A Function without an input isn't a valid config-base provider in
            // the Python contract (which expects a callable taking no args);
            // treat it as null to be safe.
            return null;
        }
        return configBaseProvider;
    }

    // ── Reflection helpers ───────────────────────────────────────────────

    private static SystemPromptBuilder resolveBuilder(Object agent) {
        if (agent == null) {
            return null;
        }
        Object value = getAttribute(agent, "systemPromptBuilder");
        return value instanceof SystemPromptBuilder spb ? spb : null;
    }

    private static Object getAttribute(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (NoSuchFieldException e) {
            return null;
        } catch (IllegalAccessException e) {
            return null;
        }
    }
}
