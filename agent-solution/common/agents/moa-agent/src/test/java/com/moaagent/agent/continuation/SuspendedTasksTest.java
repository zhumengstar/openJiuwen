/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.continuation;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.carryout.SessionLedger;
import com.moaagent.agent.carryout.SuspendedTaskCarryout;
import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.support.Json;
import com.moaagent.support.TestSession;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 验证 SuspendedTasks 的行为及回归场景。
 *
 * @since 0.1.0
 */
class SuspendedTasksTest {
    private final MemorySession session = new MemorySession();
    private final CandidateCard binding = CandidatePack.loadFromClasspath("fixtures/routing.yaml").cards().get(0);

    @Test
    void suspendsOnlyUnfinishedTasksAndRecordsWhetherExecutionStarted() {
        StagePlan plan = plan("v1", StagePlan.Status.RUNNING, StagePlan.Status.PENDING,
                StagePlan.Status.SUCCEEDED, StagePlan.Status.FAILED, StagePlan.Status.NO_CANDIDATE);
        SessionLedger.started(session, "v1-0", binding, "原请求");
        SuspendedTasks.suspend(session, plan);
        SuspendedTasks.suspend(session, plan);
        assertThat(SuspendedTasks.records(session)).hasSize(2);
        assertThat(SuspendedTasks.records(session)).extracting(SuspendedTasks.Task::executionStarted)
                .containsExactly(true, false);
        assertThat(plan.getTodos()).extracting(todo -> todo.getStatus()).containsExactly(StagePlan.Status.SUSPENDED,
                StagePlan.Status.SUSPENDED, StagePlan.Status.SUCCEEDED, StagePlan.Status.FAILED, StagePlan.Status
                        .NO_CANDIDATE);
        assertThat(SessionLedger.records(session).get(0)).containsEntry("status", "SUSPENDED");
    }

    @Test
    void taskIdentityDoesNotDependOnQueryOrCandidate() {
        SuspendedTasks.suspend(session, plan("v1", StagePlan.Status.RUNNING, StagePlan.Status.PENDING));
        SuspendedTasks.suspend(session, plan("v2", StagePlan.Status.RUNNING));
        assertThat(SuspendedTasks.records(session)).extracting(SuspendedTasks.Task::id)
                .containsExactly("v1-0", "v1-1", "v2-0");
        SessionLedger.started(session, "new-task", binding, "原请求");
        SessionLedger.finished(session, "new-task", "SUCCEEDED");
        assertThat(SuspendedTasks.records(session)).hasSize(3).allMatch(task -> "SUSPENDED".equals(task.status()));
    }

    @Test
    void unboundTasksDoNotInventRemoteIntentOrWorkflowState() {
        StagePlan plan = plan("v1", StagePlan.Status.DRAFT);
        plan.getTodos().get(0).setBinding(null);
        SuspendedTasks.suspend(session, plan);
        SuspendedTasks.Task task = SuspendedTasks.records(session).get(0);
        assertThat(task.adapter()).isEmpty();
        assertThat(task.intent()).isEmpty();
        assertThat(task.executionStarted()).isFalse();
    }

    @Test
    void recordsAreSessionScopedAndSurviveSerialization() {
        SuspendedTasks.suspend(session, plan("v1", StagePlan.Status.RUNNING));
        MemorySession restored = new MemorySession();
        assertThat(SuspendedTasks.records(restored)).isEmpty();
        restored.updateState(Map.of(SuspendedTasks.STATE_KEY, session.getState(SuspendedTasks.STATE_KEY)));
        assertThat(SuspendedTasks.records(restored)).isEqualTo(SuspendedTasks.records(session));
        List<SuspendedTasks.Task> detached = SuspendedTasks.records(session);
        detached.clear();
        assertThat(SuspendedTasks.records(session)).hasSize(1);
    }

    @Test
    void carryoutIsReadOnlyDeduplicatedAndExplicitlyRefreshable() {
        SuspendedTasks.suspend(session, plan("v1", StagePlan.Status.RUNNING));
        SuspendedTaskCarryout carryout = new SuspendedTaskCarryout();
        AgentCallbackContext ctx = AgentCallbackContext.builder().session(session).build();
        carryout.present(ctx, false);
        carryout.present(ctx, false);
        assertThat(session.events).hasSize(1);
        assertThat(session.events).singleElement().satisfies(event -> {
            if (!(event instanceof com.openjiuwen.core.session.stream.OutputSchema output)) {
                throw new AssertionError("Expected custom OutputSchema");
            }
            Map<String, Object> payload = Json.object(output.getPayload());
            assertThat(payload).containsOnlyKeys("event", "content")
                    .containsEntry("event", "final_answer_chunk");
            assertThat(String.valueOf(payload.get("content"))).contains("本会话记录的挂起任务", "原请求")
                    .doesNotContain("resume_request", "resume_task_id", "选择", "继续办理");
        });
        carryout.present(ctx, true);
        assertThat(session.events).hasSize(2);
        assertThat(SuspendedTasks.records(session)).hasSize(1);
        assertThat(carryout.matches("挂起任务")).isTrue();
    }

    @Test
    void emptyHistoryIsOnlyEmittedOnExplicitQuery() {
        SuspendedTaskCarryout carryout = new SuspendedTaskCarryout();
        AgentCallbackContext ctx = AgentCallbackContext.builder().session(session).build();
        carryout.present(ctx, false);
        assertThat(session.events).isEmpty();
        assertThat(carryout.present(ctx, true)).contains("暂无挂起任务记录");
        assertThat(session.events).hasSize(1);
    }

    private StagePlan plan(String prefix, StagePlan.Status... statuses) {
        StagePlan plan = new StagePlan();
        plan.setRevision(1);
        for (int index = 0; index < statuses.length; index++) {
            StagePlan.Todo todo = new StagePlan.Todo();
            todo.setId(prefix + "-" + index);
            todo.setQuery("原请求");
            todo.setStatus(statuses[index]);
            todo.setBinding(binding);
            todo.setRisk(binding.risk());
            plan.getTodos().add(todo);
        }
        return plan;
    }

    private static final class MemorySession implements TestSession {
        private final Map<String, Object> state = new HashMap<>();
        private final List<Object> events = new ArrayList<>();

        public String getSessionId() {
            return "suspended-test";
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
        public void writeStream(Object event) {
            events.add(event);
        }
    }
}
