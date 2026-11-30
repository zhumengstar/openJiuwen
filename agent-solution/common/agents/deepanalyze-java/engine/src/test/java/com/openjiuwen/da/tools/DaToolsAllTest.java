/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.da.tools.env.DaToolEnv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * 聚合注册入口行为测试——环境字段在场性决定文件五件+通道①包装三件上架（B1 锁）。
 */
class DaToolsAllTest {
    @TempDir
    Path tempDir;

    /**
     * 最小环境桩：只有 workspaceRoot 一个有效字段，其余缺席。
     *
     * @param root 工作目录边界（null = 缺席）
     * @return 环境桩
     */
    private static DaToolEnv envWithRoot(final Path root) {
        return envWith(root, new com.openjiuwen.core.sysop.SysOperation(
                com.openjiuwen.core.sysop.SysOperationCard.builder()
                        .id("da-all-test").name("da-all-test")
                        .mode(com.openjiuwen.core.sysop.OperationMode.LOCAL)
                        .workConfig(com.openjiuwen.core.sysop.config.LocalWorkConfig.builder()
                                .workDir(System.getProperty("user.dir")).build())
                        .build()));
    }

    private static DaToolEnv envWith(final Path root, final com.openjiuwen.core.sysop.SysOperation sysop) {
        return new DaToolEnv() {
            @Override
            public com.openjiuwen.core.sysop.SysOperation sysOperation() {
                return sysop;
            }

            @Override
            public Path workspaceRoot() {
                return root;
            }

            @Override
            public com.openjiuwen.da.tools.env.KnowledgeBaseAccess knowledgeBaseContext() {
                return null;
            }

            @Override
            public com.openjiuwen.service.spec.ext.skillhub.spi.SkillHubRuntimeProvider skillHubAccess() {
                return null;
            }

            @Override
            public Map<String, com.openjiuwen.da.tools.env.ExternalServiceSpec> externalServices() {
                return Map.of();
            }

            @Override
            public com.openjiuwen.da.tools.env.SessionOutputChannel outputChannel() {
                return null;
            }
        };
    }

    @Test
    void allReturnsFileFiveWhenWorkspaceRootPresent() {
        List<Tool> tools = DaTools.all(envWithRoot(tempDir));

        assertThat(tools).hasSize(11);
        List<String> names = tools.stream().map(t -> t.getCard().getName()).toList();
        assertThat(names.toString()).contains("edit_file", "glob", "read_file", "write_file",
                "grep", "bash", "list_files", "sleep", "notebook_read", "tool_create",
                "structured_output");
    }

    @Test
    void allReturnsEmptyWhenWorkspaceRootAbsent() {
        List<Tool> tools = DaTools.all(envWithRoot(null));

        assertThat(tools).isEmpty();
    }

    @Test
    void bashRequiresSysopChannelPresence() {
        List<Tool> tools = DaTools.all(envWith(tempDir, null));

        List<String> names = tools.stream().map(t -> t.getCard().getName()).toList();
        assertThat(names).as("sysop 缺席时通道件六件不上架（bash/read/write/edit/glob/list_files），其余三件在")
                .hasSize(3);
        assertThat(names).doesNotContain("bash").doesNotContain("read_file")
                .doesNotContain("write_file").doesNotContain("edit_file")
                .doesNotContain("glob").doesNotContain("list_files")
                .doesNotContain("notebook_read", "tool_create");
    }
}
