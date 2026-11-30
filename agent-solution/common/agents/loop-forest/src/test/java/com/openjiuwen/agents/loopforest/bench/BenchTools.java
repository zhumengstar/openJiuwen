/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.bench;

import com.openjiuwen.core.foundation.tool.Tool;

import java.util.List;
import java.nio.file.Path;

/**
 * v2 基准四工具——Python looprunner 工具面的忠实移植（B 臂复现实验的执行面）。
 *
 * <p>工具面钉死 {list_dir, read_file, grep, write_artifact}（锚 §1.3，无代码执行）。
 * 语义对照 Python：错误是数据不是异常（agent 可读 error 自纠）；read 上限取
 * Python 三档（32k/64k/128k）中值 64k；grep 行上限取中值 60——两常量 Python 侧
 * 是种子随机档，Java 固定中值（harness 差异记录在案）。
 *
 * @since 2026-08
 */
final class BenchTools {
    private final Path corpusDir;
    private final Path artifactDir;

    BenchTools(Path corpusDir, Path artifactDir) {
        this.corpusDir = corpusDir;
        this.artifactDir = artifactDir;
    }

    /**
     * 构造四工具实例（各自独立 ToolCard，注册走两步）。
     *
     * @return 工具列表
     */
    List<Tool> tools() {
        return List.of(new ListDirTool(corpusDir), new ReadFileTool(corpusDir),
                new GrepTool(corpusDir), new WriteArtifactTool(artifactDir));
    }
}