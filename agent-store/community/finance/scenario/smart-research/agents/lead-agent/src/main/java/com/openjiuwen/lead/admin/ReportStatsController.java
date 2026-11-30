/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.lead.conversation.ConversationEntity;
import com.openjiuwen.lead.conversation.ConversationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * 报告统计接口 — 对接管理后台概览页（/admin/report-stats）。
 * 
 * <p>修复概览页两个指标口径错误（详见 fix/overview-report-stats）：
 * <ul>
 *   <li>「报告生成数」从 token_usage.success（LLM 调用成功次数，被严重夸大且含意图识别）
 *       改为 conversation 表报告会话数（deleted=false 且 agentType 非空，agentType 空=闲聊）。</li>
 *   <li>「平均响应延迟」（lead→子智能体 A2A 往返 EMA，与 tip 描述全链路不符）改为
 *       「报告平均生成时间」：报告会话首条 user 消息 → 首条长正文 assistant 消息的耗时平均。</li>
 * </ul>
 * 
 * <p>报告耗时口径：单份报告生成时间 = 会话内首条 user 消息 ts → 首条长正文（>200 字）assistant 消息 ts。
 * 用首条 assistant 报告而非末条，避免用户后续追问/改写把耗时拉成跨天（实测末条口径 avg 55min、max 2 天不可用）。
 * 仅统计能配对出有效耗时（assistant.ts > user.ts）的会话，无 assistant 报告或 ts 缺失的不计入耗时但计入报告数。
 * 
 * <p>messages 存 LONGTEXT JSON 数组（ConversationService.appendMessage 写入），
 * 结构 [{role,content,agent,ts}]，ts 为 System.currentTimeMillis() 毫秒。无法纯 JPQL 解析 JSON，故在 Java 层算。
 *
 * @since v1.0.0
 */
@RestController
public class ReportStatsController {
    private static final Logger log = LoggerFactory.getLogger(ReportStatsController.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 视为「报告正文」的最小内容长度（区分报告 vs 简短确认/进度碎片）。 */
    private static final int REPORT_MIN_LEN = 200;

    private final ConversationRepository repo;

    public ReportStatsController(ConversationRepository repo) {
        this.repo = repo;
    }

    /**
     * 统计。
     *
     * @param range 范围。
     * @return 返回统计的结果。
     */
    @GetMapping("/admin/report-stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "7d") String range) {
        LocalDateTime since = computeSince(range);
        List<ConversationEntity> convs = repo.findReportConversations(since);

        List<Double> durationsMin = new ArrayList<>();
        // byAgent：各智能体报告数 + 平均耗时
        Map<String, long[]> byAgentAccum = new LinkedHashMap<>(); // agentType -> [count, durSumMs]

        for (ConversationEntity c : convs) {
            long durMs = parseReportDurationMs(c.getMessages());
            byAgentAccum.computeIfAbsent(c.getAgentType(), k -> new long[2])[0]++; // count
            if (durMs > 0) {
                // G.TYP.04：毫秒→分钟除法改走 BigDecimal（DECIMAL128 为 34 位有效数字，远超 double 的
                // 17 位，doubleValue() 结果与原 durMs / 60000.0 逐位一致，JSON 输出不变）
                durationsMin.add(BigDecimal.valueOf(durMs)
                        .divide(BigDecimal.valueOf(60000), MathContext.DECIMAL128).doubleValue());
                byAgentAccum.computeIfAbsent(c.getAgentType(), k -> new long[2])[1] += durMs; // durSumMs
            }
        }

        // byAgent 列表（报告数倒序，供柱状图）
        List<Map<String, Object>> byAgent = new ArrayList<>();
        for (Map.Entry<String, long[]> e : byAgentAccum.entrySet()) {
            long[] v = e.getValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentType", e.getKey());
            m.put("reportCount", v[0]);
            m.put("avgDurationMin", v[0] == 0 ? 0 : Math.round((v[1] / 60000.0 / v[0]) * 10) / 10.0); // 保留 1 位
            byAgent.add(m);
        }
        byAgent.sort((a, b) -> Long.compare((long) b.get("reportCount"), (long) a.get("reportCount")));

        long reportCount = convs.size();
        double avgDurationMin = durationsMin.isEmpty() ? 0
                : durationsMin.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reportCount", reportCount);
        // G.TYP.04：avgDurationMin 恒非负（元素仅在 durMs>0 时加入，空列表取 0），非负域上
        // HALF_UP 与 Math.round(x*10)/10.0 的 floor(x+0.5) 语义一致，JSON 输出不变
        result.put("avgDurationMin",
                BigDecimal.valueOf(avgDurationMin).setScale(1, RoundingMode.HALF_UP).doubleValue()); // 保留 1 位
        result.put("sampleCount", durationsMin.size()); // 有效配对样本数（供 tip 说明可信度）
        result.put("byAgent", byAgent);
        log.debug("report-stats: range={} reports={} avgMin={} samples={}", range, reportCount, avgDurationMin,
                durationsMin.size());
        return result;
    }

    /**
     * 解析会话 messages JSON，算「首条 user 消息 → 首条长正文 assistant 消息」的耗时（毫秒）。
     * 无有效配对返回 0（不计入耗时统计）。
     *
     * @param messagesJson 消息JSON。
     * @return 返回处理结果。
     */
    @SuppressWarnings("unchecked")
    private long parseReportDurationMs(String messagesJson) {
        if (messagesJson == null || messagesJson.isBlank()) {
            return 0;
        }
        List<Map<String, Object>> msgs;
        try {
            msgs = MAPPER.readValue(messagesJson, new TypeReference<List<Map<String, Object>>>() {});
        } catch (JsonProcessingException e) {
            return 0;
        }
        if (msgs.size() < 2) {
            return 0;
        }

        Long firstUserTs = null;
        Long firstReportTs = null;
        for (Map<String, Object> m : msgs) {
            String role = m.get("role") == null ? null : m.get("role").toString();
            Object tsObj = m.get("ts");
            OptionalLong tsOpt = toLong(tsObj);
            if (tsOpt.isEmpty()) {
                continue;
            }
            long ts = tsOpt.getAsLong();
            if ("user".equals(role) && firstUserTs == null) {
                firstUserTs = ts;
            }
            if ("assistant".equals(role) && firstReportTs == null) {
                String content = m.get("content") == null ? "" : m.get("content").toString();
                if (content.length() > REPORT_MIN_LEN) {
                    firstReportTs = ts;
                }
            }
            if (firstUserTs != null && firstReportTs != null) {
                break;
            }
        }
        if (firstUserTs == null || firstReportTs == null || firstReportTs <= firstUserTs) {
            return 0;
        }
        return firstReportTs - firstUserTs;
    }

    private OptionalLong toLong(Object o) {
        if (o == null) {
            return OptionalLong.empty();
        }
        if (o instanceof Number) {
            return OptionalLong.of(((Number) o).longValue());
        }
        try {
            return OptionalLong.of(Long.parseLong(o.toString()));
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
    }

    /**
     * range → since 时间（与 TokenStatsController.computeSince 一致）。 
     *
     * @param range 范围。
     * @return 返回计算起始的结果。
     */
    private LocalDateTime computeSince(String range) {
        String effectiveRange = range;
        if (effectiveRange == null) {
            effectiveRange = "7d";
        }
        return switch (effectiveRange) {
            case "today" -> LocalDateTime.now().toLocalDate().atStartOfDay();
            case "30d" -> LocalDateTime.now().minusDays(30);
            case "all" -> LocalDateTime.of(1970, 1, 1, 0, 0);
            default -> LocalDateTime.now().minusDays(7);
        };
    }
}
