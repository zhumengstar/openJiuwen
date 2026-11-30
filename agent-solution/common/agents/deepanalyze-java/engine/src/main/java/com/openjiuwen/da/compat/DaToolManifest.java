/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import com.openjiuwen.agents.reactrails.toolkit.ToolContract;
import com.openjiuwen.core.foundation.tool.ToolCard;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 工具 manifest 组装——GET /api/agents/tools 的数据源（Remote 缺口定案：
 * 工具注册表快照，不维护第二份手工清单）。
 *
 * <p>数据源：运行时工具注册表（name/description 真值）左联 tool-metadata.yaml
 * 的可见性分量——deferred 取 default-visibility=deferred；readOnly 无数据源，
 * 恒 false（与 TS 本地引擎 deferred 恒 false 同款的对齐缺口，治理面补
 * readOnly 字段后切换）。单个工具元数据缺失/异常不拖垮整体（跳过该分量，
 * manifest 行仍出）。只出 name/description/deferred/readOnly 四字段，不出
 * 凭据、内部地址、白名单路径等实现细节；按 name 排序稳定输出。</p>
 *
 * @since 0.1.4
 */
public final class DaToolManifest {
    private DaToolManifest() {
    }

    /**
     * 组装 manifest 行（排序稳定）。
     *
     * @param tools 运行时工具注册表（name → ToolCard）
     * @param contracts 元数据总表契约（可空——缺表时全部按非 deferred）
     * @return manifest 行列表
     */
    public static List<Map<String, Object>> build(final Map<String, ToolCard> tools,
            final List<ToolContract> contracts) {
        List<Map<String, Object>> rows = new ArrayList<>();
        List<String> names = new ArrayList<>(tools.keySet());
        names.sort(Comparator.naturalOrder());
        for (String name : names) {
            ToolCard card = tools.get(name);
            if (card == null || card.getName() == null || card.getName().isBlank()) {
                continue;
            }
            rows.add(Map.of(
                    "name", card.getName(),
                    "description", card.getDescription() == null ? "" : card.getDescription(),
                    "deferred", isDeferred(name, contracts),
                    "readOnly", false));
        }
        return rows;
    }

    private static boolean isDeferred(final String name, final List<ToolContract> contracts) {
        if (contracts == null) {
            return false;
        }
        for (ToolContract contract : contracts) {
            if (contract != null && name.equals(contract.name())) {
                return "deferred".equals(contract.defaultVisibility());
            }
        }
        return false;
    }
}
