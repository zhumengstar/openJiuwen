/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Control-flow message flowing from a {@link Member} to the control agent (Python
 * {@code core/member.py:Message} dataclass shape
 * {@code (type, agent_id, data, timestamp, metadata)}).
 *
 * <p>{@code data} is always a {@link StreamData} frame; {@code type} is the classification result.
 * Supports snake_case {@code toDict}/{@code fromDict} so queue snapshots survive a round trip
 * (the Python oracle degrades messages to strings here; this port keeps them lossless).</p>
 *
 * @since 0.1.1
 */
public class Message {
    private MemberMessageType type;
    private String agentId;
    private StreamData data;
    private Long timestamp;
    private Map<String, Object> metadata;

    public Message() {
    }

    /**
     * Python {@code Message(type, agent_id, data)} parity.
     *
     * @param type control-flow type
     * @param agentId owning agent id
     * @param data stream frame
     * @since 0.1.1
     */
    public Message(MemberMessageType type, String agentId, StreamData data) {
        this(type, agentId, data, null, null);
    }

    /**
     * Full Python constructor parity.
     *
     * @param type control-flow type
     * @param agentId owning agent id
     * @param data stream frame
     * @param timestamp epoch millis, may be null (Python leaves it unset)
     * @param metadata metadata map, may be null
     * @since 0.1.1
     */
    public Message(MemberMessageType type, String agentId, StreamData data, Long timestamp,
            Map<String, Object> metadata) {
        this.type = type;
        this.agentId = agentId;
        this.data = data;
        this.timestamp = timestamp;
        this.metadata = metadata;
    }

    /**
     * type.
     *
     * @return control-flow type
     * @since 0.1.1
     */
    public MemberMessageType getType() {
        return type;
    }

    /**
     * Sets type.
     *
     * @param type control-flow type
     * @since 0.1.1
     */
    public void setType(MemberMessageType type) {
        this.type = type;
    }

    /**
     * agentId.
     *
     * @return owning agent id
     * @since 0.1.1
     */
    public String getAgentId() {
        return agentId;
    }

    /**
     * Sets agentId.
     *
     * @param agentId owning agent id
     * @since 0.1.1
     */
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    /**
     * data.
     *
     * @return stream frame
     * @since 0.1.1
     */
    public StreamData getData() {
        return data;
    }

    /**
     * Sets data.
     *
     * @param data stream frame
     * @since 0.1.1
     */
    public void setData(StreamData data) {
        this.data = data;
    }

    /**
     * timestamp.
     *
     * @return epoch millis, may be null
     * @since 0.1.1
     */
    public Long getTimestamp() {
        return timestamp;
    }

    /**
     * Sets timestamp.
     *
     * @param timestamp epoch millis
     * @since 0.1.1
     */
    public void setTimestamp(Long timestamp) {
        this.timestamp = timestamp;
    }

    /**
     * metadata.
     *
     * @return metadata map, may be null
     * @since 0.1.1
     */
    public Map<String, Object> getMetadata() {
        return metadata;
    }

    /**
     * Sets metadata.
     *
     * @param metadata metadata map
     * @since 0.1.1
     */
    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    /**
     * Python {@code to_dict} parity (snake_case keys); nested data via {@link StreamData#toDict()}.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("type", type == null ? null : type.getValue());
        map.put("agent_id", agentId);
        map.put("data", data == null ? null : data.toDict());
        map.put("timestamp", timestamp);
        map.put("metadata", metadata == null ? null : new LinkedHashMap<>(metadata));
        return map;
    }

    /**
     * Python {@code from_dict} parity.
     *
     * @param map serializable map
     * @return restored message
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static Message fromDict(Map<String, Object> map) {
        Message message = new Message();
        if (map == null) {
            return message;
        }
        Object type = map.get("type");
        for (MemberMessageType candidate : MemberMessageType.values()) {
            if (candidate.getValue().equals(String.valueOf(type))) {
                message.type = candidate;
                break;
            }
        }
        message.agentId = map.get("agent_id") == null ? null : String.valueOf(map.get("agent_id"));
        Object data = map.get("data");
        if (data instanceof Map<?, ?> dataMap) {
            message.data = StreamData.fromDict((Map<String, Object>) dataMap);
        }
        Object timestamp = map.get("timestamp");
        if (timestamp instanceof Number number) {
            message.timestamp = number.longValue();
        }
        Object metadata = map.get("metadata");
        if (metadata instanceof Map<?, ?> metadataMap) {
            message.metadata = new LinkedHashMap<>((Map<String, Object>) metadataMap);
        }
        return message;
    }
}
