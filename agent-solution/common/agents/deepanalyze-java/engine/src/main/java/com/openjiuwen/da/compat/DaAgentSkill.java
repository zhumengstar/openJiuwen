/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import java.util.List;

/**
 * DA 技能记录（共享 PG agent_skills 表读面投影，与 DA 侧 schema 等价、各自维护）。
 *
 * @param id 技能 id
 * @param name 名称（表内 UNIQUE）
 * @param description 描述
 * @param prompt 系统提示词模板
 * @param tools 工具清单
 * @param modelRole 模型角色（main 等）
 * @param isActive 是否启用
 * @param packageDir 技能包目录相对路径（040 迁移，纯 prompt 技能为 null）
 * @param packageFileCount 技能包内文件数（043 迁移，未持久化为 null）
 * @since 0.1.1
 */
public record DaAgentSkill(String id, String name, String description, String prompt, List<String> tools,
        String modelRole, boolean isActive, String packageDir, Integer packageFileCount) {
}
