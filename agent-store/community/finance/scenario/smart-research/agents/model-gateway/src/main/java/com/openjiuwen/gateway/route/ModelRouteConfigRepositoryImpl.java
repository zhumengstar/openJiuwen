/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import com.openjiuwen.gateway.persistence.Col;
import com.openjiuwen.gateway.persistence.JdbcDao;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

/**
 * {@link ModelRouteConfigRepository} 的 JdbcTemplate 实现。
 *
 * <p>注意本表<b>只有 {@code updated_at} 没有 {@code created_at}</b>（原实体只标了
 * {@code @UpdateTimestamp}）——DDL 里 {@code updated_at} 必须有 {@code DEFAULT CURRENT_TIMESTAMP}，
 * 否则 INSERT 时留空会撞 NOT NULL。
 *
 * @since v1.0.0
 */
@Repository
public class ModelRouteConfigRepositoryImpl extends JdbcDao<ModelRouteConfigEntity, String>
        implements ModelRouteConfigRepository {
    private static final Col<ModelRouteConfigEntity, String> ROUTE_KEY =
            Col.of("route_key", String.class,
                    ModelRouteConfigEntity::getRouteKey, ModelRouteConfigEntity::setRouteKey);

    private static final List<Col<ModelRouteConfigEntity, ?>> COLS = List.of(
            ROUTE_KEY,
            Col.of("agent_id", String.class,
                    ModelRouteConfigEntity::getAgentId, ModelRouteConfigEntity::setAgentId),
            Col.of("model_config_id", String.class,
                    ModelRouteConfigEntity::getModelConfigId, ModelRouteConfigEntity::setModelConfigId),
            Col.updatedAt("updated_at", LocalDateTime.class,
                    ModelRouteConfigEntity::getUpdatedAt, ModelRouteConfigEntity::setUpdatedAt));

    public ModelRouteConfigRepositoryImpl(JdbcTemplate jdbc) {
        super(jdbc, "model_route_config", COLS, ROUTE_KEY, ModelRouteConfigEntity::new,
                ModelRouteConfigEntity::getRouteKey, ModelRouteConfigEntity::setRouteKey);
    }

    @Override
    public List<ModelRouteConfigEntity> findByRouteKey(String routeKey) {
        return query(selectSql() + " WHERE route_key = ?", Arrays.asList(routeKey));
    }
}
