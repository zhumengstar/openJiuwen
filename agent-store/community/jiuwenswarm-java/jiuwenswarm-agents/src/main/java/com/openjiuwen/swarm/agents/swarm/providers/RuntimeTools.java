/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.swarm.providers;

import com.openjiuwen.swarm.agents.tools.SendFileToolProvider;
import com.openjiuwen.swarm.agents.tools.SwarmToolContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Runtime tool providers for swarm provider-based team assembly.
 *
 * <p>Java translation of {@code jiuwenswarm/agents/swarm/providers/runtime_tools.py}.
 *
 * <p>Covers runtime tools:
 * <ul>
 *   <li>{@code cron_tools} — per-member cron toolkit</li>
 *   <li>{@code send_file} — the {@code send_file_to_user} toolkit</li>
 * </ul>
 *
 * <p>Risk 9: the Python module uses openjiuwen's {@code @harness_element}
 * decorator and manifest catalog APIs which do NOT exist in agent-core-java
 * yet. Send-file assembly uses the explicit Swarm tool context instead.
 */
public final class RuntimeTools {

    private static final Logger log = LoggerFactory.getLogger(RuntimeTools.class);

    private RuntimeTools() {
    }

    /** Provider name constants; namespaced under the shared "swarm." prefix. */
    public static final String CRON_TOOLS = "swarm.cron_tools";
    public static final String SEND_FILE = "swarm.send_file";

    /**
     * Build the per-member cron toolkit from the config source.
     *
     * <p>Risk 9: stubbed — CronRuntimeBridge + manifest registration not yet available.
     *
     * @param params provider params (unused)
     * @param ctx    the per-member build context
     * @return the cron tool instances, or an empty list when stubbed
     */
    public static List<Object> buildCronTools(Map<String, Object> params, Object ctx) {
        // TODO Risk 9: CronRuntimeBridge + @harness_element not available in agent-core-java
        log.warn("[swarm.cron_tools] buildCronTools stubbed (risk 9): {}", CRON_TOOLS);
        return new ArrayList<>();
    }

    /**
     * Build the send_file_to_user toolkit from the config source.
     *
     * @param params provider params (unused)
     * @param ctx    the per-member build context
     * @return project-bound send-file tools; rejects an unbound context
     */
    public static List<Object> buildSendFileTools(Map<String, Object> params, Object ctx) {
        if (!(ctx instanceof SwarmToolContext context)) {
            throw new IllegalArgumentException("send_file requires a project-bound SwarmToolContext");
        }
        return new ArrayList<>(new SendFileToolProvider().createTools(context));
    }

    /**
     * Resolve whether file sending is allowed for the channel.
     *
     * <p>Reads {@code channels.<channel_id>.send_file_allowed}; when unset,
     * the {@code web} channel defaults to enabled and all others to disabled.
     *
     * @param config    the resolved config mapping
     * @param channelId the channel id
     * @return true when file sending is allowed for the channel
     */
    @SuppressWarnings("unchecked")
    public static boolean isSendFileEnabled(Map<String, Object> config, String channelId) {
        Boolean sendFileAllowed = null;
        if (config != null) {
            Map<String, Object> channels = (Map<String, Object>) config.get("channels");
            if (channels != null) {
                Map<String, Object> channelCfg = (Map<String, Object>) channels.get(String.valueOf(channelId));
                if (channelCfg != null) {
                    Object val = channelCfg.get("send_file_allowed");
                    if (val instanceof Boolean) {
                        sendFileAllowed = (Boolean) val;
                    }
                }
            }
        }
        if (sendFileAllowed == null) {
            return "web".equals(channelId);
        }
        return sendFileAllowed;
    }
}
