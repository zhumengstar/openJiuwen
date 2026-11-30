/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import java.util.Map;

/**
 * A parsed Feishu inbound message.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.im_platforms.feishu.feishu_connect.FeishuInboundMessage}
 * (dataclass). Mutable POJO.
 *
 * @since 0.2.0
 */
public class FeishuInboundMessage {

    private String messageId;
    private String chatId;
    private String content;
    private String userId;
    private String botId;
    private Map<String, Object> metadata;
    private Map<String, Object> params;

    public FeishuInboundMessage() {
    }

    public FeishuInboundMessage(String messageId, String chatId, String content,
            String userId, String botId, Map<String, Object> metadata, Map<String, Object> params) {
        this.messageId = messageId;
        this.chatId = chatId;
        this.content = content;
        this.userId = userId;
        this.botId = botId;
        this.metadata = metadata;
        this.params = params;
    }

    public String getMessageId() { return messageId; }
    public void setMessageId(String messageId) { this.messageId = messageId; }
    public String getChatId() { return chatId; }
    public void setChatId(String chatId) { this.chatId = chatId; }
    public String getContent() { return content; }
    public void setContent(String content) { this.content = content; }
    public String getUserId() { return userId; }
    public void setUserId(String userId) { this.userId = userId; }
    public String getBotId() { return botId; }
    public void setBotId(String botId) { this.botId = botId; }
    public Map<String, Object> getMetadata() { return metadata; }
    public void setMetadata(Map<String, Object> metadata) { this.metadata = metadata; }
    public Map<String, Object> getParams() { return params; }
    public void setParams(Map<String, Object> params) { this.params = params; }
}
