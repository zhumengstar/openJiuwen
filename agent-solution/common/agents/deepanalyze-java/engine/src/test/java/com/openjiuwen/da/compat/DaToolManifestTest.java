/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.toolkit.ToolContract;
import com.openjiuwen.core.foundation.tool.ToolCard;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * DaToolManifest 单测：deferred 左联映射、排序稳定、缺表降级、空名跳过。
 *
 * @since 0.1.4
 */
class DaToolManifestTest {
    @Test
    void build_deferredContract_marksRowDeferred() {
        // Given：注册表两工具 + 元数据总表把 ask_user 标 deferred
        Map<String, ToolCard> tools = Map.of(
                "ask_user", card("ask_user", "问用户"),
                "file_read", card("file_read", "读文件"));
        List<ToolContract> contracts = List.of(
                new ToolContract("ask_user", "builtin", "交互", "allow", "deferred", null, null, "x.ts:1"));
        // When
        List<Map<String, Object>> rows = DaToolManifest.build(tools, contracts);
        // Then：按名排序；deferred 只落在被标记行；readOnly 恒 false
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0)).containsEntry("name", "ask_user")
                .containsEntry("deferred", true).containsEntry("readOnly", false)
                .containsEntry("description", "问用户");
        assertThat(rows.get(1)).containsEntry("name", "file_read")
                .containsEntry("deferred", false);
    }

    @Test
    void build_nullContracts_allRowsNonDeferred() {
        // Given：缺元数据总表
        Map<String, ToolCard> tools = Map.of("file_read", card("file_read", "读文件"));
        // When / Then：降级为非 deferred，行仍出
        assertThat(DaToolManifest.build(tools, null)).singleElement()
                .satisfies(row -> assertThat(row)
                        .containsEntry("deferred", false).containsEntry("readOnly", false));
    }

    @Test
    void build_blankOrMissingName_skipped() {
        // Given：一张空名卡
        Map<String, ToolCard> tools = Map.of("broken", card("", "缺名"));
        // When / Then：跳过不拖垮整体
        assertThat(DaToolManifest.build(tools, List.of())).isEmpty();
    }

    @Test
    void build_nullDescription_emitsEmptyString() {
        // Given：描述缺失
        Map<String, ToolCard> tools = Map.of("file_read", card("file_read", null));
        // When / Then：描述固化空串不出 null
        assertThat(DaToolManifest.build(tools, List.of())).singleElement()
                .satisfies(row -> assertThat(row).containsEntry("description", ""));
    }

    private static ToolCard card(final String name, final String description) {
        return ToolCard.builder().id(name).name(name).description(description).build();
    }
}
