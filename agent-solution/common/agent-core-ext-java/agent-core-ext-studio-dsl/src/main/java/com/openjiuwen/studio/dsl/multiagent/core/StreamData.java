/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.core;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Stream frame carrier, mirroring the Python
 * {@code jiuwen/orchestration/flow/stream/base.py:StreamData} shape
 * {@code (code, msg, data, execution_id, index, is_struct_message)}.
 *
 * <p>{@code code} is stored as a plain int (the Python property unwraps its enum the same way),
 * so classification is a direct int comparison against {@link StreamCode#getValue()}.</p>
 *
 * @since 0.1.1
 */
public class StreamData {
    private int code;
    private String msg;
    private Object data;
    private String executionId;
    private int index;
    private boolean structMessage;

    public StreamData() {
    }

    /**
     * Python {@code StreamData(code, msg, data, execution_id)} parity.
     *
     * @param code protocol code
     * @param msg status label
     * @param data payload
     * @param executionId execution id
     * @since 0.1.1
     */
    public StreamData(int code, String msg, Object data, String executionId) {
        this(code, msg, data, executionId, 0, false);
    }

    /**
     * Full Python constructor parity.
     *
     * @param code protocol code
     * @param msg status label
     * @param data payload
     * @param executionId execution id
     * @param index frame index
     * @param structMessage struct flag
     * @since 0.1.1
     */
    public StreamData(int code, String msg, Object data, String executionId, int index, boolean structMessage) {
        this.code = code;
        this.msg = msg;
        this.data = data;
        this.executionId = executionId;
        this.index = index;
        this.structMessage = structMessage;
    }

    /**
     * code.
     *
     * @return protocol code
     * @since 0.1.1
     */
    public int getCode() {
        return code;
    }

    /**
     * Sets code.
     *
     * @param code protocol code
     * @since 0.1.1
     */
    public void setCode(int code) {
        this.code = code;
    }

    /**
     * msg.
     *
     * @return status label
     * @since 0.1.1
     */
    public String getMsg() {
        return msg;
    }

    /**
     * Sets msg.
     *
     * @param msg status label
     * @since 0.1.1
     */
    public void setMsg(String msg) {
        this.msg = msg;
    }

    /**
     * data.
     *
     * @return payload
     * @since 0.1.1
     */
    public Object getData() {
        return data;
    }

    /**
     * Sets data.
     *
     * @param data payload
     * @since 0.1.1
     */
    public void setData(Object data) {
        this.data = data;
    }

    /**
     * executionId.
     *
     * @return execution id
     * @since 0.1.1
     */
    public String getExecutionId() {
        return executionId;
    }

    /**
     * Sets executionId.
     *
     * @param executionId execution id
     * @since 0.1.1
     */
    public void setExecutionId(String executionId) {
        this.executionId = executionId;
    }

    /**
     * index.
     *
     * @return frame index
     * @since 0.1.1
     */
    public int getIndex() {
        return index;
    }

    /**
     * Sets index.
     *
     * @param index frame index
     * @since 0.1.1
     */
    public void setIndex(int index) {
        this.index = index;
    }

    /**
     * structMessage.
     *
     * @return struct flag
     * @since 0.1.1
     */
    public boolean isStructMessage() {
        return structMessage;
    }

    /**
     * Sets structMessage.
     *
     * @param structMessage struct flag
     * @since 0.1.1
     */
    public void setStructMessage(boolean structMessage) {
        this.structMessage = structMessage;
    }

    /**
     * Python {@code to_dict} parity (snake_case keys).
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("code", code);
        map.put("msg", msg);
        map.put("data", data);
        map.put("execution_id", executionId);
        map.put("index", index);
        map.put("is_struct_message", structMessage);
        return map;
    }

    /**
     * Python {@code from_dict} parity.
     *
     * @param map serializable map
     * @return restored stream data
     * @since 0.1.1
     */
    public static StreamData fromDict(Map<String, Object> map) {
        StreamData streamData = new StreamData();
        if (map == null) {
            return streamData;
        }
        streamData.code = asInt(map.get("code"));
        streamData.msg = map.get("msg") == null ? null : String.valueOf(map.get("msg"));
        streamData.data = map.get("data");
        streamData.executionId = map.get("execution_id") == null ? null : String.valueOf(map.get("execution_id"));
        streamData.index = asInt(map.get("index"));
        Object struct = map.get("is_struct_message");
        streamData.structMessage = Boolean.TRUE.equals(struct) || "true".equalsIgnoreCase(String.valueOf(struct));
        return streamData;
    }

    private static int asInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }
}
