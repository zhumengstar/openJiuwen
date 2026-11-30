/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Component;

/**
 * Token 用量记录实现（M1 自 lead admin/tokenusage 迁入 gateway config 域并实现扩展后的
 * {@link TokenRecorder}——routeKey/provider 落新列，均 nullable 兼容旧调用方）。
 *
 * @since v1.0.0
 */
@Component
public class TokenUsageRecorderImpl implements TokenRecorder {
    private static final Logger log = LoggerFactory.getLogger(TokenUsageRecorderImpl.class);

    private final TokenUsageRepository repo;

    public TokenUsageRecorderImpl(TokenUsageRepository repo) {
        this.repo = repo;
    }

    @Override
    public void record(TokenUsage usage) {
        try {
            TokenUsageEntity e = baseEntity(usage.sessionId(), usage.agentId(), usage.role(), usage.model(),
                    usage.routeKey());
            e.setProvider(usage.provider());
            e.setPromptTokens(usage.inputTokens());
            e.setCompletionTokens(usage.outputTokens());
            e.setTotalTokens(usage.totalTokens());
            e.setStatus("success");
            repo.save(e);
        } catch (DataAccessException ex) {
            log.warn("TokenRecorder record failed: {}", ex.getMessage());
        }
    }

    @Override
    public void recordFailure(TokenFailure failure) {
        try {
            TokenUsageEntity e = baseEntity(failure.sessionId(), failure.agentId(), failure.role(), failure.model(),
                    failure.routeKey());
            e.setProvider(failure.provider());
            e.setStatus("failed");
            e.setErrorType(failure.errorType());
            e.setErrorMessage(failure.errorMessage());
            repo.save(e);
        } catch (DataAccessException ex) {
            log.warn("TokenRecorder recordFailure failed: {}", ex.getMessage());
        }
    }

    /**
     * 组装成功/失败共用的基础字段。
     *
     * @param sessionId 会话ID。
     * @param agentId 智能体ID。
     * @param role 岗位。
     * @param model 模型。
     * @param routeKey 路由键。
     * @return 已填基础字段的实体。
     */
    private TokenUsageEntity baseEntity(String sessionId, String agentId, String role, String model, String routeKey) {
        TokenUsageEntity e = new TokenUsageEntity();
        e.setSessionId(sessionId);
        e.setAgentId(agentId == null ? "unknown" : agentId);
        e.setRole(role);
        e.setModel(model);
        e.setRouteKey(routeKey);
        return e;
    }
}
