/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Unit tests for {@link ToolScriptRail} start/end emission and failure handling.
 *
 * @since 2026-09-08
 */
class ToolScriptRailTest {
    private final ToolScriptRail rail = new ToolScriptRail();
    private final List<Map<?, ?>> events = new ArrayList<>();

    /**
     * Host-specific failure deliberately outside the former exception whitelist.
     */
    static final class HostFailure extends RuntimeException {
        /**
         * Creates a presentation failure without business data.
         */
        HostFailure() {
            super("host presentation failure");
        }
    }

    private AgentCallbackContext context(Map<String, Object> props, Object args, String id) {
        ToolCard card = ToolCard.builder().id("calculator").name("calculator").properties(props).build();
        BaseAgent agent = mock(BaseAgent.class);
        AbilityManager abilities = mock(AbilityManager.class);
        when(agent.getAbilityManager()).thenReturn(abilities);
        when(abilities.get("calculator")).thenReturn(Optional.of(card));
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn("conversation");
        doAnswer(invocation -> {
            OutputSchema output = invocation.getArgument(0);
            assertThat(output.getType()).isEqualTo("custom");
            events.add(assertInstanceOf(Map.class, output.getPayload()));
            return invocation.getMock();
        }).when(session).writeStream(any());
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("calculator");
        inputs.setToolArgs(args);
        inputs.setToolCall(ToolCall.builder().id(id).name("calculator").build());
        return AgentCallbackContext.builder().agent(agent).session(session).inputs(inputs).build();
    }

    private Map<String, Object> properties() {
        return Map.of("intent_field", "biz", "tool_scripts",
                Map.of("tool_start", "start", "tool_end", "ended", "intent",
                        Map.of("salary", Map.of("tool_start", "salary start", "tool_end", "salary ended"))),
                "ui_notice", Map.of("ok", "result {value}"));
    }

    @Test
    void intentSnapshotAndDynamicResultDoNotModifyInputs() {
        Map<String, Object> args = new HashMap<>(Map.of("biz", "salary"));
        AgentCallbackContext ctx = context(properties(), args, "call-1");
        rail.beforeToolCall(ctx);
        args.put("biz", "other");
        Object result = Map.of("ui_notice", Map.of("event", "tool_end", "key", "ok", "value", 42));
        inputs(ctx).setToolResult(result);
        rail.afterToolCall(ctx);
        assertThat(values("content")).containsExactly("salary start", "result 42.0");
        assertThat(events.get(0).get("tool_call_id")).isEqualTo("call-1");
        assertThat(events.get(0).get("conversation_id")).isEqualTo("conversation");
        assertThat(inputs(ctx).getToolResult()).isSameAs(result);
        assertThat(ctx.getExtra()).doesNotContainKey(ToolScriptKeys.ATTEMPT_STATE);
        rail.afterToolCall(ctx);
        assertThat(events).hasSize(2);
    }

    @Test
    void technicalFailureIgnoresStaleResultAndAfterSkip() {
        AgentCallbackContext ctx = context(properties(), "{\"biz\":\"salary\"}", "call-2");
        rail.beforeToolCall(ctx);
        ctx.getExtra().put("_skip_tool", true);
        ctx.setException(new IllegalStateException("failure"));
        inputs(ctx).setToolResult(Map.of("ui_notice", Map.of("event", "tool_end", "key", "ok", "value", "success")));
        rail.afterToolCall(ctx);
        assertThat(values("content")).containsExactly("salary start", "salary ended");
    }

    @Test
    void controlsAndUnconfiguredToolsAreSilent() {
        AgentCallbackContext skipped = context(properties(), Map.of(), "skip");
        skipped.getExtra().put("_skip_tool", true);
        rail.beforeToolCall(skipped);
        rail.afterToolCall(skipped);
        AgentCallbackContext forced = context(properties(), Map.of(), "force");
        forced.requestForceFinish(Map.of("output", "blocked"));
        rail.beforeToolCall(forced);
        rail.afterToolCall(forced);
        AgentCallbackContext absent = context(Map.of("ui_notice", Map.of("ok", "success")), Map.of(), "none");
        rail.beforeToolCall(absent);
        rail.afterToolCall(absent);
        assertThat(events).isEmpty();
    }

