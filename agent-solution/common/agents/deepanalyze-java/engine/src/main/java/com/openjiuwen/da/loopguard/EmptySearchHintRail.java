/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.tools.DaJson;
import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * 检索结果为空时的搜索建议（DA agent-runner.ts 工具链短路 T1.7，{@code :5483-5490}、{@code :6036-6103}）。
 *
 * <p>kb_search / web_search / wiki_browse / doc_grep 返回空结果时，在交给模型的工具结果文本后追加
 * "[搜索建议]"：换更短或更通用的关键词、换检索工具、换搜索角度，让模型当轮就调整检索，不重复同一查询。
 * 只改模型看到的工具消息；工具结果本身（流式 tool_result 事件的内容）仍是 JSON 原文——与原版一致，
 * 原版建议只拼进交给模型的 resultContent，前端收到的是原始结果。</p>
 *
 * <p>与原版的差异：① 第 4 条去掉"使用 think 工具"（think 不再是工具）；② 原版只认五种形状
 * （total 为 0，results / matches / documents / pages 为空数组），这里另认空的裸数组（kb_search
 * 主路径的返回形状）与 web_search 的 "No results found" 文本——原版按对象取字段，这两种情况判不出空，
 * 建议从不出现。</p>
 *
 * <p>优先级 {@value #PRIORITY}：在 DaToolResultJsonRail（110，把 ToolOutput 写成 JSON 文本）与 DaLoopGuardRail
 * 之后。工具结果通常已是 JSON 文本，解析后判空，只在工具消息后追加建议、结果文本不动；未挂 JSON 化 rail 时
 * 结果仍是 ToolOutput，命中时写出 JSON 文本并把结果改为 {@code {content: JSON}}。</p>
 *
 * @since 0.1.3
 */
public class EmptySearchHintRail extends AgentRail {
    /** 在其余 after-tool rail 之后（高者先跑）。 */
    public static final int PRIORITY = 2;

    private static final Set<String> SEARCH_TOOLS = Set.of("kb_search", "web_search", "wiki_browse", "doc_grep");

    private static final List<String> EMPTY_LIST_KEYS = List.of("results", "matches", "documents", "pages");

    private static final List<String> QUERY_KEYS = List.of("query", "keyword", "q");

    private static final Map<String, List<String>> ALTERNATIVES = Map.of(
            "kb_search", List.of("2. 尝试使用 wiki_browse 浏览知识库文档列表",
                    "3. 尝试使用 doc_grep 进行精确文本匹配搜索"),
            "web_search", List.of("2. 尝试使用 web_fetch 直接访问相关网站", "3. 尝试使用 wikipedia 搜索背景信息"),
            "doc_grep", List.of("2. 尝试使用 kb_search 进行语义搜索", "3. 尝试放宽搜索模式或使用更短的模式"),
            "wiki_browse", List.of("2. 尝试使用 kb_search 直接搜索内容"));

    /**
     * 创建 rail。
     */
    public EmptySearchHintRail() {
        setPriority(PRIORITY);
    }

    /**
     * 工具调用后：检索工具返回空结果时追加搜索建议。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            appendHint(inputs);
        }
    }

    static void appendHint(final ToolCallInputs inputs) {
        if (!SEARCH_TOOLS.contains(inputs.getToolName())) {
            return;
        }
        Optional<ResultView> view = viewOf(inputs.getToolResult());
        if (view.isEmpty() || !isEmptyResult(inputs.getToolName(), view.get().data())) {
            return;
        }
        // 别的 rail 已改写过工具消息（如大结果卸载）时不动
        if (!(inputs.getToolMsg() instanceof ToolMessage message)
                || !Objects.equals(message.getContentAsString(), view.get().messageText())) {
            return;
        }
        String text = view.get().text();
        String hint = suggestions(inputs.getToolName(), queryOf(inputs.getToolArgs()));
        if (inputs.getToolResult() instanceof ToolOutput) {
            inputs.setToolResult(ToolOutput.builder().success(true).data(Map.of("content", text)).build());
        }
        inputs.setToolMsg(new ToolMessage(text + "\n\n" + hint, message.getToolCallId(), message.getName()));
    }

    /**
     * 工具结果的两种形状：JSON 文本（DaToolResultJsonRail 已改写）或 ToolOutput（未挂 JSON 化 rail）。
     *
     * @param data 解析后的结果数据（判空用）
     * @param messageText 当前工具消息应有的文本（与之不同说明别的 rail 改写过）
     * @param text 交给模型的结果文本
     */
    private record ResultView(Object data, String messageText, String text) {
    }

    private static Optional<ResultView> viewOf(final Object result) {
        if (result instanceof String json) {
            return Optional.of(new ResultView(DaJson.parse(json).orElse(json), json, json));
        }
        // 带 content 键的结果，模型看到的本就不是 JSON 全文
        if (!(result instanceof ToolOutput output) || !output.isSuccess()
                || output.getData() instanceof Map<?, ?> map && map.containsKey("content")) {
            return Optional.empty();
        }
        return render(output.getData())
                .map(text -> new ResultView(output.getData(), AbilityManager.buildToolMessageContent(output), text));
    }

    /**
     * 空结果判定（原版 isEmptySearchResult 的五种形状，另加空的裸数组与 web_search 的无结果文本）。
     *
     * @param toolName 工具名
     * @param data 工具结果数据
     * @return 为空返回 true
     */
    static boolean isEmptyResult(final String toolName, final Object data) {
        if (data instanceof List<?> list) {
            return list.isEmpty();
        }
        if (data instanceof String text) {
            return "web_search".equals(toolName) && text.startsWith("No results found");
        }
        if (!(data instanceof Map<?, ?> map)) {
            return false;
        }
        if (map.get("total") instanceof Number total && Double.compare(total.doubleValue(), 0d) == 0) {
            return true;
        }
        return EMPTY_LIST_KEYS.stream().anyMatch(key -> map.get(key) instanceof List<?> items && items.isEmpty());
    }

    /**
     * 搜索建议文本（原版 generateSearchSuggestions 逐条照搬，第 4 条去掉"使用 think 工具"）。
     *
     * @param toolName 工具名
     * @param query 检索词（query / keyword / q，取不到为空串）
     * @return 建议文本
     */
    static String suggestions(final String toolName, final String query) {
        List<String> lines = new ArrayList<>();
        lines.add("[搜索建议] 未找到结果。建议尝试：");
        if (query.length() > 10) {
            lines.add("1. 使用更短的关键词重新搜索（如：\"" + query.substring(0, (query.length() + 1) / 2) + "\"）");
        } else {
            lines.add("1. 使用同义词或更通用的关键词重新搜索");
        }
        lines.addAll(ALTERNATIVES.getOrDefault(toolName, List.of()));
        lines.add("4. 重新分析问题，考虑不同的搜索角度");
        return String.join("\n", lines);
    }

    private static String queryOf(final Object args) {
        Map<?, ?> map = DaJson.argsMap(args);
        for (String key : QUERY_KEYS) {
            Object value = map.get(key);
            if (value != null && !String.valueOf(value).isEmpty()) {
                return String.valueOf(value);
            }
        }
        return "";
    }

    private static Optional<String> render(final Object data) {
        if (data instanceof String text) {
            return text.isEmpty() ? Optional.empty() : Optional.of(text);
        }
        return DaJson.toJson(data);
    }
}
