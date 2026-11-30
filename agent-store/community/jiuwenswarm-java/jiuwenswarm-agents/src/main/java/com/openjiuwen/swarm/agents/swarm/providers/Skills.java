/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Member-skill visibility and toolkit provider for swarm team assembly.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/providers/skills.py}.
 *
 * <p>Skills live in exactly one physical library ({@code get_agent_skills_dir()}).
 * Which Skill a member may see is metadata — a {@code skills-visibility.json}
 * document at the member workspace root — not a materialized per-member
 * {@code skills/} directory of symlinks.
 *
 * <p>Risk 9: the Python module uses openjiuwen's {@code @harness_element}
 * decorator and manifest catalog APIs which do NOT exist in agent-core-java
 * yet. Provider name constants are preserved; factory functions are stubbed.
 */
public final class Skills {

    private static final Logger log = LoggerFactory.getLogger(Skills.class);

    private Skills() {
    }

    /** Provider name registered for the member-skill toolkit rail. */
    public static final String MEMBER_SKILL_TOOLKIT = "swarm.member_skill_toolkit";

    /**
     * Build the live Skill visibility provider for the member in the context.
     *
     * <p>Risk 9: stubbed — FileSkillVisibilityProvider + build_skill_visibility_provider
     * not yet available in agent-core-java.
     *
     * @param ctx the per-member build context
     * @return a provider, or null when stubbed
     */
    public static Object buildMemberSkillVisibilityProvider(Object ctx) {
        // TODO Risk 9: FileSkillVisibilityProvider + build_skill_visibility_provider not available
        log.warn("[swarm.skills] buildMemberSkillVisibilityProvider stubbed (risk 9)");
        return null;
    }

    /**
     * Resolve the member's (enabled, disabled) Skill name sets once.
     *
     * <p>Snapshot form of {@link #buildMemberSkillVisibilityProvider}, for callers
     * that can only accept plain name sets. An empty enabled set means "inherit
     * the whole library", never "deny everything"; disabled always wins over
     * enabled.
     *
     * @param ctx the per-member build context
     * @return two-element array [enabledSet, disabledSet]
     */
    public static Set<String>[] composeMemberSkillVisibility(Object ctx) {
        // TODO Risk 9: visibility provider not available — return empty sets
        Set<String> enabled = new HashSet<>();
        Set<String> disabled = new HashSet<>();
        // Try to load global disabled skills
        Set<String> globalDisabled = loadGlobalDisabledSkills();
        disabled.addAll(globalDisabled);
        @SuppressWarnings("unchecked")
        Set<String>[] result = new Set[]{enabled, disabled};
        return result;
    }

    /**
     * Return the process-wide execution-disabled Skill names.
     *
     * <p>Risk 9: load_execution_disabled_skills from server module not yet wired.
     *
     * @return set of disabled skill names (empty when not available)
     */
    public static Set<String> loadGlobalDisabledSkills() {
        // TODO Risk 9: jiuwenswarm.server.runtime.skill.load_execution_disabled_skills
        log.warn("[swarm.skills] loadGlobalDisabledSkills stubbed (risk 9) — returning empty set");
        return new HashSet<>();
    }

    /**
     * Build a member-scoped skill toolkit rail for the current member.
     *
     * <p>Risk 9: stubbed — SkillManager + MemberSkillToolkitRail assembly not yet available
     * via manifest in agent-core-java.
     *
     * @param params provider params
     * @param ctx    the active build context
     * @return a MemberSkillToolkitRail instance, or null when stubbed
     */
    public static Object buildMemberSkillToolkit(Map<String, Object> params, Object ctx) {
        // TODO Risk 9: SkillManager + MemberSkillToolkitRail not available via manifest
        log.warn("[swarm.skills] buildMemberSkillToolkit stubbed (risk 9): {}", MEMBER_SKILL_TOOLKIT);
        return null;
    }
}