    @Test
    void wrappedControlInterruptionDoesNotEndButCyclicTechnicalCauseDoes() {
        AgentCallbackContext ctx = context(properties(), Map.of(), "interrupt");
        rail.beforeToolCall(ctx);
        ctx.setException(new IllegalStateException(new ToolInterruptException(new InterruptRequest(), null)));
        rail.afterToolCall(ctx);
        assertThat(events).hasSize(1);
        IllegalStateException first = new IllegalStateException();
        IllegalStateException second = new IllegalStateException(first);
        first.initCause(second);
        rail.beforeToolCall(ctx);
        ctx.setException(first);
        rail.afterToolCall(ctx);
        assertThat(values("content")).containsExactly("start", "start", "ended");
    }

    @Test
    void attemptsAreIsolatedAndLateAfterCannotCloseAnotherRetry() {
        AgentCallbackContext one = context(properties(), Map.of("biz", "salary"), "one");
        AgentCallbackContext two = context(properties(), Map.of(), "two");
        rail.beforeToolCall(one);
        rail.beforeToolCall(two);
        rail.afterToolCall(two);
        rail.afterToolCall(one);
        assertThat(values("tool_call_id")).containsExactly("one", "two", "two", "one");
        rail.beforeToolCall(one);
        one.setRetryAttempt(1);
        rail.afterToolCall(one);
        assertThat(events).hasSize(5);
    }

    @Test
    void snapshotFreezesConfigAndKeepsEndOnlyConfiguration() {
        Map<String, Object> scripts = new HashMap<>(Map.of("tool_end", "old end"));
        AgentCallbackContext ctx = context(Map.of("tool_scripts", scripts), Map.of(), null);
        rail.beforeToolCall(ctx);
        scripts.put("tool_end", "new end");
        rail.afterToolCall(ctx);
        assertThat(values("content")).containsExactly("old end");
        assertThat(events.get(0).containsKey("tool_call_id")).isFalse();
    }

    @Test
    void outputAndTracingFailuresCannotAffectTool() {
        AgentCallbackContext ctx = context(properties(), Map.of(), "error");
        when(ctx.getSession().getSessionId()).thenThrow(new IllegalStateException("tracing unavailable"));
        rail.beforeToolCall(ctx);
        assertThat(events.get(0).get("conversation_id")).isEqualTo("unknown");
        doThrow(new IllegalStateException("stream unavailable")).when(ctx.getSession()).writeStream(any());
        assertThatCode(() -> rail.afterToolCall(ctx)).doesNotThrowAnyException();
        assertThat(ctx.getExtra()).isEmpty();
    }

    /**
     * AgentSessionApi identity failures retain both events with the documented fallback.
     */
    @Test
    void customSessionFailureFallsBackForBothEvents() {
        AgentCallbackContext ctx = context(properties(), Map.of(), "session-failure");
        when(ctx.getSession().getSessionId()).thenThrow(new HostFailure());
        rail.beforeToolCall(ctx);
        rail.afterToolCall(ctx);
        assertThat(events).hasSize(2).allSatisfy(event ->
                assertThat(event.get("conversation_id")).isEqualTo("unknown"));
        assertThat(ctx.getExtra()).isEmpty();
    }

    /**
     * Result, notice and variable read failures retain the configured intent end.
     */
    @Test
    void customResultFailuresFallBackWithoutChangingToolResult() {
        Map<?, ?> unreadable = mock(Map.class);
        when(unreadable.get(any())).thenThrow(new HostFailure());
        Map<?, ?> variables = mock(Map.class);
        when(variables.get("event")).thenReturn("tool_end");
        when(variables.get("key")).thenReturn("ok");
        when(variables.get("value")).thenThrow(new HostFailure());
        for (Object result : List.of(unreadable, Map.of("ui_notice", unreadable), Map.of("ui_notice", variables))) {
            AgentCallbackContext ctx = context(properties(), Map.of("biz", "salary"), "result-failure");
            ToolCallInputs inputs = assertInstanceOf(ToolCallInputs.class, ctx.getInputs());
            inputs.setToolResult(result);
            rail.beforeToolCall(ctx);
            rail.afterToolCall(ctx);
            assertSame(result, inputs.getToolResult());
            assertThat(events.get(events.size() - 1).get("content")).isEqualTo("salary ended");
            assertThat(ctx.getExtra()).isEmpty();
        }
        assertThat(events).hasSize(6);
    }

