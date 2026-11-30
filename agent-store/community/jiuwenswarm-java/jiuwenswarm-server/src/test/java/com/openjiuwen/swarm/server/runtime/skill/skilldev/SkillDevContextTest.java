/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;

/**
 * Tests for {@link SkillDevContext}.
 */
class SkillDevContextTest {

    @Test
    @DisplayName("constructor preserves all fields")
    void constructorPreservesFields() {
        SkillDevDeps deps = SkillDevDeps.withoutSysop(
                "m", Map.of("k", "v"), java.util.List::of, "s", "w");
        SkillDevState state = new SkillDevState("t1");
        Path ws = Path.of("/tmp/ws");
        LinkedBlockingQueue<Map<String, Object>> q = new LinkedBlockingQueue<>();
        SkillDevContext c = new SkillDevContext("t1", deps, state, ws, q);
        assertThat(c.getTaskId()).isEqualTo("t1");
        assertThat(c.getDeps()).isSameAs(deps);
        assertThat(c.getState()).isSameAs(state);
        assertThat(c.getWorkspace()).isEqualTo(ws);
    }

    @Test
    @DisplayName("emit pushes a task-tagged event onto the queue")
    void emitPushesEvent() throws InterruptedException {
        SkillDevDeps deps = SkillDevDeps.withoutSysop(
                "m", Map.of(), java.util.List::of, "s", "w");
        LinkedBlockingQueue<Map<String, Object>> q = new LinkedBlockingQueue<>();
        SkillDevContext c = new SkillDevContext("t1", deps,
                new SkillDevState("t1"), Path.of("/tmp"), q);
        c.emit(SkillDevEventType.PROGRESS, Map.of("step", "init"));
        Map<String, Object> event = q.take();
        assertThat(event).containsEntry("event_type", "progress");
        assertThat(event).containsEntry("task_id", "t1");
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) event.get("payload");
        assertThat(payload).containsEntry("task_id", "t1");
        assertThat(payload).containsEntry("step", "init");
    }

    @Test
    @DisplayName("emit on a null payload still carries the task tag")
    void emitNullPayload() throws InterruptedException {
        SkillDevDeps deps = SkillDevDeps.withoutSysop(
                "m", Map.of(), java.util.List::of, "s", "w");
        LinkedBlockingQueue<Map<String, Object>> q = new LinkedBlockingQueue<>();
        SkillDevContext c = new SkillDevContext("t1", deps,
                new SkillDevState("t1"), Path.of("/tmp"), q);
        c.emit(SkillDevEventType.PROGRESS, null);
        Map<String, Object> event = q.take();
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) event.get("payload");
        assertThat(payload).containsEntry("task_id", "t1");
    }
}
