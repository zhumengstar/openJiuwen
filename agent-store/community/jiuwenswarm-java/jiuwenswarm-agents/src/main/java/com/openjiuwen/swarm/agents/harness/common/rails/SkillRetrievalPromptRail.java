/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.skills.SkillUseRail;

/**
 * Inject lightweight skill-tree retrieval guidance into the system prompt.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/common/rails/skill_retrieval_prompt_rail.py}.
 *
 * <p>Risk 9: {@code jiuwenswarm.symphony.agent} is not yet translated to Java.
 * The two symphony helpers ({@code is_agentic_retrieval_enabled} and
 * {@code render_skill_retrieval_prompt_for_visible_skills}) are stubbed here —
 * the rail renders an empty prompt (and therefore adds no section) until the
 * symphony module is wired.
 */
public class SkillRetrievalPromptRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(SkillRetrievalPromptRail.class);

    private static final Set<String> LEGACY_LIST_SKILL_TOOL_NAMES =
            Collections.unmodifiableSet(new HashSet<>(List.of("list_skill", "list_skills")));

    private static final String SECTION_NAME = "skill_retrieval";
    private static final int SECTION_PRIORITY = 41;
    private static final String SKILLS_SECTION = "skills";

    private final Object manager;
    private final Object visibleSkillNames;
    private Object agent;
    private SystemPromptBuilder systemPromptBuilder;
    private final Map<String, Object> hiddenLegacyAbilities = new LinkedHashMap<>();
    private PromptSection hiddenSkillsSection;

    /**
     * Construct a skill-retrieval prompt rail.
     *
     * @param manager            skill manager (symphony), may be {@code null}
     * @param visibleSkillNames  a set of visible skill names, or a supplier
     *                           returning such a set (or {@code null})
     */
    public SkillRetrievalPromptRail(Object manager, Object visibleSkillNames) {
        this.manager = manager;
        this.visibleSkillNames = visibleSkillNames;
        this.agent = null;
        this.systemPromptBuilder = null;
    }

    @Override
    public int priority() {
        return new SkillUseRail().priority() - 1;
    }

    @Override
    public void init(Object agent) {
        this.agent = agent;
        this.systemPromptBuilder = getSystemPromptBuilder(agent);
    }

    @Override
    public void uninit(Object agent) {
        restoreLegacyListSkill(agent);
        restoreNativeSkillsSection();
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection(SECTION_NAME);
        }
        systemPromptBuilder = null;
        this.agent = null;
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        Object ctxAgent = ctx.getAgent();
        if (ctxAgent != null) {
            this.agent = ctxAgent;
            if (systemPromptBuilder == null) {
                systemPromptBuilder = getSystemPromptBuilder(ctxAgent);
            }
        }

        if (!isAgenticRetrievalEnabled()) {
            disableAgenticPrompt(ctx);
            return;
        }

        if (systemPromptBuilder == null) {
            return;
        }

        String language = getBuilderLanguage();
        String content;
        try {
            content = renderSkillRetrievalPromptForVisibleSkills(
                    manager, language, resolveVisibleSkillNames());
        } catch (Exception exc) {
            LOG.warn("[SkillRetrievalPromptRail] render failed: {}", exc.getMessage());
            content = "";
        }

        if (content == null || content.isBlank()) {
            systemPromptBuilder.removeSection(SECTION_NAME);
            restoreNativeSkillsSection();
            return;
        }

        hideLegacyListSkill();
        filterLegacyListSkillFromModelInputs(ctx);
        hideNativeSkillsSection();
        Map<String, String> contentMap = new LinkedHashMap<>();
        contentMap.put(language, content);
        systemPromptBuilder.addSection(new PromptSection(SECTION_NAME, contentMap, SECTION_PRIORITY));
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        restoreLegacyListSkill(ctx.getAgent());
        restoreNativeSkillsSection();
    }

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        restoreLegacyListSkill(ctx.getAgent());
        restoreNativeSkillsSection();
    }

    private void disableAgenticPrompt(AgentCallbackContext ctx) {
        restoreLegacyListSkill(ctx.getAgent());
        restoreNativeSkillsSection();
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection(SECTION_NAME);
        }
    }

    @SuppressWarnings("unchecked")
    private Set<String> resolveVisibleSkillNames() {
        if (visibleSkillNames instanceof Supplier<?>) {
            Object result = ((Supplier<?>) visibleSkillNames).get();
            if (result instanceof Set<?>) {
                return (Set<String>) result;
            }
            return null;
        }
        if (visibleSkillNames instanceof Set<?>) {
            return (Set<String>) visibleSkillNames;
        }
        return null;
    }

    private void hideLegacyListSkill() {
        Object abilityManager = getField(agent, "abilityManager");
        if (abilityManager == null) {
            return;
        }
        for (String name : LEGACY_LIST_SKILL_TOOL_NAMES) {
            if (hiddenLegacyAbilities.containsKey(name)) {
                continue;
            }
            Object card = invokeMethod(abilityManager, "get", new Class[]{String.class}, name);
            if (card == null) {
                continue;
            }
            Object removed = invokeMethod(abilityManager, "remove", new Class[]{String.class}, name);
            if (removed != null) {
                hiddenLegacyAbilities.put(name, removed);
            }
        }
    }

    private void restoreLegacyListSkill(Object agentParam) {
        if (agentParam != null) {
            this.agent = agentParam;
        }
        Object abilityManager = getField(this.agent, "abilityManager");
        if (abilityManager == null || hiddenLegacyAbilities.isEmpty()) {
            return;
        }
        List<String> names = new ArrayList<>(hiddenLegacyAbilities.keySet());
        for (String name : names) {
            Object existing = invokeMethod(abilityManager, "get", new Class[]{String.class}, name);
            if (existing == null) {
                Object card = hiddenLegacyAbilities.get(name);
                invokeMethod(abilityManager, "add", new Class[]{Object.class}, card);
            }
            hiddenLegacyAbilities.remove(name);
        }
    }

    private void hideNativeSkillsSection() {
        if (systemPromptBuilder == null) {
            return;
        }
        if (hiddenSkillsSection == null) {
            hiddenSkillsSection = systemPromptBuilder.getSection(SKILLS_SECTION).orElse(null);
        }
        systemPromptBuilder.removeSection(SKILLS_SECTION);
    }

    private void restoreNativeSkillsSection() {
        if (systemPromptBuilder == null || hiddenSkillsSection == null) {
            return;
        }
        if (!systemPromptBuilder.hasSection(SKILLS_SECTION)) {
            systemPromptBuilder.addSection(hiddenSkillsSection);
        }
        hiddenSkillsSection = null;
    }

    private static void filterLegacyListSkillFromModelInputs(AgentCallbackContext ctx) {
        EventInputsAccessor accessor = EventInputsAccessor.from(ctx.getInputs());
        List<Object> tools = accessor.getTools();
        if (tools == null || tools.isEmpty()) {
            return;
        }
        List<Object> filtered = new ArrayList<>();
        for (Object tool : tools) {
            String name = modelToolName(tool);
            if (!LEGACY_LIST_SKILL_TOOL_NAMES.contains(name)) {
                filtered.add(tool);
            }
        }
        if (filtered.size() != tools.size()) {
            accessor.setTools(filtered);
        }
    }

    private static String modelToolName(Object tool) {
        if (tool instanceof Map<?, ?> m) {
            Object function = m.get("function");
            if (function instanceof Map<?, ?> fm) {
                Object nm = fm.get("name");
                return nm != null ? String.valueOf(nm) : "";
            }
            Object nm = m.get("name");
            return nm != null ? String.valueOf(nm) : "";
        }
        if (tool instanceof ToolCard tc) {
            return tc.getName() != null ? tc.getName() : "";
        }
        Object name = getField(tool, "name");
        return name != null ? String.valueOf(name) : "";
    }

    private String getBuilderLanguage() {
        if (systemPromptBuilder != null) {
            String lang = systemPromptBuilder.getLanguage();
            if (lang != null && !lang.isBlank()) {
                return lang;
            }
        }
        return SystemPromptBuilder.DEFAULT_LANGUAGE;
    }

    private static SystemPromptBuilder getSystemPromptBuilder(Object agent) {
        return (SystemPromptBuilder) getField(agent, "systemPromptBuilder");
    }

    // ---------- symphony stubs (Risk 9) ----------

    /**
     * Stub for {@code jiuwenswarm.symphony.agent.is_agentic_retrieval_enabled}.
     *
     * <p>Risk 9: the symphony module is not yet translated, so agentic retrieval
     * is treated as disabled. The rail therefore renders an empty prompt.
     */
    private static boolean isAgenticRetrievalEnabled() {
        LOG.debug("[SkillRetrievalPromptRail] is_agentic_retrieval_enabled stubbed: returning false");
        return false;
    }

    /**
     * Stub for {@code jiuwenswarm.symphony.agent.render_skill_retrieval_prompt_for_visible_skills}.
     *
     * <p>Risk 9: returns an empty string until the symphony module is wired.
     */
    @SuppressWarnings("unused")
    private static String renderSkillRetrievalPromptForVisibleSkills(
            Object manager, String language, Set<String> visibleSkillNames) {
        LOG.debug("[SkillRetrievalPromptRail] render_skill_retrieval_prompt_for_visible_skills stubbed");
        return "";
    }

    // ---------- reflection helpers ----------

    private static Object getField(Object target, String fieldName) {
        if (target == null) {
            return null;
        }
        try {
            java.lang.reflect.Field f = findField(target.getClass(), fieldName);
            if (f == null) {
                return null;
            }
            f.setAccessible(true);
            return f.get(target);
        } catch (Exception e) {
            return null;
        }
    }

    private static java.lang.reflect.Field findField(Class<?> clazz, String fieldName) {
        Class<?> current = clazz;
        while (current != null && current != Object.class) {
            try {
                return current.getDeclaredField(fieldName);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            }
        }
        return null;
    }

    private static Object invokeMethod(
            Object target, String methodName, Class<?>[] paramTypes, Object... args) {
        if (target == null) {
            return null;
        }
        try {
            java.lang.reflect.Method m = target.getClass().getMethod(methodName, paramTypes);
            return m.invoke(target, args);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Helper that abstracts reading/writing the {@code tools} field on the
     * callback context's event inputs. The concrete {@code EventInputs}
     * implementation is not part of the public API, so we use reflection to
     * read and replace the tools list.
     */
    private static final class EventInputsAccessor {
        private final Object inputs;

        private EventInputsAccessor(Object inputs) {
            this.inputs = inputs;
        }

        static EventInputsAccessor from(Object inputs) {
            return new EventInputsAccessor(inputs);
        }

        @SuppressWarnings("unchecked")
        List<Object> getTools() {
            if (inputs == null) {
                return null;
            }
            Object tools = getField(inputs, "tools");
            if (tools instanceof List<?>) {
                return (List<Object>) tools;
            }
            return null;
        }

        void setTools(List<Object> tools) {
            if (inputs == null) {
                return;
            }
            try {
                java.lang.reflect.Field f = findField(inputs.getClass(), "tools");
                if (f != null) {
                    f.setAccessible(true);
                    f.set(inputs, tools);
                }
            } catch (Exception e) {
                LOG.warn("[SkillRetrievalPromptRail] failed to set tools on inputs: {}", e.getMessage());
            }
        }
    }
}
