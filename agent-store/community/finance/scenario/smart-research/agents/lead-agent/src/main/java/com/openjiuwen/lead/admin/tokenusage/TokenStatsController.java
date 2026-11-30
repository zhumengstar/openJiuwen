/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.tokenusage;

import com.openjiuwen.gateway.config.TokenUsageRepository;
import com.openjiuwen.lead.orchestrator.RegistryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Token 用量统计接口 — 对接管理后台概览页(/admin/token-stats)。
 * <p>聚合 token_usage 表,返回 {totalTokens, byModel, byAgent, byBusinessAgent, byDate}。
 * <p>range 参数:7d(默认)/30d/all。按 created_at 过滤。
 * 
 * <p><b>byAgent 与 byBusinessAgent 的区别</b>：{@code byAgent} 是**原始账本**（含执行角色前缀
 * {@code writer-}/{@code collector-}/{@code deepagent-}，以及 {@code lead-intent} 意图识别、
 * {@code collector-__common__} 公共取材这类内部记账桶），供排查用；{@code byBusinessAgent} 是
 * **智能体维度**的可渲染视图（剥角色前缀、只留已注册智能体、带 displayName），是**榜单类展示
 * 应当消费的那个**。口径由 {@link BusinessAgentLedger} 权威定义——本平台纯 jar 交付、前端客户
 * 自研，这套内部约定不能推给客户实现。
 *
 * @since v1.0.0
 */
@RestController
public class TokenStatsController {
    private static final Logger log = LoggerFactory.getLogger(TokenStatsController.class);

    private final TokenUsageRepository repo;

    /** 业务智能体判定源：注册表全量（启动时 loadFromDb 不过滤 status ⇒ 含离线，历史 token 不丢）。 */
    private final RegistryService registry;

    public TokenStatsController(TokenUsageRepository repo, RegistryService registry) {
        this.repo = repo;
        this.registry = registry;
    }

    /**
     * 统计。
     *
     * @param range 范围。
     * @return 返回统计的结果。
     */
    @GetMapping("/admin/token-stats")
    public Map<String, Object> stats(@RequestParam(defaultValue = "7d") String range) {
        LocalDateTime since = computeSince(range);
        Map<String, Object> result = new LinkedHashMap<>();

        long total = repo.sumTotal(since);
        result.put("totalTokens", total);

        // byModel
        List<Map<String, Object>> byModel = new ArrayList<>();
        for (TokenUsageRepository.ModelAgg agg : repo.aggregateByModel(since)) {
            byModel.add(Map.of("model", agg.getModel() == null ? "unknown" : agg.getModel(),
                    "tokens", agg.getTokens() == null ? 0 : agg.getTokens()));
        }
        result.put("byModel", byModel);

        // 账本按 agent_id 聚合一次，byAgent / byBusinessAgent 两个视图共用（省一次全表聚合）
        List<TokenUsageRepository.AgentHealthAgg> rawByAgent = repo.aggregateHealthByAgent(since);

        // byAgent（原始账本，带调用数/成功/失败/token，供排查与兼容既有消费方）
        List<Map<String, Object>> byAgent = new ArrayList<>();
        for (TokenUsageRepository.AgentHealthAgg agg : rawByAgent) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", agg.getAgentId() == null ? "unknown" : agg.getAgentId());
            m.put("tokens", agg.getTokens() == null ? 0 : agg.getTokens());
            m.put("totalCalls", agg.getTotalCalls() == null ? 0 : agg.getTotalCalls());
            m.put("successCalls", agg.getSuccessCalls() == null ? 0 : agg.getSuccessCalls());
            m.put("failedCalls", agg.getFailedCalls() == null ? 0 : agg.getFailedCalls());
            byAgent.add(m);
        }
        result.put("byAgent", byAgent);

        // byBusinessAgent（智能体维度：剥角色前缀 + 只留已注册 + displayName；榜单类展示消费这个）
        Map<String, String> displayNames = registryDisplayNames();
        List<Map<String, Object>> byBusinessAgent = new ArrayList<>();
        for (BusinessAgentLedger.Row r : BusinessAgentLedger.rows(rawByAgent, displayNames.keySet())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("agentId", r.agentId());
            m.put("displayName", displayNames.getOrDefault(r.agentId(), r.agentId()));
            m.put("tokens", r.tokens());
            m.put("totalCalls", r.totalCalls());
            m.put("successCalls", r.successCalls());
            m.put("failedCalls", r.failedCalls());
            byBusinessAgent.add(m);
        }
        result.put("byBusinessAgent", byBusinessAgent);

        // byDate
        List<Map<String, Object>> byDate = new ArrayList<>();
        for (TokenUsageRepository.DateAgg agg : repo.aggregateByDate(since)) {
            byDate.add(Map.of("date", agg.getDate() == null ? "" : agg.getDate().toString(),
                    "tokens", agg.getTokens() == null ? 0 : agg.getTokens()));
        }
        result.put("byDate", byDate);

        log.debug("token-stats: range={} total={} models={} agents={} businessAgents={} dates={}",
                range, total, byModel.size(), byAgent.size(), byBusinessAgent.size(), byDate.size());
        return result;
    }

    /**
     * 注册表 → {agentId: displayName}（同一 agentId 多副本时取首个；displayName 空则回退 agentId）。
     * <p>keySet 即「已注册智能体」集合，供 {@link BusinessAgentLedger} 判定业务智能体。
     *
     * @return 返回注册表显示名称列表的结果。
     */
    private Map<String, String> registryDisplayNames() {
        Map<String, String> names = new LinkedHashMap<>();
        for (RegistryService.AgentEntry e : registry.listAll()) {
            if (e == null || e.getAgentId() == null || e.getAgentId().isBlank()) {
                continue;
            }
            String dn = (e.getDisplayName() == null || e.getDisplayName().isBlank())
                    ? e.getAgentId() : e.getDisplayName();
            names.putIfAbsent(e.getAgentId(), dn);
        }
        return names;
    }

    /**
     * range → since 时间。today/7d/30d/all。 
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
            case "today" -> LocalDateTime.now().toLocalDate().atStartOfDay();  // 今天 0 点
            case "30d" -> LocalDateTime.now().minusDays(30);
            case "all" -> LocalDateTime.of(1970, 1, 1, 0, 0);
            default -> LocalDateTime.now().minusDays(7);  // 7d 默认
        };
    }
}
