/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * WriteArtifactTool 文本工件契约测试（深轮①——信封家族四例根因锁定）：
 * 旧卡 schema content type:"object" 与描述"OR as a string"精神分裂，
 * schema-守法模型（qf）依类型包信封是守法行为。修复后：文本后缀路径
 * 收结构化 content 必须拒绝+纠正回喂；字符串直写；.json 工件（V2
 * 形态）不受影响。
 */
class WriteArtifactToolTest {
    /**
     * .md 路径 + Map content → 拒绝+纠正（不落盘）。
     *
     * @param work 工件根目录
     * @throws Exception 工具 IO 异常
     */
    @Test
    void markdownPathRejectsWrappedObjectContent(@TempDir Path work)
            throws Exception {
        WriteArtifactTool tool = new WriteArtifactTool(work);
        Object r = tool.invoke(Map.of("path", "out/rpt1.md",
                "content", Map.of("report", "# 标题")), Map.of());
        assertThat(((Map<?, ?>) r).get("error"))
                .as("信封 content 必须拒绝并给纠正提示")
                .asString()
                .contains("ONE string value");
        assertThat(Files.exists(work.resolve("out/rpt1.md")))
                .as("拒绝时不落盘（落盘=模型原始输出，不静默改写）")
                .isFalse();
    }

    /**
     * .md 路径 + String content → 原样落盘。
     *
     * @param work 工件根目录
     * @throws Exception 工具 IO 异常
     */
    @Test
    void markdownPathWritesStringContentVerbatim(@TempDir Path work)
            throws Exception {
        WriteArtifactTool tool = new WriteArtifactTool(work);
        String md = "# 标题\n\n正文 [1] 事实句。";
        Object r = tool.invoke(Map.of("path", "out/rpt1.md", "content", md),
                Map.of());
        assertThat(((Map<?, ?>) r).get("bytes")).isEqualTo(md.length());
        assertThat(Files.readString(work.resolve("out/rpt1.md"))).isEqualTo(md);
    }

    /**
     * .json 路径 + Map content → 对象序列化落盘（V2 工件回归锁）。
     *
     * @param work 工件根目录
     * @throws Exception 工具 IO 异常
     */
    @Test
    void jsonPathStillSerializesObjectContent(@TempDir Path work)
            throws Exception {
        WriteArtifactTool tool = new WriteArtifactTool(work);
        Object r = tool.invoke(Map.of("path", "out/v2a5.json",
                "content", Map.of("verdict", "SAT")), Map.of());
        assertThat(((Map<?, ?>) r).get("path")).isEqualTo("out/v2a5.json");
        assertThat(Files.readString(work.resolve("out/v2a5.json")))
                .contains("\"verdict\"");
    }

    /**
     * 卡 schema：content 类型为诚实联合（object|string）。
     */
    @Test
    void cardSchemaDeclaresHonestUnionType() {
        WriteArtifactTool tool = new WriteArtifactTool(Path.of("/tmp/x"));
        Map<?, ?> params = tool.getCard().getInputParams();
        Map<?, ?> props = (Map<?, ?>) params.get("properties");
        Map<?, ?> content = (Map<?, ?>) props.get("content");
        assertThat(content.get("type"))
                .as("类型必须联合声明——单 object 是信封家族根因")
                .isEqualTo(List.of("object", "string"));
    }
}