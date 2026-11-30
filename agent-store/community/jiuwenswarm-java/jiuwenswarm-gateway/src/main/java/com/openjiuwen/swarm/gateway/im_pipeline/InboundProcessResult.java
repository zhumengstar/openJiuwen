/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Result of {@link IMConversationProcessor#process}.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_inbound.InboundProcessResult} dataclass.
 * Mutable POJO (mirrors the Python dataclass, which is mutable by default).
 *
 * @since 0.2.0
 */
public class InboundProcessResult {

    private boolean shouldForward = true;
    private String rewrittenContent;
    private Map<String, Object> metadataPatch = new LinkedHashMap<>();
    private String reason = "";

    public InboundProcessResult() {
    }

    public InboundProcessResult(boolean shouldForward, String reason) {
        this.shouldForward = shouldForward;
        this.reason = reason;
    }

    public boolean isShouldForward() {
        return shouldForward;
    }

    public void setShouldForward(boolean shouldForward) {
        this.shouldForward = shouldForward;
    }

    public String getRewrittenContent() {
        return rewrittenContent;
    }

    public void setRewrittenContent(String rewrittenContent) {
        this.rewrittenContent = rewrittenContent;
    }

    public Map<String, Object> getMetadataPatch() {
        return metadataPatch;
    }

    public void setMetadataPatch(Map<String, Object> metadataPatch) {
        this.metadataPatch = metadataPatch == null ? new LinkedHashMap<>() : metadataPatch;
    }

    public String getReason() {
        return reason;
    }

    public void setReason(String reason) {
        this.reason = reason == null ? "" : reason;
    }
}
