/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.hooks;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.swarm.common.HooksConfig;
import com.openjiuwen.swarm.common.hooks.HookExecutor;
import com.openjiuwen.swarm.common.hooks.HookResult;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

class GatewayHookHandlerTest {
    @TempDir
    private Path workspace;

    private CapturingExecutor executor;
    private GatewayHookHandler handler;

    @AfterEach
    void closeHandler() {
        if (handler != null) {
            handler.close();
        }
    }

    @Test
    void sessionStartIsIdempotentAndDoesNotMutateConfiguredTimeout() {
        executor = new CapturingExecutor(workspace);
        Map<String, Object> hook = new LinkedHashMap<>(
                Map.of("type", "command", "command_args", List.of("true")));
        handler = new GatewayHookHandler(config(HooksConfig.HookEvent.SESSION_START, "web", hook), executor);

        handler.onSessionStart("session-1", "web").join();
        handler.onSessionStart("session-1", "web").join();

        assertThat(executor.inputs).singleElement().satisfies(input -> assertThat(input)
                .containsEntry("event", "SessionStart")
                .containsEntry("source", "web")
                .containsEntry("session_id", "session-1"));
        assertThat(executor.configs.get(0)).containsEntry("timeout", 10);
        assertThat(hook).doesNotContainKey("timeout");
    }

    @Test
    void sessionEndAllowsAFollowingSessionStartAndPromptKeepsText() {
        executor = new CapturingExecutor(workspace);
        Map<String, List<HooksConfig.HookMatcher>> events = new LinkedHashMap<>();
        add(events, HooksConfig.HookEvent.SESSION_START, "*", Map.of("type", "command", "command", "true"));
        add(events, HooksConfig.HookEvent.SESSION_END, "clear", Map.of("type", "command", "command", "true"));
        add(events, HooksConfig.HookEvent.USER_PROMPT_SUBMIT, "*", Map.of("type", "command", "command", "true"));
        handler = new GatewayHookHandler(new HooksConfig.Config(events, false), executor);

        handler.onSessionStart("session-1", "web").join();
        handler.onUserPromptSubmit("session-1", "hello").join();
        handler.onSessionEnd("session-1", "clear").join();
        handler.onSessionStart("session-1", "web").join();

        assertThat(executor.inputs).extracting(input -> input.get("event"))
                .containsExactly("SessionStart", "UserPromptSubmit", "SessionEnd", "SessionStart");
        assertThat(executor.inputs.get(1)).containsEntry("prompt", "hello");
    }

    @Test
    void appliesLifecycleDefaultsAndKeepsNotificationFailuresNonBlocking() {
        executor = new CapturingExecutor(workspace);
        Map<String, List<HooksConfig.HookMatcher>> events = new LinkedHashMap<>();
        add(events, HooksConfig.HookEvent.SESSION_START, "startup",
                Map.of("type", "command", "command", "true"));
        add(events, HooksConfig.HookEvent.SESSION_END, "clear",
                Map.of("type", "command", "command", "true"));
        add(events, HooksConfig.HookEvent.NOTIFICATION, "warning",
                Map.of("type", "command", "command", "true"));
        executor.result = HookResult.nonBlockingError("redacted failure");
        handler = new GatewayHookHandler(new HooksConfig.Config(events, false), executor);

        handler.onSessionStart("session-1", null).join();
        handler.onNotification("warning", "check status", null).join();
        handler.onSessionEnd("session-1", null).join();

        assertThat(executor.inputs).extracting(input -> input.get("event"))
                .containsExactly("SessionStart", "Notification", "SessionEnd");
        assertThat(executor.inputs.get(0)).containsEntry("source", "startup").containsKey("cwd");
        assertThat(executor.inputs.get(1)).containsEntry("notification_type", "warning")
                .containsEntry("message", "check status").containsEntry("session_id", "");
        assertThat(executor.inputs.get(2)).containsEntry("reason", "clear");
    }

    @Test
    void isolatesExecutorFailureAndSkipsUnmatchedEvents() {
        executor = new CapturingExecutor(workspace);
        handler = new GatewayHookHandler(config(HooksConfig.HookEvent.USER_PROMPT_SUBMIT, "*",
                Map.of("type", "command", "command", "true")), executor);
        executor.failure = new IllegalStateException("hook backend failed");

        handler.onUserPromptSubmit("session-1", "hello").join();
        handler.onNotification("info", "unmatched", "session-1").join();

        assertThat(executor.inputs).hasSize(1);
    }

    private static HooksConfig.Config config(HooksConfig.HookEvent event, String matcher,
            Map<String, Object> hook) {
        Map<String, List<HooksConfig.HookMatcher>> events = new LinkedHashMap<>();
        add(events, event, matcher, hook);
        return new HooksConfig.Config(events, false);
    }

    private static void add(Map<String, List<HooksConfig.HookMatcher>> events, HooksConfig.HookEvent event,
            String matcher, Map<String, Object> hook) {
        events.put(event.wire(), new ArrayList<>(List.of(new HooksConfig.HookMatcher(matcher, List.of(hook)))));
    }

    private static final class CapturingExecutor extends HookExecutor {
        private final List<Map<String, Object>> configs = new ArrayList<>();
        private final List<Map<String, Object>> inputs = new ArrayList<>();
        private HookResult result = HookResult.success();
        private RuntimeException failure;

        CapturingExecutor(Path workspace) {
            super((prompt, model, timeout) -> "", workspace);
        }

        @Override
        public CompletableFuture<List<HookResult>> runAll(List<Map<String, Object>> hookConfigs,
                Map<String, Object> hookInput) {
            configs.addAll(hookConfigs);
            inputs.add(new LinkedHashMap<>(hookInput));
            if (failure != null) {
                return CompletableFuture.failedFuture(failure);
            }
            return CompletableFuture.completedFuture(List.of(result));
        }
    }
}
