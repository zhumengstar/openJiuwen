/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.team.rails;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.swarm.agents.harness.team.TeamPromptMessageSupport;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Inject team permission policy into member prompts.
 *
 * <p>Only mounted on the leader when {@code enable_permissions} is true. The
 * section describes the base permission configuration so the leader can make
 * informed narrowing decisions when calling {@code spawn_teammate}.
 *
 * <p>Translation of {@code jiuwenswarm/agents/harness/team/rails/team_permission_policy_rail.py}.
 *
 * <p>The Java runtime writes the named section directly to the current
 * {@code ModelCallInputs}. This preserves request isolation when multiple Team
 * members share one pooled DeepAgent.
 */
public class TeamPermissionPolicyRail extends DeepAgentRail {

    public static final String SECTION_NAME = "team_permission_policy";
    public static final int SECTION_PRIORITY = 39;

    private final Map<String, Object> permissionsConfig;
    private final String language;

    /**
     * Create a team permission policy rail.
     *
     * @param permissionsConfig the base permission configuration
     * @param language          prompt language ("cn" or "en")
     */
    public TeamPermissionPolicyRail(Map<String, Object> permissionsConfig, String language) {
        this.permissionsConfig = permissionsConfig == null
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(permissionsConfig));
        this.language = language != null ? language : "cn";
        setPriority(5);
    }

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        TeamPromptMessageSupport.replaceSystemSection(ctx, SECTION_NAME, buildContent());
    }

    /** Build the non-secret permission summary presented to a Team leader. */
    public String buildContent() {
        String heading = "en".equals(language) ? "# Teammate Permission Rules\n\n"
                : "# Teammate 权限规则\n\n";
        List<String> lines = new ArrayList<>();
        permissionsConfig.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            String name = entry.getKey();
            if (!isSensitive(name)) {
                lines.add("- " + name + ": " + render(entry.getValue()));
            }
        });
        if (lines.isEmpty()) {
            lines.add("- No capability is delegated unless the runtime explicitly grants it.");
        }
        return heading + String.join("\n", lines)
                + "\n- Teammate permissions may only narrow the parent scope; they can never widen it.";
    }

    private static String render(Object value) {
        if (value instanceof Collection<?> values) {
            return values.stream().map(String::valueOf).sorted().map(item -> "`" + sanitize(item) + "`")
                    .reduce((left, right) -> left + ", " + right).orElse("none");
        }
        if (value instanceof Boolean || value instanceof Number) {
            return String.valueOf(value);
        }
        return value == null || String.valueOf(value).isBlank() ? "none" : "configured";
    }

    private static String sanitize(String value) {
        return value.replace("`", "").replace('\n', ' ').replace('\r', ' ');
    }

    private static boolean isSensitive(String name) {
        return name != null && name.toLowerCase(java.util.Locale.ROOT)
                .matches(".*(secret|token|password|api[_-]?key|authorization).*");
    }
}
