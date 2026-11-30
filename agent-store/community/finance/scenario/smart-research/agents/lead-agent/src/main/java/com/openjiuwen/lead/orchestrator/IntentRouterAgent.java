/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.orchestrator;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.llm.LlmClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * IntentRouterAgent — 聊天入口的路由小 Agent（2026-09-16 意图识别改造，原生工具路由）。
 * 
 * <p>替代旧 {@code recognizeCapability}（全量在线智能体塞进一次 LLM 调用）：模型手里只有一个
 * {@code query_agents} 工具，能答就答、该路由才查——
 * <ul>
 *   <li>一般问题/闲聊/寒暄 → 模型直接回答（1 次小调用，prompt 不含任何智能体信息）；</li>
 *   <li>要生成报告 → 模型调 {@code query_agents} 按需查在线智能体 → 按结果路由；</li>
 *   <li>客户意图不清楚/多候选 → 模型把决策权交给客户（answer 提问/列候选），不擅自跳转。</li>
 * </ul>
 * 
 * <p><b>工具是"哑查询"，匹配判断归模型</b>（2026-09-16 用户定稿）：query_agents 只做<b>分页 + 可选关键词
 * 过滤</b>（简单 contains），返回完整可用智能体列表（agentId/名称/能力说明/能力列表）给模型，<b>模型自己
 * 读列表判断哪个匹配用户需求</b>——代码不做语义打分/排序（原先代码侧分词匹配有中文混合关键词漏配的坑，
 * 已删）。可用条件唯一权威仍在代码侧：只返回 online 且 description/capabilities 非空的智能体
 * （hasCapabilityDescription），返回列表是模型判断可用性的唯一依据。
 * 
 * <p>原生 function-calling 走 {@link LlmClient#chatWithTools}（对齐 agent-core OpenAiCompatibleModelClient
 * 格式：tools + tool_choice=auto，写手链路已实证该格式在平台模型网关可用）。
 * system prompt 从 {@link ScopeConfig#assistantPrompt()} 读（lead-scope-config.yaml，改配置重启生效）。
 *
 * @since v1.0.0
 */
@Component
public class IntentRouterAgent {
    /** salvage 正则：从自由文本里提 agentId（宽容 JSON 恢复用）。 */
    private static final java.util.regex.Pattern AGENT_ID_IN_TEXT =
            java.util.regex.Pattern.compile("\"agentId\"\\s*:\\s*\"([^\"]+)\"");

    private final LlmClient llm;
    private final RegistryService registry;
    private final ObjectMapper mapper = new ObjectMapper();

    /** 历史窗口（user+assistant 条数；默认 50=25 轮，env AGENT_SMALLTALK_HISTORY_LIMIT 覆盖）。 */
    private final int historyLimit;

    public IntentRouterAgent(LlmClient llm, RegistryService registry,
                             @Value("${agent.smalltalk-history-limit:50}") int historyLimit) {
        this.llm = llm;
        this.registry = registry;
        this.historyLimit = historyLimit;
    }

    /** 路由/回答决策。action: answer（平台直接回答/提问，决策交客户）| route（转发指定 agentId）。 */
    public record RouteOrAnswer(String action, String text, String agentId) {
        /**
         * 执行 answer 相关逻辑。
         *
         * @param text 文本。
         * @return 返回处理结果。
         */
        public static RouteOrAnswer answer(String text) {
            return new RouteOrAnswer("answer", text, null);
        }

        /**
         * 路由。
         *
         * @param agentId 智能体ID。
         * @return 返回路由的结果。
         */
        public static RouteOrAnswer route(String agentId) {
            return new RouteOrAnswer("route", null, agentId);
        }

        /**
         * 判断是否 answer。
         *
         * @return 返回布尔结果。
         */
        public boolean isAnswer() {
            return !"route".equals(action);
        }
    }

    /**
     * 单次消息的路由/回答决策（2026-10-08 拍板：回答=自由 markdown 文本，跳转=route_agent 工具调用）。
     * 模型想跳转时调 route_agent(agentId)（function call 结构化，训练分布内最稳）；
     * 其余情况直接 markdown 回答（前端按 md 渲染），不再约定 JSON 输出壳。
     *
     * @param userMessage 用户消息。
     * @param history 原始会话历史（Map 含 role/content），可空
     * @return 决策；LLM 调用失败/完全空返回才抛 {@link IllegalStateException}（调用方回退 fallback 文案）；
     *         其余输出一律宽容消费（parse/salvage 兜底旧 JSON 残壳与纯文本）
     */
    public RouteOrAnswer routeOrAnswer(String userMessage, List<Map<String, Object>> history) {
        String systemPrompt = ScopeConfig.get().assistantPrompt();
        List<Map<String, String>> llmHistory = toLlmHistory(history);
        String user = userMessage == null ? "" : userMessage;

        // route_agent 捕获：工具回调里记下 agentId（只记首次），循环结束优先按跳转决策
        java.util.concurrent.atomic.AtomicReference<String> routedAgentId =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        String raw = llm.chatWithTools(
                new LlmClient.ToolChatRequest(systemPrompt, llmHistory, user, 0.0,
                        List.of(queryAgentsSchema(), routeAgentSchema())),
                (toolName, argsJson) -> {
                    if ("route_agent".equals(toolName)) {
                        routedAgentId.compareAndSet(null, extractAgentIdArg(argsJson));
                        return "已收到跳转决策。";
                    }
                    return executeQueryAgents(toolName, argsJson);
                }).orElse(null);

        String routed = routedAgentId.get();
        if (routed != null && !routed.isBlank()) {
            RegistryService.AgentEntry entry = registry.get(routed).orElse(null);
            if (entry != null && "online".equals(entry.getStatus())) {
                return RouteOrAnswer.route(routed);
            }
            // 模型编造/智能体离线 → 降级引导回答（不跳转）
            return RouteOrAnswer.answer("该报告智能体暂不可用，请稍后再试或选择其他报告类型。");
        }
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("意图路由返回空");
        }
        return parse(raw);
    }

    // ===================== query_agents 工具实现（哑查询：分页 + 可选关键词过滤）=====================

    /**
     * OpenAI function schema：query_agents(query?, page?, pageSize?)。 
     *
     * @return 返回处理结果。
     */
    private static Map<String, Object> queryAgentsSchema() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", Map.of(
                "query", Map.of("type", "string",
                        "description", "可选关键词（报告类型/名称/能力，contains 过滤），如\"投价\"\"信贷\"\"EDD\"。不传=查看全量列表"),
                "page", Map.of("type", "integer", "description", "可选，页码，默认 1"),
                "pageSize", Map.of("type", "integer", "description", "可选，每页条数，默认 10，最大 50")));
        params.put("required", List.of());
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "query_agents");
        function.put("description", "分页查询当前可用的报告智能体列表（支持可选关键词过滤）。返回 {total,page,pageSize,agents}，"
                + "agents 每项含 agentId/名称/能力说明/能力列表。只返回真实可用的智能体（已过滤在线且能力声明齐全）。"
                + "模型自行阅读列表判断哪个匹配用户需求；列表为空 = 当前无可用智能体。");
        function.put("parameters", params);
        return Map.of("type", "function", "function", function);
    }

    /**
     * route_agent 工具参数里的 agentId 提取（包可见供测试；坏参数返回空串）。 
     *
     * @param argsJson 参数JSON。
     * @return 返回处理结果。
     */
    String extractAgentIdArg(String argsJson) {
        if (argsJson == null || argsJson.isBlank()) {
            return "";
        }
        try {
            return mapper.readTree(argsJson).path("agentId").asText("").trim();
        } catch (JsonProcessingException e) {
            return "";
        }
    }

    /**
     * OpenAI function schema：route_agent(agentId)。跳转决策走 function call，回答走自由 markdown。 
     *
     * @return 返回路由智能体结构的结果。
     */
    private static Map<String, Object> routeAgentSchema() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "object");
        params.put("properties", Map.of(
                "agentId", Map.of("type", "string",
                        "description", "要跳转到的报告智能体 agentId（必须是 query_agents 返回列表中的 agentId）")));
        params.put("required", List.of("agentId"));
        Map<String, Object> function = new LinkedHashMap<>();
        function.put("name", "route_agent");
        function.put("description", "用户明确要生成/撰写/分析某类报告，且已确定要跳转到哪个智能体时调用此工具完成跳转，"
                + "调用后不需要再输出任何文字。一般性问答/澄清/列选项/介绍说明不要调用此工具，直接回答即可。");
        function.put("parameters", params);
        return Map.of("type", "function", "function", function);
    }

    /**
     * 工具执行：解析 query/page/pageSize → 查在线智能体 → 返回 JSON。 
     *
     * @param toolName 工具名称。
     * @param argsJson 参数JSON。
     * @return 返回处理结果。
     */
    private String executeQueryAgents(String toolName, String argsJson) {
        if (!"query_agents".equals(toolName)) {
            throw new IllegalArgumentException("未知工具: " + toolName);
        }
        String query = "";
        Integer page = null;
        Integer pageSize = null;
        if (argsJson != null && !argsJson.isBlank()) {
            try {
                JsonNode n = mapper.readTree(argsJson);
                query = n.path("query").asText("");
                if (n.path("page").isInt()) {
                    page = n.path("page").asInt();
                }
                if (n.path("pageSize").isInt()) {
                    pageSize = n.path("pageSize").asInt();
                }
            } catch (JsonProcessingException ignored) {
                // 可忽略：工具入参 JSON 解析失败时按默认值查询（空 query、不分页）
            }
        }
        return queryAgentsJson(query, page, pageSize);
    }

    /**
     * 分页 + 可选关键词查询可用智能体（内存 registry，不查库）。
     * 可用条件唯一权威在代码侧：只返回 online 且 description/capabilities 都非空的智能体。
     * 关键词过滤=简单 contains（大小写不敏感，对 displayName/agentId/description/capabilities/tags/intents），
     * 不做语义打分——匹配由模型读返回列表自己判断。
     *
     * @param query 查询。
     * @param page 页面。
     * @param pageSize 页面大小。
     * @return {total, page, pageSize, agents:[{agentId, displayName, description, capabilities}]}
     */
    private String queryAgentsJson(String query, Integer page, Integer pageSize) {
        List<RegistryService.AgentEntry> candidates = registry.listAll().stream()
                .filter(e -> "online".equals(e.getStatus()) && hasCapabilityDescription(e))
                .distinct()
                .collect(java.util.stream.Collectors.toList());

        if (query != null && !query.isBlank()) {
            String q = query.trim().toLowerCase();
            candidates = candidates.stream()
                    .filter(e -> contains(e.getDisplayName(), q) || contains(e.getAgentId(), q)
                            || contains(e.getDescription(), q) || listContains(e.getCapabilities(), q)
                            || listContains(e.getTags(), q) || listContains(e.getIntents(), q))
                    .collect(java.util.stream.Collectors.toList());
        }

        int total = candidates.size();
        int p = page != null && page >= 1 ? page : 1;
        int ps = pageSize != null && pageSize >= 1 ? Math.min(pageSize, 50) : 10;
        int from = Math.min((p - 1) * ps, total);
        int to = Math.min(from + ps, total);

        List<Map<String, Object>> items = new ArrayList<>();
        for (RegistryService.AgentEntry e : candidates.subList(from, to)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", e.getAgentId());
            m.put("displayName", e.getDisplayName());
            m.put("description", truncate(e.getDescription(), 120));
            m.put("capabilities", e.getCapabilities());
            items.add(m);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("total", total);
        result.put("page", p);
        result.put("pageSize", ps);
        result.put("agents", items);
        try {
            return mapper.writeValueAsString(result);
        } catch (JsonProcessingException e) {
            return "{}";
        }
    }

    /**
     * 智能体是否"说明了能力"：description 与 capabilities 都非空（缺一不分配流量）。 
     *
     * @param e 异常。
     * @return 返回是否包含能力描述。
     */
    private static boolean hasCapabilityDescription(RegistryService.AgentEntry e) {
        boolean hasDesc = e.getDescription() != null && !e.getDescription().isBlank();
        boolean hasCaps = e.getCapabilities() != null && !e.getCapabilities().isEmpty();
        return hasDesc && hasCaps;
    }

    private static boolean contains(String text, String token) {
        return text != null && text.toLowerCase(Locale.ROOT).contains(token);
    }

    private static boolean listContains(List<String> list, String token) {
        if (list == null) {
            return false;
        }
        for (String s : list) {
            if (s != null && s.toLowerCase(Locale.ROOT).contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ===================== 决策解析 =====================

    /**
     * 解析模型输出为决策（包可见供测试）。JSON 契约失守时宽容恢复（salvage）：
     *  先救 route 意图（原文提 agentId），救不了把原文当 answer——绝不让 fallback 欢迎语
     *  顶掉模型已答对的内容（2026-10-08 用户实测：模型长窗口下直接输出正文答案被 fallback 顶掉）。 
     *
     * @param raw 原始。
     * @return 返回解析的结果。
     */
    RouteOrAnswer parse(String raw) {
        String json = extractFirstJson(raw).orElse(null);
        if (json != null) {
            try {
                JsonNode node = mapper.readTree(json);
                String action = node.path("action").asText("").trim();
                String agentId = node.path("agentId").asText("").trim();
                if ("route".equals(action)) {
                    if (agentId.isEmpty()) {
                        return salvage(raw); // route 缺 agentId：原文里可能有线索
                    }
                    RegistryService.AgentEntry entry = registry.get(agentId).orElse(null);
                    if (entry == null || !"online".equals(entry.getStatus())) {
                        // 智能体不存在/不在线（模型可能凭知识编造 agentId）→ 降级为引导回答
                        return RouteOrAnswer.answer("该报告智能体暂不可用，请稍后再试或选择其他报告类型。");
                    }
                    return RouteOrAnswer.route(agentId);
                }
                String text = node.path("text").asText("").trim();
                if (!text.isEmpty()) {
                    return RouteOrAnswer.answer(text);
                }
                return salvage(raw);  // action/text 全缺：按文本救
            } catch (JsonProcessingException e) {
                return salvage(raw);  // JSON 残缺（未转义引号/换行等）：宽容恢复
            }
        }
        return salvage(raw);  // 纯文本无 JSON：模型顺上下文直接回答（长窗口下高发）
    }

    /**
     * JSON 契约失守时的宽容恢复：先从原文提 agentId（route 意图），提不到把原文当 answer 显示。 
     *
     * @param raw 原始。
     * @return 返回处理结果。
     */
    private RouteOrAnswer salvage(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalStateException("意图路由返回空");
        }
        java.util.regex.Matcher m = AGENT_ID_IN_TEXT.matcher(raw);
        if (m.find()) {
            String agentId = m.group(1).trim();
            RegistryService.AgentEntry entry = registry.get(agentId).orElse(null);
            if (entry != null && "online".equals(entry.getStatus())) {
                return RouteOrAnswer.route(agentId);
            }
        }
        return RouteOrAnswer.answer(truncate(raw.trim(), 2000));
    }

    /**
     * 从原始文本提取首个 JSON 对象（容忍前后多余文字与 ```json 代码块）。 
     *
     * @param raw 原始。
     * @return 返回处理结果；无 JSON 结构返回 {@link java.util.Optional#empty()}。
     */
    private static java.util.Optional<String> extractFirstJson(String raw) {
        String s = raw.trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) {
                s = s.substring(nl + 1);
            }
            int fence = s.lastIndexOf("```");
            if (fence >= 0) {
                s = s.substring(0, fence).trim();
            }
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return java.util.Optional.empty();
        }
        return java.util.Optional.of(s.substring(start, end + 1));
    }

    /**
     * 对话历史转 LLM 多轮格式（assistant 截断 200 字符避免报告全文爆 token；条数=historyLimit）。 
     *
     * @param history 历史。
     * @return 返回目标LLM历史的结果。
     */
    private List<Map<String, String>> toLlmHistory(List<Map<String, Object>> history) {
        List<Map<String, String>> out = new ArrayList<>();
        if (history == null) {
            return out;
        }
        int kept = 0;
        for (Map<String, Object> m : history) {
            if (kept >= historyLimit) {
                break;
            }
            String role = String.valueOf(m.get("role"));
            Object c = m.get("content");
            if (c == null || c.toString().isBlank()) {
                continue;
            }
            String content = c.toString();
            if ("assistant".equals(role) && content.length() > 200) {
                content = content.substring(0, 200) + "…";
            }
            if ("user".equals(role) || "assistant".equals(role)) {
                out.add(Map.of("role", role, "content", content));
                kept++;
            }
        }
        return out;
    }
}
