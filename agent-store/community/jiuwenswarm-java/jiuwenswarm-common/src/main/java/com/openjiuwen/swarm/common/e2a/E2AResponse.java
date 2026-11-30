/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.openjiuwen.swarm.common.Json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * E2A unified response: one instance per outbound record (including each streaming frame).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.E2AResponse} dataclass. {@link #toDict()} uses Jackson;
 * {@link #fromDict(Map)} mirrors {@code _e2a_response_from_dict} (provenance + timestamp normalization).
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class E2AResponse {
    @JsonProperty("protocol_version")
    private String protocolVersion = E2AEnvelope.E2A_PROTOCOL_VERSION;

    @JsonProperty("response_id")
    private String responseId;

    @JsonProperty("request_id")
    private String requestId;

    private int sequence;

    @JsonProperty("is_final")
    private boolean finalResponse;

    private String status = E2AConstants.E2A_RESPONSE_STATUS_IN_PROGRESS;

    @JsonProperty("response_kind")
    private String responseKind = "";

    private String timestamp;

    private E2AProvenance provenance = new E2AProvenance();

    private Map<String, Object> body = new LinkedHashMap<>();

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

    @JsonProperty("is_stream")
    private boolean stream;

    @JsonProperty("identity_origin")
    private IdentityOrigin identityOrigin = IdentityOrigin.AGENT;

    private String channel;
    private String userId;

    @JsonProperty("agent_ref")
    private Object agentRef;

    @JsonProperty("source_agent_id")
    private String sourceAgentId;

    private String method;

    private Map<String, Object> projections = new LinkedHashMap<>();

    @JsonProperty("channel_context")
    private Map<String, Object> channelContext = new LinkedHashMap<>();

    private Map<String, Object> metadata = new LinkedHashMap<>();

    @JsonProperty("a2a_metadata")
    private Map<String, Object> a2aMetadata = new LinkedHashMap<>();

    @JsonProperty("acp_meta")
    private Map<String, Object> acpMeta = new LinkedHashMap<>();

    public E2AResponse() {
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
     * Serialize to a JSON-friendly dict.
     *
     * @return the serialized map
     * @since 0.2.0
     */
    public Map<String, Object> toDict() {
        return Json.MAPPER.convertValue(this, Json.MAP_TYPE);
    }

    /**
     * Deserialize from a dict (with provenance + timestamp normalization).
     *
     * @param data source map
     * @return a new response
     * @since 0.2.0
     */
    public static E2AResponse fromDict(Map<String, Object> data) {
        return E2AResponseDeserializer.deserialize(data);
    }

    // ==================== getters / setters ====================

    public String getProtocolVersion() {
        return protocolVersion;
    }

    public void setProtocolVersion(String protocolVersion) {
        this.protocolVersion = protocolVersion;
    }

    public String getResponseId() {
        return responseId;
    }

    public void setResponseId(String responseId) {
        this.responseId = responseId;
    }

    public String getRequestId() {
        return requestId;
    }

    public void setRequestId(String requestId) {
        this.requestId = requestId;
    }

    public int getSequence() {
        return sequence;
    }

    public void setSequence(int sequence) {
        this.sequence = sequence;
    }

    public boolean isFinalResponse() {
        return finalResponse;
    }

    public void setFinalResponse(boolean finalResponse) {
        this.finalResponse = finalResponse;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getResponseKind() {
        return responseKind;
    }

    public void setResponseKind(String responseKind) {
        this.responseKind = responseKind != null ? responseKind : "";
    }

    public String getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(String timestamp) {
        this.timestamp = timestamp;
    }

    public E2AProvenance getProvenance() {
        return provenance;
    }

    public void setProvenance(E2AProvenance provenance) {
        this.provenance = provenance != null ? provenance : new E2AProvenance();
    }

    public Map<String, Object> getBody() {
        return body;
    }

    public void setBody(Map<String, Object> body) {
        this.body = body != null ? body : new LinkedHashMap<>();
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

    public boolean isStream() {
        return stream;
    }

    public void setStream(boolean stream) {
        this.stream = stream;
    }

    public IdentityOrigin getIdentityOrigin() {
        return identityOrigin;
    }

    public void setIdentityOrigin(IdentityOrigin identityOrigin) {
        this.identityOrigin = identityOrigin != null ? identityOrigin : IdentityOrigin.AGENT;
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

    public Map<String, Object> getProjections() {
        return projections;
    }

    public void setProjections(Map<String, Object> projections) {
        this.projections = projections != null ? projections : new LinkedHashMap<>();
    }

    public Map<String, Object> getChannelContext() {
        return channelContext;
    }

    public void setChannelContext(Map<String, Object> channelContext) {
        this.channelContext = channelContext != null ? channelContext : new LinkedHashMap<>();
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public void setMetadata(Map<String, Object> metadata) {
        this.metadata = metadata != null ? metadata : new LinkedHashMap<>();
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
