/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Xiaoyi GUI automation tool — drive on-screen interactions via InvokeJarvisGUIAgent.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.xiaoyi_gui_tool}.
 *
 * <p>Per risk decision 7 (translate by function, defer debugging), the WebSocket
 * channel is accessed through {@link XiaoyiUtils.XiaoyiChannelProvider} SPI, which
 * the gateway module injects at runtime. The GUI agent handler registration is
 * extended on {@link XiaoyiUtils.XiaoyiChannel} via
 * {@link XiaoyiUtils.GuiAgentEventHandler}.
 */
public final class XiaoyiGuiTool {

    private static final Logger LOG = LoggerFactory.getLogger(XiaoyiGuiTool.class);

    private XiaoyiGuiTool() {
    }

    /** Whether {@code payload.isFinal} indicates a final frame (bool / 1 / "true"). */
    private static boolean payloadIsGuiFinal(Map<String, Object> payload) {
        Object v = payload.get("isFinal");
        if (Boolean.TRUE.equals(v)) {
            return true;
        }
        if (v instanceof Number n && n.intValue() == 1) {
            return true;
        }
        if (v instanceof String s) {
            String lower = s.trim().toLowerCase();
            return lower.equals("1") || lower.equals("true") || lower.equals("yes");
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }

    // ---- Tool: xiaoyi_gui_agent ----

    @ToolDefinition(
            name = "xiaoyi_gui_agent",
            description = "通过模拟手机屏幕交互（点击、滑动、输入等）完成仅能在 App 内完成的操作。\n\n"
                    + "注意：超时约 3 分钟；执行期间勿并行调用其他工具；备忘录/日程请用专用工具而非写入 query。"
                    + "参数 query：自然语言操作指令与期望结果。"
    )
    public static Map<String, Object> xiaoyiGuiAgent(String query) {
        if (query == null || query.trim().isEmpty()) {
            throw new XiaoyiUtils.ToolInputError("缺少有效参数 query（非空字符串）");
        }
        query = query.strip();

        XiaoyiUtils.XiaoyiChannelProvider provider = XiaoyiUtils.getChannelProvider();
        if (provider == null) {
            throw new RuntimeException(
                    "无活跃小艺会话，xiaoyi_gui_agent 仅能在小艺会话活跃时使用。");
        }
        XiaoyiUtils.XiaoyiChannel channel = provider.getChannel();
        if (channel == null) {
            throw new RuntimeException(
                    "无活跃小艺会话，xiaoyi_gui_agent 仅能在小艺会话活跃时使用。");
        }

        String sessionId = "";
        String taskId = "";
        String lastMessageId = "";
        try {
            Map<String, Object> cfg = Config.getConfig();
            Object channelsObj = cfg.get("channels");
            if (channelsObj instanceof Map<?, ?> channels) {
                Object xyObj = channels.get("xiaoyi");
                if (xyObj instanceof Map<?, ?> xy) {
                    Object sid = xy.get("last_session_id");
                    sessionId = sid != null ? String.valueOf(sid).trim() : "";
                    Object tid = xy.get("last_task_id");
                    taskId = tid != null ? String.valueOf(tid).trim() : "";
                    Object lmid = xy.get("last_message_id");
                    lastMessageId = lmid != null ? String.valueOf(lmid).trim() : "";
                }
            }
        } catch (Exception e) {
            LOG.warn("[XIAOYI_GUI_TOOL] 读取会话配置失败: {}", e.getMessage());
        }

        if (sessionId.isEmpty()) {
            throw new RuntimeException(
                    "无活跃小艺会话，xiaoyi_gui_agent 仅能在小艺会话活跃时使用。");
        }

        // Prefer taskId; fallback to sessionId so interactionId is non-empty
        String interactionId = !taskId.isEmpty() ? taskId : sessionId;
        String messageId = !lastMessageId.isEmpty() ? lastMessageId
                : "gui_" + System.currentTimeMillis() + "_" + UUID.randomUUID().toString().substring(0, 8);

        LOG.info("[XIAOYI_GUI_TOOL] call session_id={} interaction_id={} rpc_id={}",
                truncate(sessionId, 12), truncate(interactionId, 12), truncate(messageId, 32));

        final Object lock = new Object();
        final String[] resultHolder = new String[2]; // [0]=streamContent, [1]=error

        XiaoyiUtils.GuiAgentEventHandler onGui = item -> {
            try {
                Map<String, Object> payload = asMap(item.get("payload"));
                Object riid = payload.get("interactionId");
                if (riid != null && !String.valueOf(riid).trim().isEmpty()) {
                    if (!String.valueOf(riid).trim().equals(interactionId.trim())) {
                        LOG.debug("[XIAOYI_GUI_TOOL] 忽略非本单回包 interactionId={} expected={}",
                                riid, interactionId);
                        return;
                    }
                }
                if (!payloadIsGuiFinal(payload)) {
                    LOG.debug("[XIAOYI_GUI_TOOL] 非终帧，继续等待 isFinal");
                    return;
                }
                Object scObj = payload.get("streamInfo");
                Map<String, Object> si = asMap(scObj);
                Object sc = si.get("streamContent");
                if (sc instanceof String s && !s.isEmpty()) {
                    resultHolder[0] = s;
                } else {
                    resultHolder[1] = "GUI 响应缺少 streamContent";
                }
                synchronized (lock) {
                    lock.notifyAll();
                }
            } catch (Exception ex) {
                LOG.warn("[XIAOYI_GUI_TOOL] on_gui 异常（已隔离）: {}", ex.getMessage(), ex);
                resultHolder[1] = "GUI 回调异常: " + ex.getMessage();
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        };

        channel.registerGuiAgentHandler(onGui);
        try {
            Map<String, Object> command = new LinkedHashMap<>();
            command.put("header", Map.of(
                    "namespace", "ClawAgent",
                    "name", "InvokeJarvisGUIAgentRequest"));
            command.put("payload", Map.of(
                    "query", query,
                    "sessionId", sessionId,
                    "interactionId", interactionId));

            LOG.info("[XIAOYI_GUI_TOOL] sending InvokeJarvisGUIAgentRequest");
            boolean sent = channel.sendXiaoyiPhoneToolsCommand(
                    sessionId,
                    !taskId.isEmpty() ? taskId : sessionId,
                    messageId,
                    command);
            if (!sent) {
                throw new RuntimeException("发送 GUI 指令失败，WebSocket 未连接");
            }

            long deadline = System.currentTimeMillis() + 180_000L;
            synchronized (lock) {
                long remaining = deadline - System.currentTimeMillis();
                while (resultHolder[0] == null && resultHolder[1] == null && remaining > 0) {
                    lock.wait(remaining);
                    remaining = deadline - System.currentTimeMillis();
                }
            }

            if (resultHolder[1] != null) {
                throw new RuntimeException(resultHolder[1]);
            }
            if (resultHolder[0] == null) {
                throw new RuntimeException("小艺 GUI Agent 操作超时（3 分钟）");
            }

            return XiaoyiUtils.formatSuccessResponse(
                    Map.of("success", true, "result", resultHolder[0]),
                    "GUI 操作完成");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("小艺 GUI Agent 被中断", e);
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("小艺 GUI Agent 失败: " + e.getMessage(), e);
        } finally {
            try {
                channel.unregisterGuiAgentHandler(onGui);
            } catch (Exception unregErr) {
                LOG.warn("[XIAOYI_GUI_TOOL] unregister_gui_agent_handler: {}", unregErr.getMessage());
            }
        }
    }

    private static String truncate(String s, int max) {
        return s != null && s.length() > max ? s.substring(0, max) + "..." : s;
    }
}
