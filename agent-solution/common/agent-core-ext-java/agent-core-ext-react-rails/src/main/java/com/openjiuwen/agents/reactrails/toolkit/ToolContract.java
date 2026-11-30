/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.toolkit;

import java.util.List;
import java.util.Map;

/**
 * 工具治理元数据条目——tool-metadata.yaml 一行的强类型承载（《DA工具交付约定》§2.5）。
 *
 * <p>治理面与本体面分离：本条目只承载治理字段（通道/危险级别/可见性三态/条件启用/
 * 外部依赖/TS 溯源），工具本体契约（description/inputParams）在 ToolCard/spec——
 * metadata 行不重复本体。全部通道的工具都登记（embedded/mcp/openapi/builtin）。</p>
 *
 * @param name 工具名（snake_case，全局唯一，一经发布冻结——§2.2）
 * @param channel 接入通道：builtin / mcp / openapi / embedded（§2.0）
 * @param domain 功能域分组（工具清单分组）
 * @param riskLevel 危险级别建议：allow / ask / deny（供 actrule 编写，宿主评审定稿）
 * @param defaultVisibility 可见性三态：visible / deferred / conditional（§2.5 平移口径）
 * @param conditionalOn 条件启用声明（如 kb 上下文在场）；非 conditional 为空列表
 * @param externalDeps 外部服务依赖（endpoint/凭据引用/超时建议的描述行）
 * @param tsSource TS 实现溯源（文件:行号）
 * @since 0.1.3
 */
public record ToolContract(String name, String channel, String domain, String riskLevel,
        String defaultVisibility, List<String> conditionalOn, List<String> externalDeps, String tsSource) {

    /**
     * 规范化构造：可缺省字段固化，整体不可变。
     *
     * @param name 工具名
     * @param channel 通道
     * @param domain 功能域
     * @param riskLevel 危险级别
     * @param defaultVisibility 可见性
     * @param conditionalOn 条件启用
     * @param externalDeps 外部依赖
     * @param tsSource TS 溯源
     */
    public ToolContract {
        conditionalOn = conditionalOn == null ? List.of() : List.copyOf(conditionalOn);
        externalDeps = externalDeps == null ? List.of() : List.copyOf(externalDeps);
    }

    /**
     * 校验通道枚举合法。
     *
     * @return 通道枚举校验合法
     */
    public boolean validChannel() {
        return "builtin".equals(channel) || "mcp".equals(channel) || "openapi".equals(channel)
                || "embedded".equals(channel);
    }

    /**
     * 校验可见性枚举合法。
     *
     * @return 可见性枚举校验合法
     */
    public boolean validVisibility() {
        return "visible".equals(defaultVisibility) || "deferred".equals(defaultVisibility)
                || "conditional".equals(defaultVisibility);
    }

    /**
     * 校验危险级别枚举合法。
     *
     * @return 危险级别枚举校验合法
     */
    public boolean validRisk() {
        return "allow".equals(riskLevel) || "ask".equals(riskLevel) || "deny".equals(riskLevel);
    }

    /**
     * 获取治理字段原始视图。
     *
     * @return 治理字段的原始视图（日志/对账用）
     */
    public Map<String, Object> governanceView() {
        return Map.of("name", name, "channel", channel, "risk", riskLevel, "visibility", defaultVisibility);
    }
}
