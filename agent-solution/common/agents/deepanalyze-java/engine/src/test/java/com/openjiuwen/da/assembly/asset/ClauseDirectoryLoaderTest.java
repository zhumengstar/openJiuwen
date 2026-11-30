/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.assembly.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.da.assembly.ClauseContent;
import com.openjiuwen.da.assembly.DaAssetException;
import com.openjiuwen.da.assembly.InjectionTargets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.util.List;

/**
 * ClauseDirectoryLoader 单测：必备元数据缺一即失败、enable-flag 命中、多语言变体。
 *
 * @since 0.1.1
 */
class ClauseDirectoryLoaderTest {
    private static final String TEST_ROOT = "classpath:prompt-assets-test/clauses";
    private static final String TEST_FLAG = "test.flag.enabled";

    private final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();

    @Test
    void loadEnabled_validClause_loadsTextAndMetadata() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("valid-clause"),
                TEST_FLAG);
        // When
        List<ClauseContent> contents = loader.loadEnabled();
        // Then
        assertThat(contents).hasSize(1);
        ClauseContent content = contents.get(0);
        assertThat(content.name()).isEqualTo("valid-clause");
        assertThat(content.text()).contains("Test clause English text.");
        assertThat(content.language()).isEqualTo("en");
        assertThat(content.injectionTarget()).isEqualTo(InjectionTargets.COMPRESSION_OUTPUT_RULES);
        assertThat(content.strength()).isEqualTo("hard");
        assertThat(content.assetVersion()).isEqualTo("1.0.0");
    }

    @Test
    void loadEnabled_missingAssetVersion_throwsDaAssetException() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("missing-version"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("asset-version");
    }

    @Test
    void loadEnabled_enableFlagMismatch_throwsDaAssetException() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("wrong-flag"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("enable-flag mismatch");
    }

    @Test
    void loadEnabled_notApplicableWithoutReason_throwsDaAssetException() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("nap-no-reason"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("not-applicable-reason");
    }

    @Test
    void loadEnabled_compressionAssetNotApplicable_throwsDaAssetException() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("compression-nap"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("must-pin-core-version");
    }

    @Test
    void loadEnabled_compressionAssetMissingEnglish_throws() {
        // Given：压缩面资产缺英文变体（core 模板为英文，英文变体必备）
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("missing-en"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("english-variant-required");
    }

    @Test
    void loadEnabled_zhOnlySystemPromptAsset_loadsWithPreferredZh() {
        // Given：系统面资产仅中文变体（语言规则按注入目标区分，系统面不强制英文）
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("valid-system-zh"),
                TEST_FLAG, "zh");
        // When
        List<ClauseContent> contents = loader.loadEnabled();
        // Then
        assertThat(contents).hasSize(1);
        assertThat(contents.get(0).language()).isEqualTo("zh");
        assertThat(contents.get(0).text()).contains("仅中文变体的系统提示词条款。");
    }

    @Test
    void loadEnabled_zhOnlyAsset_fallsBackToAvailableVariant() {
        // Given：首选 en 但资产仅中文变体（系统面），回落到可用变体而非报错
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("valid-system-zh"),
                TEST_FLAG);
        // When
        List<ClauseContent> contents = loader.loadEnabled();
        // Then
        assertThat(contents.get(0).language()).isEqualTo("zh");
    }

    @Test
    void loadEnabled_clauseDirectoryMissing_throwsDaAssetException() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("no-such-clause"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("metadata file missing");
    }

    @Test
    void loadEnabled_missingPresenceMarkers_throwsDaAssetException() {
        // Given：未声明在场性判定关键词（条款资产必备元数据）
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("missing-markers"),
                TEST_FLAG);
        // When / Then
        assertThatThrownBy(loader::loadEnabled).isInstanceOf(DaAssetException.class)
                .hasMessageContaining("presence-markers");
    }

    @Test
    void loadEnabled_realAntiHallucinationBasicAsset_passesValidation() {
        // Given：真实迁移资产（DA anti-hallucination.ts basic 级）
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, "classpath:prompt-assets/clauses",
                List.of("anti-hallucination-basic"), "deepanalyze.prompt-assembly.system-prompt.enabled", "zh");
        // When
        List<ClauseContent> contents = loader.loadEnabled();
        // Then
        assertThat(contents).hasSize(1);
        assertThat(contents.get(0).text()).contains("零幻觉底线");
        assertThat(contents.get(0).strength()).isEqualTo("hard");
    }

    @Test
    void loadEnabled_preferredLanguageZh_picksChineseVariant() {
        // Given
        ClauseDirectoryLoader loader = new ClauseDirectoryLoader(resolver, TEST_ROOT, List.of("valid-clause"),
                TEST_FLAG, "zh");
        // When
        List<ClauseContent> contents = loader.loadEnabled();
        // Then
        assertThat(contents.get(0).language()).isEqualTo("zh");
        assertThat(contents.get(0).text()).contains("测试条款中文文本。");
    }
}
