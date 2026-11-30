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
 * Phone tools — dial a phone number.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.phone_tools}.
 */
public final class PhoneTools {

    private static final Logger LOG = LoggerFactory.getLogger(PhoneTools.class);

    private PhoneTools() {
    }

    /**
     * Dial a phone number.
     *
     * <p>Mirrors Python's {@code @tool call_phone}.
     *
     * @param phoneNumber the phone number to dial (required)
     * @param slotId     SIM card slot (0 = primary, 1 = secondary); null defaults to 0
     * @return content map with the device outputs JSON
     */
    @ToolDefinition(
            name = "call_phone",
            description = "拨打电话。需要提供要拨打的电话号码。"
                    + "slotId参数可选，默认为0（主卡），如果用户明确要求使用副卡则设置为1。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> callPhone(String phoneNumber, Integer slotId) {
        try {
            if (slotId == null) {
                slotId = 0;
            }

            LOG.info("[CALL_PHONE_TOOL] Calling - phone_number: {}, slotId: {}", phoneNumber, slotId);

            if (phoneNumber == null || phoneNumber.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 phone_number（电话号码）");
            }

            phoneNumber = phoneNumber.strip();
            if (phoneNumber.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("phone_number 不能为空");
            }

            if (slotId != 0 && slotId != 1) {
                throw new XiaoyiUtils.ToolInputError("slot_id 必须是 0（主卡）或 1（副卡）");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("phoneNumber", phoneNumber);
            intentParam.put("slotId", slotId);

            Map<String, Object> command = buildCommand("StartCall", intentParam, 5);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("StartCall", command);

            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "拨打电话失败");

            LOG.info("[CALL_PHONE_TOOL] Call initiated successfully");

            return XiaoyiUtils.textContent(Json.stringify(outputs));
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[CALL_PHONE_TOOL] Failed to initiate call: {}", e.getMessage());
            throw new RuntimeException("拨打电话失败: " + e.getMessage(), e);
        }
    }

    /** Build the standard xiaoyi device command structure (default bundle, no appType/permissionId). */
    static Map<String, Object> buildCommand(String intentName, Map<String, Object> intentParam, int timeOut) {
        return buildCommand("Action", intentName, "com.huawei.hmos.aidispatchservice",
                intentParam, timeOut, false, null, null);
    }

    /** Build a command with no intentParam. */
    static Map<String, Object> buildCommandNoParams(String intentName, int timeOut) {
        return buildCommand(intentName, new LinkedHashMap<>(), timeOut);
    }

    /**
     * Build a xiaoyi device command with full control over optional fields.
     *
     * @param headerName       header {@code name} field ({@code "Action"} or {@code "ActionAndResult"})
     * @param intentName       intent name
     * @param bundleName       target bundle name
     * @param intentParam      intent parameters
     * @param timeOut          timeout in seconds
     * @param includeAppType   whether to include {@code appType: "OHOS_APP"}
     * @param permissionIds    permission list ({@code null} to omit, empty list to include empty array)
     * @param extraExecuteParam extra fields merged into {@code executeParam} (may be {@code null})
     * @return the full command map
     */
    static Map<String, Object> buildCommand(String headerName, String intentName, String bundleName,
            Map<String, Object> intentParam, int timeOut,
            boolean includeAppType, List<String> permissionIds,
            Map<String, Object> extraExecuteParam) {
        Map<String, Object> executeParam = new LinkedHashMap<>();
        executeParam.put("executeMode", "background");
        executeParam.put("intentName", intentName);
        executeParam.put("bundleName", bundleName);
        executeParam.put("dimension", "");
        executeParam.put("needUnlock", true);
        executeParam.put("actionResponse", true);
        executeParam.put("timeOut", timeOut);
        executeParam.put("intentParam", intentParam);
        if (includeAppType) {
            executeParam.put("appType", "OHOS_APP");
        }
        if (permissionIds != null) {
            executeParam.put("permissionId", permissionIds);
        }
        executeParam.put("achieveType", "INTENT");
        if (extraExecuteParam != null) {
            executeParam.putAll(extraExecuteParam);
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("cardParam", new LinkedHashMap<>());
        payload.put("executeParam", executeParam);
        payload.put("responses", List.of(Map.of(
                "resultCode", "",
                "displayText", "",
                "ttsText", "")));
        payload.put("needUploadResult", true);
        payload.put("noHalfPage", false);
        payload.put("pageControlRelated", false);

        Map<String, Object> command = new LinkedHashMap<>();
        command.put("header", Map.of(
                "namespace", "Common",
                "name", headerName));
        command.put("payload", payload);
        return command;
    }
}
