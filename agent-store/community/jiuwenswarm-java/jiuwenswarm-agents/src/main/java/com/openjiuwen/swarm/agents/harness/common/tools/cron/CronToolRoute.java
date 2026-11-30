/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.cron;

/**
 * 当前请求同步到 Gateway 时使用的路由 (request_id / channel / session / chat_type / app_id).
 *
 * <p>Mirrors Python's {@code @dataclass(frozen=True, slots=True) CronToolRoute}
 * from {@code jiuwenswarm.agents.harness.common.tools.cron.cron_tools}.
 *
 * <p>Plain immutable POJO (no Lombok). All fields default to empty strings /
 * {@code null} so a default route is effectively the "web" channel with no
 * session.
 *
 * @since 0.2.5
 */
public final class CronToolRoute {

    private final String requestId;
    private final String channelId;
    private final String sessionId;
    private final String chatType;
    private final String appId;
    private final String projectDir;
    private final String projectId;
    private final String workMode;

    /**
     * Construct a fully-specified route. Mirrors the Python dataclass field
     * defaults ({@code channel_id = CronTargetChannel.WEB.value}).
     *
     * @param requestId request id (default {@code ""})
     * @param channelId channel id (default {@code "web"})
     * @param sessionId session id (default {@code null})
     * @param chatType chat type — {@code "group"} 群聊, {@code "p2p"} 或 {@code null} 私聊
     * @param appId app id (default {@code ""})
     * @param projectDir 当前 agent 工作目录, 用于 cron 任务归属项目解析
     * @param projectId 当前会话锁定项目 ID; 优先于 project_dir, 避免同路径双模式误判
     * @param workMode 当前会话锁定工作模式, 用于 project_dir 归属消歧
     */
    public CronToolRoute(String requestId, String channelId, String sessionId, String chatType,
            String appId, String projectDir, String projectId, String workMode) {
        this.requestId = requestId == null ? "" : requestId;
        this.channelId = channelId == null || channelId.isEmpty() ? "web" : channelId;
        this.sessionId = sessionId;
        this.chatType = chatType;
        this.appId = appId == null ? "" : appId;
        this.projectDir = projectDir == null ? "" : projectDir;
        this.projectId = projectId == null ? "" : projectId;
        this.workMode = workMode == null ? "" : workMode;
    }

    /** Default route: web channel, no session. */
    public CronToolRoute() {
        this("", "web", null, null, "", "", "", "");
    }

    public String getRequestId() {
        return requestId;
    }

    public String getChannelId() {
        return channelId;
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getChatType() {
        return chatType;
    }

    public String getAppId() {
        return appId;
    }

    public String getProjectDir() {
        return projectDir;
    }

    public String getProjectId() {
        return projectId;
    }

    public String getWorkMode() {
        return workMode;
    }

    @Override
    public String toString() {
        return "CronToolRoute{requestId='" + requestId + "', channelId='" + channelId
                + "', sessionId=" + sessionId + ", chatType=" + chatType
                + ", appId='" + appId + "', projectDir='" + projectDir
                + "', projectId='" + projectId + "', workMode='" + workMode + "'}";
    }
}