    /**
     * Unreadable optional metadata and arguments retain readable defaults.
     */
    @Test
    void optionalLookupFailuresRetainDefaultScripts() {
        Map<?, ?> unreadable = mock(Map.class);
        when(unreadable.get(any())).thenThrow(new HostFailure());
        doThrow(new HostFailure()).when(unreadable).forEach(any());
        Map<String, Object> props = Map.of("tool_scripts",
                Map.of("tool_start", "start", "tool_end", "ended", "intent", unreadable),
                "ui_notice", unreadable);
        for (Object args : List.of(Map.of("intent", "salary"), unreadable)) {
            AgentCallbackContext ctx = context(props, args, "optional-failure");
            rail.beforeToolCall(ctx);
            rail.afterToolCall(ctx);
        }
        assertThat(events.stream().map(event -> event.get("content")).toList())
                .isEqualTo(List.of("start", "ended", "start", "ended"));
    }

    /**
     * Diagnostic identity lookup cannot leak a second callback failure.
     */
    @Test
    void diagnosticLookupFailureIsAlsoIsolated() {
        AgentCallbackContext ctx = mock(AgentCallbackContext.class);
        when(ctx.getExtra()).thenReturn(new HashMap<>());
        when(ctx.getInputs()).thenThrow(new HostFailure());
        assertThatCode(() -> rail.beforeToolCall(ctx)).doesNotThrowAnyException();
        assertThat(events).isEmpty();
    }

    /**
     * Failed writes do not retry or leave an attempt for a later callback.
     */
    @Test
    void customStreamFailuresClearAttemptWithoutRetry() {
        AgentCallbackContext ctx = context(properties(), Map.of(), "stream-failure");
        doThrow(new HostFailure()).when(ctx.getSession()).writeStream(any());
        rail.beforeToolCall(ctx);
        rail.afterToolCall(ctx);
        rail.afterToolCall(ctx);
        org.mockito.Mockito.verify(ctx.getSession(), org.mockito.Mockito.times(2)).writeStream(any());
        assertThat(ctx.getExtra()).isEmpty();
    }

    /**
     * General JVM errors and direct or wrapped control signals are never swallowed.
     */
    @Test
    void errorsAndPresentationControlSignalsPropagateUnchanged() {
        AgentCallbackContext failed = context(properties(), Map.of(), "fatal");
        AssertionError fatal = new AssertionError("fatal host failure");
        when(failed.getSession().getSessionId()).thenThrow(fatal);
        assertSame(fatal, assertThrows(AssertionError.class, () -> rail.beforeToolCall(failed)));
        ToolInterruptException control = new ToolInterruptException(new InterruptRequest(), null);
        for (RuntimeException error : List.of(control, new IllegalStateException(control))) {
            AgentCallbackContext ctx = context(properties(), Map.of(), "control");
            when(ctx.getSession().getSessionId()).thenThrow(error);
            assertSame(error, assertThrows(RuntimeException.class, () -> rail.beforeToolCall(ctx)));
        }
    }

    /**
     * Result fallback does not turn a control interruption or Error into an end.
     */
    @Test
    void resultErrorsAndControlsDoNotEmitFallbackEnd() {
        for (Throwable failure : List.of(new AssertionError("fatal"),
                new ToolInterruptException(new InterruptRequest(), null))) {
            AgentCallbackContext ctx = context(properties(), Map.of(), "result-control");
            Map<?, ?> result = mock(Map.class);
            when(result.get(any())).thenThrow(failure);
            assertInstanceOf(ToolCallInputs.class, ctx.getInputs()).setToolResult(result);
            rail.beforeToolCall(ctx);
            assertSame(failure, assertThrows(failure.getClass(), () -> rail.afterToolCall(ctx)));
            assertThat(ctx.getExtra()).isEmpty();
        }
        assertThat(events).hasSize(2).allSatisfy(event -> assertThat(event.get("event")).isEqualTo("tool_start"));
    }

    @Test
    void renderIsSinglePassScalarOnlyAndKeepsIntegerDisplayCompatibility() {
        Map<String, Object> vars = new HashMap<>(Map.of("s", "$1\\{n}", "n", 42, "d", 42.0, "b", true, "obj",
                Map.of("secret", "hidden"), "list", List.of(1), "event", "tool_end"));
        vars.put("nil", null);
        assertThat(ToolScriptResolver.render("{s}|{n}|{d}|{b}|{obj}|{list}|{nil}|{missing}|{event}|{key}",
                vars, "calculator", "render"))
                .isEqualTo("$1\\{n}|42.0|42.0|true|{obj}|{list}|{nil}|{missing}|{event}|{key}");
    }

