/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 架构边界门禁——DA 是 solution 的 agent，<b>只能依赖 core 组件与 core 的
 * extension</b>；禁止依赖同仓其他 solution agent 模块。
 *
 * <p>锁的是 import 面（源码级）：允许 {@code com.openjiuwen.core.*}（core）、
 * {@code com.openjiuwen.service.*}（runtime/hosting）、
 * {@code com.openjiuwen.agents.reactrails.*} 与
 * {@code com.openjiuwen.agents.orchestration.*}（core-ext 层，agent-solution 仓的
 * agent-core-ext-java 模块族）；禁止 smartresearch / edpa / pev / loop-forest
 * / versatile 等 agent 模块的包前缀。注意区分：{@code agents.reactrails.loopforest}
 * 是 core-ext（允许），{@code agents.loopforest} 是 agent 模块（禁止）。</p>
 *
 * <p>消费不复制（器官复用纪律）与依赖下沉（通用能力落 core-ext）都从这条
 * 边界开始——边界破了，"复制器官"的老病就会复发。</p>
 *
 * <p><b>只扫 src/main 的承重说明</b>：pom 未声明任何
 * agent 模块依赖，测试代码 import 越界连编译都过不了——pom 是更强的第一道
 * 闸，本测试是第二道（防依赖被间接带入后 main 悄悄用）；重复扫 test 属
 * 冗余防线，不加。</p>
 */
class DaArchitectureBoundaryTest {
    /** 禁止依赖的 solution agent 模块包前缀。 */
    private static final List<String> FORBIDDEN_IMPORT_PREFIXES = List.of(
            "com.openjiuwen.agents.smartresearch.",
            "com.openjiuwen.agents.edpa.",
            "com.openjiuwen.agents.pev.",
            "com.openjiuwen.agents.loopforest.",
            "com.openjiuwen.agents.versatile.");

    @Test
    void engineMustNotDependOnOtherSolutionAgents() throws IOException {
        Path mainJava = Path.of("src", "main", "java");
        assertThat(Files.isDirectory(mainJava)).as("须在 engine 模块目录内运行").isTrue();
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(mainJava)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                scanFileForViolations(file, violations);
            }
        }
        assertThat(violations).as("DA 只许依赖 core 与 core-ext；以下 import 越界（必须改为消费 "
                + "core-ext 或下沉新器官，禁止复制）").isEmpty();
    }

    private static void scanFileForViolations(final Path file, final List<String> violations) throws IOException {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            scanLineForViolations(file, line, violations);
        }
    }

    private static void scanLineForViolations(final Path file, final String line,
            final List<String> violations) {
        String trimmed = line.strip();
        if (!trimmed.startsWith("import ")) {
            return;
        }
        for (String prefix : FORBIDDEN_IMPORT_PREFIXES) {
            if (trimmed.contains(prefix)) {
                violations.add(file + " -> " + trimmed);
            }
        }
    }
}
