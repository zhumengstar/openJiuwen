/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.swarm.common.Json;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * E2A unified envelope: single structure compatible with multi-protocol entry, parsed by the gateway/adapter layer
 * before invoking the Agent.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.E2AEnvelope} dataclass. {@link #toDict()} uses Jackson to
 * mirror the recursive {@code _dataclass_to_json_dict} behaviour (enums → value, nested dataclasses → dict); the static
 * {@link #fromDict(Map)} mirrors the Python {@code _envelope_from_dict} including provenance migration, legacy
 * {@code payload} merge and timestamp normalization.
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class E2AEnvelope {
    /** E2A payload protocol version (mirrors Python {@code E2A_PROTOCOL_VERSION}). */
    public static final String E2A_PROTOCOL_VERSION = "1.0";

    @JsonProperty("protocol_version")
    private String protocolVersion = E2A_PROTOCOL_VERSION;

    private E2AProvenance provenance = new E2AProvenance();

    @JsonProperty("request_id")
    private String requestId;

    @JsonProperty("jsonrpc_id")
    private Object jsonrpcId;

    @JsonProperty("correlation_id")
    private String correlationId;

    @JsonProperty("task_id")
    private String taskId;

    @JsonProperty("context_id")
    private String contextId;

    @JsonProperty("session_id")
    private String sessionId;

    @JsonProperty("message_id")
    private String messageId;

    private String timestamp;

    @JsonProperty("identity_origin")
    private IdentityOrigin identityOrigin = IdentityOrigin.USER;

    private String channel;
    private String userId;

    @JsonProperty("agent_ref")
    private Object agentRef;

    @JsonProperty("chat_id")
    private String chatId;

    @JsonProperty("source_agent_id")
    private String sourceAgentId;

    private String method;

    private Map<String, Object> params = new LinkedHashMap<>();

    @JsonProperty("ext_method")
    private String extMethod;

    @JsonProperty("session_update_kind")
    private String sessionUpdateKind;

    @JsonProperty("is_stream")
    private boolean stream;

    @JsonProperty("expected_output_modes")
    private List<String> expectedOutputModes = new ArrayList<>();

    private E2AAuth auth;

    @JsonProperty("channel_context")
    private Map<String, Object> channelContext = new LinkedHashMap<>();

    @JsonProperty("a2a_metadata")
    private Map<String, Object> a2aMetadata = new LinkedHashMap<>();

    @JsonProperty("acp_meta")
    private Map<String, Object> acpMeta = new LinkedHashMap<>();

    public E2AEnvelope() {
    }

    /**
     * If {@code timestamp} is unset, fill the current UTC ISO-8601 string.
     *
     * @since 0.2.0
     */
    public void ensureTimestamp() {
        if (timestamp == null) {
            timestamp = E2AModels.utcNowIso();
        }
    }

    /**
     * Serialize to a JSON-friendly dict (enums → values, nested dataclasses → dicts).
     *
     * @return the serialized map
     * @since 0.2.0
     */
    public Map<String, Object> toDict() {
        return Json.MAPPER.convertValue(this, Json.MAP_TYPE);
    }

    /**
     * Deserialize from a dict (with provenance migration, legacy {@code payload} merge, timestamp normalization).
     *
     * @param data source map
     * @return a new envelope
     * @since 0.2.0
     */
    public static E2AEnvelope fromDict(Map<String, Object> data) {
        return E2AEnvelopeDeserializer.deserialize(data);
    }

    // ==================== getters / setters ====================

    public String getProtocolVersion() {
        return protocolVersion;
    }

    public void setProtocolVersion(String protocolVersion) {
        this.protocolVersion = protocolVersion;
    }

    public E2AProvenance getProvenance() {
        return provenance;
    }

    public void setProvenance(E2AProvenance provenance) {
        this.provenance = provenance != null ? provenance : new E2AProvenance();
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public Object getJsonrpcId() {
        return jsonrpcId;
    }

    public void setJsonrpcId(Object jsonrpcId) {
        this.jsonrpcId = jsonrpcId;
    }

    public String getCorrelationId() {
        return correlationId;
    }

    public void setCorrelationId(String correlationId) {
        this.correlationId = correlationId;
    }

    public String getTaskId() {
        return taskId;
    }

    public void setTaskId(String taskId) {
        this.taskId = taskId;
    }

    public String getContextId() {
        return contextId;
    }

    public void setContextId(String contextId) {
        this.contextId = contextId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public void setSessionId(String sessionId) {
        this.sessionId = sessionId;
    }

    public String getMessageId() {
        return messageId;
    }

    public void setMessageId(String messageId) {
        this.messageId = messageId;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(String timestamp) {
        this.timestamp = timestamp;
    }

    public IdentityOrigin getIdentityOrigin() {
        return identityOrigin;
    }

    public void setIdentityOrigin(IdentityOrigin identityOrigin) {
        this.identityOrigin = identityOrigin != null ? identityOrigin : IdentityOrigin.USER;
    }

    public String getChannel() {
        return channel;
    }

    public void setChannel(String channel) {
        this.channel = channel;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public Object getAgentRef() {
        return agentRef;
    }

    public void setAgentRef(Object agentRef) {
        this.agentRef = agentRef;
    }

    public String getChatId() {
        return chatId;
    }

    public void setChatId(String chatId) {
        this.chatId = chatId;
    }

    public String getSourceAgentId() {
        return sourceAgentId;
    }

    public void setSourceAgentId(String sourceAgentId) {
        this.sourceAgentId = sourceAgentId;
    }

    public String getMethod() {
        return method;
    }

    public void setMethod(String method) {
        this.method = method;
    }

    public Map<String, Object> getParams() {
        return params;
    }

    public void setParams(Map<String, Object> params) {
        this.params = params != null ? params : new LinkedHashMap<>();
    }

    public String getExtMethod() {
        return extMethod;
    }

    public void setExtMethod(String extMethod) {
        this.extMethod = extMethod;
    }

    public String getSessionUpdateKind() {
        return sessionUpdateKind;
    }

    public void setSessionUpdateKind(String sessionUpdateKind) {
        this.sessionUpdateKind = sessionUpdateKind;
    }

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public List<String> getExpectedOutputModes() {
        return expectedOutputModes;
    }

    public void setExpectedOutputModes(List<String> expectedOutputModes) {
        this.expectedOutputModes = expectedOutputModes != null ? expectedOutputModes : new ArrayList<>();
    }

    public E2AAuth getAuth() {
        return auth;
    }

    public void setAuth(E2AAuth auth) {
        this.auth = auth;
    }

    public Map<String, Object> getChannelContext() {
        return channelContext;
    }

    public void setChannelContext(Map<String, Object> channelContext) {
        this.channelContext = channelContext != null ? channelContext : new LinkedHashMap<>();
    }

    public Map<String, Object> getA2aMetadata() {
        return a2aMetadata;
    }

    public void setA2aMetadata(Map<String, Object> a2aMetadata) {
        this.a2aMetadata = a2aMetadata != null ? a2aMetadata : new LinkedHashMap<>();
    }

    public Map<String, Object> getAcpMeta() {
        return acpMeta;
    }

    public void setAcpMeta(Map<String, Object> acpMeta) {
        this.acpMeta = acpMeta != null ? acpMeta : new LinkedHashMap<>();
    }
}
