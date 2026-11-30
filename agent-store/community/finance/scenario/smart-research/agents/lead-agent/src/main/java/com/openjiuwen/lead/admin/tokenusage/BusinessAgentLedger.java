/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.tokenusage;

import com.openjiuwen.gateway.config.TokenUsageRepository;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 账本（token_usage）→ **业务智能体**维度的归集（后端权威实现）。
 *
 * <p><b>为什么必须在接口侧做</b>：本平台按**纯 jar** 交付，前端由客户自研。若把「哪些
 * agent_id 算业务智能体、执行角色前缀怎么剥」留给前端，等于要求每个客户把我们的内部记账
 * 约定重实现一遍，而且各实现必然漂移。所以口径收敛到这里，接口直接给出可渲染的智能体维度
 * 视图（{@code /admin/token-stats} 的 {@code byBusinessAgent}）。
 *
 * <p><b>哪些行必须滤掉</b>（都是**真实 LLM 调用**，该记账、token 也照常计入「Token 总消耗」，
 * 但**不是业务智能体**，不该出现在「业务智能体 Token 消耗 Top5」这类榜单上）：
 * <ul>
 *   <li>{@code lead-intent} —— lead 自己的**意图识别**调用（{@code LlmClient} 有意单独记账，
 *       {@code route_key='intent'}）；</li>
 *   <li>{@code collector-__common__} —— **公共取材**：{@code CollectorAgent} 在父 report agent id
 *       缺失时回退 {@code "collector-" + chapterId}，而 {@code __common__} 是共享层键。</li>
 * </ul>
 *
 * <p><b>角色前缀</b>：与前端 {@code dryrun/admin/src/utils/agentLedger.ts}、以及 finance 侧的
 * {@code AgentRoles} **三处必须一致**（改一处要同步其余）。本仓内产生前缀的只有
 * {@code CollectorAgent} 的回退分支，但 finance 写的行会进同一个库，故三条前缀一并处理。
 *
 * <p><b>为什么按「已注册智能体」判定</b>：数据源是 {@code RegistryService.listAll()}，它启动时
 * 从注册表**全量装载（不过滤 status）**⇒ 离线的业务智能体仍算数，其历史 token 不会凭空消失。
 *
 * @since v1.0.0
 */
public final class BusinessAgentLedger {
    /** 执行角色前缀（与 AgentRoles / 前端 agentLedger.ts 同步）。 */
    public static final List<String> ROLE_PREFIXES = List.of("deepagent-", "writer-", "collector-");

    private BusinessAgentLedger() {
    }

    /**
     * 账本 {@code agent_id} → 业务智能体 id。
     * <p>带角色前缀且**父 id 已注册** → 剥前缀；否则（无前缀 / 父 id 未注册 / 空）原样返回
     * —— 免得剥出一个更看不懂的半截 id。
     *
     * @param agentId 账本里的 agent_id（可空）。
     * @param knownAgentIds 已注册的业务智能体 id 集合，用于判断父 id 是否已注册。
     * @return 归一后的业务智能体 id；入参为空时返回 {@link Optional#empty()}。
     */
    public static Optional<String> toBusinessAgentId(String agentId, Set<String> knownAgentIds) {
        if (agentId == null) {
            return Optional.empty();
        }
        for (String prefix : ROLE_PREFIXES) {
            if (agentId.startsWith(prefix)) {
                String parent = agentId.substring(prefix.length());
                if (!parent.isEmpty() && knownAgentIds.contains(parent)) {
                    return Optional.of(parent);
                }
            }
        }
        return Optional.of(agentId);
    }

    /** 业务智能体维度的一行。 */
    public record Row(String agentId, long tokens, long totalCalls, long successCalls, long failedCalls) {
    }

    /**
     * 归集（同一智能体的多个执行角色相加）+ **只保留已注册智能体**，按 tokens 降序。
     * <p>未注册的行（内部记账桶、历史脏行）直接丢弃——榜单只展示智能体层面的消耗。
     *
     * @param raw 账本按 agent_id 聚合的原始行（可空）。
     * @param knownAgentIds 已注册的业务智能体 id 集合，未注册的行会被丢弃。
     * @return 业务智能体维度的行，按 tokens 降序；无有效行时返回空列表。
     */
    public static List<Row> rows(List<TokenUsageRepository.AgentHealthAgg> raw, Set<String> knownAgentIds) {
        Map<String, long[]> acc = new LinkedHashMap<>();
        if (raw != null) {
            for (TokenUsageRepository.AgentHealthAgg a : raw) {
                Optional<String> id = toBusinessAgentId(a.getAgentId(), knownAgentIds);
                if (id.isEmpty() || !knownAgentIds.contains(id.get())) {
                    continue;
                }
                long[] v = acc.computeIfAbsent(id.get(), k -> new long[4]);
                v[0] += nz(a.getTokens());
                v[1] += nz(a.getTotalCalls());
                v[2] += nz(a.getSuccessCalls());
                v[3] += nz(a.getFailedCalls());
            }
        }
        List<Row> rows = new ArrayList<>();
        for (Map.Entry<String, long[]> e : acc.entrySet()) {
            long[] v = e.getValue();
            rows.add(new Row(e.getKey(), v[0], v[1], v[2], v[3]));
        }
        rows.sort((x, y) -> Long.compare(y.tokens(), x.tokens()));
        return rows;
    }

    private static long nz(Long v) {
        return v == null ? 0L : v;
    }
}
