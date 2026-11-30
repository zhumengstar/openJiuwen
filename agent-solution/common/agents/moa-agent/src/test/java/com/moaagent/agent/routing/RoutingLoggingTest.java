/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.discovery.CapabilityDiscovery;
import com.moaagent.agent.execution.ExecutionEngine;
import com.moaagent.agent.execution.ExecutionResources;
import com.moaagent.agent.planning.StagePlanningRail;
import com.moaagent.agent.routing.arbitration.IntentArbitration;
import com.moaagent.agent.routing.cardinality.TaskCardinality;
import com.moaagent.agent.routing.policy.DefaultRequestRoutingPolicy;
import com.moaagent.agent.routing.recognition.IntentRecognition;
import com.moaagent.agent.support.Json;
import com.moaagent.support.RailTestSupport;
import com.moaagent.support.TestInputs;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 RoutingLogging 的行为及回归场景。
 *
 * @since 0.1.0
 */
class RoutingLoggingTest {
    private final CandidatePack pack = CandidatePack.loadFromClasspath("fixtures/routing.yaml");
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final List<Logger> loggers = List.of(IntentRouter.class, DefaultRequestRoutingPolicy.class,
            IntentRoutingRail.class, StagePlanningRail
            .class).stream()
            .map(type -> org.junit.jupiter.api.Assertions.assertInstanceOf(Logger.class, LoggerFactory
                    .getLogger(type))).toList();
    private final MemorySession session = new MemorySession();

    @BeforeEach
    void captureLogs() {
        appender.start();
        loggers.forEach(logger -> logger.addAppender(appender));
    }

    @AfterEach
    void detachLogs() {
        loggers.forEach(logger -> logger.detachAppender(appender));
        appender.stop();
    }

    @Test
    void fastPathLogsMatchingExecutionAndSuspensionWithoutQueryOrResult() {
        ExecutionEngine engine = new ExecutionEngine(new ExecutionResources(Path.of("target", "logging")));
        CapabilityDiscovery discovery = CapabilityDiscovery.catalog(pack);
        StagePlanningRail planning = new StagePlanningRail(pack, discovery, engine);
        try (IntentRouter router = new IntentRouter(recall(), query -> TaskCardinality.SINGLE, pack, Duration
                .ofSeconds(1))) {
            IntentRoutingRail rail = new IntentRoutingRail(router, discovery, planning, engine);
            invoke(rail, Json.write(Map.of("query", "secret-user-query", "intent", "cap.workspace.capacity.query")));
            planning.suspend(session);
        }
        assertThat(messages()).contains("source=explicit", "path=FAST", "intentCandidateCount=1",
                "catalogRecallCount=0",
                "planningCandidateCount=1", "intent=查询工作区容量", "action=prepare", "action=await_result",
                "[MOA-REQUEST]", "action=begin_request", "[MOA-SUSPEND]", "suspendedCount=1", "session=log-session")
                .doesNotContain("secret-user-query", "[MOA-PLAN]");
    }

    @Test
    void slowPathLogsCardinalityAndRecallCounts() {
        ExecutionEngine engine = new ExecutionEngine(Map.of());
        try (IntentRouter router = new IntentRouter(recall(), query -> TaskCardinality.MULTIPLE, pack, Duration
                .ofSeconds(1))) {
            invoke(rail(router, engine), "secret-user-query");
        }
        assertThat(messages()).contains("cardinality=MULTIPLE", "directFastEligible=false",
                "arbitrationRequired=false", "path=SLOW",
                "catalogRecallCount=2", "planningCandidateCount=2", "[MOA-REQUEST]", "action=begin_request")
                .doesNotContain("secret-user-query", "[MOA-PLAN]");
    }

    @Test
    void unsupportedExecutorIsLoggedAsSlowDespiteFastEligibleDecision() {
        try (IntentRouter router = new IntentRouter(recall(), query -> TaskCardinality.SINGLE, pack, Duration
                .ofSeconds(1))) {
            invoke(rail(router, new ExecutionEngine(Map.of())), "secret-user-query");
        }
        assertThat(messages()).contains("directFastEligible=true", "path=SLOW reason=executor_unsupported")
                .doesNotContain("path=FAST");
    }

