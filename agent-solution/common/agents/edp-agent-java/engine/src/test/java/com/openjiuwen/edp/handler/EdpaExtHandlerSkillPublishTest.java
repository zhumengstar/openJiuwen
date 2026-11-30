/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

/**
 * registerSkills 发布 skill 目录到 SkillDirectoryBridge 的回归（issue #420 评审 critical）：
 * 生产初始化走 registerSkills，若此处不发布，otel 侧 skill 归属属性恒为空。
 */
class EdpaExtHandlerSkillPublishTest {
    @TempDir
    Path tempDir;

    @AfterEach
    void clearBridge() {
        SkillDirectoryBridge.clear();
    }

    @Test
    void registerSkillsPublishesExistingDirectory() {
        DeepAgent deepAgent = mock(DeepAgent.class);
        when(deepAgent.getAgent()).thenReturn(mock(ReActAgent.class));
        EdpaExtHandler.registerSkills(deepAgent, tempDir, "EDPAgent");
        assertThat(SkillDirectoryBridge.snapshot())
                .contains(tempDir.toAbsolutePath().normalize().toString());
    }

    @Test
    void registerSkillsSkipsPublishWhenDirectoryMissing() {
        EdpaExtHandler.registerSkills(mock(DeepAgent.class), tempDir.resolve("missing"), "EDPAgent");
        assertThat(SkillDirectoryBridge.snapshot()).isEmpty();
    }
}
