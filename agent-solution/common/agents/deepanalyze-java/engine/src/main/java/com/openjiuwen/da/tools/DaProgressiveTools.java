/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.openjiuwen.agents.reactrails.toolkit.FunctionTool;
import com.openjiuwen.agents.reactrails.toolkit.ProgressiveVisibilityRail;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.harness.deep_agent.DeepAgent;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 渐进工具发现（承接原版 tool_discover）：挂载 search_tools / load_tools 及其检索与装载实现，并挂可见性 rail。
 *
 * <p>core 0.1.17 的 ProgressiveToolRail 只剩注入使用规则有效（它的工具过滤不回写请求）；可见集过滤与
 * 未装载工具的拦截由 react-rails 的 ProgressiveVisibilityRail 做。装载结果写进会话状态
 * {@value #VISIBLE_TOOLS_KEY}，rail 下一次调模型前读取。</p>
 *
 * <p>与原版的差异：原版 select 模式一次查到即可调用；这里先 search_tools 再 load_tools（core 的两步式）。</p>
 *
 * @since 0.1.3
 */
public final class DaProgressiveTools {
    /** core ProgressiveToolRail 读取的会话可见集状态键（rail 内包可见常量，取值照抄）。 */
    public static final String VISIBLE_TOOLS_KEY = "__progressive_visible_tool_names__";

    /** 两个 meta 工具名（需常显，rail 才会放行）。 */
    public static final List<String> META_TOOLS = List.of("search_tools", "load_tools");

    private static final int SUMMARY_CHARS = 120;

    private DaProgressiveTools() {
    }

    /**
     * 渐进披露打开时挂载 search_tools / load_tools，并挂可见性 rail。
     *
     * <p>两个 meta 工具不用 core 的 SearchToolsTool / LoadToolsTool：0.1.17 里它们的卡片 id 是类名、
     * 参数 schema 为空，模型按类名调用、参数全丢，还因不在放行名单里弹确认。过滤也不靠 core rail：它经
     * CallbackContext 改的 tools 不回写 ModelCallInputs，隐藏工具照样可见；由 ProgressiveVisibilityRail
     * 直接改请求并拦截未装载工具的调用。</p>
     *
     * @param config deepanalyze.progressive-tool 配置
     * @param agent 目标 DeepAgent
     */
    public static void attachIfEnabled(final com.openjiuwen.da.config.DaProperties.ProgressiveTool config,
            final DeepAgent agent) {
        if (!config.isEnabled()) {
            return;
        }
        Supplier<Map<String, ToolCard>> catalog = () -> agent.getAgent().getAbilityManager().getTools();
        ToolMount.mount(agent.getAgent(), new FunctionTool(META_TOOLS.get(0),
                "Search tools that are not loaded yet by keywords (name and description). Use it when the "
                        + "current tool list lacks a capability you need (e.g. chemistry data, SQL over the "
                        + "knowledge base, scheduled jobs, external databases, image analysis). Results are "
                        + "discovery-only: call load_tools with the names before calling them.",
                Map.of("query", Map.of("type", "string", "description", "Keywords, separated by spaces"),
                        "limit", Map.of("type", "integer", "description", "Max results (default 10, max 20)"),
                        "detail_level", Map.of("type", "integer",
                                "description", "1 = summary, 2 = parameter names, 3 = full input schema")),
                List.of("query"), (args, session) -> searchOutput(candidates(catalog.get(), session), args)));
        ToolMount.mount(agent.getAgent(), new FunctionTool(META_TOOLS.get(1),
                "Load tools by exact name so they become callable from your next step.",
                Map.of("names", Map.of("type", "array", "items", Map.of("type", "string"),
                                "description", "Exact tool names from search_tools"),
                        "replace", Map.of("type", "boolean",
                                "description", "true: replace the loaded set; false (default): add to it")),
                List.of("names"), (args, session) -> load(candidates(catalog.get(), session),
                        session, stringList(args.get("names")),
                        Boolean.TRUE.equals(args.get("replace")), config.getMaxLoadedTools())));
        Set<String> baseline = new LinkedHashSet<>(META_TOOLS);
        baseline.addAll(config.getAlwaysVisibleTools());
        baseline.addAll(config.getDefaultVisibleTools());
        agent.getAgent().registerRail(new ProgressiveVisibilityRail(baseline, VISIBLE_TOOLS_KEY, META_TOOLS.get(1)));
    }

    static Map<String, Object> searchOutput(final Map<String, ToolCard> tools, final Map<String, Object> args) {
        String query = args.get("query") == null ? "" : String.valueOf(args.get("query")).strip();
        if (query.isEmpty()) {
            return Map.of("error", "query is required");
        }
        int limit = args.get("limit") instanceof Number n ? Math.max(1, Math.min(n.intValue(), 20)) : 10;
        int detail = args.get("detail_level") instanceof Number n ? n.intValue() : 1;
        List<Map<String, Object>> matches = search(tools, query, limit, detail);
        return Map.of("query", query, "matches", matches, "count", matches.size(),
                "next_step", matches.isEmpty() ? "No match; try other keywords."
                        : "Call load_tools with the names you need; they are not callable before that.");
    }

    /**
     * 只留本会话能用的工具：可见性 rail 记下的、其他 rail（知识库 / 联网 / 动态工具归属）过滤后的候选。
     *
     * @param tools 已挂载的工具卡
     * @param session 当前会话（不是 AgentSessionApi 或没有候选记录时原样返回 tools）
     * @return 本会话的候选工具卡
     */
    static Map<String, ToolCard> candidates(final Map<String, ToolCard> tools, final Object session) {
        if (!(session instanceof AgentSessionApi api)
                || !(api.getState(ProgressiveVisibilityRail.CANDIDATES_KEY) instanceof List<?> offered)) {
            return tools;
        }
        Map<String, ToolCard> kept = new LinkedHashMap<>(tools);
        kept.keySet().retainAll(offered.stream().map(String::valueOf).toList());
        return kept;
    }

    private static List<String> stringList(final Object value) {
        List<String> names = new ArrayList<>();
        if (value instanceof List<?> list) {
            list.forEach(item -> names.add(String.valueOf(item)));
            return names;
        }
        if (value != null && !String.valueOf(value).isBlank()) {
            names.add(String.valueOf(value));
        }
        return names;
    }

    /**
     * 按名称与描述检索候选工具（关键词任一命中即入选，命中多、名称命中的排前）。
     *
     * @param tools 已挂载的工具卡
     * @param query 检索词（空格分隔多个关键词）
     * @param limit 返回上限
     * @param detailLevel 1 = 名称 + 描述摘要；2 = 另加参数名；3 = 另加完整参数 schema
     * @return 候选工具
     */
    static List<Map<String, Object>> search(final Map<String, ToolCard> tools, final String query, final int limit,
            final int detailLevel) {
        List<String> keywords = List.of(query.toLowerCase(Locale.ROOT).trim().split("[\\s,，]+"));
        List<Map.Entry<Integer, ToolCard>> scored = new ArrayList<>();
        for (ToolCard card : tools.values()) {
            String name = card.getName() == null ? "" : card.getName();
            if (META_TOOLS.contains(name)) {
                continue;
            }
            String haystack = (name + " " + description(card)).toLowerCase(Locale.ROOT);
            int score = 0;
            for (String keyword : keywords) {
                if (!keyword.isEmpty() && haystack.contains(keyword)) {
                    score += name.toLowerCase(Locale.ROOT).contains(keyword) ? 2 : 1;
                }
            }
            if (score > 0) {
                scored.add(Map.entry(score, card));
            }
        }
        scored.sort(Comparator.comparing((Map.Entry<Integer, ToolCard> entry) -> -entry.getKey())
                .thenComparing(entry -> entry.getValue().getName()));
        List<Map<String, Object>> matches = new ArrayList<>();
        for (Map.Entry<Integer, ToolCard> entry : scored.subList(0, Math.min(limit, scored.size()))) {
            matches.add(describe(entry.getValue(), detailLevel));
        }
        return matches;
    }

    /**
     * 把工具装进本会话的可见集。
     *
     * @param tools 已挂载的工具卡
     * @param session 当前会话
     * @param names 要装载的工具名
     * @param isReplace true = 替换已装载集；false = 追加
     * @param maxLoaded 可见集上限（超出时丢掉最早装载的）
     * @return loaded / not_found / visible_tools
     */
    static Map<String, Object> load(final Map<String, ToolCard> tools, final Object session,
            final List<String> names, final boolean isReplace, final int maxLoaded) {
        if (!(session instanceof AgentSessionApi api)) {
            throw new IllegalStateException("load_tools needs a session");
        }
        Set<String> known = new LinkedHashSet<>();
        tools.values().forEach(card -> known.add(card.getName()));
        List<String> loaded = new ArrayList<>();
        List<String> notFound = new ArrayList<>();
        for (String name : names) {
            (known.contains(name) && !META_TOOLS.contains(name) ? loaded : notFound).add(name);
        }
        LinkedHashSet<String> visible = new LinkedHashSet<>();
        if (!isReplace && api.getState(VISIBLE_TOOLS_KEY) instanceof List<?> current) {
            current.forEach(name -> visible.add(String.valueOf(name)));
        }
        loaded.forEach(name -> {
            visible.remove(name);
            visible.add(name);
        });
        List<String> kept = new ArrayList<>(visible);
        kept = kept.subList(Math.max(0, kept.size() - Math.max(1, maxLoaded)), kept.size());
        api.updateState(Map.of(VISIBLE_TOOLS_KEY, List.copyOf(kept)));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("loaded", loaded);
        result.put("not_found", notFound);
        result.put("visible_tools", kept);
        result.put("message", loaded.isEmpty()
                ? "No tools loaded. Use search_tools to find the exact tool names."
                : "Loaded " + loaded.size() + " tool(s); they are callable from your next step.");
        return result;
    }

    private static Map<String, Object> describe(final ToolCard card, final int detailLevel) {
        Map<String, Object> match = new LinkedHashMap<>();
        match.put("name", card.getName());
        String text = description(card);
        match.put("description", detailLevel >= 2 || text.length() <= SUMMARY_CHARS
                ? text : text.substring(0, SUMMARY_CHARS) + "…");
        Map<String, Object> params = card.getInputParams() == null ? Map.of() : card.getInputParams();
        if (detailLevel >= 3) {
            match.put("input_schema", params);
            return match;
        }
        if (detailLevel == 2 && params.get("properties") instanceof Map<?, ?> properties) {
            match.put("parameters", List.copyOf(properties.keySet()));
            match.put("required", params.getOrDefault("required", List.of()));
        }
        return match;
    }

    private static String description(final ToolCard card) {
        return card.getDescription() == null ? "" : card.getDescription().strip();
    }
}
