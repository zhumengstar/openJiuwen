/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stable-identity → rotating agent-session-id mapping, persisted to JSON.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.routing.session_map.SessionMap} class:
 * load/save/get_session_id. The scope enum and module-level helpers live in {@link SessionMapScope}.
 *
 * @since 0.2.0
 */
public final class SessionMap {

    private static final Logger LOG = LoggerFactory.getLogger(SessionMap.class);

    private final SessionMapScope scope;
    private final Path storePath;
    private final Map<String, String> mapping = new LinkedHashMap<>();

    /**
     * Construct with optional explicit scope (falls back to config).
     *
     * @param scope explicit scope (nullable → {@link SessionMapScope#loadSessionMapScope()})
     * @since 0.2.0
     */
    public SessionMap(SessionMapScope scope) {
        this.scope = scope != null ? scope : SessionMapScope.loadSessionMapScope();
        this.storePath = Paths.getCheckpointDir().resolve("session_map.json");
        load();
    }

    /**
     * No-arg constructor (uses config scope).
     *
     * @since 0.2.0
     */
    public SessionMap() {
        this(null);
    }

    private void load() {
        if (!Files.exists(storePath)) {
            return;
        }
        try {
            String content = Files.readString(storePath);
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.MAPPER.readValue(content, Map.class);
            for (Map.Entry<String, Object> e : data.entrySet()) {
                if (e.getValue() instanceof String s) {
                    mapping.put(e.getKey(), s);
                }
            }
        } catch (Exception e) {
            LOG.warn("failed to load session_map.json at {}: {}", storePath, e.getMessage());
        }
    }

    private void save() {
        try {
            Files.createDirectories(storePath.getParent());
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(mapping);
            Files.writeString(storePath, json);
        } catch (Exception e) {
            LOG.warn("failed to save session_map.json at {}: {}", storePath, e.getMessage());
        }
    }

    /**
     * Get the agent session id for a stable identity.
     *
     * <p>Unlike the pre-0.2.5 version which auto-allocated, this now raises a
     * {@link RuntimeException} when no session exists and {@code rotate=false}, matching Python:
     * "SessionMap cannot allocate session IDs; use AgentServer session.create".
     *
     * @param provider provider
     * @param chatId chat id
     * @param botId bot id
     * @param userId user id
     * @param rotate whether to force a new session id (reserved — still raises if no existing)
     * @return the session id
     * @throws RuntimeException if no session exists for this identity
     * @since 0.2.0
     */
    public String getSessionId(String provider, String chatId, String botId, String userId, boolean rotate) {
        String key = SessionMapScope.makeKey(scope, provider, chatId, botId, userId);
        String existing = mapping.get(key);
        if (existing != null && !rotate) {
            return existing;
        }
        throw new RuntimeException(
                "SessionMap cannot allocate session IDs; use AgentServer session.create");
    }

    /**
     * Convenience for {@link #getSessionId(String, String, String, String, boolean)} with
     * {@code rotate=false}.
     *
     * @since 0.2.0
     */
    public String getSessionId(String provider, String chatId, String botId, String userId) {
        return getSessionId(provider, chatId, botId, userId, false);
    }

    /**
     * Read-only lookup of the session id for a stable identity (no allocation, no raise).
     *
     * <p>Mirrors Python {@code find_session_id}. Returns {@code null} when no session exists.
     *
     * @param provider provider
     * @param chatId chat id
     * @param botId bot id
     * @param userId user id
     * @return the session id, or {@code null} if not found
     * @since 0.2.5
     */
    public String findSessionId(String provider, String chatId, String botId, String userId) {
        String key = SessionMapScope.makeKey(scope, provider, chatId, botId, userId);
        return mapping.get(key);
    }

    /**
     * Set the agent session id for a stable identity (persisted).
     *
     * <p>Mirrors Python {@code set_session_id}. Raises {@link IllegalArgumentException} if
     * {@code sessionId} is blank. Only writes when the value differs.
     *
     * @param provider provider
     * @param chatId chat id
     * @param botId bot id
     * @param userId user id
     * @param sessionId the session id (must be non-blank)
     * @throws IllegalArgumentException if sessionId is blank
     * @since 0.2.5
     */
    public void setSessionId(String provider, String chatId, String botId, String userId,
            String sessionId) {
        String key = SessionMapScope.makeKey(scope, provider, chatId, botId, userId);
        String sid = sessionId != null ? sessionId.strip() : "";
        if (sid.isEmpty()) {
            throw new IllegalArgumentException("session_id is required");
        }
        if (!sid.equals(mapping.get(key))) {
            mapping.put(key, sid);
            save();
        }
    }
}
