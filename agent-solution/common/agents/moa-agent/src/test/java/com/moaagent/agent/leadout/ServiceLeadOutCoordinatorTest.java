/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.leadout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.session.stream.OutputSchema;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 验证服务带出解析、过滤、状态保存和异常隔离。
 *
 * @since 0.1.0
 */
class ServiceLeadOutCoordinatorTest {
    private final CandidateCard completed = card("cap.completed", "已完成服务", CandidateCard.Risk.LOW,
            CandidateCard.Kind.AGENT);
    private final CandidateCard capacity = card("cap.capacity", "查询工作区容量", CandidateCard.Risk.LOW,
            CandidateCard.Kind.AGENT);
    private final CandidateCard weather = card("cap.weather", "查询天气", CandidateCard.Risk.LOW,
            CandidateCard.Kind.AGENT);
    private final CandidateCard assign = card("cap.assign", "分配工时", CandidateCard.Risk.HIGH,
            CandidateCard.Kind.AGENT);
    private final CandidateCard tool = card("cap.tool", "内部工具", CandidateCard.Risk.LOW, CandidateCard.Kind.TOOL);

    @Test
    void publishesOnlyPublicValidSuggestionsAndStoresJsonState() {
        MemorySession session = new MemorySession();
        StagePlan plan = completedPlan();
        ServiceLeadOutResolver resolver = context -> java.util.Optional.of(new ServiceLeadOut("", "",
                null, List.of(
                        item("cap.capacity", "查询容量"),
                        item("cap.weather", "查天气"),
                        item("cap.assign", "分配工时"),
                        item("cap.tool", "内部工具"),
                        item("cap.unknown", "不存在"),
                        item("cap.capacity", "重复"),
                        item("cap.completed", "当前计划已包含"))));

        new ServiceLeadOutCoordinator(pack(), resolver).publish(session, plan);

        assertThat(session.events).hasSize(1);
        Map<String, Object> event = event(session.events.get(0));
        assertThat(event).containsEntry("event", "message")
                .containsEntry(com.moaagent.agent.interaction.OutputEvent.SEMANTIC_TYPE_KEY, "service_lead_out");
        assertThat(event.get("content")).isInstanceOf(String.class).isNotEqualTo("");
        Map<String, Object> data = Json.object(event.get("data"));
        assertThat(data).containsOnlyKeys("items");
        assertThat(data.get("items")).isInstanceOf(List.class);
        assertThat(((List<?>) data.get("items"))).hasSize(2);
        assertThat(Json.write(data)).doesNotContain("trigger", "task-", "schema", "source", "adapter");
        assertThat(Json.object(String.valueOf(session.getState(ServiceLeadOutCoordinator.STATE_KEY))))
                .containsEntry("schema", "moa.service_lead_out.v1");
    }

    @Test
    void normalizesSourceToPublicProtocolValues() {
        assertThat(ServiceLeadOut.normalizeSource(null)).isEqualTo(ServiceLeadOut.SOURCE_SKILL);
        assertThat(ServiceLeadOut.normalizeSource("l2")).isEqualTo(ServiceLeadOut.SOURCE_L2);
        assertThat(ServiceLeadOut.normalizeSource("business")).isEqualTo(ServiceLeadOut.SOURCE_BUSINESS);
        assertThat(ServiceLeadOut.normalizeSource("a2a_delegate")).isEqualTo(ServiceLeadOut.SOURCE_BUSINESS);
    }

    @Test
    void emptyResultClearsStateWithoutEmittingEvent() {
        MemorySession session = new MemorySession();
        session.updateState(Map.of(ServiceLeadOutCoordinator.STATE_KEY, "old"));

        new ServiceLeadOutCoordinator(pack(), context -> java.util.Optional.empty()).publish(session, completedPlan());

        assertThat(session.events).isEmpty();
        assertThat(session.getState(ServiceLeadOutCoordinator.STATE_KEY)).isEqualTo("{\"items\":[]}");
    }

    @ParameterizedTest
    @MethodSource("resolverFailures")
    void resolverFailureDoesNotEscapeAndClearsState(RuntimeException failure) {
        MemorySession session = new MemorySession();
        session.updateState(Map.of(ServiceLeadOutCoordinator.STATE_KEY, "old"));

        StagePlan plan = completedPlan();
        new ServiceLeadOutCoordinator(pack(), context -> {
            throw failure;
        }).publish(session, plan);

        assertThat(session.events).isEmpty();
        assertThat(session.getState(ServiceLeadOutCoordinator.STATE_KEY)).isEqualTo("{\"items\":[]}");
        assertThat(plan.getPhase()).isEqualTo(StagePlan.Phase.COMPLETED);
        assertThat(plan.getTodos()).allSatisfy(todo ->
                assertThat(todo.getStatus()).isEqualTo(StagePlan.Status.SUCCEEDED));
    }

    private static List<RuntimeException> resolverFailures() {
        return List.of(new IllegalStateException("business resolver failed"),
                new UnsupportedOperationException("unexpected extension failure"));
    }

    @Test
    void contextKeepsNullableMetadataValuesReadOnly() {
        Map<String, Object> metadata = new HashMap<>();
        metadata.put("optional", null);
        ServiceLeadOutContext context = new ServiceLeadOutContext("sid", "query", "task", "name", "cap",
                "name", "result", List.of(), List.of(), List.of(), metadata, "", "moa");

        assertThat(context.requestMetadata()).containsEntry("optional", null);
        org.junit.jupiter.api.Assertions.assertThrows(UnsupportedOperationException.class,
                () -> context.requestMetadata().put("new", "value"));
    }

