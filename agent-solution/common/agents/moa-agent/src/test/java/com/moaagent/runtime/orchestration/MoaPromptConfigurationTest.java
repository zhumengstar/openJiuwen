/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.runtime.orchestration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.moaagent.agent.support.PromptTemplates;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 验证 MoaPromptConfiguration 的行为与回归场景。
 *
 * @since 0.1.0
 */
class MoaPromptConfigurationTest {
    @TempDir
    Path root;

    @Test
    void allDefaultsAreAvailableWithoutConfiguration() {
        var properties = new MoaProperties(null);
        PromptTemplates.NAMES.forEach(name -> assertThat(properties.prompt(name)).isNotBlank());
        assertThat(properties.prompt("orchestration")).contains("不预设行业", "不得替用户生成确认答复");
    }

    @Test
    void bindsUtf8ExternalPromptAndPreservesOtherDefaults() throws Exception {
        Path file = root.resolve("自定义提示词.md");
        Files.writeString(file, "外部 Skill 规则\n第二行");
        new ApplicationContextRunner().withUserConfiguration(Config.class)
                .withPropertyValues("moa.prompts.native-skill=" + file.toUri(), "moa.llm.headers.userid=user")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    var properties = context.getBean(MoaProperties.class);
                    assertThat(properties.prompt("native-skill")).isEqualTo("外部 Skill 规则\n第二行");
                    assertThat(properties.prompt("intent-arbitration"))
                            .isEqualTo(PromptTemplates.defaultPrompt("intent-arbitration"));
                    assertThat(properties.effectiveLlmHeaders()).containsEntry("userid", "user");
                });
    }

    @Test
    void supportsClasspathOverrides() {
        var properties = new MoaProperties(null,
                Map.of("orchestration", "classpath:prompts/native-skill.md"));
        assertThat(properties.prompt("orchestration")).isEqualTo(PromptTemplates.defaultPrompt("native-skill"));
    }

    @Test
    void rejectsMissingBlankRemoteAndMisspelledOverrides() throws Exception {
        Path blank = root.resolve("blank.md");
        Files.writeString(blank, " \n");
        for (String location : java.util.List.of(blank.toUri().toString(),
                root.resolve("missing.md").toUri().toString(), "", "https://example.com/prompt.md")) {
            var properties = new MoaProperties(null, Map.of("native-skill", location));
            assertThatThrownBy(() -> properties.prompt("native-skill"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new MoaProperties(null, Map.of("typo", "classpath:prompts/native-skill.md")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知提示词");
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(MoaProperties.class)
    static class Config { }
}
