/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.reactrails.toolscripts.ToolScriptRail;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolCallInterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.EdpaToolEventIngress;
import com.openjiuwen.edp.config.SessionStateStore.BackendBinding;
import com.openjiuwen.edp.config.SessionStateStore.CasOutcome;
import com.openjiuwen.edp.config.SessionStateStore.PinnedRead;
import com.openjiuwen.edp.config.SessionStateStore;
import com.openjiuwen.edp.config.SysScriptsConfig;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Lifecycle coverage for business tool start/end/interrupt events on EdpaEventRail.
 *
 * @since 2026-09-08
 */
class BusinessToolEventLifecycleTest {
    private final List<Map<?, ?>> events = new ArrayList<>();
    private final Map<String, Object> state = new HashMap<>();
    private final AgentSessionApi session = mock(AgentSessionApi.class);

    /**
     * 注入内存版统一 Redis 客户端（FEAT-053：状态机经 eval/hget 驱动）。
     */
    @BeforeEach
    void installFakeRedisClient() {
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
    }

    @AfterEach
    void uninstallFakeRedisClient() {
        EdpaRedisAccess.uninstall();
    }

    private EdpaEventRail setup() {
        when(session.getSessionId()).thenReturn(UUID.randomUUID().toString());
        when(session.getState(anyString())).thenAnswer(i -> state.get(i.getArgument(0)));
        doAnswer(i -> {
            Map<String, Object> update = i.getArgument(0);
            state.putAll(update);
            return i.getMock();
        }).when(session).updateState(anyMap());
        doAnswer(i -> {
            OutputSchema output = i.getArgument(0);
            events.add(assertInstanceOf(Map.class, output.getPayload()));
            return i.getMock();
        })
                .when(session).writeStream(any());
        SysScriptsConfig scripts = new SysScriptsConfig();
        scripts.mergeSkillScripts(Map.of("tool_start", "start {tool_name}", "tool_end", "ended {tool_name}"));
        return new EdpaEventRail(null, scripts, 0, 0);
    }

    private AgentCallbackContext parent() {
        return AgentCallbackContext.builder().session(session).build();
    }

    private AgentCallbackContext child(AgentCallbackContext parent, String name, String id) {
        ToolCall call = ToolCall.builder().id(id).name(name).arguments("{}").build();
        ToolCallInputs fixtureTool1 = new ToolCallInputs();
        fixtureTool1.setToolCall(call);
        fixtureTool1.setToolName(name);
        fixtureTool1.setToolArgs(Map.of("query_description", "PRIVATE INPUT"));
        return AgentCallbackContext
                .builder().session(session).extra(new HashMap<>(parent.getExtra())).inputs(fixtureTool1)
                .build();
    }

    private long count(String type) {
        return events.stream().filter(e -> type.equals(e.get("event"))).count();
    }

