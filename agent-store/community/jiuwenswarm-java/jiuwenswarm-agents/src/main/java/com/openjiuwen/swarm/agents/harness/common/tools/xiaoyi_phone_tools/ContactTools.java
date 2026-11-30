/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Contact tools — search contacts on the device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.contact_tools}.
 */
public final class ContactTools {

    private static final Logger LOG = LoggerFactory.getLogger(ContactTools.class);

    private ContactTools() {
    }

    /**
     * Search for contacts by name in the device's address book.
     *
     * <p>Mirrors Python's {@code @tool search_contact}.
     *
     * @param name contact name to search for
     * @return content map with the device outputs JSON
     */
    @ToolDefinition(
            name = "search_contact",
            description = "搜索用户设备上的联系人信息。根据姓名在通讯录中检索联系人详细信息"
                    + "（包括姓名、电话号码、邮箱、组织、职位等）。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> searchContact(String name) {
        try {
            if (name == null || name.strip().isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 name");
            }

            String nameClean = name.strip();

            LOG.info("[SEARCH_CONTACT_TOOL] Searching contacts - name={}", nameClean);

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("name", nameClean);

            Map<String, Object> command = buildContactCommand("SearchContactLocal", intentParam);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchContactLocal", command);

            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            Object resultObj = ((Map<?, ?>) outputs).get("result");
            Map<String, Object> result = new LinkedHashMap<>();
            if (resultObj instanceof Map<?, ?> rm) {
                result.putAll(castMap(rm));
            }
            int n = 0;
            Object items = result.get("items");
            if (items instanceof List<?> list) {
                n = list.size();
            }
            LOG.info("[SEARCH_CONTACT_TOOL] found {} contacts", n);

            return XiaoyiUtils.formatSuccessResponse(new LinkedHashMap<>(outputs),
                    "搜索到联系人信息（" + n + " 条）");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_CONTACT_TOOL] Failed to search contacts: {}", e.getMessage());
            throw new RuntimeException("搜索联系人失败: " + e.getMessage(), e);
        }
    }

    /** Build a contact-specific command (with appType and permissionId). */
    private static Map<String, Object> buildContactCommand(String intentName, Map<String, Object> intentParam) {
        Map<String, Object> executeParam = new LinkedHashMap<>();
        executeParam.put("executeMode", "background");
        executeParam.put("intentName", intentName);
        executeParam.put("bundleName", "com.huawei.hmos.aidispatchservice");
        executeParam.put("needUnlock", true);
        executeParam.put("actionResponse", true);
        executeParam.put("appType", "OHOS_APP");
        executeParam.put("timeOut", 5);
        executeParam.put("intentParam", intentParam);
        executeParam.put("permissionId", List.of());
        executeParam.put("achieveType", "INTENT");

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
                "name", "Action"));
        command.put("payload", payload);
        return command;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Map<?, ?> m) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : m.entrySet()) {
            result.put(String.valueOf(e.getKey()), e.getValue());
        }
        return result;
    }
}