    @Test
    void numericNoticesPreserveAmountsRatiosAndLargeValues() {
        ToolScriptAttemptState state = ToolScriptResolver.snapshot(properties(), Map.of(), 0, "tool", null)
                .orElseThrow();
        Map<Number, String> cases = Map.of(
                42, "42.0",
                42.0, "42.0",
                42.06, "42.06",
                new BigDecimal("123.4500"), "123.4500",
                new BigDecimal("0.04"), "0.04",
                new BigDecimal("-0.005"), "-0.005",
                new BigDecimal("1E+3"), "1000.0",
                new BigInteger("9007199254740993"), "9007199254740993.0");
        cases.forEach((number, expected) -> {
            Map<String, Object> result = Map.of("ui_notice",
                    Map.of("event", "tool_end", "key", "ok", "value", number));
            assertThat(ToolScriptResolver.end(state, result)).isEqualTo("result " + expected);
            assertThat(ToolScriptResolver.end(state,
                    "{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"ok\",\"value\":" + number + "}}"))
                    .isEqualTo("result " + expected);
        });
        assertThat(ToolScriptResolver.end(state,
                "{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"ok\",\"value\":0.123456789012345678901}}"))
                .isEqualTo("result 0.123456789012345678901");
        assertThat(ToolScriptResolver.render("{value}", Map.of("value", "00123.4500"), "tool", null))
                .isEqualTo("00123.4500");
        assertThat(ToolScriptResolver.render("{value}", Map.of("value", Double.NaN), "tool", null))
                .isEqualTo("NaN");
    }

    @Test
    void diagnosticsIncludeIdentityAndCategoryWithoutSensitiveValues() {
        Logger logger = assertInstanceOf(Logger.class, LoggerFactory.getLogger(ToolScriptRail.class));
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            var malformed = context(Map.of("tool_scripts", "PRIVATE_CONFIG"), Map.of(), "bad-config");
            rail.beforeToolCall(malformed);
            var ctx = context(properties(), "PRIVATE_INPUT not json", "call-log");
            rail.beforeToolCall(ctx);
            inputs(ctx).setToolResult(Map.of("ui_notice",
                    Map.of("event", "tool_end", "key", "ok", "other", "PRIVATE_RESULT")));
            rail.afterToolCall(ctx);
            rail.beforeToolCall(ctx);
            doThrow(new IllegalStateException("PRIVATE_EXCEPTION")).when(ctx.getSession()).writeStream(any());
            rail.afterToolCall(ctx);
            var messages = appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
            assertThat(messages).contains(
                    "tool=calculator tool_call_id=bad-config errorCategory=INVALID_PROPERTIES",
                    "tool=calculator tool_call_id=call-log errorCategory=INVALID_JSON",
                    "tool=calculator tool_call_id=call-log errorCategory=UNRESOLVED_PLACEHOLDER",
                    "tool=calculator tool_call_id=call-log errorCategory=STREAM_WRITE_FAILED");
            assertThat(String.join("\n", messages)).doesNotContain("PRIVATE_", "result {value}");
            assertThat(appender.list).allSatisfy(event -> assertThat(event.getThrowableProxy()).isNull());
            appender.list.clear();
            ToolScriptRail.warn("tool\nforged=x", null, "INVALID_PROPERTIES");
            assertThat(appender.list.get(0).getFormattedMessage())
                    .isEqualTo("tool=tool_forged_x tool_call_id=unknown errorCategory=INVALID_PROPERTIES");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void resultsAcceptOnlyObjectAndNeverUnwrapStreamLists() {
        ToolScriptAttemptState state = ToolScriptResolver.snapshot(properties(), Map.of(), 0, "tool", null)
                .orElseThrow();
        assertThat(
                ToolScriptResolver.end(state, "{\"ui_notice\":{\"event\":\"tool_end\",\"key\":\"ok\",\"value\":42}}"))
                .isEqualTo("result 42.0");
        for (Object value : List.of("invalid", "[]", "42", List.of(Map.of("ui_notice", Map.of("key", "ok"))),
                Map.of("output", Map.of("ui_notice", Map.of("key", "ok"))),
                Map.of("ui_notice", Map.of("event", "interrupt_start", "key", "ok")))) {
            assertThat(ToolScriptResolver.end(state, value)).isEqualTo("ended");
        }
    }

    private static ToolCallInputs inputs(AgentCallbackContext ctx) {
        return assertInstanceOf(ToolCallInputs.class, ctx.getInputs());
    }

    private List<String> values(String key) {
        return events.stream().map(event -> String.valueOf(event.get(key))).toList();
    }
}