/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevEnums.SkillDevEventType;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Static utility for building the {@link AgentResponseChunk}s the
 * SkillDev pipeline emits.
 *
 * <p>Mirrors the {@code _error_chunk} / {@code _event_to_chunk} static
 * methods in Python's
 * {@code jiuwenswarm/server/runtime/skill/skilldev/service.py}. The
 * class is a stand-alone utility so the {@code SkillDevService} body
 * (which depends on the agent-core SDK + the request lifecycle) can
 * reuse the builders when it lands.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>errorChunk + eventToChunk: migrated.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class SkillDevChunkBuilder {

    private SkillDevChunkBuilder() {
    }

    /**
     * Wrap a {@link SkillDevEvent} into a non-terminal
     * {@link AgentResponseChunk}. Mirrors Python's
     * {@code SkillDevService._event_to_chunk}.
     */
    public static AgentResponseChunk eventToChunk(SkillDevEvent event,
                                                String requestId,
                                                String channelId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", event.eventType().typeName());
        if (event.payload() != null) {
            payload.putAll(event.payload());
        }
        AgentResponseChunk chunk = new AgentResponseChunk(requestId, channelId);
        chunk.setPayload(payload);
        chunk.setComplete(false);
        return chunk;
    }

    /**
     * Build a terminal error chunk. Mirrors Python's
     * {@code SkillDevService._error_chunk}.
     */
    public static AgentResponseChunk errorChunk(String requestId,
                                               String channelId,
                                               String message) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("event_type", "skilldev.error");
        payload.put("error", message);
        AgentResponseChunk chunk = new AgentResponseChunk(requestId, channelId);
        chunk.setPayload(payload);
        chunk.setComplete(true);
        return chunk;
    }
}
