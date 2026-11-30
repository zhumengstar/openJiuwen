/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.routing.recognition;

import com.moaagent.agent.discovery.CandidateCard;
import com.moaagent.agent.discovery.CandidatePack;
import com.openjiuwen.core.session.AgentSessionApi;

import java.util.Objects;

/**
 * 提供本轮请求、会话和候选目录，供意图候选解析器使用。
 *
 * @since 0.1.0
 */
public record CandidateResolutionContext(String query, AgentSessionApi session, CandidatePack catalog) {
    public CandidateResolutionContext {
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(catalog, "catalog");
    }

    /**
     * 从部署目录查找指定候选，缺失时拒绝解析。
     *
     * @param id 执行实例或能力的稳定标识
     * @return 从部署目录查找指定候选，缺失时拒绝解析
     */
    public CandidateCard requireCandidate(String id) {
        return catalog.cards().stream().filter(candidate -> candidate.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("候选目录中不存在: " + id));
    }
}
