/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;

/**
 * 代码预算门禁——DA-engine 自有主代码不得超过 {@value #BUDGET_LINES} 行。
 *
 * <p>预算是落仓规则的量化约束：新增通用能力应优先下沉 core-ext，由 engine
 * 消费既有能力，避免在 engine 中重复实现或持续膨胀。</p>
 *
 * <p>统计范围为 {@code src/main/java} 下全部 {@code .java} 文件的物理行，
 * 包含 Javadoc 和空行，不包含测试代码与资源。</p>
 */
class DaEngineCodeBudgetTest {
    /**
     * 预算上限（行），用于约束当前实现规模并保留合理的扩展余量。
     */
    static final int BUDGET_LINES = 40_000;

    @Test
    void engineOwnCodeStaysWithinBudget() throws IOException {
        Path mainJava = Path.of("src", "main", "java");
        assertThat(Files.isDirectory(mainJava)).as("须在 engine 模块目录内运行").isTrue();
        long lines;
        try (Stream<Path> files = Files.walk(mainJava)) {
            lines = files.filter(p -> p.toString().endsWith(".java"))
                    .mapToLong(p -> {
                        try {
                            return Files.lines(p).count();
                        } catch (IOException ex) {
                            throw new IllegalStateException("count failed: " + p, ex);
                        }
                    }).sum();
        }
        assertThat(lines).as("DA-engine 自有主代码预算 %d 行（当前 %d，余量 %d）——超额时把通用能力"
                + "下沉 core-ext，而不是继续膨胀 engine", BUDGET_LINES, lines, BUDGET_LINES - lines)
                .isLessThanOrEqualTo(BUDGET_LINES);
    }
}
