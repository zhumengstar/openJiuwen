/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolscripts;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.session.AgentSession;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Integration checks for tool script rail execution against real core dispatch.
 *
 * @since 2026-09-08
 */
class ToolScriptExecutionTest {
    @Test
    void streamFailuresDoNotPreventRealToolExecutionOrChangeResult() {
        String sid = UUID.randomUUID().toString();
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(sid).name("tool-script-test").build());
        AgentSessionApi session = mock(AgentSessionApi.class);
        when(session.getSessionId()).thenReturn(sid);
        AtomicInteger writes = new AtomicInteger();
        doAnswer(invocation -> {
            writes.incrementAndGet();
            throw new ToolScriptRailTest.HostFailure();
        }).when(session).writeStream(any());
        AtomicInteger executions = new AtomicInteger();
        ToolCard card = toolCard(sid);
        agent.getAbilityManager().add(card);
        agent.getAbilityManager().registerSessionTool(sid, tool(card, executions));
        ToolScriptRail scripts = new ToolScriptRail();
        agent.registerRail(scripts);
        try {
            var ctx = AgentCallbackContext.builder().agent(agent).session(session).build();
            var results = agent.getAbilityManager().execute(ctx,
                    List.of(ToolCall.builder().id("stream-failure").name("test_tool").arguments("{}").build()),
                    session, true);
            assertEquals(1, executions.get());
            assertEquals(1, results.size());
            assertEquals(Map.of("ui_notice", Map.of("event", "tool_end", "key", "ok", "n", 42)),
                    results.get(0).result());
            assertEquals(2, writes.get());
        } finally {
            agent.unregisterRail(scripts);
        }
    }

    /**
     * Unreadable card metadata cannot prevent real Core execution.
     */
    @Test
    void unreadablePropertiesDoNotPreventRealToolExecution() {
        String sid = UUID.randomUUID().toString();
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(sid).name("tool-script-test").build());
        List<Map<?, ?>> events = new CopyOnWriteArrayList<>();
        AgentSessionApi session = session(sid, events);
        AtomicInteger executions = new AtomicInteger();
        ToolCard card = toolCard(sid);
        card.setProperties(new java.util.HashMap<>() {
            @Override
            public boolean containsKey(Object key) {
                throw new ToolScriptRailTest.HostFailure();
            }
        });
        agent.getAbilityManager().add(card);
        agent.getAbilityManager().registerSessionTool(sid, tool(card, executions));
        ToolScriptRail scripts = new ToolScriptRail();
        agent.registerRail(scripts);
        try {
            var ctx = AgentCallbackContext.builder().agent(agent).session(session).build();
            var results = agent.getAbilityManager().execute(ctx,
                    List.of(ToolCall.builder().id("bad-properties").name("test_tool").arguments("{}").build()),
                    session, true);
            assertEquals(1, executions.get());
            assertEquals(Map.of("ui_notice", Map.of("event", "tool_end", "key", "ok", "n", 42)),
                    results.get(0).result());
            assertEquals(0, events.size());
        } finally {
            agent.unregisterRail(scripts);
        }
    }

    @Test
    void realCoreDispatchKeepsParallelCallsAndFailureEndIndependent() {
        String sid = UUID.randomUUID().toString();
        ReActAgent agent = new ReActAgent(AgentCard.builder().id(sid).name("tool-script-test").build());
        List<Map<?, ?>> events = new CopyOnWriteArrayList<>();
        AtomicInteger executions = new AtomicInteger();
        AgentSessionApi session = session(sid, events);
        ToolCard card = toolCard(sid);
        LocalFunction tool = tool(card, executions);
        agent.getAbilityManager().add(card);
        agent.getAbilityManager().registerSessionTool(sid, tool);
        ToolScriptRail scripts = new ToolScriptRail();
        AgentRail block = blockingRail();
        agent.registerRail(block);
        agent.registerRail(scripts);
        try {
            var ctx = AgentCallbackContext.builder().agent(agent).session(session).build();
            var result = agent.getAbilityManager().execute(ctx,
                    List.of(ToolCall.builder().id("normal").name("test_tool").arguments("{}").build(),
                            ToolCall.builder().id("failed").name("test_tool").arguments("{\"fail\":true}").build(),
                            ToolCall.builder().id("blocked").name("test_tool").arguments("{}").build()),
                    session, true);
            assertEquals(3, result.size());
            assertEquals(2, executions.get());
            assertEquals(4, events.size());
            assertFalse(events.stream().anyMatch(e -> "blocked".equals(e.get("tool_call_id"))));
            assertEquals(List.of("start", "result 42.0"), events.stream()
                    .filter(e -> "normal".equals(e.get("tool_call_id"))).map(e -> e.get("content")).toList());
            assertEquals(List.of("start", "ended"), events.stream().filter(e -> "failed".equals(e.get("tool_call_id")))
                    .map(e -> e.get("content")).toList());
        } finally {
            agent.unregisterRail(scripts);
            agent.unregisterRail(block);
        }
    }

    private AgentSessionApi session(String sid, List<Map<?, ?>> events) {
        AgentSessionApi session = new AgentSession() {
            /**
             * Returns the session identifier used by the test.
             *
             * @return test session identifier
             */
            @Override
            public String getSessionId() {
                return sid;
            }

            /**
             * Returns an empty state value for this lightweight test session.
             *
             * @param key state key
             * @return empty optional marker
             */
            @Override
            public Object getState(String key) {
                return java.util.Optional.empty();
            }

            /**
             * Accepts state updates without persistence for this test session.
             *
             * @param state state update values
             */
            @Override
            public void updateState(Map<String, Object> state) {
                return;
            }

            /**
             * Captures custom stream payloads emitted by the rail under test.
             *
             * @param value stream payload
             */
            @Override
            public void writeStream(Object value) {
                OutputSchema output = assertInstanceOf(OutputSchema.class, value);
                events.add(assertInstanceOf(Map.class, output.getPayload()));
            }
        };
        return session;
    }

    private ToolCard toolCard(String sid) {
        ToolCard card = ToolCard
                .builder().id(sid + ":tool").name("test_tool").properties(Map.of("tool_scripts",
                        Map.of("tool_start", "start", "tool_end", "ended"), "ui_notice", Map.of("ok", "result {n}")))
                .build();
        return card;
    }

    private LocalFunction tool(ToolCard card, AtomicInteger executions) {
        return new LocalFunction(card, args -> {
            executions.incrementAndGet();
            if (Boolean.TRUE.equals(args.get("fail"))) {
                throw new IllegalStateException("technical");
            }
            return Map.of("ui_notice", Map.of("event", "tool_end", "key", "ok", "n", 42));
        });
    }

    private AgentRail blockingRail() {
        return new AgentRail() {
            /**
             * Marks the selected call as blocked for this test.
             *
             * @param ctx callback context
             */
            @Override
            public void beforeToolCall(AgentCallbackContext ctx) {
                if (ctx.getInputs() instanceof ToolCallInputs input
                        && "blocked".equals((ToolCall.class.cast(input.getToolCall())).getId())) {
                    ctx.getExtra().put("_skip_tool", true);
                }
            }
        };
    }
}