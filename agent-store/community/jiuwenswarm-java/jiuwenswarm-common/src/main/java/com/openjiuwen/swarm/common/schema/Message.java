/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Unified inter-component message structure.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.message.Message} dataclass. Mutable POJO (mirrors the Python
 * dataclass which is mutable by default), with an explicit no-arg constructor and direct field access via
 * getters/setters.
 *
 * <p>The {@code type} field is one of {@code "req"}/{@code "res"}/{@code "event"} (kept as a {@link String} to mirror
 * the Python {@code Literal["req","res","event"]}).
 *
 * <p>Field names follow the Python snake_case wire form via {@link JsonProperty} so that
 * any Jackson-based serialization matches Python's {@code dataclasses.asdict}.
 *
 * @since 0.2.0
 */
public class Message {
    private String id;
    private String type;
    @JsonProperty("channel_id")
    private String channelId;
    @JsonProperty("session_id")
    private String sessionId;
    private Map<String, Object> params;
    private double timestamp;
    private boolean ok;
    private String provider;
    @JsonProperty("chat_id")
    private String chatId;
    @JsonProperty("user_id")
    private String userId;
    @JsonProperty("bot_id")
    private String botId;
    @JsonProperty("app_id")
    private String appId;
    @JsonProperty("agent_ref")
    private Object agentRef;
    private Map<String, Object> payload;
    @JsonProperty("req_method")
    private ReqMethod reqMethod;
    @JsonProperty("event_type")
    private EventType eventType;
    private Mode mode = Mode.AGENT;
    @JsonProperty("is_stream")
    private boolean stream;
    @JsonProperty("stream_seq")
    private Integer streamSeq;
    @JsonProperty("stream_id")
    private String streamId;
    private Map<String, Object> metadata;
    @JsonProperty("group_digital_avatar")
    private boolean groupDigitalAvatar;
    @JsonProperty("enable_memory")
    private Boolean enableMemory;
    @JsonProperty("enable_streaming")
    private boolean enableStreaming = true;

    /**
     * No-arg constructor (defaults: {@code mode = AGENT}, {@code enableStreaming = true}).
     *
     * @since 0.2.0
     */
    public Message() {
    }

    /**
     * Required-fields constructor mirroring the Python dataclass required fields.
     *
     * @param id id
     * @param type "req"/"res"/"event"
     * @param channelId channel id
     * @param sessionId session id (nullable)
     * @param params params
     * @param timestamp timestamp (epoch seconds, matches Python {@code float})
     * @param ok ok flag
     * @since 0.2.0
     */
    public Message(String id, String type, String channelId, String sessionId, Map<String, Object> params,
            double timestamp, boolean ok) {
        this.id = Objects.requireNonNull(id, "id");
        this.type = Objects.requireNonNull(type, "type");
        this.channelId = Objects.requireNonNull(channelId, "channelId");
        this.sessionId = sessionId;
        this.params = params != null ? params : new LinkedHashMap<>();
        this.timestamp = timestamp;
        this.ok = ok;
    }

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public Map<String, Object> getParams() {
        return params;
    }

    public void setParams(Map<String, Object> params) {
        this.params = params;
    }

    public double getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(double timestamp) {
        this.timestamp = timestamp;
    }

    public boolean isOk() {
        return ok;
    }

    public void setOk(boolean ok) {
        this.ok = ok;
    }

    public String getProvider() {
        return provider;
    }

    public void setProvider(String provider) {
        this.provider = provider;
    }

    public String getChatId() {
        return chatId;
    }

    public void setChatId(String chatId) {
        this.chatId = chatId;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getBotId() {
        return botId;
    }

    public void setBotId(String botId) {
        this.botId = botId;
    }

    public String getAppId() {
        return appId;
    }

    public void setAppId(String appId) {
        this.appId = appId;
    }

    public Object getAgentRef() {
        return agentRef;
    }

    public void setAgentRef(Object agentRef) {
        this.agentRef = agentRef;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public void setPayload(Map<String, Object> payload) {
        this.payload = payload;
    }

    public ReqMethod getReqMethod() {
        return reqMethod;
    }

    public void setReqMethod(ReqMethod reqMethod) {
        this.reqMethod = reqMethod;
    }

    public EventType getEventType() {
        return eventType;
    }

    public void setEventType(EventType eventType) {
        this.eventType = eventType;
    }

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode != null ? mode : Mode.AGENT;
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public Integer getStreamSeq() {
        return streamSeq;
    }

    public void setStreamSeq(Integer streamSeq) {
        this.streamSeq = streamSeq;
    }

    public String getStreamId() {
        return streamId;
    }

    public void setStreamId(String streamId) {
        this.streamId = streamId;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata;
    }

    public boolean isGroupDigitalAvatar() {
        return groupDigitalAvatar;
    }

    public void setGroupDigitalAvatar(boolean groupDigitalAvatar) {
        this.groupDigitalAvatar = groupDigitalAvatar;
    }

    public Boolean getEnableMemory() {
        return enableMemory;
    }

    public void setEnableMemory(Boolean enableMemory) {
        this.enableMemory = enableMemory;
    }

    public boolean isEnableStreaming() {
        return enableStreaming;
    }

    public void setEnableStreaming(boolean enableStreaming) {
        this.enableStreaming = enableStreaming;
    }
}
