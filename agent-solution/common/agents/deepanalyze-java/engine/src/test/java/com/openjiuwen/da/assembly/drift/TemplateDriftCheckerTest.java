/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.drift;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.da.assembly.asset.ControlledTemplateStore;
import com.openjiuwen.da.assembly.asset.ResourceText;

import org.junit.jupiter.api.Test;

/**
 * TemplateDriftChecker 单测：漂移正/反例与报告字段（真实 core 构件常量 + 真实受控副本）。
 *
 * @since 0.1.1
 */
class TemplateDriftCheckerTest {
    private static final String COPY_LOCATION =
            "classpath:prompt-assets/templates/compression/default-compression-prompt.en.txt";
    private static final String META_LOCATION =
            "classpath:prompt-assets/templates/compression/template.meta.yaml";

    @Test
    void check_originalControlledCopy_reportsCoreUpgradeDrift() {
        // Given：真实受控副本与钉死基线版本
        String copy = ResourceText.read(COPY_LOCATION);
        String pinned = new ControlledTemplateStore(copy, ResourceText.read(META_LOCATION)).pinnedCoreVersion();
        TemplateDriftChecker checker = new TemplateDriftChecker(copy, pinned);
        // When
        DriftReport report = checker.check();
        // Then
        assertThat(report.isDrifted()).isTrue();
        assertThat(report.pinnedCoreVersion()).isEqualTo("0.1.15");
        assertThat(report.consumedCoreVersion()).isNotBlank();
        assertThat(report.diffSummary()).contains("pinnedCoreVersion=0.1.15");
        assertThat(report.diffLines()).isNotEmpty();
    }

    @Test
    void check_tamperedCopy_reportsDriftWithVersionsAndDiff() {
        // Given：人为制造漂移（副本尾部追加一行）
        String copy = ResourceText.read(COPY_LOCATION) + "tampered line\n";
        TemplateDriftChecker checker = new TemplateDriftChecker(copy, "0.1.15");
        // When
        DriftReport report = checker.check();
        // Then
        assertThat(report.isDrifted()).isTrue();
        assertThat(report.pinnedCoreVersion()).isEqualTo("0.1.15");
        assertThat(report.consumedCoreVersion()).isNotBlank();
        assertThat(report.diffSummary()).contains("pinnedCoreVersion=0.1.15");
        assertThat(report.diffLines()).isNotEmpty();
    }

    @Test
    void readCoreDefaultPrompt_invoked_returnsNonBlankTemplate() {
        // Given / When
        String prompt = TemplateDriftChecker.readCoreDefaultPrompt();
        // 新版 core 默认模板仍需提供目标 token 占位符。
        assertThat(prompt).isNotBlank();
        assertThat(prompt).contains("{compression_target_tokens}");
    }
}
