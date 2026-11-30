/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.feishu;

import java.util.ArrayList;
import java.util.List;

/**
 * Feishu/Lark channel configuration.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.im_platforms.feishu.feishu_connect.FeishuConfig}
 * (pydantic BaseModel). Mutable POJO with the same fields and defaults.
 *
 * @since 0.2.0
 */
public class FeishuConfig {

    private boolean enabled = false;
    private String appId = "";
    private String appSecret = "";
    private String encryptKey = "";
    private String verificationToken = "";
    private List<String> allowFrom = new ArrayList<>();
    private boolean enableStreaming = true;
    private String chatId = "";
    private String channelId = "feishu";
    private String botKey = "";
    private String lastChatId = "";
    private String lastOpenId = "";
    private long maxDownloadSize = 100L * 1024 * 1024; // 100 MB
    private int downloadTimeout = 60;
    private boolean enableFileUpload = true;
    private String tempFileDir = "";
    private String myUserId = "";
    private String botName = "";
    private boolean groupDigitalAvatar = false;
    private boolean enableMemory = false;
    private int messageMergeWindowMs = 15000;

    public FeishuConfig() {
    }

    // ── getters / setters ───────────────────────────────

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getAppId() { return appId; }
    public void setAppId(String appId) { this.appId = appId != null ? appId : ""; }

    public String getAppSecret() { return appSecret; }
    public void setAppSecret(String appSecret) { this.appSecret = appSecret != null ? appSecret : ""; }

    public String getEncryptKey() { return encryptKey; }
    public void setEncryptKey(String encryptKey) { this.encryptKey = encryptKey != null ? encryptKey : ""; }

    public String getVerificationToken() { return verificationToken; }
    public void setVerificationToken(String verificationToken) {
        this.verificationToken = verificationToken != null ? verificationToken : "";
    }

    public List<String> getAllowFrom() { return allowFrom; }
    public void setAllowFrom(List<String> allowFrom) {
        this.allowFrom = allowFrom != null ? allowFrom : new ArrayList<>();
    }

    public boolean isEnableStreaming() { return enableStreaming; }
    public void setEnableStreaming(boolean enableStreaming) { this.enableStreaming = enableStreaming; }

    public String getChatId() { return chatId; }
    public void setChatId(String chatId) { this.chatId = chatId != null ? chatId : ""; }

    public String getChannelId() { return channelId; }
    public void setChannelId(String channelId) {
        this.channelId = channelId != null && !channelId.isEmpty() ? channelId : "feishu";
    }

    public String getBotKey() { return botKey; }
    public void setBotKey(String botKey) { this.botKey = botKey != null ? botKey : ""; }

    public String getLastChatId() { return lastChatId; }
    public void setLastChatId(String lastChatId) { this.lastChatId = lastChatId != null ? lastChatId : ""; }

    public String getLastOpenId() { return lastOpenId; }
    public void setLastOpenId(String lastOpenId) { this.lastOpenId = lastOpenId != null ? lastOpenId : ""; }

    public long getMaxDownloadSize() { return maxDownloadSize; }
    public void setMaxDownloadSize(long maxDownloadSize) { this.maxDownloadSize = maxDownloadSize; }

    public int getDownloadTimeout() { return downloadTimeout; }
    public void setDownloadTimeout(int downloadTimeout) { this.downloadTimeout = downloadTimeout; }

    public boolean isEnableFileUpload() { return enableFileUpload; }
    public void setEnableFileUpload(boolean enableFileUpload) { this.enableFileUpload = enableFileUpload; }

    public String getTempFileDir() { return tempFileDir; }
    public void setTempFileDir(String tempFileDir) { this.tempFileDir = tempFileDir != null ? tempFileDir : ""; }

    public String getMyUserId() { return myUserId; }
    public void setMyUserId(String myUserId) { this.myUserId = myUserId != null ? myUserId : ""; }

    public String getBotName() { return botName; }
    public void setBotName(String botName) { this.botName = botName != null ? botName : ""; }

    public boolean isGroupDigitalAvatar() { return groupDigitalAvatar; }
    public void setGroupDigitalAvatar(boolean groupDigitalAvatar) {
        this.groupDigitalAvatar = groupDigitalAvatar;
    }

    public boolean isEnableMemory() { return enableMemory; }
    public void setEnableMemory(boolean enableMemory) { this.enableMemory = enableMemory; }

    public int getMessageMergeWindowMs() { return messageMergeWindowMs; }
    public void setMessageMergeWindowMs(int messageMergeWindowMs) {
        this.messageMergeWindowMs = messageMergeWindowMs;
    }
}
