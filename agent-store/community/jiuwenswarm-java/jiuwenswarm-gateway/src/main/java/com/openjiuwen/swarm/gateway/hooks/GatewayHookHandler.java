/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.hooks;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.hooks.HookExecutor;
import com.openjiuwen.swarm.common.hooks.HookResult;

/**
 * Gateway-level hook handler.
 *
 * <p>Mirrors Python's {@code GatewayHookHandler} in {@code gateway/hooks/handler.py}.
 * Executes session/lifecycle hooks synchronously at the gateway layer.
 *
 * <p>Gateway hooks characteristics:
 * <ul>
 *   <li>Synchronous serial execution (ensures session lifecycle ordering)</li>
 *   <li>Default timeout 10s (shorter than AgentServer 30s to avoid blocking message forwarding)</li>
 *   <li>Failures never block user requests (logging only)</li>
 * </ul>
 *
 * @since 0.2.0
 */
public class GatewayHookHandler implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(GatewayHookHandler.class);

    private final HooksConfig.Config config;
    private final HookExecutor executor;
    private final int gatewayTimeout = 10;
    private final Set<String> activeSessions = ConcurrentHashMap.newKeySet();

    public GatewayHookHandler(HooksConfig.Config config) {
        this(config, new HookExecutor());
    }

    /**
     * Create a handler with an injected executor.
     *
     * @param config resolved hook configuration
     * @param executor hook executor
     */
    public GatewayHookHandler(HooksConfig.Config config, HookExecutor executor) {
        this.config = config == null ? new HooksConfig.Config() : config;
        this.executor = executor == null ? new HookExecutor() : executor;
    }

    public GatewayHookHandler() {
        this(HooksConfig.loadHooksConfig());
    }

    /**
     * Trigger SessionStart hooks when a session begins.
     */
    public CompletableFuture<Void> onSessionStart(String sessionId, String source) {
        if (source == null) {
            source = "startup";
        }
        if (activeSessions.contains(sessionId)) {
            return CompletableFuture.completedFuture(null);
        }
        activeSessions.add(sessionId);

        List<Map<String, Object>> hookConfigs = config.match(
                HooksConfig.HookEvent.SESSION_START.wire(), source);
        if (hookConfigs.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        hookConfigs = withDefaultTimeout(hookConfigs);

        Map<String, Object> hookInput = new LinkedHashMap<>();
        hookInput.put("event", "SessionStart");
        hookInput.put("source", source);
        hookInput.put("session_id", sessionId);
        hookInput.put("cwd", Path.of(".").toAbsolutePath().toString());

        return executor.runAll(hookConfigs, hookInput)
                .thenAccept(results -> {
                    for (HookResult r : results) {
                        if (HookResult.NON_BLOCKING_ERROR.equals(r.getOutcome())) {
                            LOG.warn("GatewayHookHandler: SessionStart hook failed: {}", r.getError());
                        }
                    }
                })
                .exceptionally(e -> {
                    LOG.warn("GatewayHookHandler: SessionStart hook failed: {}", e.getMessage());
                    return null;
                });
    }

    /**
     * Trigger UserPromptSubmit hooks when a user submits a message.
     */
    public CompletableFuture<Void> onUserPromptSubmit(String sessionId, String prompt) {
        List<Map<String, Object>> hookConfigs = config.match(
                HooksConfig.HookEvent.USER_PROMPT_SUBMIT.wire(), null);
        if (hookConfigs.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        hookConfigs = withDefaultTimeout(hookConfigs);

        Map<String, Object> hookInput = new LinkedHashMap<>();
        hookInput.put("event", "UserPromptSubmit");
        hookInput.put("prompt", prompt);
        hookInput.put("session_id", sessionId);

        return executor.runAll(hookConfigs, hookInput)
                .thenAccept(results -> {
                    for (HookResult r : results) {
                        if (HookResult.NON_BLOCKING_ERROR.equals(r.getOutcome())) {
                            LOG.warn("GatewayHookHandler: UserPromptSubmit hook failed: {}", r.getError());
                        }
                    }
                })
                .exceptionally(e -> {
                    LOG.warn("GatewayHookHandler: UserPromptSubmit hook failed: {}", e.getMessage());
                    return null;
                });
    }

    /**
     * Trigger SessionEnd hooks when a session ends.
     */
    public CompletableFuture<Void> onSessionEnd(String sessionId, String reason) {
        if (reason == null) {
            reason = "clear";
        }
        activeSessions.remove(sessionId);

        List<Map<String, Object>> hookConfigs = config.match(
                HooksConfig.HookEvent.SESSION_END.wire(), reason);
        if (hookConfigs.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        hookConfigs = withDefaultTimeout(hookConfigs);

        Map<String, Object> hookInput = new LinkedHashMap<>();
        hookInput.put("event", "SessionEnd");
        hookInput.put("reason", reason);
        hookInput.put("session_id", sessionId);

        return executor.runAll(hookConfigs, hookInput)
                .thenAccept(results -> {
                    for (HookResult r : results) {
                        if (HookResult.NON_BLOCKING_ERROR.equals(r.getOutcome())) {
                            LOG.warn("GatewayHookHandler: SessionEnd hook failed: {}", r.getError());
                        }
                    }
                })
                .exceptionally(e -> {
                    LOG.warn("GatewayHookHandler: SessionEnd hook failed: {}", e.getMessage());
                    return null;
                });
    }

    /**
     * Trigger Notification hooks when a notification is sent.
     */
    public CompletableFuture<Void> onNotification(String notificationType, String message, String sessionId) {
        List<Map<String, Object>> hookConfigs = config.match(
                HooksConfig.HookEvent.NOTIFICATION.wire(), notificationType);
        if (hookConfigs.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        hookConfigs = withDefaultTimeout(hookConfigs);

        Map<String, Object> hookInput = new LinkedHashMap<>();
        hookInput.put("event", "Notification");
        hookInput.put("notification_type", notificationType);
        hookInput.put("message", message);
        hookInput.put("session_id", sessionId != null ? sessionId : "");

        return executor.runAll(hookConfigs, hookInput)
                .thenAccept(results -> {
                    for (HookResult r : results) {
                        if (HookResult.NON_BLOCKING_ERROR.equals(r.getOutcome())) {
                            LOG.warn("GatewayHookHandler: Notification hook failed: {}", r.getError());
                        }
                    }
                })
                .exceptionally(e -> {
                    LOG.warn("GatewayHookHandler: Notification hook failed: {}", e.getMessage());
                    return null;
                });
    }

    private List<Map<String, Object>> withDefaultTimeout(List<Map<String, Object>> hookConfigs) {
        return hookConfigs.stream().map(config -> {
            Map<String, Object> copy = new LinkedHashMap<>(config);
            copy.putIfAbsent("timeout", gatewayTimeout);
            return copy;
        }).toList();
    }

    /** Release the hook executor and any active child process. */
    @Override
    public void close() {
        executor.close();
    }
}
