/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Note tools — create, search, and modify notes (备忘录) on a HarmonyOS device.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.note_tools}.
 */
public final class NoteTools {

    private static final Logger LOG = LoggerFactory.getLogger(NoteTools.class);

    private NoteTools() {
    }

    // ---- Tool: create_note ----

    @ToolDefinition(
            name = "create_note",
            description = """
                    在用户设备上创建备忘录。需要提供备忘录标题和内容。
                  注意:
                  a. 操作超时时间为60秒,请勿重复调用此工具
                  b. 如果遇到各类调用失败场景,最多只能重试一次，不可以重复调用多次。
                  c. 调用工具前需认真检查调用参数是否满足工具要求
                  """
    )
    public static Map<String, Object> createNote(String title, String content) {
        try {
            LOG.info("[CREATE_NOTE_TOOL] Creating note - title: {}", title);

            if (title == null || title.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 title（备忘录标题）");
            }
            if (content == null || content.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 content（备忘录内容）");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("title", title);
            intentParam.put("content", content);

            // CreateNote: no appType/permissionId
            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "CreateNote", "com.huawei.hmos.notepad",
                    intentParam, 5, false, null, null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("CreateNote", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "创建备忘录失败");

            LOG.info("[CREATE_NOTE_TOOL] Note create completed");
            return XiaoyiUtils.formatSuccessResponse(outputs, "备忘录 '" + title + "' 创建成功");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[CREATE_NOTE_TOOL] Failed to create note: {}", e.getMessage());
            throw new RuntimeException("创建备忘录失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: search_notes ----

    @ToolDefinition(
            name = "search_notes",
            description = "搜索用户设备上的备忘录内容。根据关键词在备忘录的标题、内容和附件名称中进行检索。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> searchNotes(String query) {
        try {
            LOG.info("[SEARCH_NOTE_TOOL] Searching notes - query: {}", query);

            if (query == null || query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 query（搜索关键词）");
            }
            query = query.strip();
            if (query.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("query 不能为空");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("query", query);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "SearchNote", "com.huawei.hmos.notepad",
                    intentParam, 5, false, null, null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("SearchNote", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "搜索备忘录失败");

            Object result = outputs.get("result");
            int n = 0;
            if (result instanceof Map<?, ?> m) {
                Object items = m.get("items");
                if (items instanceof List<?> l) {
                    n = l.size();
                }
            }
            LOG.info("[SEARCH_NOTE_TOOL] Search completed, items={}", n);
            return XiaoyiUtils.formatSuccessResponse(outputs, "搜索到 " + n + " 条备忘录");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[SEARCH_NOTE_TOOL] Failed to search notes: {}", e.getMessage());
            throw new RuntimeException("搜索备忘录失败: " + e.getMessage(), e);
        }
    }

    // ---- Tool: modify_note ----

    @ToolDefinition(
            name = "modify_note",
            description = "在指定备忘录中追加新内容。使用前必须先调用 search_notes 工具获取备忘录的 entityId。"
                    + "参数说明：entityId 是备忘录的唯一标识符（从 search_notes 工具获取），"
                    + "text 是要追加的文本内容。"
                    + "注意:操作超时时间为60秒,请勿重复调用此工具,如果超时或失败,最多重试一次。"
    )
    public static Map<String, Object> modifyNote(String entityId, String text) {
        try {
            LOG.info("[MODIFY_NOTE_TOOL] Modifying note - entity_id: {}", entityId);

            if (entityId == null || entityId.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 entity_id（设备侧 entityId）");
            }
            if (text == null || text.isEmpty()) {
                throw new XiaoyiUtils.ToolInputError("缺少必填参数 text（要追加的文本内容）");
            }

            Map<String, Object> intentParam = new LinkedHashMap<>();
            intentParam.put("contentType", "1");
            intentParam.put("text", text);
            intentParam.put("entityId", entityId);

            Map<String, Object> command = PhoneTools.buildCommand(
                    "Action", "ModifyNote", "com.huawei.hmos.notepad",
                    intentParam, 5, true, List.of(), null);

            Map<String, Object> outputs = XiaoyiUtils.executeDeviceCommand("ModifyNote", command);
            if (!(outputs instanceof Map)) {
                outputs = new LinkedHashMap<>();
                outputs.put("outputs", outputs);
            }

            XiaoyiUtils.raiseIfDeviceError(outputs, "修改备忘录失败");

            LOG.info("[MODIFY_NOTE_TOOL] Note modified successfully");
            return XiaoyiUtils.formatSuccessResponse(outputs, "备忘录修改成功");
        } catch (XiaoyiUtils.ToolInputError e) {
            throw e;
        } catch (Exception e) {
            LOG.error("[MODIFY_NOTE_TOOL] Failed to modify note: {}", e.getMessage());
            throw new RuntimeException("修改备忘录失败: " + e.getMessage(), e);
        }
    }
}
