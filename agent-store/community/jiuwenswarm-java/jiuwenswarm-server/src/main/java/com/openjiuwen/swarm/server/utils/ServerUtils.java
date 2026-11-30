/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.utils;

import com.openjiuwen.swarm.common.ModeMatrix;

import java.util.Map;

/**
 * AgentServer utility functions.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/utils/utils.py} (41 lines).
 * Provides:
 * <ul>
 *   <li>{@link #getChatId(AgentRequestLike)} — extract the platform
 *       chat id from an {@link com.openjiuwen.swarm.common.schema.agent.AgentRequest}.
 *       Prefers the top-level {@code chat_id} field, falls back to
 *       platform-specific metadata keys.</li>
 *   <li>{@link #isTeamParams(Map)} — return whether the request
 *       params indicate team mode.</li>
 * </ul>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>The functions are pure (no I/O, no async).</li>
 *   <li>{@code isTeamParams} delegates to
 *       {@link ModeMatrix#isTeamMode(Object)} (the
 *       {@code jiuwenswarm.common.mode_matrix.is_team_mode} helper).</li>
 *   <li>The {@code AgentRequestLike} interface is a thin read-only
 *       view of {@code AgentRequest} so the helper does not
 *       pull the SDK schema into the call site.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class ServerUtils {

    private ServerUtils() {
    }

    /**
     * Read-only view of an AgentServer request object. The runtime
     * passes the SDK's {@code AgentRequest} via a small adapter;
     * tests can implement the interface directly.
     */
    public interface AgentRequestLike {
        String getChatId();
        Map<String, Object> getMetadata();
    }

    /**
     * Return the platform chat id from {@code request}. Prefers the
     * top-level {@code chat_id} field, falls back to a
     * platform-specific metadata lookup (Feishu, WeCom, DingTalk,
     * Xiaoyi).
     *
     * <p>Mirrors Python's {@code get_chat_id}.
     */
    public static String getChatId(AgentRequestLike request) {
        if (request == null) {
            return null;
        }
        String chatId = request.getChatId();
        if (chatId != null && !chatId.isEmpty()) {
            return chatId;
        }
        Map<String, Object> metadata = request.getMetadata();
        if (metadata == null) {
            return null;
        }
        Object feishu = metadata.get("feishu_chat_id");
        if (notEmpty(feishu)) {
            return feishu.toString();
        }
        Object wecom = metadata.get("wecom_chat_id");
        if (notEmpty(wecom)) {
            return wecom.toString();
        }
        Object dingtalk = metadata.get("dingtalk_chat_id");
        if (notEmpty(dingtalk)) {
            return dingtalk.toString();
        }
        Object xiaoyi = metadata.get("xiaoyi_session_id");
        if (notEmpty(xiaoyi)) {
            return xiaoyi.toString();
        }
        return null;
    }

    /**
     * Return whether the request params indicate team mode. Mirrors
     * Python's {@code is_team_params}.
     */
    public static boolean isTeamParams(Map<String, Object> params) {
        if (params == null) {
            return false;
        }
        Object team = params.get("team");
        if (team instanceof Boolean b) {
            if (b) {
                return true;
            }
        } else if (team != null) {
            // Truthy non-boolean values count.
            if (!"false".equalsIgnoreCase(team.toString())
                    && !"0".equals(team.toString())) {
                return true;
            }
        }
        return ModeMatrix.isTeamMode(params.get("mode"));
    }

    private static boolean notEmpty(Object value) {
        if (value == null) {
            return false;
        }
        String s = value.toString();
        return s != null && !s.isEmpty();
    }
}
