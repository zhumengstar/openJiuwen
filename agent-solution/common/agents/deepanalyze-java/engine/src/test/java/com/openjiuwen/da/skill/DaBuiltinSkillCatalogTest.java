/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.skill;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.agents.orchestration.SkillSubAgents;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 内置技能目录的完整性与 core 安全格式测试。
 *
 * @since 0.1.4
 */
class DaBuiltinSkillCatalogTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String SOURCE_COMMIT = "0134f3779836f8ed969bdf4c7210fee7ade59c6f";

    private static final List<String> EXPECTED_NAMES = List.of(
            "deep-research", "chunked-analysis", "precise-qa", "全面知识库分析", "深度检索",
            "报告生成", "长篇写作", "audit_long_form", "文档摘要", "对比分析", "表格专项分析",
            "cross-table-analysis", "实体提取", "知识库预处理", "sql-query", "skill-find",
            "progressive-report", "coding-assistant", "code-review", "skillify",
            "systematic-debugging", "PPT生成");

    @Test
    void catalog_containsExactlyOriginalTwentyTwoSkills() throws IOException {
        JsonNode catalog = readCatalog();
        assertThat(catalog.path("sourceCommit").asText()).isEqualTo(SOURCE_COMMIT);
        assertThat(catalog.path("skills")).hasSize(22);
        assertThat(catalog.path("skills").findValuesAsText("name"))
                .containsExactlyElementsOf(EXPECTED_NAMES)
                .doesNotHaveDuplicates();
        for (JsonNode skill : catalog.path("skills")) {
            String name = skill.path("name").asText();
            assertThat(skill.path("path").asText()).isEqualTo(name + "/SKILL.md");
            assertThat(skill.path("source").asText()).isEqualTo("builtin");
            assertThat(skill.path("modelRole").asText()).isEqualTo("main");
            assertThat(skill.path("tools")).isNotEmpty();
            assertThat(resource(skill.path("path").asText())).isNotNull();
        }
    }

    @Test
    void skillDocuments_haveSafeFrontmatterAndRenderedPrompts() throws IOException {
        for (JsonNode skill : readCatalog().path("skills")) {
            String name = skill.path("name").asText();
            String markdown = readAsset(skill.path("path").asText());
            SkillSubAgents.SkillDoc document = SkillSubAgents.parse(markdown);
            assertThat(document.frontmatter().get("name")).isEqualTo(name);
            assertThat(document.frontmatter().get("description")).isNotNull();
            assertThat(document.frontmatter()).doesNotContainKeys("tools", "allowed-tools");
            assertThat(document.body()).isNotBlank();
            assertThat(markdown).doesNotContain("${get", "getAntiHallucinationSection(",
                    "getOutputFormatSection(", "getLanguageRule(");
            assertThat(markdown.contains("{{DA_CURRENT_DATE_UTC}}")).isEqualTo("文档摘要".equals(name));
        }
    }

    @Test
    void catalog_preservesSpecialDeclarations() throws IOException {
        JsonNode skills = readCatalog().path("skills");
        JsonNode longForm = skills.get(6);
        assertThat(longForm.path("name").asText()).isEqualTo("长篇写作");
        assertThat(longForm.path("preFinishVerification").path("auditSkill").asText())
                .isEqualTo("audit_long_form");
        assertThat(longForm.path("preFinishVerification").path("minScore").asDouble()).isEqualTo(6.0);
        assertThat(longForm.path("preFinishVerification").path("blockOnCritical").asBoolean()).isTrue();
        assertThat(readAsset(longForm.path("path").asText())).doesNotContain("框架会", "framework 会");
        for (JsonNode skill : skills) {
            if (!"长篇写作".equals(skill.path("name").asText())) {
                assertThat(skill.has("preFinishVerification")).isFalse();
            }
        }
    }

    private static JsonNode readCatalog() throws IOException {
        try (InputStream stream = resource("catalog.json")) {
            assertThat(stream).isNotNull();
            return MAPPER.readTree(stream);
        }
    }

    private static String readAsset(String path) throws IOException {
        try (InputStream stream = resource(path)) {
            assertThat(stream).isNotNull();
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static InputStream resource(String path) {
        return DaBuiltinSkillCatalogTest.class.getResourceAsStream("/builtin-skills/" + path);
    }
}
