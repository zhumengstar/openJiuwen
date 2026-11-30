/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.schema.agent;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Permission context — carries identity and scene info for permission checks.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.schema.agent.PermissionContext} dataclass.
 *
 * @since 0.2.0
 */
public class PermissionContext {
    private String principalUserId = "";
    private String triggeringUserId = "";
    private String channelId = "";
    private boolean groupDigitalAvatar;
    private String webUserId = "";

    public PermissionContext() {
    }

    /**
     * Derive the scene from {@code channel_id} + {@code group_digital_avatar} (no external assignment needed).
     *
     * @return {@code "web"}, {@code "group_digital_avatar"}, or {@code "normal_im"}
     * @since 0.2.0
     */
    public String scene() {
        if ("web".equals(channelId)) {
            return "web";
        }
        if (groupDigitalAvatar) {
            return "group_digital_avatar";
        }
        return "normal_im";
    }

    /**
     * Key for owner_scopes config lookup: {@code (channel_id, principal_user_id)}.
     *
     * <p>Returned as a two-element array to mirror the Python {@code tuple[str, str]}.
     *
     * @return {@code [channelId, principalUserId]}
     * @since 0.2.0
     */
    public String[] ownerScopeKey() {
        return new String[] {channelId, principalUserId};
    }

    /**
     * Serialize to a dict (for Gateway→AgentServer WebSocket transport).
     *
     * @return the serialized map
     * @since 0.2.0
     */
    public Map<String, Object> toDict() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("principal_user_id", principalUserId);
        result.put("triggering_user_id", triggeringUserId);
        result.put("channel_id", channelId);
        result.put("group_digital_avatar", groupDigitalAvatar);
        result.put("web_user_id", webUserId);
        return result;
    }

    /**
     * Deserialize from a dict.
     *
     * @param data source map
     * @return a new instance
     * @since 0.2.0
     */
    public static PermissionContext fromDict(Map<String, Object> data) {
        PermissionContext ctx = new PermissionContext();
        if (data == null) {
            return ctx;
        }
        ctx.principalUserId = strOr(data.get("principal_user_id"), "");
        ctx.triggeringUserId = strOr(data.get("triggering_user_id"), "");
        ctx.channelId = strOr(data.get("channel_id"), "");
        ctx.groupDigitalAvatar = boolOr(data.get("group_digital_avatar"), false);
        ctx.webUserId = strOr(data.get("web_user_id"), "");
        return ctx;
    }

    private static String strOr(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private static boolean boolOr(Object value, boolean fallback) {
        // Mirror Python bool() truthiness so string "yes"/"1"/"false" and numbers/collections
        // behave like the Python source. A null (key absent after Jackson parse) falls back.
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0;
        }
        if (value instanceof CharSequence cs) {
            return cs.length() > 0;
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    public String getPrincipalUserId() {
        return principalUserId;
    }

    public void setPrincipalUserId(String principalUserId) {
        this.principalUserId = principalUserId == null ? "" : principalUserId;
    }

    public String getTriggeringUserId() {
        return triggeringUserId;
    }

    public void setTriggeringUserId(String triggeringUserId) {
        this.triggeringUserId = triggeringUserId == null ? "" : triggeringUserId;
    }

    public String getChannelId() {
        return channelId;
    }

    public void setChannelId(String channelId) {
        this.channelId = channelId == null ? "" : channelId;
    }

    public boolean isGroupDigitalAvatar() {
        return groupDigitalAvatar;
    }

    public void setGroupDigitalAvatar(boolean groupDigitalAvatar) {
        this.groupDigitalAvatar = groupDigitalAvatar;
    }

    public String getWebUserId() {
        return webUserId;
    }

    public void setWebUserId(String webUserId) {
        this.webUserId = webUserId == null ? "" : webUserId;
    }
}
