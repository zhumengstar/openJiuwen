/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.routing;

import com.openjiuwen.swarm.common.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Map;

/**
 * How SessionMap keys and agent session_id strings are derived from inbound identity.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.routing.session_map.SessionMapScope} {@code (str, Enum)}.
 * <ul>
 *   <li>{@code PER_CHAT_BOT} — one agent session per (provider, chat, bot); users in the same chat share context.</li>
 *   <li>{@code PER_CHAT_BOT_USER} — one agent session per (provider, chat, bot, user).</li>
 * </ul>
 *
 * <p>Also hosts the module-level helpers from {@code session_map.py}:
 * <ul>
 *   <li>{@link #loadSessionMapScope()} — read scope from config (Python {@code load_session_map_scope}).</li>
 *   <li>{@link #makeKey} — stable key (Python {@code _make_key}).</li>
 *   <li>{@link #makeSessionId} — rotating session id (Python {@code _make_session_id}).</li>
 * </ul>
 *
 * @since 0.2.0
 */
public enum SessionMapScope {

    /** One agent session per (provider, chat, bot); users in the same chat share context. */
    PER_CHAT_BOT("per_chat_bot"),
    /** One agent session per (provider, chat, bot, user). */
    PER_CHAT_BOT_USER("per_chat_bot_user");

    private static final Logger LOG = LoggerFactory.getLogger(SessionMapScope.class);
    private static final SecureRandom RNG = new SecureRandom();

    private final String value;

    SessionMapScope(String value) {
        this.value = value;
    }

    /**
     * @return the wire-format value (Python {@code str} value)
     */
    public String value() {
        return value;
    }

    /**
     * Parse a raw string into a {@link SessionMapScope}.
     *
     * @param raw the raw string (e.g. {@code "per_chat_bot"})
     * @return the matching scope
     * @throws IllegalArgumentException if no scope matches
     * @since 0.2.0
     */
    public static SessionMapScope fromValue(String raw) {
        for (SessionMapScope s : values()) {
            if (s.value.equals(raw)) {
                return s;
            }
        }
        throw new IllegalArgumentException("unknown SessionMapScope: " + raw);
    }

    /**
     * Read {@code gateway.session_map_scope} from config.
     *
     * <p>Mirrors Python {@code load_session_map_scope()}. On missing/unknown value, returns
     * {@link #PER_CHAT_BOT} and logs a warning.
     *
     * @return the configured scope, or {@link #PER_CHAT_BOT} on missing/unknown value
     * @since 0.2.0
     */
    public static SessionMapScope loadSessionMapScope() {
        SessionMapScope defaultScope = SessionMapScope.PER_CHAT_BOT;
        String raw = null;
        try {
            Map<String, Object> cfg = Config.getConfig();
            Object gw = cfg.get("gateway");
            if (gw instanceof Map<?, ?> g) {
                Object v = g.get("session_map_scope");
                if (v != null) {
                    raw = String.valueOf(v).strip().toLowerCase();
                }
            }
            if (raw == null || raw.isEmpty()) {
                return defaultScope;
            }
            return SessionMapScope.fromValue(raw);
        } catch (IllegalArgumentException e) {
            LOG.warn("Unknown gateway.session_map_scope {}, using {}", raw, defaultScope.value);
            return defaultScope;
        } catch (Exception e) {
            LOG.warn("SessionMap scope load failed, using {}: {}", defaultScope.value, e.getMessage());
            return defaultScope;
        }
    }

    /**
     * Build the stable key for a (provider, chat, bot, user) tuple.
     *
     * <p>Mirrors Python {@code _make_key(scope, provider, chat_id, bot_id, user_id)}.
     *
     * @param scope scope
     * @param provider provider
     * @param chatId chat id
     * @param botId bot id
     * @param userId user id
     * @return stable key string
     * @since 0.2.0
     */
    public static String makeKey(SessionMapScope scope, String provider, String chatId, String botId, String userId) {
        if (scope == SessionMapScope.PER_CHAT_BOT) {
            return provider + "::" + chatId + "::" + botId;
        }
        return provider + "::" + chatId + "::" + botId + "::" + userId;
    }

    /**
     * Build a rotating session id: hex-ms timestamp + 6 hex random chars.
     *
     * <p>Mirrors Python {@code _make_session_id(scope, provider, chat_id, bot_id, user_id)}.
     *
     * @param scope scope
     * @param provider provider
     * @param chatId chat id
     * @param botId bot id
     * @param userId user id
     * @return new session id
     * @since 0.2.0
     */
    public static String makeSessionId(SessionMapScope scope, String provider, String chatId, String botId, String userId) {
        String ts = Long.toHexString(System.currentTimeMillis());
        byte[] rand = new byte[3];
        RNG.nextBytes(rand);
        String suffix = HexFormat.of().formatHex(rand);
        if (scope == SessionMapScope.PER_CHAT_BOT) {
            return provider + "::" + chatId + "::" + botId + "::" + ts + "::" + suffix;
        }
        return provider + "::" + chatId + "::" + botId + "::" + userId + "::" + ts + "::" + suffix;
    }
}
