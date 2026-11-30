/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.orchestration;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 模板资产门（雏形）——templates/ 目录下全部图纸资产装载即合法。
 *
 * <p>P1-2 团队模板库的验收口径先落地为最小形态：任何新增模板必须过装载校验
 * （fail-fast），坏模板合不进来。正式模板库（9 套 + 按库生成）落 deepanalyze-java
 * 装配侧时，本测试形态即迁移为资产门。</p>
 */
class TeamTemplateAssetsTest {
    private static final String[] TEMPLATES = {"research-pipeline.yaml", "zero-hallucination-trio.yaml",
        "multi-lens-review.yaml"};

    @Test
    void allShippedTemplatesLoad() throws IOException {
        List<String> loaded = new ArrayList<>();
        for (String name : TEMPLATES) {
            try (InputStream in = getClass().getResourceAsStream("/templates/" + name)) {
                assertThat(in).as("template asset missing: " + name).isNotNull();
                BlueprintSpec spec = BlueprintLoader.load(
                        new String(in.readAllBytes(), StandardCharsets.UTF_8));
                assertThat(spec.id()).as(name + " id").isNotBlank();
                assertThat(spec.members()).as(name + " members").isNotEmpty();
                loaded.add(spec.id());
            }
        }
        assertThat(loaded).containsExactly("research-pipeline", "zero-hallucination-trio", "multi-lens-review");
    }
}
