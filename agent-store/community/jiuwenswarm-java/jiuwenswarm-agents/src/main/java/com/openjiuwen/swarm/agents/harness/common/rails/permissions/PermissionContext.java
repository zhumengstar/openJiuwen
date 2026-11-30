/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.permissions;

/**
 * Permission context for the digital-avatar scenario.
 *
 * <p>Translates {@code rails/permissions/owner_scopes.py::PermissionContext}.
 * <p>Not serialized into {@code AgentRequest}; only constructed from metadata,
 * bound to the current thread, and matched against config.
 *
 * @since 0.2.5
 */
public class PermissionContext {

    public String channelId = "";
    public boolean groupDigitalAvatar = false;
    public String principalUserId = "";
    public String triggeringUserId = "";
    public boolean enableMemory = true;
    public String avatarPrincipalName = "";
    public boolean avatarMode = false;

    /** Return the scene identifier. */
    public String getScene() {
        if (groupDigitalAvatar) {
            return "group_digital_avatar";
        }
        if ("web".equals(channelId.strip())) {
            return "web";
        }
        return "normal_im";
    }

    /** Return {@code (channel_id, principal_user_id)} — used for owner_scopes config lookup. */
    public String[] getOwnerScopeKey() {
        return new String[]{channelId.strip(), principalUserId.strip()};
    }
}
