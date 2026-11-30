/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.multiagent.state;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Serialized snapshot of both queue slots (Python
 * {@code core/runner/agent_message_queue.py:MessageQueueState}: {@code receive_queue_messages},
 * {@code processing_queue_messages}, {@code snapshot_time}).
 *
 * @since 0.1.1
 */
public class MessageQueueState {
    private List<Map<String, Object>> receiveQueueMessages;
    private List<Map<String, Object>> processingQueueMessages;
    private String snapshotTime;

    public MessageQueueState() {
        this(new ArrayList<>(), new ArrayList<>(), java.time.Instant.now().toString());
    }

    /**
     * Full constructor.
     *
     * @param receiveQueueMessages serialized receive-queue envelopes
     * @param processingQueueMessages serialized processing-queue envelopes
     * @param snapshotTime ISO snapshot timestamp
     * @since 0.1.1
     */
    public MessageQueueState(List<Map<String, Object>> receiveQueueMessages,
            List<Map<String, Object>> processingQueueMessages, String snapshotTime) {
        this.receiveQueueMessages = receiveQueueMessages == null ? new ArrayList<>() : receiveQueueMessages;
        this.processingQueueMessages = processingQueueMessages == null
                ? new ArrayList<>() : processingQueueMessages;
        this.snapshotTime = snapshotTime;
    }

    /**
     * Python {@code from_dict} parity — empty/null data yields an empty snapshot.
     *
     * @param data serialized map
     * @return restored state
     * @since 0.1.1
     */
    @SuppressWarnings("unchecked")
    public static MessageQueueState fromDict(Map<String, Object> data) {
        if (data == null) {
            return new MessageQueueState();
        }
        return new MessageQueueState(
                copyList(data.get("receive_queue_messages")),
                copyList(data.get("processing_queue_messages")),
                data.get("snapshot_time") == null ? java.time.Instant.now().toString()
                        : String.valueOf(data.get("snapshot_time")));
    }

    /**
     * Python {@code to_dict} parity.
     *
     * @return serializable map
     * @since 0.1.1
     */
    public Map<String, Object> toDict() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("receive_queue_messages", new ArrayList<>(receiveQueueMessages));
        map.put("processing_queue_messages", new ArrayList<>(processingQueueMessages));
        map.put("snapshot_time", snapshotTime);
        return map;
    }

    /**
     * receiveQueueMessages.
     *
     * @return serialized receive-queue envelopes
     * @since 0.1.1
     */
    public List<Map<String, Object>> getReceiveQueueMessages() {
        return receiveQueueMessages;
    }

    /**
     * processingQueueMessages.
     *
     * @return serialized processing-queue envelopes
     * @since 0.1.1
     */
    public List<Map<String, Object>> getProcessingQueueMessages() {
        return processingQueueMessages;
    }

    /**
     * snapshotTime.
     *
     * @return ISO snapshot timestamp
     * @since 0.1.1
     */
    public String getSnapshotTime() {
        return snapshotTime;
    }

    private static List<Map<String, Object>> copyList(Object raw) {
        List<Map<String, Object>> copy = new ArrayList<>();
        if (raw instanceof List<?> source) {
            // 逐项容错（与 AgentMessageQueue.loadState 风格一致）：非 Map 元素跳过，
            // 避免恢复时 ClassCastException 使整个队列恢复失败
            for (Object item : source) {
                if (item instanceof Map<?, ?> map) {
                    copy.add(new LinkedHashMap<>(stringKeyMap(map)));
                }
            }
        }
        return copy;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringKeyMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((k, v) -> result.put(String.valueOf(k), v));
        return result;
    }
}
