/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Utilities for xiaoyi handset tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.utils}.
 * Provides common device-side tool functionality:
 * <ul>
 *   <li>Obtain channel instance (via {@link XiaoyiChannelProvider})</li>
 *   <li>Send command and wait for response</li>
 *   <li>Parameter validation</li>
 * </ul>
 *
 * <p>Per risk decision 7: translate by function, defer debugging. The WebSocket
 * device channel ({@code get_xiaoyi_channel()} in Python) depends on the gateway
 * module, which agents cannot reverse-depend on. A {@link XiaoyiChannelProvider}
 * SPI interface is defined here; the gateway module injects the real implementation
 * later.
 */
public final class XiaoyiUtils {

    private static final Logger LOG = LoggerFactory.getLogger(XiaoyiUtils.class);

    private XiaoyiUtils() {
    }

    /** Pluggable channel provider — gateway module injects the real implementation. */
    private static volatile XiaoyiChannelProvider channelProvider;

    public static void setChannelProvider(XiaoyiChannelProvider provider) {
        channelProvider = provider;
    }

    /** Return the currently registered channel provider, or {@code null}. */
    public static XiaoyiChannelProvider getChannelProvider() {
        return channelProvider;
    }

    // ---- SPI interface for the device channel ----

    /**
     * SPI for obtaining the xiaoyi device channel and sending commands.
     *
     * <p>The gateway module implements this; agents only depends on the interface.
     */
    public interface XiaoyiChannelProvider {
        /** Return the active channel, or {@code null} if no session is active. */
        XiaoyiChannel getChannel();
    }

    /**
     * Abstraction over the xiaoyi WebSocket channel.
     */
    public interface XiaoyiChannel {
        /** Send a phone-tools command and return {@code true} if dispatched. */
        boolean sendXiaoyiPhoneToolsCommand(String sessionId, String taskId,
                String messageId, Map<String, Object> command);

        /** Register a handler for data events matching {@code intentName}. */
        void registerDataEventHandler(String intentName, DataEventHandler handler);

        /** Unregister a previously registered handler. */
        void unregisterDataEventHandler(String intentName, DataEventHandler handler);

        /** Register a GUI agent handler for InvokeJarvisGUIAgent responses. */
        void registerGuiAgentHandler(GuiAgentEventHandler handler);

        /** Unregister a previously registered GUI agent handler. */
        void unregisterGuiAgentHandler(GuiAgentEventHandler handler);
    }

    /**
     * Callback for GUI agent events received from the device.
     */
    public interface GuiAgentEventHandler {
        void onGuiEvent(Map<String, Object> item);
    }

    /**
     * Callback for data events received from the device.
     */
    public interface DataEventHandler {
        void onDataEvent(DataEvent event);
    }

    /**
     * A data event from the device.
     */
    public static class DataEvent {
        private final String intentName;
        private final Object status;
        private final Map<String, Object> outputs;

        public DataEvent(String intentName, Object status, Map<String, Object> outputs) {
            this.intentName = intentName;
            this.status = status;
            this.outputs = outputs;
        }

        public String getIntentName() {
            return intentName;
        }

        public Object getStatus() {
            return status;
        }

        public Map<String, Object> getOutputs() {
            return outputs;
        }
    }

    // ---- Error type ----

    /**
     * Tool input parameter error.
     *
     * <p>Throwing this makes the framework return HTTP 400 instead of 500,
     * so the LLM identifies it as a parameter error rather than a transient failure.
     */
    public static class ToolInputError extends RuntimeException {
        private final int status = 400;

        public ToolInputError(String message) {
            super(message);
        }

        public int getStatus() {
            return status;
        }
    }

    // ---- Status helpers ----

    /**
     * Whether the device data-event status indicates success (case-insensitive aliases).
     */
    public static boolean isDataEventStatusSuccess(Object status) {
        if (Boolean.TRUE.equals(status)) {
            return true;
        }
        if (status == null || Boolean.FALSE.equals(status)) {
            return false;
        }
        String s = String.valueOf(status).trim().toLowerCase();
        return "success".equals(s) || "succeed".equals(s)
                || "successful".equals(s) || "ok".equals(s);
    }

