/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Resolves the effective Team mode with the Python 0.2.5 derivation rules. */
public final class TeamModeResolver {
    private static final Set<String> SUPPORTED_MODES = Set.of("default", "hybrid", "predefined");
    private static final Set<String> AVATAR_ROLES = Set.of("human_agent", "bridge_agent");

    private TeamModeResolver() {
    }

    /**
     * Resolve an explicit mode or derive one from the predefined roster.
     *
     * <p>An ordinary predefined AI member derives {@code hybrid}; a missing roster,
     * or a roster containing only human/bridge avatars, derives {@code default}.
     * Only an explicit {@code team_mode: predefined} locks the roster.
     *
     * @param teamTemplate raw or normalized Team template
     * @return {@code default}, {@code hybrid}, or {@code predefined}
     */
    public static String resolve(Map<String, Object> teamTemplate) {
        Map<String, Object> template = teamTemplate == null ? Map.of() : teamTemplate;
        String explicit = normalized(template.get("team_mode"));
        if (!explicit.isEmpty()) {
            if (!SUPPORTED_MODES.contains(explicit)) {
                throw new IllegalArgumentException("unsupported team_mode");
            }
            return explicit;
        }
        Object predefined = template.get("predefined_members");
        if (predefined instanceof Iterable<?> members) {
            for (Object value : members) {
                if (value instanceof Map<?, ?> member && !AVATAR_ROLES.contains(memberRole(member))) {
                    return "hybrid";
                }
            }
        }
        return "default";
    }

    private static String memberRole(Map<?, ?> member) {
        Object role = member.get("role_type");
        if (role == null || String.valueOf(role).isBlank()) {
            role = member.get("role");
        }
        String normalized = normalized(role);
        return normalized.isEmpty() ? "teammate" : normalized;
    }

    private static String normalized(Object value) {
        return value == null ? "" : String.valueOf(value).strip().toLowerCase(Locale.ROOT);
    }
}
