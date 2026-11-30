/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.conversation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.llm.LlmClient;
import com.openjiuwen.lead.security.SessionOwnershipGuard;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 闲时联想建议端点（L2 式开放式联想，spec《闲时联想建议通道》2026-10-13）。
 *
 * <p>流结束且无动线气泡时，前端调本端点生成 2-3 条「猜你想问」候选问句。
 *
 * <p>纯增强通道（双侧防御哲学）：任何失败——LLM 异常/超时/解析烂——都返回 200 + 空数组，
 * 前端零错误分支可写，绝不影响主流程。鉴权 = /api/**
 * 全局 JwtAuthFilter
 * + 会话属主越权守卫（{@link SessionOwnershipGuard}）：他人 sessionId → 404（不泄露存在性），
 * admin 旁路。服务端自读历史（不信任前端载荷，杜绝历史注入面）。
 * 
 * <p>C1 扩展（spec《接下来行合并》v3 §3）：可选请求体 {@code {"exclude":[".."],"stage":".."}}——
 * stage=报告阶段枚举（六档白名单，引导语由服务端持、注入【报告阶段】段根修问句相关性；前端只传
 * 枚举键，零自由文本注入面）；exclude=已挂动作 chip 文案（系统词条件追加排除规则——动作由前端
 * 状态机算出、LLM 永不生成动作，生成隔离）。S4 扩展再增 {@code handled}=已处理 finding 显示
 * 摘要（规则 7——已修正/已忽略的问题勿再推荐同主题问句，前端从 QA_OPTIMIZE/QA_DISMISS 事件
 * 提取）。键全可缺省：无 body/烂 body/白名单外一律退化
 * 现行为（逐字节），纯增强语义不变。
 *
 * @since v1.0.0
 */
@RestController
@RequestMapping("/api/suggestions")
public class SuggestionController {
    /** 最近对话窗口与单条内容截断长度——联想只需话题脉络，不需全文（spec §2.2）。 */
    static final int HISTORY_WINDOW = 8;
    static final int CONTENT_TRUNCATE = 300;

    /** exclude 收口：至多前 {@value} 项、每项截 {@value #EXCLUDE_ITEM_TRUNCATE} 字——过滤词表
     *  虽非历史内容（注入面有限），仍按「不信任前端载荷」哲学钳死（spec v3 §3）。 */
    static final int EXCLUDE_MAX_ITEMS = 8;
    static final int EXCLUDE_ITEM_TRUNCATE = 30;

    /** handled 收口（S4《猜你想问消费处理状态》）：已处理 finding 显示摘要至多前 {@value} 项、
     *  每项截 {@value #HANDLED_ITEM_TRUNCATE} 字——与 exclude 同「不信任前端载荷」钳死哲学。 */
    static final int HANDLED_MAX_ITEMS = 5;
    static final int HANDLED_ITEM_TRUNCATE = 40;

    /** 报告阶段枚举 → 引导语（白名单=键集，白名单外 stage 解析时即丢弃退化为无状态段）。
     *  串只在服务端持，前端只传枚举键——零自由文本注入面（spec v3 §3）。 */
    static final Map<String, String> STAGE_GUIDANCE = Map.of(
            "draft_done", "报告刚生成完成，尚未质检。用户此刻关心：报告质量如何、结论是否可靠、接下来该做什么验证。",
            "qa_pending", "报告已质检，存在待处理问题。用户此刻关心：问题严重程度、影响哪些章节结论、修复方式与代价。",
            "qa_clean", "报告已质检且无待处理问题。用户此刻关心：结论细节、数据来源、是否可交付。",
            "rated", "报告已完成质量评分。用户此刻关心：哪个维度拉分、改进建议优先级、评分依据是否公允。",
            "revised", "报告已按意见修订且质检事实已自动刷新。用户此刻关心：修订是否解决问题、复评后分数变化、还剩什么缺口。",
            "optimized", "报告刚按优化清单完成修正（内嵌收敛复检非真身门）。用户此刻关心：修正是否解决原问题、有无新引入问题、修正后质检结果如何。");