    @Test
    void failedAnalysisBlocksAndHidesExceptionPayload() {
        IntentRecognition failing = (query, current) -> {
            throw new IllegalStateException("secret-token-and-query");
        };
        try (IntentRouter router = new IntentRouter(failing, query -> TaskCardinality.SINGLE, pack, Duration
                .ofSeconds(1))) {
            invoke(rail(router, new ExecutionEngine(Map.of())), "secret-user-query");
        }
        assertThat(messages()).contains("path=BLOCKED", "reason=analysis_unavailable", "errorType=ExecutionException")
                .doesNotContain("path=SLOW", "secret-token-and-query", "secret-user-query");
    }

    @Test
    void rankingLogsOutcomeAndIndexButNeverQueryPromptOrFailurePayload() {
        IntentRecognition multiple = (query, current) -> java.util.List.copyOf(pack.cards().subList(0, 2));
        List<IntentArbitration> cases = List.of((query, candidates) -> List.of(2), (query, candidates) -> List.of(2,
                1), (query, candidates) -> List.of(),
                (query, candidates) -> {
                    throw new IllegalArgumentException("secret-model-reply-token");
                });
        for (IntentArbitration arbitration : cases) {
            try (IntentRouter router = new IntentRouter(multiple, query -> TaskCardinality.SINGLE, pack, Duration
                    .ofSeconds(1), arbitration, Duration.ofSeconds(1))) {
                router.route("secret-user-query", "", session);
            }
        }
        assertThat(messages()).contains("arbitrationRequired=true", "[MOA-ARBITRATE]", "candidateCount=2",
                "outcome=SELECTED", "selectedIndex=2", "outcome=SHORTLISTED", "selectedCount=2",
                        "selectedIndices=[2, 1]",
                "outcome=UNRESOLVED", "outcome=UNAVAILABLE", "errorType=IllegalArgumentException")
                .doesNotContain("secret-user-query", "secret-model-reply-token", "candidate_list");
    }

    @Test
    void debugFailureLogsStackFramesWithoutProviderMessage() {
        Logger logger = org.junit.jupiter.api.Assertions.assertInstanceOf(Logger.class, LoggerFactory
                .getLogger(DefaultRequestRoutingPolicy.class));
        ch.qos.logback.classic.Level previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards().subList(0,
                2)),
                query -> TaskCardinality.SINGLE, pack, Duration.ofSeconds(1), (query, candidates) -> {
                    assertThat(org.slf4j.MDC.get("moaArbitrationSession")).isEqualTo("log-session");
                    throw new IllegalArgumentException("secret-provider-payload");
                }, Duration.ofSeconds(1))) {
            router.route("secret-user-query", "", session);
            assertThat(messages()).contains("failureStack=", "RoutingLoggingTest", "session=log-session")
                    .doesNotContain("secret-provider-payload", "secret-user-query");
        } finally {
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void fastSelectionLogsItsPathWithoutRequestContentOrPlanningCalls() {
        try (IntentRouter router = new IntentRouter((query, current) -> java.util.List.copyOf(pack.cards()),
                query -> TaskCardinality.SINGLE,
                pack, Duration.ofSeconds(1), (query, candidates) -> List.of(1, 2), Duration.ofSeconds(1))) {
            invoke(rail(router, new ExecutionEngine(new ExecutionResources(Path.of("target", "logging")))),
                    "secret-user-query");
        }
        assertThat(messages()).contains("path=FAST_SELECT", "catalogRecallCount=0", "[MOA-FAST-SELECT]",
                "action=await_selection", "candidateCount=2").doesNotContain("secret-user-query", "[MOA-PLAN]");
    }

    private IntentRoutingRail rail(IntentRouter router, ExecutionEngine engine) {
        CapabilityDiscovery discovery = (input, candidates) -> pack.cards().subList(0, 2);
        return new IntentRoutingRail(router, discovery, new StagePlanningRail(pack, discovery, engine), engine);
    }

    private IntentRecognition recall() {
        return (query, current) -> java.util.List.copyOf(pack.cards().subList(0, 1));
    }

    private void invoke(IntentRoutingRail rail, String query) {
        RailTestSupport.invoke(rail, AgentCallbackContext.builder().session(session)
                .inputs(TestInputs.invoke(query, null, null)).build());
    }

    private String messages() {
        return appender.list.stream().map(ILoggingEvent::getFormattedMessage).reduce("", (first, second) -> first
                + "\n" + second);
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new HashMap<>();

        public String getSessionId() {
            return "log-session";
        }
        public Object getState(String key) {
            return state.get(key);
        }

        /**
         * 将测试状态更新写入模拟会话。
         *
         * @param values 待写入的状态字段
         */
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        /**
         * 接收测试中的流式输出事件。
         *
         * @param event 待发送的前端事件
         */
        public void writeStream(Object event) { }
    }
}
