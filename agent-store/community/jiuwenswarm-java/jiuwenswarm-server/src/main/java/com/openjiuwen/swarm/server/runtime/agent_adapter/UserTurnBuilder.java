/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.swarm.server.runtime.agent_adapter.UserTurn.UserTurnRec;

import java.util.List;
import java.util.Map;

/**
 * Thin wrapper over {@link UserTurn#render} for callers that hold loose
 * arguments rather than a pre-built {@link UserTurnRec}.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.server.runtime.agent_adapter.
 * interface.build_user_prompt}. The class exists so legacy call-sites
 * that pre-date the {@link UserTurn} data class can stay readable;
 * the actual rendering remains centralized in {@link UserTurn}.
 *
 * @since 0.2.5
 */
public final class UserTurnBuilder {

    private UserTurnBuilder() {
    }

    /**
     * Build the user prompt for an agent.
     *
     * <p>Mirrors Python's {@code build_user_prompt}. The {@code skills}
     * parameter, when provided, is forwarded as the explicit
     * {@code skills_to_use} and the {@code content} string is left
     * untouched (no {@code /skills use} stripping). When {@code skills}
     * is {@code null}, the renderer falls back to parsing
     * {@code /skills use} out of {@code content} via
     * {@link UserTurn#resolveSkills}.
     */
    public static Object buildUserPrompt(Object content, Map<String, Object> files,
                                         String channel, String language,
                                         List<String> trustedDirs,
                                         Map<String, Object> metadata,
                                         List<String> skills) {
        UserTurnRec turn = new UserTurnRec(
                content,
                channel == null ? "" : channel,
                language == null ? "" : language,
                files == null ? Map.of() : files,
                trustedDirs,
                skills,
                metadata == null ? Map.of() : metadata);
        return UserTurn.render(turn);
    }
}