    /** 基础系统词（规则 1-4；包私有=测试逐字节回归锚）。规则 5/6 由 {@link #buildSystemPrompt}
     *  按请求体条件追加——缺省请求体时拼装结果与本常量逐字节一致（#959 已部署调用方零感知）。 */
    static final String SYSTEM_PROMPT = """
            你是对话助手的联想建议生成器。根据最近的对话，推测用户接下来最可能想问的问题，帮助用户继续对话。

            只输出一个 JSON 字符串数组（2 到 3 个元素），例如 ["问题一？","问题二？","问题三？"]。不要输出数组以外的任何文字。

            要求：
            1. 每条是一个中文问句，以「？」结尾，不超过 20 个字；
            2. 不要重复用户已经问过或已在对话中解答的问题；
            3. 围绕当前对话与报告主题进度（如继续追问细节、核对结论、了解下一步）；
            4. 不要编造对话上下文中没有出现的事实或数据。""";
    private static final Logger log = LoggerFactory.getLogger(SuggestionController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConversationService conversationService;
    private final LlmClient llmClient;
    private final SessionOwnershipGuard ownershipGuard;

    public SuggestionController(ConversationService conversationService, LlmClient llmClient,
                                SessionOwnershipGuard ownershipGuard) {
        this.conversationService = conversationService;
        this.llmClient = llmClient;
        this.ownershipGuard = ownershipGuard;
    }

    /** 可选请求体的宽容解析结果；任何烂形状一律 {@link #EMPTY} 视同无 body（纯增强通道不 400/500）。
     *  handled（S4《猜你想问消费处理状态》）=已处理 finding 显示摘要——系统词规则 7 告知 LLM
     *  勿再推荐围绕这些问题的问句。 */
    record SuggestionBody(List<String> exclude, String stage, List<String> handled) {
        static final SuggestionBody EMPTY = new SuggestionBody(List.of(), null, List.of());
    }

    /**
     * 生成联想建议。响应恒 200：{@code {suggestions: string[]}}——LLM 异常也 200 空数组
     * （纯增强语义）。有效对话轮次不足一轮（user/assistant &lt;2 条）不调 LLM 直接空数组（省 token）。
     * 可选体 {@link SuggestionBody}（exclude/stage/handled，类注释 C1+ S4 扩展）缺省/烂形状退化现行为。
     *
     * @param sessionId 会话ID。
     * @param httpRequest HTTP请求。
     * @return 返回处理结果。
     */
    @PostMapping("/{sessionId}")
    public ResponseEntity<Map<String, Object>> suggest(@PathVariable String sessionId,
                                                        HttpServletRequest httpRequest) {
        ownershipGuard.requireOwner(httpRequest, sessionId);  // 越权守卫：他人会话→404
        SuggestionBody body = parseBody(httpRequest);  // 可选体：烂形状视同无 body
        return ResponseEntity.ok(Map.of("suggestions", generate(sessionId, body)));
    }

    private List<String> generate(String sessionId, SuggestionBody body) {
        try {
            Optional<Map<String, Object>> conv = conversationService.get(sessionId);
            if (conv.isEmpty()) {
                return List.of();
            }
            List<Map<String, Object>> msgs = messagesOf(conv.get());
            if (spokenTurns(msgs) < 2) {
                return List.of();
            }
            String raw = llmClient.chat(
                    buildSystemPrompt(body.exclude(), body.stage(), body.handled()),
                    buildContext(agentNameOf(conv.get()), msgs, body.stage()),
                    0.3).orElse(null);
            return parseSuggestions(raw);
        } catch (org.springframework.dao.DataAccessException ex) {
            // 纯增强：会话读取失败只降级为空数组，一行 WARN 不抛栈，前端无感
            log.warn("idle suggestions failed (session={}): {}", sessionId, ex.getMessage());
            return List.of();
        }
    }

    /**
     * 可选体宽容解析：{@code {"exclude": ["已挂动作文案", ...], "stage": "qa_pending"}}。
     * 手读原始流而非 @RequestBody 绑定——绑定异常即 400，违背「恒 200 纯增强」；这里任何烂形状
     * （无 body/空 body/烂 JSON/非对象根）都视同无 body，旧调用方与已部署 bundle 不发 body 零感知。
     *
     * @param req 请求。
     * @return 返回解析请求体的结果。
     */
    static SuggestionBody parseBody(HttpServletRequest req) {
        try {
            byte[] raw = req.getInputStream().readAllBytes();
            if (raw.length == 0) {
                return SuggestionBody.EMPTY;
            }
            JsonNode root = MAPPER.readTree(raw);
            if (root == null || !root.isObject()) {
                return SuggestionBody.EMPTY;
            }
            return new SuggestionBody(sanitizeExclude(root.get("exclude")),
                    sanitizeStage(root.get("stage")).orElse(null), sanitizeHandled(root.get("handled")));
        } catch (IOException ex) {
            return SuggestionBody.EMPTY;
        }
    }

    /**
     * exclude 收口：非字符串项丢弃（数字/布尔/对象/嵌套数组全拒）、trim 空丢弃、每项截
     *  {@value #EXCLUDE_ITEM_TRUNCATE} 字、至多前 {@value #EXCLUDE_MAX_ITEMS} 项。 
     *
     * @param exclude 排除。
     * @return 返回处理结果。
     */
    static List<String> sanitizeExclude(JsonNode exclude) {
        return sanitizeTextList(exclude, EXCLUDE_MAX_ITEMS, EXCLUDE_ITEM_TRUNCATE);
    }

    /**
     * handled 收口（S4）：同 exclude 哲学——非字符串项丢弃、trim 空丢弃、每项截
     *  {@value #HANDLED_ITEM_TRUNCATE} 字、至多前 {@value #HANDLED_MAX_ITEMS} 项。 
     *
     * @param handled 已处理。
     * @return 返回处理结果。
     */
    static List<String> sanitizeHandled(JsonNode handled) {
        return sanitizeTextList(handled, HANDLED_MAX_ITEMS, HANDLED_ITEM_TRUNCATE);
    }

    /**
     * 文本数组收口共用体（exclude/handled 同一套不信任哲学，仅限额不同）。 
     *
     * @param arr 数组。
     * @param maxItems 最大值条目。
     * @param itemTruncate 条目截断。
     * @return 返回处理结果。
     */
    private static List<String> sanitizeTextList(JsonNode arr, int maxItems, int itemTruncate) {
        if (arr == null || !arr.isArray()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : arr) {
            if (!item.isTextual()) {
                continue;
            }
            String s = item.asText().trim();
            if (s.isEmpty()) {
                continue;
            }
            out.add(truncate(s, itemTruncate));
            if (out.size() >= maxItems) {
                break;
            }
        }
        return out;
    }

    /**
     * stage 白名单校验：非文本/白名单外键 → null（退化 exclude-only，不注入状态段）。 
     *
     * @param stage 阶段。
     * @return 返回处理结果。
     */
    static Optional<String> sanitizeStage(JsonNode stage) {
        if (stage == null || !stage.isTextual()) {
            return Optional.empty();
        }
        String s = stage.asText().trim();
        return STAGE_GUIDANCE.containsKey(s) ? Optional.of(s) : Optional.empty();
    }

    /**
     * 系统词拼装：基座规则 1-4 + 条件追加规则 5（exclude 非空——动作按钮已在前端挂载，
     * 问句不得复述动作本身）/ 规则 6（stage 合法——问句围绕报告阶段用户真实关切）/
     * 规则 7（handled 非空，S4——已处理 finding 勿再推荐同主题问句）。
     * 三条件都不成立时返回 {@link #SYSTEM_PROMPT} 原引用——缺省请求体逐字节现行为。
     *
     * @param exclude 排除。
     * @param stage 阶段。
     * @param handled 已处理。
     * @return 返回构建系统提示词的结果。
     */
    static String buildSystemPrompt(List<String> exclude, String stage, List<String> handled) {
        boolean hasExclude = exclude != null && !exclude.isEmpty();
        boolean hasStage = stage != null;
        boolean hasHandled = handled != null && !handled.isEmpty();
        if (!hasExclude && !hasStage && !hasHandled) {
            return SYSTEM_PROMPT;
        }
        StringBuilder sb = new StringBuilder(SYSTEM_PROMPT);
        if (hasExclude) {
            sb.append("\n5. 以下操作按钮已经提供（如质检/优化/评分/修订/导出），不要建议这些动作本身，只生成其他方面的问句：")
                .append(String.join("、", exclude));
        }
        if (hasStage) {
            sb.append("\n6. 结合【报告阶段】生成问句：问句必须围绕该阶段描述的用户真实关切提问，不要泛泛围绕章节正文内容提问。");
        }
        if (hasHandled) {
            sb.append("\n7. 以下质检问题用户已处理（已修正或已忽略），不要再推荐围绕这些问题或其主题的问句：")
                .append(String.join("、", handled));
        }
        return sb.toString();
    }

    /**
     * conv.get("messages") 防御性取值（类型/空均回落空列表）。 
     *
     * @param conv 会话。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> messagesOf(Map<String, Object> conv) {
        Object m = conv.get("messages");
        if (m instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : list) {
                if (o instanceof Map) {
                    out.add((Map<String, Object>) o);
                }
            }
            return out;
        }
        return List.of();
    }

    /**
     * 有效对话轮次（user/assistant 计数）——与 buildContext 消费口径同源：messagesOf 含
     *  system/tool 等全部角色，闸门若按总条数，1 user + 1 system 也会过闸空调一次 LLM。 
     *
     * @param msgs 消息。
     * @return 返回处理结果。
     */
    static long spokenTurns(List<Map<String, Object>> msgs) {
        long n = 0L;
        for (Map<String, Object> m : msgs) {
            Object role = m.get("role");
            if ("user".equals(role) || "assistant".equals(role)) {
                n++;
            }
        }
        return n;
    }

    static String agentNameOf(Map<String, Object> conv) {
        Object n = conv.get("agent_name");
        return n == null ? "" : String.valueOf(n);
    }

    /**
     * 上下文段 = 智能体名 + [报告阶段] + 最近 {@value #HISTORY_WINDOW} 条对话（role 只取
     * user/assistant），每条 content 截断 {@value #CONTENT_TRUNCATE} 字。
     * 
     * <p>三参版（spec《接下来行合并》v3 §3）：stage 非空（已过白名单）时在【智能体】与
     * 【最近对话】之间插【报告阶段】段——问句相关性的根修（旧版上下文零报告状态，问句只能
     * 泛泛围绕章节内容）。旧两参签名保留并委托本版，既有调用方与直调测试零破坏。
     *
     * @param agentName 智能体名称。
     * @param msgs 消息。
     * @param stage 阶段。
     * @return 返回构建上下文的结果。
     */
    static String buildContext(String agentName, List<Map<String, Object>> msgs, String stage) {
        StringBuilder sb = new StringBuilder();
        if (agentName != null && !agentName.isBlank()) {
            sb.append("【智能体】").append(agentName.trim()).append('\n');
        }
        String guidance = stage == null ? null : STAGE_GUIDANCE.get(stage);
        if (guidance != null) {
            sb.append("【报告阶段】").append(guidance).append('\n');
        }
        sb.append("【最近对话】\n");
        int from = Math.max(0, msgs.size() - HISTORY_WINDOW);
        for (int i = from; i < msgs.size(); i++) {
            Map<String, Object> m = msgs.get(i);
            Object role = m.get("role");
            Object content = m.get("content");
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            sb.append("user".equals(role) ? "用户：" : "助手：")
                .append(truncate(content == null ? "" : String.valueOf(content), CONTENT_TRUNCATE))
                .append('\n');
        }
        sb.append("\n请输出 JSON 字符串数组。");
        return sb.toString();
    }

    /**
     * 旧签名（无报告状态）委托三参版——存量行为逐字节不变。 
     *
     * @param agentName 智能体名称。
     * @param msgs 消息。
     * @return 返回构建上下文的结果。
     */
    static String buildContext(String agentName, List<Map<String, Object>> msgs) {
        return buildContext(agentName, msgs, null);
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /**
     * 解析容错：剥 markdown code fence → 截取首个 [ 到最后一个 ] 的数组段（容错模型前后带说明文字）
     * → JSON 解析 → trim/非空/去重 → 至多 3 条；任何异常返回空列表（WARN 由调用侧统一记）。
     *
     * @param raw 原始。
     * @return 返回解析建议列表的结果。
     */
    static List<String> parseSuggestions(String raw) {
        try {
            if (raw == null || raw.isBlank()) {
                return List.of();
            }
            String s = raw.trim();
            if (s.startsWith("```")) {   // ```json\n[...]\n``` → [...]
                int firstNl = s.indexOf('\n');
                int end = s.lastIndexOf("```");
                if (firstNl >= 0 && end > firstNl) {
                    s = s.substring(firstNl + 1, end);
                }
            }
            int lb = s.indexOf('[');
            int rb = s.lastIndexOf(']');
            if (lb < 0 || rb <= lb) {
                return List.of();
            }
            List<?> arr = MAPPER.readValue(s.substring(lb, rb + 1), List.class);
            LinkedHashSet<String> out = new LinkedHashSet<>();
            for (Object o : arr) {
                if (o == null) {
                    continue;
                }
                String t = String.valueOf(o).trim();
                if (!t.isEmpty()) {
                    out.add(t);
                }
                if (out.size() >= 3) {
                    break;
                }
            }
            return new ArrayList<>(out);
        } catch (JsonProcessingException ex) {
            return List.of();
        }
    }
}
