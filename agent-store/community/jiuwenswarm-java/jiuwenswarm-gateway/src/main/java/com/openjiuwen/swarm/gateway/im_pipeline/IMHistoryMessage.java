/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.im_pipeline;

/**
 * A recent IM message loaded from a platform's history, used as LLM prompt context.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.im_pipeline.im_inbound.IMHistoryMessage} dataclass.
 * Mutable POJO (mirrors the Python dataclass, which is mutable by default).
 *
 * @since 0.2.0
 */
public class IMHistoryMessage {

    private String userId;
    private String userName;
    private String content;
    private long timestampMs;

    public IMHistoryMessage() {
    }

    public IMHistoryMessage(String userId, String userName, String content, long timestampMs) {
        this.userId = userId;
        this.userName = userName;
        this.content = content;
        this.timestampMs = timestampMs;
    }

    public String getUserId() {
        return userId;
    }

    public void setUserId(String userId) {
        this.userId = userId;
    }

    public String getUserName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public long getTimestampMs() {
        return timestampMs;
    }

    public void setTimestampMs(long timestampMs) {
        this.timestampMs = timestampMs;
    }
}