    @Test
    void defaultResolverDoesNotReadSuggestionsFromBusinessAnswer() {
        ServiceLeadOutContext context = new ServiceLeadOutContext("sid", "query", "task", "name", "cap",
                "name", "{\"data\":{\"result\":{\"lead_out\":{\"items\":["
                        + "{\"capability_id\":\"cap.capacity\",\"hint\":null},"
                        + "{\"title\":\"missing id\"}]}}}}", List.of(), List.of(), List.of(), Map.of(), "", "moa");

        assertThat(new DefaultServiceLeadOutResolver().resolve(context)).isEmpty();
    }

    @Test
    void metadataDeliveryDoesNotEmitAndClearsOnlyItsOwnKey() {
        var collected = new HashMap<String, Object>();
        collected.put("other", "retained");
        var session = org.mockito.Mockito.mock(com.openjiuwen.core.session.AgentSession.class);
        org.mockito.Mockito.when(session.getEnv("runtime.response_metadata")).thenReturn(collected);
        org.mockito.Mockito.when(session.getSessionId()).thenReturn("metadata-test");
        var coordinator = new ServiceLeadOutCoordinator(pack(), context -> java.util.Optional.of(
                new ServiceLeadOut(null, "BUSINESS", null, List.of(item("cap.capacity", "查看容量")))),
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                ServiceLeadOutCoordinator.Delivery.RESPONSE_METADATA, new ServiceLeadOutTextProvider() { });
        coordinator.publish(session, completedPlan());
        assertThat(collected).containsKeys("leadOut", "other");
        org.mockito.Mockito.verify(session, org.mockito.Mockito.never()).writeStream(org.mockito
                .ArgumentMatchers.any());
        coordinator.clear(session);
        assertThat(collected).containsOnlyKeys("other");
    }

    @Test
    void customDisplayChangesOnlyPresentationAndFailureUsesOriginalText() {
        var session = new MemorySession();
        var provider = new ServiceLeadOutTextProvider() {
            @Override
            public String content(ServiceLeadOutContext context, ServiceLeadOut result) {
                return "还可以看看这些服务";
            }
            @Override
            public String hint(ServiceLeadOutContext context, ServiceLeadOutItem item) {
                return "按需查看容量";
            }
        };
        var resolver = (ServiceLeadOutResolver) context -> java.util.Optional.of(
                new ServiceLeadOut(null, "BUSINESS", null, List.of(item("cap.capacity", "原提示"))));
        new ServiceLeadOutCoordinator(pack(), resolver,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                ServiceLeadOutCoordinator.Delivery.FRONTEND, provider).publish(session, completedPlan());
        assertThat(event(session.events.get(0))).containsEntry("content", "还可以看看这些服务");
        assertThat(Json.write(event(session.events.get(0)))).contains("按需查看容量", "查询工作区容量");
        var broken = new ServiceLeadOutTextProvider() {
            @Override
            public String content(ServiceLeadOutContext context, ServiceLeadOut result) {
                throw new IllegalStateException("unavailable");
            }
        };
        new ServiceLeadOutCoordinator(pack(), resolver,
                com.moaagent.agent.interaction.narration.ProgressNarrationCoordinator.disabled(),
                ServiceLeadOutCoordinator.Delivery.FRONTEND, broken).publish(session, completedPlan());
        assertThat(Json.write(event(session.events.get(1)))).contains("原提示").doesNotContain("unavailable");
    }

    @Test
    void disabledCoordinatorPreservesLegacyNoopBehavior() {
        MemorySession session = new MemorySession();

        ServiceLeadOutCoordinator.disabled().publish(session, completedPlan());
        ServiceLeadOutCoordinator.disabled().clear(session);

        assertThat(session.events).isEmpty();
        assertThat(session.state).isEmpty();
    }

    private StagePlan completedPlan() {
        StagePlan plan = new StagePlan();
        plan.setPhase(StagePlan.Phase.COMPLETED);
        plan.setRequest("办理完成");
        StagePlan.Todo first = todo("task-1", "已完成", completed, "{}");
        StagePlan.Todo second = todo("task-2", "触发带出", completed, "{\"ok\":true}");
        plan.setTodos(new ArrayList<>(List.of(first, second)));
        return plan;
    }

    private CandidatePack pack() {
        return new CandidatePack(List.of(completed, capacity, weather, assign, tool));
    }

    private static StagePlan.Todo todo(String id, String query, CandidateCard card, String result) {
        StagePlan.Todo todo = new StagePlan.Todo();
        todo.setId(id);
        todo.setQuery(query);
        todo.setBinding(card);
        todo.setStatus(StagePlan.Status.SUCCEEDED);
        todo.setResult(result);
        return todo;
    }

    private static ServiceLeadOutItem item(String id, String hint) {
        return new ServiceLeadOutItem(id, "ignored", hint, null, null);
    }

    private static CandidateCard card(String id, String name, CandidateCard.Risk risk, CandidateCard.Kind kind) {
        return new CandidateCard(id, name, name, List.of(), List.of(), "adapter-" + id, "intent-" + id, risk,
                null, kind);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> event(Object value) {
        OutputSchema schema = assertInstanceOf(OutputSchema.class, value);
        return (Map<String, Object>) schema.getPayload();
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new ConcurrentHashMap<>();
        private final List<Object> events = new ArrayList<>();

        @Override
        public String getSessionId() {
            return "lead-out-test";
        }

        @Override
        public Object getState(String key) {
            return state.get(key);
        }

        @Override
        public void updateState(Map<String, Object> values) {
            state.putAll(values);
        }

        @Override
        public void writeStream(Object value) {
            events.add(value);
        }
    }
}
