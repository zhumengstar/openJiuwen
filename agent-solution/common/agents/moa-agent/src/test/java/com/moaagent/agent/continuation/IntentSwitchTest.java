/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.continuation;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.support.AgentSessions;
import com.moaagent.agent.support.Json;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * 验证 IntentSwitch 的行为及回归场景。
 *
 * @since 0.1.0
 */
class IntentSwitchTest {
    private final String signal = Json.write(Map.of("type", IntentSwitch.TYPE));

    @Test
    void requestChainBudgetSurvivesReDelegationAndLowerReportedCounts() {
        var session = AgentSessions.create("switch-budget", Map.of(
                "runtime.request_context", Json.write(Map.of("metadata", Map.of(IntentSwitch.COUNT_METADATA, 3)))),
                com.openjiuwen.core.singleagent.schema.AgentCard.builder().id("budget-test").build(), List.of());
        IntentSwitch.resetCount(session);
        IntentSwitch.pending(session, Map.of("type", IntentSwitch.TYPE, "user_query", "查配额"));
        assertThat(IntentSwitch.takePending(session)).containsEntry("user_query", "查配额");
        assertThat(IntentSwitch.takePending(session)).isEmpty();
        assertThat(IntentSwitch.count(session)).isEqualTo(3);
        assertThat(IntentSwitch.advanceCount(session, Map.of("type", IntentSwitch.TYPE, "moa_switch_hops", 1)))
                .isEqualTo(4);
        assertThat(IntentSwitch.advanceCount(session, Map.of("type", IntentSwitch.TYPE, "moa_switch_hops", 7)))
                .isEqualTo(7);
    }

    @Test
    void acceptsActualAdapterSignalWithoutQueryOrMetadata() {
        assertThat(IntentSwitch.detected(Map.of("type", IntentSwitch.TYPE,
                "handoff_type", "OTHER", "intent", "查询容量", "domain", "工作区管理"))).isTrue();
        assertThat(IntentSwitch.query(signal, "查容量", "分配工时200分钟")).isEqualTo("查容量");
    }

    @Test
    void scansConcatenatedArtifactsAndPlainTextPrefix() {
        assertThat(IntentSwitch.detected("{\"content\":\"处理中\"}" + signal)).isTrue();
        assertThat(IntentSwitch.detected("处理中\n" + signal)).isTrue();
        assertThat(IntentSwitch.detected(Map.of("result", "{\"ok\":true}" + signal))).isTrue();
    }

    @Test
    void ignoresOrdinaryBusinessResultsAndQuotedMarkers() {
        assertThat(IntentSwitch.detected(null)).isFalse();
        assertThat(IntentSwitch.detected(Map.of("type", "other", "content", signal))).isFalse();
        assertThat(IntentSwitch.detected(Map.of("result", "办理完成"))).isFalse();
    }

    @Test
    void latestRuntimeInputWinsAndKeepsOriginalBusinessEnvelope() {
        String request = Json.write(Map.of("query", "分配工时给张三", "intent", "cap.assign"));
        assertThat(IntentSwitch.query(Map.of("type", IntentSwitch.TYPE, "query", "不应采信"), request, "查容量"))
                .isEqualTo(request);
    }

    @Test
    void inScopeSignalPreservesExactIntentAcrossAdapterResultShapes() {
        String intent = "领域内意图：工作区明细\"查询\"";
        Map<String, Object> payload = Map.of("type", IntentSwitch.IN_SCOPE_TYPE, "intent", intent, "user_query",
                "查明细");
        String envelope = Json.write(payload);
        for (Object result : java.util.List.of(payload, envelope, "{\"content\":\"处理中\"}" + envelope,
                "处理中\n" + envelope, Map.of("result", "处理中\n" + envelope), "处理中\n" + envelope + "尾部文字")) {
            assertThat(IntentSwitch.detected(result)).isTrue();
            assertThat(IntentSwitch.type(result)).isEqualTo(IntentSwitch.IN_SCOPE_TYPE);
            assertThat(IntentSwitch.intent(result)).isEqualTo(intent);
            assertThat(IntentSwitch.query(result, "", "查容量")).isEqualTo("查明细");
        }
    }

    @Test
    void missingMalformedOrCrossDomainIntentIsNeverUsedAsInScopeIntent() {
        for (Object intent : java.util.List.of("", "  ", 123, Map.of("name", "查明细"))) {
            assertThat(IntentSwitch.intent(Map.of("type", IntentSwitch.IN_SCOPE_TYPE, "intent", intent))).isEmpty();
        }
        assertThat(IntentSwitch.intent(Map.of("type", IntentSwitch.TYPE, "intent", "其他领域"))).isEmpty();
        assertThat(IntentSwitch.intent("prefix {\"type\":\"" + IntentSwitch.IN_SCOPE_TYPE + "\",\"intent\":"))
                .isEmpty();
        assertThat(IntentSwitch.detected(Map.of("content", Json.write(Map.of("type", IntentSwitch
                .IN_SCOPE_TYPE))))).isFalse();
    }

    @Test
    void nestedSignalQueryIsFallbackButNeverReplaysOriginal() {
        Object result = Map.of("result", Json.write(Map.of("type", IntentSwitch.TYPE, "user_query", "查容量")));
        assertThat(IntentSwitch.query(result, "", "分配工时200分钟")).isEqualTo("查容量");
        assertThat(IntentSwitch.query(signal, "{\"query\":\"分配工时200分钟\"}", "分配工时200分钟")).isEmpty();
        assertThat(IntentSwitch.query(Map.of("type", IntentSwitch.TYPE, "query", "分配工时200分钟"), null, "分配工时200分钟"))
                .isEmpty();
    }
}
