/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.route;

import java.time.LocalDateTime;

/**
 * 模型路由配置（MR-1 统一模型配置；M1 自 lead admin/model 迁入 gateway route 域 + v2 子智能体维度）。
 * 
 * <p>route_key 两行起步（与 ModelRouter 路由键映射，RouteService 负责归并）：
 * <ul>
 *   <li>{@code conversation} — DeepAgent 对话层（意图/对话/播报轮）</li>
 *   <li>{@code writer} — 写作链（检索/写作/质检/重写）</li>
 * </ul>
 * 将来按章节阶段细分（7 阶段路由）加行即可，零 schema 变更。
 * 
 * <p><b>v2 agent_id 维度（M1）</b>：NULL/'' = 该用途全局默认（!260 存量行与种子行）；具体 agentId =
 * 该子智能体专属绑定（RouteService 精确行优先匹配）。注意：物理表主键在本版仍为 route_key
 * （ddl-auto update 不会改主键），agent 专属行的写入须待主键迁移 (route_key, agent_id) 后开放，
 * M1 仅交付列 + 解析匹配逻辑。
 * 
 * <p>改绑定即生效：RouteService 每次解析现查本表，管理面保存后下一次对话/写作直接用新模型，
 * 无需重启 lead / 重新发布 agent。
 *
 * @since v1.0.0
 */
public class ModelRouteConfigEntity {
    private String routeKey;

    /** 子智能体维度（v2）：NULL/'' = 该用途全局默认；具体 agentId = 专属绑定。 */
    private String agentId;

    /** 绑定的 model_config.id（该行须 status=active，RouteService 校验） */
    private String modelConfigId;

    private LocalDateTime updatedAt;

    public ModelRouteConfigEntity() { }

    public ModelRouteConfigEntity(String routeKey, String modelConfigId) {
        this(routeKey, null, modelConfigId);
    }

    public ModelRouteConfigEntity(String routeKey, String agentId, String modelConfigId) {
        this.routeKey = routeKey;
        this.agentId = agentId;
        this.modelConfigId = modelConfigId;
    }

    public String getRouteKey() {
        return routeKey;
    }
    public void setRouteKey(String routeKey) {
        this.routeKey = routeKey;
    }
    public String getAgentId() {
        return agentId;
    }
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }
    public String getModelConfigId() {
        return modelConfigId;
    }
    public void setModelConfigId(String modelConfigId) {
        this.modelConfigId = modelConfigId;
    }
    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