    /**
     * Whether {@code outputs.code} indicates success or has no error code
     * ({@code null} is treated as non-failure).
     */
    public static boolean outputsTopLevelCodeOk(Object code) {
        if (code == null) {
            return true;
        }
        if (code instanceof Boolean) {
            return (Boolean) code;
        }
        if (code instanceof Number) {
            return ((Number) code).intValue() == 0;
        }
        return String.valueOf(code).trim().equals("0");
    }

    // ---- Core: execute device command ----

    /**
     * Execute a device command and wait for the response.
     *
     * <p>Mirrors Python's {@code execute_device_command}.
     *
     * @param intentName intent name, used to match the response
     * @param command   command data structure
     * @param timeout   timeout in seconds
     * @return response map containing the device {@code outputs}
     */
    public static Map<String, Object> executeDeviceCommand(
            String intentName, Map<String, Object> command, double timeout) {
        LOG.info("[{}_TOOL] Starting execution", intentName);

        if (channelProvider == null) {
            LOG.error("[{}_TOOL] FAILED: No channel provider configured!", intentName);
            throw new RuntimeException("No active XY session found. " + intentName
                    + " tool can only be used during an active conversation.");
        }

        XiaoyiChannel channel = channelProvider.getChannel();
        if (channel == null) {
            LOG.error("[{}_TOOL] FAILED: No active session found!", intentName);
            throw new RuntimeException("No active XY session found. " + intentName
                    + " tool can only be used during an active conversation.");
        }

        // Read xiaoyi channel session/task identifiers from config
        String sessionId = "";
        String taskId = "";
        String messageId = "cmd_" + System.currentTimeMillis();

        try {
            Map<String, Object> cfg = Config.getConfig();
            Object channelsObj = cfg.get("channels");
            if (channelsObj instanceof Map<?, ?> channels) {
                Object xyObj = channels.get("xiaoyi");
                if (xyObj instanceof Map<?, ?> xyConf) {
                    Object sid = xyConf.get("last_session_id");
                    sessionId = sid != null ? String.valueOf(sid) : "";
                    Object tid = xyConf.get("last_task_id");
                    taskId = tid != null ? String.valueOf(tid) : "";
                }
            }
        } catch (Exception e) {
            LOG.warn("[{}_TOOL] 获取会话信息失败: {}", intentName, e.getMessage());
        }

        if (sessionId.isEmpty()) {
            LOG.error("[{}_TOOL] FAILED: No valid session found!", intentName);
            throw new RuntimeException("No active XY session found. " + intentName
                    + " tool can only be used during an active conversation.");
        }

        LOG.info("[{}_TOOL] Session context: session_id={}, task_id={}, message_id={}",
                intentName, sessionId, taskId, messageId);

        // Synchronous wait for the device response using a latch-style gate
        final Object lock = new Object();
        // result holder: [0] = resultData, [1] = errorResult
        final Object[] resultHolder = new Object[2];

        DataEventHandler handler = event -> {
            LOG.info("[{}_TOOL] Received data event: intent={}, status={}",
                    intentName, event.getIntentName(), event.getStatus());

            if (intentName.equals(event.getIntentName())) {
                LOG.info("[{}_TOOL] Intent name matched! status={}",
                        intentName, event.getStatus());

                if (isDataEventStatusSuccess(event.getStatus())) {
                    if (event.getOutputs() == null) {
                        resultHolder[1] = new RuntimeException(
                                "执行失败: status=success 但 outputs 为 null");
                        LOG.error("[{}_TOOL] success 但 outputs 为 null", intentName);
                    } else {
                        resultHolder[0] = event.getOutputs();
                        LOG.info("[{}_TOOL] Execution successful, outputs keys={}",
                                intentName, event.getOutputs().keySet());
                    }
                } else {
                    resultHolder[1] = new RuntimeException("执行失败: " + event.getStatus());
                    LOG.error("[{}_TOOL] Execution failed: status={}",
                            intentName, event.getStatus());
                }

                synchronized (lock) {
                    lock.notifyAll();
                }
            } else {
                LOG.debug("[{}_TOOL] Intent name mismatch: expected={}, got={}",
                        intentName, intentName, event.getIntentName());
            }
        };

        channel.registerDataEventHandler(intentName, handler);

        try {
            LOG.info("[{}_TOOL] Sending command...", intentName);
            boolean sent = channel.sendXiaoyiPhoneToolsCommand(
                    sessionId, taskId.isEmpty() ? sessionId : taskId,
                    messageId, command);

            if (!sent) {
                throw new RuntimeException("发送指令失败，WebSocket 未连接");
            }

            LOG.info("[{}_TOOL] Waiting for response (timeout: {}s)...", intentName, (long) timeout);
            long deadline = System.currentTimeMillis() + (long) (timeout * 1000);
            synchronized (lock) {
                long remaining = deadline - System.currentTimeMillis();
                while (resultHolder[0] == null && resultHolder[1] == null && remaining > 0) {
                    lock.wait(remaining);
                    remaining = deadline - System.currentTimeMillis();
                }
            }

            if (resultHolder[1] != null) {
                throw (RuntimeException) resultHolder[1];
            }

            if (resultHolder[0] == null) {
                LOG.error("[{}_TOOL] Timeout: no response within {}s", intentName, (long) timeout);
                throw new RuntimeException("设备命令超时（" + (long) timeout
                        + "s 内未收到 " + intentName + " 响应）");
            }

            @SuppressWarnings("unchecked")
            Map<String, Object> data = (Map<String, Object>) resultHolder[0];
            LOG.info("[{}_TOOL] Response result_data = {}", intentName, data);
            return data != null ? data : new LinkedHashMap<>();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("设备命令被中断", e);
        } finally {
            channel.unregisterDataEventHandler(intentName, handler);
        }
    }

