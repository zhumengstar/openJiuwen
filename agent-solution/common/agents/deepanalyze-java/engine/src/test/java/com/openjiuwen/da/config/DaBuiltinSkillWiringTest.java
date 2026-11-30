/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.openjiuwen.da.ownstore.DaAgentSkillStore;
import com.openjiuwen.da.skill.DaBuiltinSkillInstaller;
import com.openjiuwen.da.skill.DaSkillMaterializer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * 内置技能随 Agent 启动安装的接线测试。
 *
 * @since 0.1.4
 */
class DaBuiltinSkillWiringTest {
    @TempDir
    Path tempDir;

    @Test
    void prepare_installsAfterMaterializerProvider() {
        DaProperties properties = new DaProperties();
        properties.getSkills().setLocalFallbackDir(tempDir.resolve("skills").toString());
        ObjectProvider<DaSkillMaterializer> provider = mock(ObjectProvider.class);
        ObjectProvider<DaAgentSkillStore> stores = mock(ObjectProvider.class);

        DaBuiltinSkillInstaller.InstallReport report =
                DaEngineConfiguration.prepareBuiltinSkills(properties, provider, stores);

        assertThat(report.installed()).isEqualTo(22);
        assertThat(Files.isRegularFile(tempDir.resolve("skills/deep-research/SKILL.md"))).isTrue();
        verify(provider).ifAvailable(any());
    }

    @Test
    void prepare_targetRootIsFile_degradesWithoutStartupFailure() throws IOException {
        DaProperties properties = new DaProperties();
        Path root = tempDir.resolve("skills");
        properties.getSkills().setLocalFallbackDir(root.toString());
        Files.writeString(root, "occupied");
        ObjectProvider<DaSkillMaterializer> materializers = mock(ObjectProvider.class);
        ObjectProvider<DaAgentSkillStore> stores = mock(ObjectProvider.class);

        assertThatCode(() -> DaEngineConfiguration.prepareBuiltinSkills(properties, materializers, stores))
                .doesNotThrowAnyException();
        DaBuiltinSkillInstaller.InstallReport report =
                DaEngineConfiguration.prepareBuiltinSkills(properties, materializers, stores);

        assertThat(report.installed()).isZero();
        assertThat(report.updated()).isZero();
        assertThat(report.skipped()).isZero();
        assertThat(root).hasContent("occupied");
    }

    @Test
    void prepare_databaseRowPresent_doesNotRestoreDisabledSkill() {
        DaProperties properties = new DaProperties();
        Path root = tempDir.resolve("skills");
        properties.getSkills().setLocalFallbackDir(root.toString());
        ObjectProvider<DaSkillMaterializer> materializers = mock(ObjectProvider.class);
        ObjectProvider<DaAgentSkillStore> stores = mock(ObjectProvider.class);
        DaAgentSkillStore store = mock(DaAgentSkillStore.class);
        when(stores.getIfAvailable()).thenReturn(store);
        when(store.findAllNames()).thenReturn(Set.of("deep-research"));

        DaBuiltinSkillInstaller.InstallReport report =
                DaEngineConfiguration.prepareBuiltinSkills(properties, materializers, stores);

        assertThat(report.installed()).isEqualTo(21);
        assertThat(report.skipped()).isEqualTo(1);
        assertThat(root.resolve("deep-research")).doesNotExist();
    }
}
