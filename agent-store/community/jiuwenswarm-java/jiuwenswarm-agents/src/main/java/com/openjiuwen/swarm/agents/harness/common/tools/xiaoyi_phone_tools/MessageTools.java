/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Message tools — send and search SMS messages on a HarmonyOS device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.message_tools}.
 */
public final class MessageTools {

    private static final Logger LOG = LoggerFactory.getLogger(MessageTools.class);

    private MessageTools() {
    }

    /** Mask phone number for log output. */
    private static String maskPhoneForLog(String phone) {
        String p = phone != null ? phone.trim() : "";
        if (p.length() <= 7) {
            return "***";
        }
        return p.substring(0, 3) + "***" + p.substring(p.length() - 4);
    }

    /** Extract nested error message from {@code result} sub-object if present. */
    private static String nestedResultErrorMessage(Map<?, ?> outputs) {
        Object r = outputs.get("result");
        if (!(r instanceof Map<?, ?> rm)) {
            return null;
        }
        Object c = rm.get("code");
        if (c == null || XiaoyiUtils.outputsTopLevelCodeOk(c)) {
            return null;
        }
        Object msg = rm.get("errorMsg");
        if (msg == null || msg.toString().isEmpty()) {
            msg = rm.get("errMsg");
        }
        if (msg == null) {
            msg = c;
        }
        return String.valueOf(msg);
    }

    private static void logOutputsSummary(String intent, Map<?, ?> outputs) {
        String blob;
        try {
            blob = Json.stringify(outputs);
        } catch (Exception e) {
            blob = String.valueOf(outputs);
        }
        LOG.info("[{}_TOOL] outputs summary len={} preview={}",
                intent, blob.length(), blob.substring(0, Math.min(blob.length(), 800)));
    }

    // ---- Tool: send_message ----

    @ToolDefinition(
            name = "send_message",
            description = "通过手机发送短信。需要提供接收方手机号码和短信内容。"
                    + "手机号码会自动添加+86前缀（如果没有的话）。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> sendMessage(String phoneNumber, String content) {
        try {
            LOG.info("[SEND_MESSAGE_TOOL] Starting exec - phone_number: {}, content len: {}",
                    phoneNumber, content != null ? content.length() : 0);

            if (phoneNumber == null || phoneNumber.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 phone_number（接收方手机号码）");
            }
            if (content == null || content.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 content（短信内容）");
            }

            phoneNumber = phoneNumber.strip();
            content = content.strip();

            if (phoneNumber.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("phone_number 不能为空");
            }
            if (content.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("content 不能为空");
            }

            // Normalize to +86 prefix
            if (!phoneNumber.startsWith("+86")) {
                if (phoneNumber.startsWith("0")) {
                    phoneNumber = phoneNumber.substring(1);
                }
                if (phoneNumber.startsWith("86")) {
                    phoneNumber = phoneNumber.substring(2);
                }
                phoneNumber = "+86" + phoneNumber;
            }

            LOG.info("[SEND_MESSAGE_TOOL] Normalized phone -> {}", maskPhoneForLog(phoneNumber));

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("phoneNumber", phoneNumber);
            intentParam.put("content", content);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SendShortMessage", "com.huawei.hmos.aidispatchservice",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SendShortMessage", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            logOutputsSummary("SEND_MESSAGE", outputs);
            XiaoyiUtils.raiseIfDeviceError(outputs, "发送短信失败");

            String nestedErr = nestedResultErrorMessage(outputs);
            if (nestedErr != null) {
                LOG.error("[SEND_MESSAGE_TOOL] nested result error: {}", nestedErr);
                throw new RuntimeException("发送短信失败: " + nestedErr);
            }

            LOG.info("[SEND_MESSAGE_TOOL] Message send completed");
            return XiaoyiUtils.formatSuccessResponse(outputs, "短信已发送至 " + phoneNumber);
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEND_MESSAGE_TOOL] Failed to send message: {}", e.getMessage());
            throw new RuntimeException("发送短信失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: search_message ----

    @ToolDefinition(
            name = "search_message",
            description = "搜索手机短信。根据关键词搜索短信内容。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> searchMessage(String content) {
        try {
            if (content == null || content.isEmpty() || content.strip().isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 content（须为非空字符串）");
            }
            content = content.strip();
            LOG.info("[SEARCH_MESSAGE_TOOL] Searching messages - keyword={}", content);

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("content", content);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchMessage", "com.huawei.hmos.aidispatchservice",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchMessage", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            logOutputsSummary("SEARCH_MESSAGE", outputs);

            // Per search-message-tool.ts: text is full event.outputs JSON
            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_MESSAGE_TOOL] Failed to search messages: {}", e.getMessage());
            throw new RuntimeException("搜索短信失败: " + e.getMessage(), e);
        }
    }
}