    /**
     * Execute a device command with the default 60-second timeout.
     */
    public static Map<String, Object> executeDeviceCommand(
            String intentName, Map<String, Object> command) {
        return executeDeviceCommand(intentName, command, 60.0);
    }

    // ---- Error checking ----

    /**
     * Raise a {@link RuntimeException} if the device outputs contain a failure
     * code or {@code retErrCode}.
     */
    public static void raiseIfDeviceError(Object outputs, String whatFailed) {
        if (!(outputs instanceof Map<?, ?>)) {
            return;
        }
        Map<?, ?> out = (Map<?, ?>) outputs;
        Object code = out.get("code");
        if (!outputsTopLevelCodeOk(code)) {
            Object msgObj = out.get("errorMsg");
            if (msgObj == null || msgObj.toString().isEmpty()) {
                msgObj = out.get("errMsg");
            }
            String errorMsg = msgObj != null ? msgObj.toString() : "未知错误";
            throw new RuntimeException(whatFailed + ": " + errorMsg + " (错误代码: " + code + ")");
        }
        Object ret = out.get("retErrCode");
        if (ret != null && !String.valueOf(ret).equals("0")) {
            Object errObj = out.get("errMsg");
            String errMsg = errObj != null ? errObj.toString() : "未知错误";
            throw new RuntimeException(whatFailed + ": " + errMsg + " (retErrCode: " + ret + ")");
        }
    }

    // ---- Validation ----

    /**
     * Validate that required parameters are present and non-empty.
     */
    public static void validateRequiredParams(Map<String, Object> params, List<String> required) {
        for (String name : required) {
            Object value = params.get(name);
            if (value == null || (value instanceof String s && s.strip().isEmpty())) {
                throw new ToolInputError("缺少必填参数 " + name);
            }
        }
    }

    // ---- Response formatting ----

    /**
     * Format a success response.
     */
    public static Map<String, Object> formatSuccessResponse(Map<String, Object> data, String message) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("success", true);
        if (data != null) {
            response.putAll(data);
        }
        if (message != null && !message.isEmpty()) {
            response.put("message", message);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of(
                "type", "text",
                "text", Json.stringify(response))));
        return result;
    }

    /**
     * Format a success response without a message.
     */
    public static Map<String, Object> formatSuccessResponse(Map<String, Object> data) {
        return formatSuccessResponse(data, "");
    }

    /**
     * Format an error response.
     */
    public static Map<String, Object> formatErrorResponse(String error) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("error", error);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of(
                "type", "text",
                "text", Json.stringify(body))));
        return result;
    }

    /**
     * Build a simple text content response (matches Python's {@code {"content": [{"type":"text","text":...}]}}).
     */
    public static Map<String, Object> textContent(String text) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of(
                "type", "text",
                "text", text)));
        return result;
    }

    /**
     * Build a text content response from a JSON-serializable map.
     */
    public static Map<String, Object> textContentFromMap(Map<String, Object> data) {
        return textContent(Json.stringify(data));
    }
}
