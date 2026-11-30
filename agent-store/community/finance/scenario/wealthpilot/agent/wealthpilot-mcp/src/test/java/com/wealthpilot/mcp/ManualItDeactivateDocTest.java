/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.mcp;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守护测试：ManualIT javadoc 里的 -Djunit.jupiter.conditions.deactivate 模式必须能匹配
 *
 * @Disabled 的真实处理器 org.junit.jupiter.engine.extension.DisabledCondition（engine 包）。
 * @Disabled 保持生效，冒烟测试静默 skip 且 surefire 不报错，形成假通过。
 */
class ManualItDeactivateDocTest {
    private static final String REAL_DISABLED_CONDITION_FQCN =
            "org.junit.jupiter.engine.extension.DisabledCondition";

    private static final Pattern DEACTIVATE_DOC =
            Pattern.compile("junit\\.jupiter\\.conditions\\.deactivate=([\\w.*?]+)");

    @Test
    void realDisabledConditionClassExistsOnEngineClasspath() {
        // 匹配目标必须真实存在，防止本测试自身退化为空转
        assertThat(classExists(REAL_DISABLED_CONDITION_FQCN))
                .as("engine 包的 DisabledCondition 应在测试 classpath 上")
                .isTrue();

        // 曾经误写的 api.condition 包 FQCN 必须不存在（错误文档的前提）
        assertThat(classExists("org.junit.jupiter.api.condition.DisabledCondition"))
                .as("api.condition 包下不应存在 DisabledCondition")
                .isFalse();
    }

    @Test
    void wealthMcpClientManualItJavadocPatternMatchesRealDisabledCondition() throws IOException {
        Path source = Path.of("src/test/java/com/wealthpilot/mcp/WealthMcpClientManualIT.java");
        assertThat(source).as("ManualIT 源文件应可定位（surefire 工作目录=模块根）").exists();

        String javadoc = Files.readString(source, StandardCharsets.UTF_8);
        Matcher m = DEACTIVATE_DOC.matcher(javadoc);
        assertThat(m.find())
                .as("javadoc 应包含 conditions.deactivate 激活命令")
                .isTrue();

        String pattern = m.group(1);
        String regex = pattern
                .replace(".", "\\.")
                .replace("*", ".*")
                .replace("?", ".");
        assertThat(REAL_DISABLED_CONDITION_FQCN)
                .as("文档中的 deactivate 模式 <%s> 必须能匹配 @Disabled 的真实处理器 FQCN，"
                        + "否则手动冒烟会静默 skip 形成假通过", pattern)
                .matches(regex);
    }

    private static boolean classExists(String fqcn) {
        try {
            Class.forName(fqcn);
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }
}
