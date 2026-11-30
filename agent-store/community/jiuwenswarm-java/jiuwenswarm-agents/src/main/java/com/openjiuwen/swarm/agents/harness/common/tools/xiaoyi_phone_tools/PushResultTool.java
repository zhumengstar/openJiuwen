/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools.xiaoyi_phone_tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Push result tool — view execution results of scheduled tasks or push messages.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.xiaoyi_phone_tools.push_result_tool}.
 *
 * <p>Exposes {@code view_push_result}, aligned with {@code xy_channel view-push-result-tool.ts}.
 * The tool searches the local push data store (see {@link PushdataManager}) by keyword
 * (or returns recent records when no keyword is given), sorts records by time in
 * descending order, and formats the result as a JSON payload.
 *
 * @since 0.2.5
 */
public final class PushResultTool {

    private static final Logger LOG = LoggerFactory.getLogger(PushResultTool.class);

    private PushResultTool() {
    }

    /**
     * View execution results of scheduled tasks or push messages.
     *
     * <p>Mirrors Python's {@code @tool view_push_result}.
     *
     * @param keywords optional search keyword used to filter push records
     * @param limit    maximum number of records to return; defaults to 10, capped at 50
     * @return content map with a JSON string of {@code {success, count, items, message}}
     */
    @ToolDefinition(
            name = "view_push_result",
            description = "查看定时任务或推送消息的执行结果。当用户说\"查看我xxx的定时任务执行结果\"、"
                    + "\"查看我的xxxx的推送消息\"或类似语料时调用此工具。\n\n"
                    + "功能说明：\n"
                    + "- 支持关键词搜索：如果用户提到具体任务名称或内容，可以按关键词筛选\n"
                    + "- 无关键词时：返回最近的推送记录（默认10条）\n"
                    + "- 返回内容包括：推送ID、时间、内容摘要\n\n"
                    + "使用场景：\n"
                    + "- \"查看我昨天的定时任务执行结果\"\n"
                    + "- \"帮我看看天气推送消息\"\n"
                    + "- \"查看最近的推送记录\"\n"
                    + "- \"我的提醒任务执行了吗\" "
    )
    public static Map<String, Object> viewPushResult(String keywords, Integer limit) {
        try {
            int effectiveLimit = Math.min(limit == null ? 10 : limit, 50);
            String kw = (keywords != null && !keywords.isBlank()) ? keywords.strip() : null;

            LOG.info("[VIEW_PUSH_RESULT_TOOL] 开始查询 keywords={} limit={}", kw, effectiveLimit);

            // Pick the data source based on whether a keyword was supplied
            List<Map<String, Object>> results = kw != null
                    ? PushdataManager.searchPushData(kw)
                    : PushdataManager.getAllPushData();
            LOG.info("[VIEW_PUSH_RESULT_TOOL] 数据源返回 {} 条记录, 查询方式={}",
                    results.size(), kw != null ? "关键词搜索" : "全量查询");

            // Sort by time descending (newest first)
            results.sort(Comparator.comparing((Map<String, Object> x) -> {
                Object t = x.get("time");
                return t == null ? "" : String.valueOf(t);
            }).reversed());

            // Apply the limit
            List<Map<String, Object>> limited = results.size() > effectiveLimit
                    ? new ArrayList<>(results.subList(0, effectiveLimit))
                    : new ArrayList<>(results);
            LOG.info("[VIEW_PUSH_RESULT_TOOL] 截取后返回 {} 条记录", limited.size());

            if (limited.isEmpty()) {
                LOG.info("[VIEW_PUSH_RESULT_TOOL] 无匹配记录, keywords={}", kw);
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("success", true);
                body.put("count", 0);
                body.put("items", List.of());
                body.put("message", kw != null
                        ? "未找到包含关键词\"" + kw + "\"的推送记录"
                        : "暂无推送记录");
                return XiaoyiUtils.textContent(Json.stringify(body));
            }

            // Format the result items
            List<Map<String, Object>> formattedItems = new ArrayList<>();
            for (Map<String, Object> item : limited) {
                Object detailObj = item.get("dataDetail");
                String detail = detailObj == null ? "" : String.valueOf(detailObj);
                Object idObj = item.get("pushDataId");
                String fullId = idObj == null ? "" : String.valueOf(idObj);
                Object timeObj = item.get("time");
                String time = timeObj == null ? "" : String.valueOf(timeObj);

                Map<String, Object> formatted = new LinkedHashMap<>();
                formatted.put("pushDataId", fullId.length() >= 8 ? fullId.substring(0, 8) : fullId);
                formatted.put("fullPushDataId", fullId);
                formatted.put("time", time);
                formatted.put("dataDetail", detail.length() > 200 ? detail.substring(0, 200) + "..." : detail);
                formatted.put("fullLength", detail.length());
                formattedItems.add(formatted);
            }

            LOG.info("[VIEW_PUSH_RESULT_TOOL] 查询完成, 返回 {} 条记录", formattedItems.size());

            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("count", formattedItems.size());
            body.put("totalMatched", limited.size());
            body.put("items", formattedItems);
            body.put("message", kw != null
                    ? "找到 " + formattedItems.size() + " 条包含\"" + kw + "\"的推送记录"
                    : "返回最近 " + formattedItems.size() + " 条推送记录");
            return XiaoyiUtils.textContent(Json.stringify(body));
        } catch (Exception e) {
            LOG.error("[VIEW_PUSH_RESULT_TOOL] Failed: {}", e.getMessage());
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", false);
            body.put("error", e.getMessage());
            body.put("message", "查询推送记录失败");
            return XiaoyiUtils.textContent(Json.stringify(body));
        }
    }
}
