/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.lead.admin.model;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

/**
 * model_config 表启动迁移：
 * <ol>
 *   <li>params 列兜底：information_schema 检测缺失则 ALTER TABLE ADD COLUMN params TEXT
 *       （存量库零手工 SQL——schema.sql 只覆盖新库）；</li>
 *   <li>provider 统一为协议层（批2 语义收敛）：接口格式 = 标准协议（openai=OpenAI 兼容 /
 *       anthropic=Anthropic 原生），方言（glm/deepseek/qwen/doubao/generic 扩展集）不再存列——
 *       运行时经 ApiFormatRegistry.forModelConfig(provider=openai, apiBase, model) 按 apiBase
 *       域名为主、模型名为辅推导（与 ApiFormatDetector 同源，ApiFormatSpecTest 锁定），幂等。</li>
 * </ol>
 *
 * @since v1.0.0
 */
@Component
public class ModelConfigSchemaMigrator {
    private static final Logger log = LoggerFactory.getLogger(ModelConfigSchemaMigrator.class);

    private final JdbcTemplate jdbc;

    public ModelConfigSchemaMigrator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @PostConstruct
    void migrateAndBackfill() {
        ensureParamsColumn();
        unifyProviderToProtocol();
    }

    /**
     * params 列兜底：information_schema 检测 → 缺失则 ALTER。 
     */
    private void ensureParamsColumn() {
        try {
            Integer cnt = jdbc.queryForObject(
                "SELECT COUNT(*) FROM information_schema.COLUMNS "
                + "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'model_config' AND COLUMN_NAME = 'params'",
                Integer.class);
            if (cnt == null || cnt == 0) {
                jdbc.execute("ALTER TABLE model_config ADD COLUMN params TEXT");
                log.info("ModelConfigSchemaMigrator: model_config.params column added");
            }
        } catch (DataAccessException e) {
            log.warn("ModelConfigSchemaMigrator: params column detect/add failed (does not block startup): {}",
                e.getMessage());
        }
    }

    /**
     * provider 统一为协议层值（批2 语义收敛，幂等）：接口格式 = 标准协议（openai=OpenAI 兼容 /
     * anthropic=Anthropic 原生），方言扩展集（glm/deepseek/qwen/doubao/generic）不再存列——
     * 运行时经 ApiFormatRegistry.forModelConfig(provider=openai, apiBase, model) 按 apiBase
     * 域名为主、模型名为辅推导（ApiFormatSpecTest 的 derivation 用例锁定）。
     * dialect 旧值（批1 回填的 glm 等）→ openai；openai/anthropic 不动；未知值也归一为 openai
     * （运行时探测兜底 generic）。
     */
    private void unifyProviderToProtocol() {
        try {
            int n = jdbc.update(
                "UPDATE model_config SET provider = 'openai' WHERE provider IS NOT NULL "
                + "AND provider <> 'openai' AND provider <> 'anthropic'");
            if (n > 0) {
                log.info("ModelConfigSchemaMigrator: provider unified to protocol layer openai ({} rows, dialect "
                        + "derived at runtime from apiBase+model name)", n);
            }
        } catch (DataAccessException e) {
            log.warn("ModelConfigSchemaMigrator: provider unify failed (does not block startup): {}", e.getMessage());
        }
    }
}