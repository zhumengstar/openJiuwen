/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Identity authentication info (filled on demand).
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.models.E2AAuth} dataclass.
 *
 * @since 0.2.0
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class E2AAuth {
    @JsonProperty("method_id")
    private String methodId;

    @JsonProperty("bearer_token")
    private String bearerToken;

    @JsonProperty("api_key_ref")
    private String apiKeyRef;

    @JsonProperty("credential_ref")
    private String credentialRef;

    @JsonProperty("extra_headers")
    private Map<String, String> extraHeaders = new LinkedHashMap<>();

    @JsonProperty("_meta")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, Object> meta = new LinkedHashMap<>();

    public E2AAuth() {
    }

    public String getMethodId() {
        return methodId;
    }

    public void setMethodId(String methodId) {
        this.methodId = methodId;
    }

    public String getBearerToken() {
        return bearerToken;
    }

    public void setBearerToken(String bearerToken) {
        this.bearerToken = bearerToken;
    }

    public String getApiKeyRef() {
        return apiKeyRef;
    }

    public void setApiKeyRef(String apiKeyRef) {
        this.apiKeyRef = apiKeyRef;
    }

    public String getCredentialRef() {
        return credentialRef;
    }

    public void setCredentialRef(String credentialRef) {
        this.credentialRef = credentialRef;
    }

    public Map<String, String> getExtraHeaders() {
        return extraHeaders;
    }

    public void setExtraHeaders(Map<String, String> extraHeaders) {
        this.extraHeaders = extraHeaders != null ? extraHeaders : new LinkedHashMap<>();
    }

    public Map<String, Object> getMeta() {
        return meta;
    }

    public void setMeta(Map<String, Object> meta) {
        this.meta = meta != null ? meta : new LinkedHashMap<>();
    }
}
