/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;

/**
 * Tests for {@link SkillDevChunkBuilder}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/service.py} helper
 * methods {@code _event_to_chunk} and {@code _error_chunk}. Python
 * only puts {@code event_type} + the event payload into the
 * {@code AgentResponseChunk.payload} (no {@code task_id} at this
 * level; the request_id and channel_id live in the chunk's own
 * fields).</p>
 */
class SkillDevChunkBuilderTest {

    @Test
    @DisplayName("errorChunk produces a terminal chunk with event_type=skilldev.error")
    void errorChunkShape() {
        AgentResponseChunk c = SkillDevChunkBuilder.errorChunk("r1", "c1", "bad");
        assertThat(c.getRequestId()).isEqualTo("r1");
        assertThat(c.getChannelId()).isEqualTo("c1");
        assertThat(c.isComplete()).isTrue();
        Map<String, Object> p = c.getPayload();
        assertThat(p).containsEntry("event_type", "skilldev.error");
        assertThat(p).containsEntry("error", "bad");
    }

    @Test
    @DisplayName("eventToChunk copies the event payload + emits the type, non-terminal")
    void eventToChunkShape() {
        SkillDevEvent e = new SkillDevEvent(
                SkillDevEnums.SkillDevEventType.PROGRESS,
                Map.of("step", "init"),
                "t1");
        AgentResponseChunk c = SkillDevChunkBuilder.eventToChunk(e, "r1", "c1");
        assertThat(c.getRequestId()).isEqualTo("r1");
        assertThat(c.getChannelId()).isEqualTo("c1");
        assertThat(c.isComplete()).isFalse();
        Map<String, Object> p = c.getPayload();
        assertThat(p).containsEntry("event_type", "progress");
        assertThat(p).containsEntry("step", "init");
        assertThat(p).doesNotContainKey("task_id");
    }

    @Test
    @DisplayName("eventToChunk tolerates null event payload")
    void eventToChunkNullPayload() {
        SkillDevEvent e = new SkillDevEvent(
                SkillDevEnums.SkillDevEventType.STAGE_CHANGED, null, "t1");
        AgentResponseChunk c = SkillDevChunkBuilder.eventToChunk(e, "r", "c");
        Map<String, Object> p = c.getPayload();
        assertThat(p).containsEntry("event_type", "stage_changed");
        assertThat(p).doesNotContainKey("task_id");
    }
}
