/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.permissions;

/**
 * Holds the {@code channel_id} for the current thread so permission host
 * callbacks can read it without depending on the legacy permissions package.
 *
 * <p>Translates {@code rails/permissions/tool_permission_context.py}, which uses
 * Python's {@code ContextVar}. In Java the equivalent is a {@link ThreadLocal}
 * that the caller must {@link #clear()} after the task completes.
 *
 * @since 0.2.5
 */
public final class ToolPermissionContext {

    private static final ThreadLocal<String> CHANNEL_ID = new ThreadLocal<>();

    private ToolPermissionContext() {
    }

    /** Set the channel id for the current thread. */
    public static void setChannelId(String channelId) {
        CHANNEL_ID.set(channelId);
    }

    /** Get the channel id for the current thread, or null. */
    public static String getChannelId() {
        return CHANNEL_ID.get();
    }

    /** Clear the channel id for the current thread. */
    public static void clear() {
        CHANNEL_ID.remove();
    }
}
