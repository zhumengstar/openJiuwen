/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.channel_manager.im_platforms.wechat;

import java.util.ArrayList;
import java.util.List;

/**
 * Personal WeChat (iLink Bot API) channel configuration.
 *
 * <p>Mirrors Python's {@code jiuwenclaw.gateway.channel_manager.im_platforms.wechat.wechat_connect.WechatConfig}
 * (pydantic BaseModel). Mutable POJO with the same fields and defaults.
 *
 * @since 0.2.0
 */
public class WechatConfig {

    private boolean enabled = false;
    private String baseUrl = "https://ilinkai.weixin.qq.com";
    private String botToken = "";
    private String ilinkBotId = "";
    private String ilinkUserId = "";
    private List<String> allowFrom = new ArrayList<>();
    private boolean autoLogin = true;
    private double qrcodePollIntervalSec = 2.0;
    private int longPollTimeoutSec = 45;
    private double backoffBaseSec = 1.0;
    private double backoffMaxSec = 30.0;
    private String credentialFile = "~/.wx-ai-bridge/credentials.json";
    private boolean enableStreaming = true;

    public WechatConfig() {
    }

    // ── getters / setters ───────────────────────────────

    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }

    public String getBaseUrl() { return baseUrl; }
    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl != null && !baseUrl.isEmpty() ? baseUrl : "https://ilinkai.weixin.qq.com";
    }

    public String getBotToken() { return botToken; }
    public void setBotToken(String botToken) { this.botToken = botToken != null ? botToken : ""; }

    public String getIlinkBotId() { return ilinkBotId; }
    public void setIlinkBotId(String ilinkBotId) { this.ilinkBotId = ilinkBotId != null ? ilinkBotId : ""; }

    public String getIlinkUserId() { return ilinkUserId; }
    public void setIlinkUserId(String ilinkUserId) { this.ilinkUserId = ilinkUserId != null ? ilinkUserId : ""; }

    public List<String> getAllowFrom() { return allowFrom; }
    public void setAllowFrom(List<String> allowFrom) {
        this.allowFrom = allowFrom != null ? allowFrom : new ArrayList<>();
    }

    public boolean isAutoLogin() { return autoLogin; }
    public void setAutoLogin(boolean autoLogin) { this.autoLogin = autoLogin; }

    public double getQrcodePollIntervalSec() { return qrcodePollIntervalSec; }
    public void setQrcodePollIntervalSec(double qrcodePollIntervalSec) {
        this.qrcodePollIntervalSec = qrcodePollIntervalSec;
    }

    public int getLongPollTimeoutSec() { return longPollTimeoutSec; }
    public void setLongPollTimeoutSec(int longPollTimeoutSec) {
        this.longPollTimeoutSec = longPollTimeoutSec;
    }

    public double getBackoffBaseSec() { return backoffBaseSec; }
    public void setBackoffBaseSec(double backoffBaseSec) { this.backoffBaseSec = backoffBaseSec; }

    public double getBackoffMaxSec() { return backoffMaxSec; }
    public void setBackoffMaxSec(double backoffMaxSec) { this.backoffMaxSec = backoffMaxSec; }

    public String getCredentialFile() { return credentialFile; }
    public void setCredentialFile(String credentialFile) {
        this.credentialFile = credentialFile != null && !credentialFile.isEmpty()
                ? credentialFile : "~/.wx-ai-bridge/credentials.json";
    }

    public boolean isEnableStreaming() { return enableStreaming; }
    public void setEnableStreaming(boolean enableStreaming) { this.enableStreaming = enableStreaming; }
}
