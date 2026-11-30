/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限护栏与治理总表的对账锁——actrule tools.<name> 的级别必须与
 * tool-metadata.yaml 的 risk-level 列一致（治理单源律：risk-level 是
 * actrule 编写的建议值来源，两处分歧即配置腐坏，装载即拦截）。
 *
 * <p>允许 actrule 存在元数据表外的防御性 deny 行（如 delete_file——
 * 未上架工具的显式拒绝不构成身份分裂）；反向不允许：元数据表内的
 * 已登记工具若在 actrule 有行，级别必须一致。</p>
 */
class ActruleMetadataConsistencyTest {
    private static final String ALLOW = "allow";
    private static final String ASK = "ask";
    private static final String DENY = "deny";

    /**
     * 已登记工具的护栏级别与 risk-level 逐行一致（分歧即腐坏）。
     *
     * @throws IOException 资源读取失败
     */
    @Test
    void actruleLevelsMatchMetadataRiskLevels() throws IOException {
        Map<String, String> actrule = loadActruleTools();
        Map<String, String> riskLevels = loadMetadataRiskLevels();

        assertThat(actrule).as("护栏非空").isNotEmpty();
        for (Map.Entry<String, String> entry : riskLevels.entrySet()) {
            String name = entry.getKey();
            if (actrule.containsKey(name)) {
                assertThat(actrule.get(name))
                        .as("工具 %s 的护栏级别须与治理表 risk-level 一致", name)
                        .isEqualTo(entry.getValue());
            }
        }
    }

    /**
     * 防御性 deny 行（元数据表外的显式拒绝）合法且仅允许 deny 级。
     *
     * @throws IOException 资源读取失败
     */
    @Test
    void actruleRowsOutsideMetadataMustBeDeny() throws IOException {
        Map<String, String> actrule = loadActruleTools();
        Map<String, String> riskLevels = loadMetadataRiskLevels();

        for (Map.Entry<String, String> entry : actrule.entrySet()) {
            if (!riskLevels.containsKey(entry.getKey())) {
                assertThat(entry.getValue())
                        .as("元数据表外的护栏行 %s 只允许防御性 deny", entry.getKey())
                        .isEqualTo(DENY);
            }
        }
    }

    private static Map<String, String> loadActruleTools() throws IOException {
        String yaml = readResource("classpath:governance/actrule.yaml");
        Map<String, String> tools = new HashMap<>();
        boolean inTools = false;
        for (String line : yaml.split("\n")) {
            if (line.startsWith("tools:")) {
                inTools = true;
                continue;
            }
            if (inTools && line.startsWith("  ") && line.contains(":")) {
                String name = line.substring(2, line.indexOf(':', 2)).trim();
                String level = line.substring(line.indexOf(':', 2) + 1).split("#")[0].trim();
                tools.put(name, level);
            }
        }
        return tools;
    }

    private static Map<String, String> loadMetadataRiskLevels() throws IOException {
        String yaml = readResource("classpath:tools/tool-metadata.yaml");
        Map<String, String> levels = new HashMap<>();
        String currentName = null;
        for (String line : yaml.split("\n")) {
            if (line.startsWith("  - name:")) {
                currentName = line.substring(line.indexOf(':') + 1).trim();
            } else if (currentName != null && line.trim().startsWith("risk-level:")) {
                levels.put(currentName, line.substring(line.indexOf(':') + 1).trim());
                currentName = null;
            } else {
                // 非姓名/风险级行不参与解析
                continue;
            }
        }
        return levels;
    }

    private static String readResource(final String location) throws IOException {
        try (InputStream in = new DefaultResourceLoader().getResource(location).getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * 级别取值域校验（拼写错误即拦）。
     *
     * @throws IOException 资源读取失败
     */
    @Test
    void actruleLevelsUseLegalValues() throws IOException {
        List<String> legal = List.of(ALLOW, ASK, DENY);
        for (String level : loadActruleTools().values()) {
            assertThat(level).isIn(legal);
        }
    }
}
