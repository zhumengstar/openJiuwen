/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.customrest;

import static org.assertj.core.api.Assertions.assertThat;

import com.moaagent.agent.execution.local.LocalDelegationIds;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCaller;

import org.a2aproject.sdk.spec.Artifact;
import org.a2aproject.sdk.spec.TaskArtifactUpdateEvent;
import org.a2aproject.sdk.spec.TextPart;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * 验证 MOA Custom REST 前端事件可见性策略，不涉及 Skill 调度或中断恢复。
 *
 * @since 0.1.0
 */
class MoaFrontendEventVisibilityPolicyTest {
    @Test
    void hidesParentDeltasButPreservesEventsAndDirectRemoteOutput() {
        var policy = new MoaFrontendEventVisibilityPolicy();
        var scope = new HashSet<String>();
        for (String name : List.of("llm_output", "llm_reasoning")) {
            var delta = Map.<String, Object>of("event", name, "content", "private model delta");
            assertHidden(policy.filter(null, delta, scope));
            assertThat(policy.filter(projected(Map.of("type", "output", "source",
                    Map.of("agentId", "domain", "taskId", "direct"))), delta, scope)).isEqualTo(delta);
        }
        for (String name : List.of("think_chunk", "final_answer_chunk", "interrupt_start", "todo_start")) {
            var explicit = Map.<String, Object>of("event", name, "content", "controlled");
            assertThat(policy.filter(null, explicit, scope)).isEqualTo(explicit);
        }
    }

    @Test
    void localProjectionHidesRawResultsButKeepsFormsNoAffectingDirectL2() {
        var policy = new MoaFrontendEventVisibilityPolicy();
        var scope = new HashSet<String>();
        var target = Map.of("agentId", "domain", "taskId", "child-task");
        var raw = Map.<String, Object>of("event", "summary", "content", "private");
        assertHidden(policy.filter(projected(Map.of("type", "delegation", "toolCallId",
                LocalDelegationIds.external("parent", "child"), "target", target)), raw, scope));
        var output = projected(Map.of("type", "output", "source", target));
        for (String name : List.of("summary", "think_chunk", "final_answer_chunk", "message")) {
            assertHidden(policy.filter(output, Map.of("event", name, "content", "private"), scope));
        }
        var form = Map.<String, Object>of("event", "message", "data", Map.of("node_type", "form", "text", "公开表单"));
        assertThat(policy.filter(output, form, scope)).isEqualTo(form);
        var question = Map.<String, Object>of("event", "task_input_required", "content", "请输入验证码");
        assertThat(policy.filter(output, question, scope)).isEqualTo(question);
        assertThat(policy.filter(projected(Map.of("type", "output", "source",
                Map.of("agentId", "domain", "taskId", "direct-task"))), raw, scope)).isEqualTo(raw);
        assertThat(policy.filter(output, raw, new HashSet<>())).isEqualTo(raw);
    }

    @Test
    void mainEventsAreKeptAndInternalControlIsHidden() {
        var policy = new MoaFrontendEventVisibilityPolicy();
        var scope = new HashSet<String>();
        var controlled = Map.<String, Object>of("event", "todo_start", "skill_protocol", "native_skill_events_v1",
                "execution_id", "execution-1", "data", Map.of("parent_id", "todo-1"));
        assertThat(policy.filter(null, controlled, scope)).isEqualTo(controlled);
        var cancelled = Map.<String, Object>of("event", "final_answer_chunk", "skill_protocol",
                "native_skill_events_v1",
                "content", "已取消当前任务，不再执行后续步骤。已完成的业务不会自动撤销。");
        assertThat(policy.filter(null, cancelled, scope)).isEqualTo(cancelled);
        assertHidden(policy.filter(null, Map.of("event", "controller_output", "data",
                Map.of(LocalDelegationIds.LOCAL_CONTEXT, true, "message", "private")), scope));
        assertHidden(policy.filter(null, Map.of("event", "final_answer_chunk", "content",
                "{\"protocol\":\"native_skill_v1\",\"success\":true}"), scope));
        var raw = Map.<String, Object>of("event", "summary", "content", "ordinary parent result");
        assertThat(policy.filter(null, raw, scope)).isEqualTo(raw);
        var ordinaryControl = Map.<String, Object>of("event", "controller_output", "data", "ordinary control");
        assertThat(policy.filter(null, ordinaryControl, scope)).isEqualTo(ordinaryControl);
    }

    private static TaskArtifactUpdateEvent projected(Map<String, Object> projection) {
        var artifact = new Artifact("artifact", null, null, List.of(new TextPart("private")),
                Map.of(RemoteAgentCaller.AGENT_EVENT_METADATA, projection), null);
        return new TaskArtifactUpdateEvent("task", artifact, "session", null, null, null);
    }

    private static void assertHidden(Map<String, Object> result) {
        assertThat(result).containsExactlyInAnyOrderEntriesOf(Map.of("event", "task_output", "content", ""));
    }
}