    @Test
    void streamFailureDoesNotEscapeOrReopenClosedCall() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            doThrow(new IllegalStateException("stream unavailable")).when(session).writeStream(any());
            var ctx = child(parent, "call_mcp", "stream-failure");
            assertDoesNotThrow(() -> rail.beforeToolCall(ctx));
            var invocation = EdpaInvocationEventState.get(parent).orElseThrow();
            var key = EdpaInvocationEventState.attempt(ctx).orElseThrow().key();
            assertEquals(LegacyToolCallState.Stage.OPEN, invocation.manager.read(key, invocation.backend)
                    .orElseThrow().stage());
            Object result = Map.of("value", 42);
            inputs(ctx).setToolResult(result);
            assertDoesNotThrow(() -> rail.afterToolCall(ctx));
            assertEquals(LegacyToolCallState.Stage.CLOSED, invocation.manager.read(key, invocation.backend)
                    .orElseThrow().stage());
            assertSame(result, inputs(ctx).getToolResult());
            assertNull(ctx.getException());
            clearInvocations(session);
            assertDoesNotThrow(() -> rail.beforeToolCall(ctx));
            assertDoesNotThrow(() -> rail.afterToolCall(ctx));
            verify(session, never()).writeStream(any());
            assertDoesNotThrow(() -> rail.afterInvoke(parent));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void missingCallIdSuppressesLegacyEventsWithoutChangingResult() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            for (String id : new String[] {null, "", " "}) {
                var ctx = child(parent, "call_mcp", id);
                assertDoesNotThrow(() -> rail.beforeToolCall(ctx));
                Object result = Map.of("value", 42);
                inputs(ctx).setToolResult(result);
                assertDoesNotThrow(() -> rail.afterToolCall(ctx));
                assertSame(result, inputs(ctx).getToolResult());
                assertNull(ctx.getException());
                assertTrue(EdpaInvocationEventState.attempt(ctx).isEmpty());
            }
            assertEquals(0, count("tool_start"));
            assertEquals(0, count("tool_end"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void delegateWithoutCallIdDoesNotKeepConversationPending() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            for (String id : new String[] {null, "", " "}) {
                var ctx = child(parent, "call_subagent", id);
                InterruptRequest request = new InterruptRequest();
                request.getExtraFields().putAll(Map.of("_interrupt_kind", "a2a_delegate"));
                var interrupt = new ToolInterruptException(request, ToolCall.class.cast(inputs(ctx).getToolCall()));
                ctx.setException(interrupt);
                assertDoesNotThrow(() -> rail.onToolException(ctx));
                assertDoesNotThrow(() -> rail.afterToolCall(ctx));
                assertSame(interrupt, ctx.getException());
            }
            assertFalse(EdpaInvocationEventState.get(parent).orElseThrow().waiting());
            rail.afterInvoke(parent);
            assertEquals(0, count("tool_start"));
            assertEquals(0, count("tool_end"));
            assertEquals(1, count("conversation_end"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void validDelegateStillWaitsWhenStateWriteOutcomeIsUnknown() {
        EdpaEventRail rail = setup();
        try {
            var store = mock(SessionStateStore.class);
            when(store.bindBackend()).thenReturn(BackendBinding.REDIS);
            when(store.readPinned(anyString(), anyString(), any()))
                    .thenReturn(new PinnedRead(null, true));
            when(store.compareAndSetPinned(anyString(), anyString(), any(), isNull(), anyString()))
                    .thenReturn(CasOutcome.OUTCOME_UNKNOWN);
            var parent = parent();
            rail.beforeInvoke(parent);
            var invocation = EdpaInvocationEventState.begin(parent, store);
            var ctx = child(parent, "call_subagent", "valid-delegate");
            assertFalse(invocation.open(ctx, inputs(ctx), "", "", true));
            assertTrue(invocation.waiting());
            rail.afterInvoke(parent);
            assertEquals(0, count("conversation_end"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void originalAskUserRoundTripDoesNotBecomeDelegateResume() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var ask = child(parent, "ask_user", "ask");
            InterruptRequest request = new InterruptRequest();
            request.setMessage("confirm?");
            request.putExtraField("_interrupt_kind", "interaction");
            ask.setException(new ToolInterruptException(request, null));
            rail.onToolException(ask);
            rail.afterToolCall(ask);
            rail.afterInvoke(parent);
            assertEquals(1, count("interrupt_start"));
            assertEquals(1, count("conversation_end"));
            var next = parent();
            rail.beforeInvoke(next);
            var answer = child(next, "ask_user", "ask");
            answer.getExtra().put("_skip_tool", true);
            rail.afterToolCall(answer);
            rail.afterInvoke(next);
            assertEquals(1, count("interrupt_end"));
            assertEquals(2, count("conversation_end"));
            assertEquals(0, count("tool_start"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void genericRailOwnsNewToolEndBeforeDeferredConversationError() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var call = child(parent, "calculator", "new-tool");
            var agent = mock(BaseAgent.class);
            var manager = mock(AbilityManager.class);
            when(agent.getAbilityManager()).thenReturn(manager);
            when(manager.get("calculator"))
                    .thenReturn(
                            Optional.of(ToolCard.builder().id("calculator").name("calculator")
                                    .properties(Map.of("tool_scripts",
                                            Map.of("tool_start", "calculating", "tool_end", "calculation ended")))
                                    .build()));
            call.setAgent(agent);
            var generic = new ToolScriptRail();
            rail.beforeToolCall(call);
            generic.beforeToolCall(call);
            call.setException(new IllegalStateException("technical"));
            rail.onToolException(call);
            rail.afterToolCall(call);
            generic.afterToolCall(call);
            rail.afterInvoke(parent);
            assertEquals(1, count("tool_start"));
            assertEquals(1, count("tool_end"));
            Object toolEndContent = events.stream().filter(e -> "tool_end".equals(e.get("event"))).findFirst()
                    .orElseThrow().get("content");
            assertEquals("calculation ended", toolEndContent);
            assertEquals("conversation_end", events.get(events.size() - 1).get("event"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void blockedBusinessRailsKeepExistingResult() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var config = new EdpConfig();
            var rails = List.of(new McpInterruptRail(config),
                    new VersatileDelegateRail(config, null, null, null, null, "edpa", null, null, null, null),
                    new SubagentDelegateRail(config, null, null, null, null, "edpa", null, null, null));
            var names = List.of("call_mcp", "call_versatile", "call_subagent");
            for (int i = 0; i < names.size(); i++) {
                var ctx = child(parent, names.get(i), "blocked-" + i);
                Object blockedResult = Map.of("blocked", true);
                inputs(ctx).setToolResult(blockedResult);
                ctx.getExtra().put("_skip_tool", true);
                rails.get(i).beforeToolCall(ctx);
                rail.beforeToolCall(ctx);
                rails.get(i).afterToolCall(ctx);
                rail.afterToolCall(ctx);
                assertSame(blockedResult, inputs(ctx).getToolResult());
            }
            assertEquals(0, count("tool_start"));
            assertEquals(0, count("tool_end"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void sameNameCallsCloseIndependentlyAndDoNotExposeRawDescription() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var first = child(parent, "call_mcp", "one");
            var second = child(parent, "call_mcp", "two");
            rail.beforeToolCall(first);
            rail.beforeToolCall(second);
            rail.afterToolCall(second);
            rail.afterToolCall(first);
            rail.afterToolCall(first);
            assertEquals(2, count("tool_start"));
            assertEquals(List.of("two", "one"), events.stream().filter(e -> "tool_end".equals(e.get("event")))
                    .map(e -> e.get("tool_call_id")).toList());
            assertFalse(events.stream().anyMatch(e -> "PRIVATE INPUT".equals(e.get("content"))));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void technicalFailureClosesOnlyItsAttempt() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var failed = child(parent, "call_mcp", "failed");
            var healthy = child(parent, "call_mcp", "healthy");
            rail.beforeToolCall(failed);
            rail.beforeToolCall(healthy);
            failed.setException(new IllegalStateException("technical"));
            rail.onToolException(failed);
            assertEquals(0, count("tool_end"));
            assertEquals(0, count("conversation_end"));
            rail.afterToolCall(failed);
            rail.afterToolCall(healthy);
            rail.afterInvoke(parent);
            List<?> types = events.stream().map(e -> e.get("event")).toList();
            assertEquals(2, count("tool_end"));
            assertEquals(1, count("error_event"));
            assertEquals("conversation_end", types.get(types.size() - 1));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void afterInvokeRemovesOnlyClosedCallsOwnedByCurrentLogicalRequest() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var invocation = EdpaInvocationEventState.get(parent).orElseThrow();
            var current = child(parent, "call_mcp", "current");
            rail.beforeToolCall(current);
            var currentKey = EdpaInvocationEventState.attempt(current).orElseThrow().key();
            rail.afterToolCall(current);

            var otherKey = new LegacyToolCallStateManager.CallKey(invocation.sessionId, "other-request", "other");
            var other = invocation.manager.tryOpenLegacyCall(
                    new LegacyToolCallStateManager.OpenCall().key(otherKey).binding(invocation.backend)
                            .expected(null).retry(0).tool("call_mcp").intent("").description("").waiting(false));
            assertEquals(LegacyToolCallStateManager.Effect.START, other.effect());
            assertEquals(LegacyToolCallStateManager.Effect.END,
                    invocation.manager.tryCloseLegacyCall(otherKey, invocation.backend, other.state(), null).effect());

            rail.afterInvoke(parent);
            assertTrue(invocation.manager.read(currentKey, invocation.backend).isEmpty());
            assertEquals(LegacyToolCallState.Stage.CLOSED,
                    invocation.manager.read(otherKey, invocation.backend).orElseThrow().stage());
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void takeoverFailureBeforeEventRailClosesAndAllowsRealRetry() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var ctx = child(parent, "call_mcp", "retry");
            EdpaInvocationEventState.markHandled(ctx);
            ctx.getExtra().put("_skip_tool", true);
            ctx.setException(new IllegalStateException("takeover failed before event callback"));
            rail.onToolException(ctx);
            rail.afterToolCall(ctx);
            assertEquals(1, count("tool_start"));
            assertEquals(1, count("tool_end"));
            assertFalse(EdpaInvocationEventState.blocked(ctx));
            ctx.setRetryAttempt(1);
            ctx.setException(null);
            EdpaInvocationEventState.markHandled(ctx);
            ctx.getExtra().put("_skip_tool", true);
            rail.beforeToolCall(ctx);
            rail.afterToolCall(ctx);
            rail.afterToolCall(ctx);
            assertEquals(2, count("tool_start"));
            assertEquals(2, count("tool_end"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void delegateBatchResumesAcrossRailInstancesWithoutDuplicateStarts() {
        EdpaEventRail firstRail = setup();
        EdpaEventRail secondRail = null;
        try {
            ToolInterruptionState interruption = suspendTwoDelegates(firstRail);
            assertThrows(IllegalStateException.class, () -> firstRail.beforeInvoke(parent()));
            assertSame(interruption,
                    state.get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY));
            when(session.getEnvs())
                    .thenReturn(
                    Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("wrong-task", Set.of("one", "two"))));
            assertThrows(IllegalStateException.class, () -> firstRail.beforeInvoke(parent()));
            when(session.getEnvs())
                    .thenReturn(
                    Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of("one", "two"))));
            secondRail = new EdpaEventRail(null, new SysScriptsConfig(), 0, 0);
            var resumedParent = parent();
            secondRail.beforeInvoke(resumedParent);
            state.remove(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY);
            for (String id : List.of("two", "one")) {
                var ctx = child(resumedParent, "call_subagent", id);
                EdpaInvocationEventState.claimDelegateResume(ctx, id);
                secondRail.beforeToolCall(ctx);
                secondRail.afterToolCall(ctx);
                assertThrows(IllegalStateException.class, () -> EdpaInvocationEventState
                        .claimDelegateResume(child(resumedParent, "call_subagent", id), id));
            }
            secondRail.afterInvoke(resumedParent);
            assertEquals(2, count("tool_start"));
            assertEquals(2, count("tool_end"));
            assertEquals(1, count("conversation_start"));
            assertEquals(1, count("conversation_end"));
            // A closed checkpoint left behind by Core may be cleared for a genuine next request.
            state.put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY, interruption);
            when(session.getEnvs())
                    .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("next-task", Set.of())));
            secondRail.beforeInvoke(parent());
            assertNull(state.get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY));
        } finally {
            firstRail.uninit(Object.class.cast(null));
            if (secondRail != null) {
                secondRail.uninit(Object.class.cast(null));
            }
        }
    }

    private ToolInterruptionState suspendTwoDelegates(EdpaEventRail rail) {
        when(session.getEnvs())
                .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of())));
        var parent = parent();
        rail.beforeInvoke(parent);
        Map<String, ToolInterruptEntry> entries = new LinkedHashMap<>();
        for (String id : List.of("one", "two")) {
            var ctx = child(parent, "call_subagent", id);
            var call = ToolCall.class.cast(inputs(ctx).getToolCall());
            InterruptRequest request = new InterruptRequest();
            request.getExtraFields().putAll(Map.of("_interrupt_kind", "a2a_delegate"));
            ToolInterruptEntry entry = new ToolInterruptEntry();
            entry.setToolCall(call);
            entry.setInterruptRequests(Map.of(call.getId(), request));
            entries.put(call.getId(), entry);
            ctx.setException(new ToolInterruptException(request, call));
            rail.onToolException(ctx);
            rail.afterToolCall(ctx);
        }
        rail.afterInvoke(parent);
        assertEquals(2, count("tool_start"));
        assertEquals(0, count("tool_end"));
        assertEquals(0, count("conversation_end"));
        ToolInterruptionState interruption = new ToolInterruptionState();
        interruption.setInterruptedTools(entries);
        state.put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY, interruption);
        return interruption;
    }

    @Test
    void delegateNormalizationFailureUsesNeutralEndAndClosesClaim() {
        EdpaEventRail rail = setup();
        var config = new EdpConfig();
        var delegate = new VersatileDelegateRail(config, null, null, null, null, "edpa", null, null, null, null);
        try {
            when(session.getEnvs())
                    .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of())));
            var parent = parent();
            rail.beforeInvoke(parent);
            var initial = child(parent, "call_versatile", "call");
            var interrupt = assertThrows(ToolInterruptException.class, () -> delegate.beforeToolCall(initial));
            initial.setException(interrupt);
            rail.onToolException(initial);
            delegate.afterToolCall(initial);
            rail.afterToolCall(initial);
            rail.afterInvoke(parent);
            var checkpoint = new ToolInterruptionState();
            ToolCall pendingCall = ToolCall.class.cast(inputs(initial).getToolCall());
            ToolInterruptEntry entry = new ToolInterruptEntry();
            entry.setToolCall(pendingCall);
            entry.setInterruptRequests(Map.of(pendingCall.getId(), interrupt.getRequest()));
            checkpoint.setInterruptedTools(Map.of(pendingCall.getId(), entry));
            state.put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY, checkpoint);
            when(session.getEnvs())
                    .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of("call"))));
            var resumed = parent();
            rail.beforeInvoke(resumed);
            state.remove(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY);
            var ctx = child(resumed, "call_versatile", "call");
            ctx.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                    Map.of("call", Map.of("status", "success")));
            delegate.beforeToolCall(ctx);
            rail.beforeToolCall(ctx);
            var spyInputs = spy(inputs(ctx));
            ctx.setInputs(spyInputs);
            doThrow(new IllegalStateException("normalization failed")).when(spyInputs).setToolResult(any());
            delegate.afterToolCall(ctx);
            assertNotNull(ctx.getException());
            rail.afterToolCall(ctx);
            rail.afterInvoke(resumed);
            assertEquals(1, count("tool_start"));
            assertEquals(1, count("tool_end"));
            assertEquals("ended call_versatile", events.stream().filter(e -> "tool_end".equals(e.get("event")))
                    .findFirst().orElseThrow().get("content"));
            assertEquals(1, count("error_event"));
            assertEquals(1, count("conversation_end"));
            assertFalse(EdpaInvocationEventState.get(resumed).orElseThrow().waiting());
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void preBlockedAndUnknownControlDoNotInventLegacyEvents() {
        EdpaEventRail rail = setup();
        try {
            var parent = parent();
            rail.beforeInvoke(parent);
            var blocked = child(parent, "call_mcp", "blocked");
            blocked.getExtra().put("_skip_tool", true);
            rail.beforeToolCall(blocked);
            rail.afterToolCall(blocked);
            var unknown = child(parent, "call_subagent", "unknown");
            InterruptRequest request = new InterruptRequest();
            request.putExtraField("_interrupt_kind", "other");
            unknown.setException(new ToolInterruptException(request, null));
            rail.onToolException(unknown);
            rail.afterToolCall(unknown);
            assertEquals(0, count("tool_start"));
            assertEquals(0, count("tool_end"));
            assertEquals(0, count("interrupt_start"));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void nativeRemoteToolsDoNotRequireLegacyCallState() {
        EdpaEventRail rail = setup();
        try {
            InterruptRequest request = new InterruptRequest();
            request.getExtraFields().putAll(Map.of("_interrupt_kind", "a2a_delegate"));
            var call = ToolCall.builder().id("native").name("other_remote_agent").build();
            var checkpoint = new ToolInterruptionState();
            ToolCall pendingCall = ToolCall.class.cast(call);
            ToolInterruptEntry entry = new ToolInterruptEntry();
            entry.setToolCall(pendingCall);
            entry.setInterruptRequests(Map.of(pendingCall.getId(), request));
            checkpoint.setInterruptedTools(Map.of(pendingCall.getId(), entry));
            state.put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY, checkpoint);
            when(session.getEnvs())
                    .thenReturn(
                    Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of("native"))));
            assertDoesNotThrow(() -> rail.beforeInvoke(parent()));
            assertSame(checkpoint,
                    state.get(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY));
        } finally {
            rail.uninit(Object.class.cast(null));
        }
    }

    @Test
    void askUserInterruptAndResumeUseTheSameToolCallId() {
        for (String id : new String[] {null, "", " ", "model-call"}) {
            ToolCall call = ToolCall.builder().id(id).name("ask_user").arguments("{}").build();
            ToolCallInputs inputs = new ToolCallInputs();
            inputs.setToolCall(call);
            inputs.setToolName("ask_user");
            inputs.setToolArgs(Map.of("question", "continue?"));
            AgentCallbackContext callback = AgentCallbackContext.builder().inputs(inputs).build();
            AskUserTemplateRail rail = new AskUserTemplateRail(null, null);
            ToolInterruptException failure = assertThrows(ToolInterruptException.class,
                    () -> rail.beforeToolCall(callback));
            String expectedId = "model-call".equals(id) ? id : "ask_user_interrupt";
            assertEquals(expectedId, call.getId());
            assertEquals(expectedId, ToolCallInterruptRequest.fromToolCall(failure.getRequest(),
                    failure.getToolCall().orElseThrow()).getToolCallId());
            callback.getExtra().put(InterruptConstants.RESUME_USER_INPUT_KEY, Map.of(expectedId, "yes"));
            rail.beforeToolCall(callback);
            assertEquals("yes", assertInstanceOf(Map.class, inputs.getToolResult()).get("user_response"));
        }
    }

    private static ToolCallInputs inputs(AgentCallbackContext ctx) {
        return assertInstanceOf(ToolCallInputs.class, ctx.getInputs());
    }
}
