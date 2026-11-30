/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.agents.harness.team;

import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Immutable, non-secret Team state visible to one member model conversation. */
public record TeamModelPromptContext(
        String conversationId,
        String sessionId,
        String teamId,
        String memberId,
        String memberRole,
        TeamPermissionScope permissions,
        Map<String, Object> metadata) {

    public TeamModelPromptContext {
        conversationId = required(conversationId, "conversationId");
        sessionId = required(sessionId, "sessionId");
        teamId = required(teamId, "teamId");
        memberId = required(memberId, "memberId");
        memberRole = memberRole == null || memberRole.isBlank() ? "teammate" : memberRole.strip();
        permissions = permissions == null ? TeamPermissionScope.denyAll() : permissions;
        metadata = metadata == null || metadata.isEmpty()
                ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(metadata));
    }

    private static String required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        return value.strip();
    }
}
