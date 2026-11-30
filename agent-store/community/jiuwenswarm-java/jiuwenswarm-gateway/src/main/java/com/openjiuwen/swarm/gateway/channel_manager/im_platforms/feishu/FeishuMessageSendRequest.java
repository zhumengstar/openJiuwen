/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

/**
 * A Feishu message send request.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.im_platforms.feishu.feishu_connect.FeishuMessageSendRequest}
 * (dataclass). Mutable POJO.
 *
 * @since 0.2.0
 */
public class FeishuMessageSendRequest {

    private String receiveId;
    private String idType;
    private String msgType;
    private String content;
    private String logLabel = "";
    private int maxRetries = 3;

    public FeishuMessageSendRequest() {
    }

    public FeishuMessageSendRequest(String receiveId, String idType, String msgType, String content) {
        this.receiveId = receiveId;
        this.idType = idType;
        this.msgType = msgType;
        this.content = content;
    }

    public String getReceiveId() { return receiveId; }
    public void setReceiveId(String receiveId) { this.receiveId = receiveId; }
    public String getIdType() { return idType; }
    public void setIdType(String idType) { this.idType = idType; }
    public String getMsgType() { return msgType; }
    public void setMsgType(String msgType) { this.msgType = msgType; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getLogLabel() { return logLabel; }
    public void setLogLabel(String logLabel) { this.logLabel = logLabel != null ? logLabel : ""; }
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
}
