/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.rail;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptEntry;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.edp.channel.ToolDataChannel;
import com.openjiuwen.edp.channel.ToolDataKeyFactory;
import com.openjiuwen.edp.config.EdpConfig;
import com.openjiuwen.edp.config.EdpaFakeRedisClient;
import com.openjiuwen.edp.config.EdpaRedisAccess;
import com.openjiuwen.edp.config.EdpaToolEventIngress;
import com.openjiuwen.edp.config.SysScriptsConfig;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Exercises cache injection through actual delegate/event callbacks, without a model or remote service.
 *
 * @since 2026-09-15
 */
class InjectedDescriptionLifecycleTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PRIVATE_TEXT = "SYNTHETIC_PRIVATE_DESCRIPTION ";

    private static final Logger LOGGER = createLogger();

    private final AgentSessionApi session = mock(AgentSessionApi.class);
    private final Map<String, Object> state = new HashMap<>();
    private final List<Map<?, ?>> events = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private ToolDataChannel channel;
    private EdpaEventRail eventRail;
    private VersatileDelegateRail delegate;
    private AgentCallbackContext parent;

    private static Logger createLogger() {
        Object logger = LoggerFactory.getLogger(EdpaEventRail.class);
        if (logger instanceof Logger log) {
            return log;
        }
        throw new IllegalStateException("Unexpected logger type");
    }

    @BeforeEach
    void setup() {
        // FEAT-053：透传通道与状态机经统一接口访问，先注入内存测试替身（无本地降级）
        EdpaRedisAccess.install(new EdpaFakeRedisClient());
        when(session.getSessionId()).thenReturn(UUID.randomUUID().toString());
        when(session.getState(anyString())).thenAnswer(i -> state.get(i.getArgument(0)));
        when(session.getEnvs())
                .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of())));
        doAnswer(i -> {
            state.putAll(i.getArgument(0));
            return i.getMock();
        }).when(session).updateState(anyMap());
        doAnswer(i -> {
            OutputSchema frame = i.getArgument(0);
            events.add(assertInstanceOf(Map.class, frame.getPayload()));
            return i.getMock();
        }).when(session).writeStream(any());
        logs.start();
        LOGGER.addAppender(logs);
        SysScriptsConfig scripts = new SysScriptsConfig();
        scripts.load("tool-scripts/synthetic-keywords.yaml");
        scripts.freezeIntentToolTexts();
        channel = new ToolDataChannel();
        eventRail = new EdpaEventRail(null, scripts, 0, 0);
        delegate = new VersatileDelegateRail(new EdpConfig(), null, channel, null, scripts,
                "synthetic-agent", null, null, null, null);
        parent = AgentCallbackContext.builder().session(session).build();
        eventRail.beforeInvoke(parent);
    }

    @AfterEach
    void cleanup() {
        LOGGER.detachAppender(logs);
        logs.stop();
        eventRail.uninit(Object.class.cast(null));
        EdpaRedisAccess.uninstall();
    }

    @Test
    void cachedDescriptionDrivesStartAndResumedEndWithoutLeaking() throws Exception {
        AgentCallbackContext initial = call(parent, "cached", Map.of("query_description", ""));
        String originalArguments = (ToolCall.class.cast(inputs(initial).getToolCall())).getArguments();
        cache(initial, PRIVATE_TEXT + "KEY_SECOND");
        ToolInterruptException interrupt = suspend(initial);
        assertTrue(interrupt.getRequest().getMessage().contains(PRIVATE_TEXT + "KEY_SECOND"));
        assertEquals("SECOND_START", content("tool_start", "cached"));
        assertEquals(PRIVATE_TEXT + "KEY_SECOND",
                EdpaInvocationEventState.attempt(initial).orElseThrow().state().queryDescription());
        assertEquals("", assertInstanceOf(Map.class, inputs(initial).getToolArgs()).get("query_description"));
        assertEquals(originalArguments, (ToolCall.class.cast(inputs(initial).getToolCall())).getArguments());
        eventRail.afterInvoke(parent);
        assertEquals(0, count("tool_end"));
        assertEquals(0, count("conversation_end"));

        ToolInterruptionState checkpoint = new ToolInterruptionState();
        ToolCall pendingCall = ToolCall.class.cast(inputs(initial).getToolCall());
        ToolInterruptEntry entry = new ToolInterruptEntry();
        entry.setToolCall(pendingCall);
        entry.setInterruptRequests(Map.of(pendingCall.getId(), interrupt.getRequest()));
        checkpoint.setInterruptedTools(Map.of(pendingCall.getId(), entry));
        state.put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY, checkpoint);
        cache(initial, PRIVATE_TEXT + "KEY_FIRST");
        when(session.getEnvs())
                .thenReturn(Map.of(EdpaToolEventIngress.ENV_KEY, new EdpaToolEventIngress("task", Set.of("cached"))));
        AgentCallbackContext resumed = AgentCallbackContext.builder().session(session).build();
        eventRail.beforeInvoke(resumed);
        state.remove(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.INTERRUPTION_KEY);
        AgentCallbackContext next = call(resumed, "cached", Map.of("query_description", "KEY_FIRST"));
        next.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                Map.of("cached", Map.of("status", "success")));
        delegate.beforeToolCall(next);
        eventRail.beforeToolCall(next);
        delegate.afterToolCall(next);
        assertNull(next.getException());
        eventRail.afterToolCall(next);
        eventRail.afterToolCall(next);
        eventRail.afterInvoke(resumed);
        assertEquals("SECOND_END", content("tool_end", "cached"));
        assertEquals(1, count("tool_start"));
        assertEquals(1, count("tool_end"));
        assertEquals(1, count("conversation_end"));
        assertFalse(events.stream().anyMatch(e -> String.valueOf(e.get("content")).contains(PRIVATE_TEXT)));
        assertFalse(logs.list.stream().anyMatch(e -> e.getFormattedMessage().contains(PRIVATE_TEXT)));
        assertTrue(logs.list.stream().allMatch(e -> e.getThrowableProxy() == null));
    }

    @Test
    void explicitDescriptionWinsAndAnotherCallWithoutCacheUsesDefault() throws Exception {
        AgentCallbackContext explicit = call(parent, "explicit", Map.of("query_description", "KEY_FIRST"));
        cache(explicit, PRIVATE_TEXT + "KEY_SECOND");
        ToolInterruptException interrupt = suspend(explicit);
        assertFalse(interrupt.getRequest().getMessage().contains(PRIVATE_TEXT));
        assertEquals("FIRST_START", content("tool_start", "explicit"));
        cache(explicit, "");
        AgentCallbackContext empty = call(parent, "empty", Map.of("query_description", ""));
        suspend(empty);
        assertEquals("DEFAULT_START", content("tool_start", "empty"));
        assertEquals(2, count("tool_start"));
    }

    @Test
    void absentNullAndWhitespaceDescriptionsUseCache() throws Exception {
        List<Map<String, Object>> variants = new ArrayList<>();
        variants.add(Map.of());
        Map<String, Object> nullDescription = new HashMap<>();
        nullDescription.put("query_description", null);
        variants.add(nullDescription);
        variants.add(Map.of("query_description", "  "));
        for (int i = 0; i < variants.size(); i++) {
            AgentCallbackContext ctx = call(parent, "blank-" + i, variants.get(i));
            cache(ctx, PRIVATE_TEXT + "KEY_SECOND");
            suspend(ctx);
            assertEquals("SECOND_START", content("tool_start", "blank-" + i));
        }
    }

    @Test
    void injectedDescriptionCannotBeReusedByDifferentCallOrRetry() throws Exception {
        AgentCallbackContext initial = call(parent, "retry", Map.of("query_description", ""));
        cache(initial, PRIVATE_TEXT + "KEY_SECOND");
        suspend(initial);
        ToolCallInputs otherInputs = inputs(call(parent, "other", Map.of()));
        assertTrue(VersatileDelegateRail.eventQueryDescription(initial, otherInputs).isEmpty());
        initial.setRetryAttempt(1);
        assertTrue(VersatileDelegateRail.eventQueryDescription(initial, inputs(initial)).isEmpty());
        initial.getExtra().put("_skip_tool", true);
        delegate.beforeToolCall(initial);
        initial.setRetryAttempt(0);
        assertTrue(VersatileDelegateRail.eventQueryDescription(initial, inputs(initial)).isEmpty());
    }

    private AgentCallbackContext call(AgentCallbackContext owner, String id, Map<String, Object> description)
            throws Exception {
        Map<String, Object> args = new HashMap<>(description);
        args.put("query_intent", "sample_flow");
        ToolCall call = ToolCall.builder().id(id).name("call_versatile")
                .arguments(JSON.writeValueAsString(args)).build();
        ToolCallInputs fixtureTool1 = new ToolCallInputs();
        fixtureTool1.setToolCall(call);
        fixtureTool1.setToolName("call_versatile");
        fixtureTool1.setToolArgs(args);
        return AgentCallbackContext.builder().session(session).extra(new HashMap<>(owner.getExtra()))
                .inputs(fixtureTool1)
                .build();
    }

    private void cache(AgentCallbackContext ctx, String value) {
        channel.store(ToolDataKeyFactory.fromContext(ctx, null, "synthetic-agent"),
                "mcp_to_versatile_information", value);
    }

    private ToolInterruptException suspend(AgentCallbackContext ctx) {
        ToolInterruptException interrupt = assertThrows(ToolInterruptException.class,
                () -> delegate.beforeToolCall(ctx));
        ctx.setException(interrupt);
        eventRail.onToolException(ctx);
        delegate.afterToolCall(ctx);
        eventRail.afterToolCall(ctx);
        return interrupt;
    }

    private static ToolCallInputs inputs(AgentCallbackContext ctx) {
        return assertInstanceOf(ToolCallInputs.class, ctx.getInputs());
    }

    private String content(String event, String id) {
        return events.stream().filter(e -> event.equals(e.get("event")) && id.equals(e.get("tool_call_id")))
                .map(e -> String.valueOf(e.get("content"))).findFirst().orElseThrow();
    }

    private long count(String event) {
        return events.stream().filter(e -> event.equals(e.get("event"))).count();
    }
}
