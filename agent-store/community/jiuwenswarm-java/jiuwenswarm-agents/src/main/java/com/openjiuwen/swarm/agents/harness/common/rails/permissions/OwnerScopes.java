/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.permissions;

import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionLevel;
import com.openjiuwen.swarm.common.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Owner-scoped tool permissions for digital-avatar / DeepAgent.
 *
 * <p>Translates {@code rails/permissions/owner_scopes.py}.
 *
 * <p>The Python version uses a {@code ContextVar} for the per-request
 * {@link PermissionContext}; in Java the equivalent is a {@link ThreadLocal}
 * that the caller must {@link #cleanupPermissionContext()} after the task
 * completes.
 *
 * @since 0.2.5
 */
public final class OwnerScopes {

    private static final Logger LOG = LoggerFactory.getLogger(OwnerScopes.class);

    private static final ReentrantLock PERSIST_LOCK = new ReentrantLock();

    private static final ThreadLocal<PermissionContext> CONTEXT = new ThreadLocal<>();

    private OwnerScopes() {
    }

    /** Build a {@link PermissionContext} from request metadata and bind it to the current thread. */
    @SuppressWarnings("unchecked")
    public static void setupPermissionContext(Object request) {
        Map<String, Object> meta = getAttribute(request, "metadata");
        if (meta == null) {
            meta = Map.of();
        }
        boolean avatarMode = boolOrFalse(meta.get("avatar_mode"));
        if (!avatarMode) {
            Object enableMemory = meta.get("enable_memory");
            if (enableMemory instanceof Boolean b && !b) {
                PermissionContext ctx = new PermissionContext();
                ctx.channelId = strOrEmpty(getAttribute(request, "channel_id"));
                ctx.enableMemory = false;
                ctx.avatarMode = false;
                CONTEXT.set(ctx);
                return;
            }
            return;
        }
        PermissionContext ctx = new PermissionContext();
        ctx.channelId = strOrEmpty(getAttribute(request, "channel_id"));
        ctx.groupDigitalAvatar = boolOrFalse(meta.get("group_digital_avatar"));
        ctx.principalUserId = strOrEmpty(meta.get("principal_user_id"));
        ctx.triggeringUserId = strOrEmpty(meta.get("triggering_user_id"));
        ctx.enableMemory = meta.get("enable_memory") instanceof Boolean b ? b : true;
        ctx.avatarPrincipalName = strOrEmpty(meta.get("avatar_principal_name"));
        ctx.avatarMode = avatarMode;
        CONTEXT.set(ctx);
    }

    /** Clear the permission context for the current thread. */
    public static void cleanupPermissionContext() {
        CONTEXT.remove();
    }

    /** Get the current thread's permission context, or null. */
    public static PermissionContext getPermissionContext() {
        return CONTEXT.get();
    }

    /**
     * Single-tool owner_scopes permission check. Returns "allow" or "deny"
     * (ASK auto-downgrades to DENY).
     *
     * @param toolName  tool name
     * @param toolArgs  tool arguments
     * @param channelId channel id
     * @param sessionId session id (unused in current impl, reserved)
     * @return "allow" or "deny"
     */
    @SuppressWarnings("unchecked")
    public static String checkAvatarPermission(
            String toolName, Map<String, Object> toolArgs,
            String channelId, String sessionId) {
        PermissionContext permCtx = CONTEXT.get();
        if (permCtx == null || permCtx.principalUserId.isEmpty()) {
            LOG.info("[check_avatar_permission] perm_ctx is None or no principal_user_id");
            return "deny";
        }

        Map<String, Object> fullConfig = Config.getConfig();
        Object permObj = fullConfig.get("permissions");
        Map<String, Object> permCfg = permObj instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();

        Path workspaceRoot = Paths.get(".");
        PermissionEngine engine = new PermissionEngine(permCfg, null, null, workspaceRoot);

        Object ownerScopesObj = permCfg.get("owner_scopes");
        LOG.info("[check_avatar_permission] tool={} channel={} user={} owner_scopes_type={}",
                toolName, permCtx.channelId, permCtx.principalUserId,
                ownerScopesObj == null ? "None" : ownerScopesObj.getClass().getSimpleName());
        if (!(ownerScopesObj instanceof Map<?, ?>) || ownerScopesObj instanceof Map<?, ?> osm && osm.isEmpty()) {
            LOG.info("[check_avatar_permission] owner_scopes is empty or not dict");
            return "allow";
        }

        Map<String, Object> ownerScopes = (Map<String, Object>) ownerScopesObj;
        String cid = permCtx.channelId.strip();
        String uid = permCtx.principalUserId.strip();
        Object channelObj = ownerScopes.get(cid);
        Map<String, Object> channelCfg = channelObj instanceof Map<?, ?> c ? (Map<String, Object>) c : Map.of();
        Object scopeObj = channelCfg.get(uid);
        Map<String, Object> scopeCfg = scopeObj instanceof Map<?, ?> s ? (Map<String, Object>) s : null;

        LOG.info("[check_avatar_permission] lookup: cid={} uid={} scope_cfg={}", cid, uid, scopeCfg != null);

        String level = resolveOwnerScopeLevel(scopeCfg, toolName, toolArgs);
        LOG.info("[check_avatar_permission] resolved level={}", level);

        String globalLevelValue;
        try {
            PermissionEngine.PermissionEvaluation entry =
                    engine.evaluateGlobalPolicyDirectly(toolName, toolArgs);
            globalLevelValue = entry.permission() != null ? entry.permission().name().toLowerCase() : null;
        } catch (Exception e) {
            LOG.warn("[check_avatar_permission] evaluateGlobalPolicyDirectly failed: {}", e.getMessage());
            globalLevelValue = null;
        }

        if (level == null) {
            if ("allow".equals(globalLevelValue)) {
                return "allow";
            }
            return "deny";
        }

        Map<String, Integer> severity = Map.of("allow", 0, "ask", 1, "deny", 2);
        String finalLevel = level;
        if (globalLevelValue != null) {
            int globalSev = severity.getOrDefault(globalLevelValue, 2);
            int localSev = severity.getOrDefault(level, 2);
            if (globalSev > localSev) {
                finalLevel = globalLevelValue;
            }
        }

        return "allow".equals(finalLevel) ? "allow" : "deny";
    }

    @SuppressWarnings("unchecked")
    static String resolveOwnerScopeLevel(
            Map<String, Object> scopeCfg, String toolName, Map<String, Object> toolArgs) {
        if (scopeCfg == null || scopeCfg.isEmpty()) {
            return null;
        }

        Object toolsObj = scopeCfg.get("tools");
        Map<String, Object> toolsCfg = toolsObj instanceof Map<?, ?> t ? (Map<String, Object>) t : Map.of();

        if (toolsCfg.containsKey(toolName)) {
            Object toolEntry = toolsCfg.get(toolName);
            if (toolEntry instanceof String s) {
                return s;
            }
            if (toolEntry instanceof Map<?, ?> te) {
                Map<String, Object> toolMap = (Map<String, Object>) te;
                Object patternsObj = toolMap.get("patterns");
                if (patternsObj instanceof Map<?, ?> p) {
                    Map<String, Object> patterns = (Map<String, Object>) p;
                    for (Map.Entry<String, Object> e : patterns.entrySet()) {
                        if (matchArgs(e.getKey(), toolArgs)) {
                            return String.valueOf(e.getValue());
                        }
                    }
                }
                if (toolMap.containsKey("*")) {
                    return String.valueOf(toolMap.get("*"));
                }
            }
        }

        Object defaultsObj = scopeCfg.get("defaults");
        if (defaultsObj instanceof Map<?, ?> d) {
            Map<String, Object> defaults = (Map<String, Object>) d;
            if (defaults.containsKey("*")) {
                return String.valueOf(defaults.get("*"));
            }
        }
        return null;
    }

    static boolean matchArgs(String pattern, Map<String, Object> toolArgs) {
        try {
            for (Map.Entry<String, Object> e : toolArgs.entrySet()) {
                if (!(e.getValue() instanceof String value)) {
                    continue;
                }
                String key = e.getKey();
                if (("command".equals(key) || "cmd".equals(key)) && matchCommand(pattern, value)) {
                    return true;
                }
                if ("url".equals(key) && matchUrl(pattern, value)) {
                    return true;
                }
                if (("path".equals(key) || "file_path".equals(key)) && matchPath(pattern, value)) {
                    return true;
                }
                if (matchWildcard(pattern, value)) {
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    public static void persistToOwnerScope(
            String toolName, String pattern, String channelId, String userId, Map<String, Object> config) {
        try {
            PERSIST_LOCK.lock();
            try {
                Map<String, Object> raw = Config.getConfigRaw();
                Map<String, Object> permCfg = (Map<String, Object>) raw.computeIfAbsent(
                        "permissions", k -> new java.util.LinkedHashMap<>());
                Map<String, Object> scopes = (Map<String, Object>) permCfg.computeIfAbsent(
                        "owner_scopes", k -> new java.util.LinkedHashMap<>());
                Map<String, Object> ch = (Map<String, Object>) scopes.computeIfAbsent(
                        channelId, k -> new java.util.LinkedHashMap<>());
                Map<String, Object> user = (Map<String, Object>) ch.computeIfAbsent(
                        userId, k -> new java.util.LinkedHashMap<>());
                Map<String, Object> tools = (Map<String, Object>) user.computeIfAbsent(
                        "tools", k -> new java.util.LinkedHashMap<>());
                Object existing = tools.get(toolName);
                if (existing instanceof Map<?, ?> ex) {
                    ((Map<String, Object>) ex).put("*", pattern);
                } else {
                    tools.put(toolName, pattern);
                }
                Config.setConfig(raw);
            } finally {
                PERSIST_LOCK.unlock();
            }
        } catch (Exception e) {
            LOG.warn("persist_to_owner_scope failed: {}", e.getMessage());
        }
    }

    // ── pattern matchers (stubs until agent-core-java ships them) ─────

    static boolean matchCommand(String pattern, String value) {
        return matchWildcard(pattern, value);
    }

    static boolean matchPath(String pattern, String value) {
        return matchWildcard(pattern, value);
    }

    static boolean matchUrl(String pattern, String value) {
        return matchWildcard(pattern, value);
    }

    static boolean matchWildcard(String pattern, String value) {
        if (pattern == null || value == null) {
            return false;
        }
        if ("*".equals(pattern)) {
            return true;
        }
        return value.matches(wildcardToRegex(pattern));
    }

    private static String wildcardToRegex(String pattern) {
        StringBuilder sb = new StringBuilder();
        for (char c : pattern.toCharArray()) {
            switch (c) {
                case '*' -> sb.append(".*");
                case '?' -> sb.append(".");
                case '.', '(', ')', '[', ']', '{', '}', '^', '$', '|', '+', '\\' ->
                        sb.append('\\').append(c);
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static <T> T getAttribute(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            if (obj instanceof Map<?, ?> m) {
                return (T) ((Map<String, Object>) m).get(name);
            }
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return (T) field.get(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean boolOrFalse(Object o) {
        if (o instanceof Boolean b) return b;
        if (o instanceof String s) return "true".equalsIgnoreCase(s) || "1".equals(s);
        return false;
    }
}
