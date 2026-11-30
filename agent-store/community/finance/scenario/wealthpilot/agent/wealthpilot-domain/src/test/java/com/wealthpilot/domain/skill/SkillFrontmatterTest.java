/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SkillFrontmatter 单测：与 Python admin_skills.py _parse_frontmatter/_build_skill_md 行为逐字对齐。
 * 往返 fixture 使用仓库根 skills/ 的现有 6 技能 SKILL.md（随仓库分发）。
 */
class SkillFrontmatterTest {
    /**
     * 仓库根（含 start-backend.sh 的目录）下的 skills/；surefire CWD=模块目录，故向上查找。
     */
    private static final Path REAL_SKILLS = findRepoRoot().resolve("skills");

    private static Path findRepoRoot() {
        Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("start-backend.sh"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        return Path.of("."); // 定位失败回落（下方 assumeTrue 会跳过真实 fixture）
    }

    // ---------- 真实 6 技能 fixture：parse → rebuild → parse 往返一致 ----------

    @Test
    void realSkillsRoundTripIsConsistent() throws IOException {
        Assumptions.assumeTrue(Files.isDirectory(REAL_SKILLS), "仓库 skills/ 目录不存在，跳过真实 fixture");
        List<Path> dirs;
        try (Stream<Path> s = Files.list(REAL_SKILLS)) {
            dirs = s.filter(Files::isDirectory)
                    .filter(d -> Files.isRegularFile(d.resolve("SKILL.md")))
                    .sorted()
                    .toList();
        }
        assertThat(dirs).hasSize(6); // 现有 6 技能（wealth-customer-first-impression ... wealth-recommendation-script）
        for (Path dir : dirs) {
            String md = Files.readString(dir.resolve("SKILL.md"), StandardCharsets.UTF_8);
            SkillFrontmatter.Frontmatter fm = SkillFrontmatter.parse(md);
            assertThat(fm.name()).as("%s 的 name", dir.getFileName()).isNotBlank();
            assertThat(fm.description()).as("%s 的 description", dir.getFileName()).isNotBlank();
            assertThat(fm.body()).as("%s 的 body", dir.getFileName()).isNotBlank();

            String rebuilt = SkillFrontmatter.rebuild(fm.name(), fm.description(), fm.body());
            SkillFrontmatter.Frontmatter again = SkillFrontmatter.parse(rebuilt);
            assertThat(again.name()).isEqualTo(fm.name());

            // >- 折叠块解析出的 description 是单行（空格拼接），rebuild 内联后往返必须逐字一致
            assertThat(again.description()).isEqualTo(fm.description());
            assertThat(again.body().strip()).isEqualTo(fm.body().strip());
        }
    }

    // ---------- 解析：单行 KV ----------

    @Test
    void parseInlineKeyValue() {
        var fm = SkillFrontmatter.parse("---\nname: my-skill\ndescription: hello world\n---\n\n# Title\n");
        assertThat(fm.name()).isEqualTo("my-skill");
        assertThat(fm.description()).isEqualTo("hello world");
        assertThat(fm.body()).isEqualTo("# Title\n");
    }

    @Test
    void parseWithoutFrontmatterReturnsWholeTextAsBody() {
        var fm = SkillFrontmatter.parse("# just body\n");
        assertThat(fm.name()).isNull();
        assertThat(fm.description()).isEmpty();
        assertThat(fm.body()).isEqualTo("# just body\n");
    }

    @Test
    void parseUnterminatedFrontmatterFallsBackToNoFrontmatter() {
        // Python: parts = text.split("---", 2); len(parts) < 3 → ({}, text)
        String md = "---\nname: orphan\n";
        var fm = SkillFrontmatter.parse(md);
        assertThat(fm.name()).isNull();
        assertThat(fm.body()).isEqualTo(md);
    }

    @Test
    void parseSkipsLinesWithoutColonOrEmptyKeyOrValue() {
        // Python: ":" not in line → skip；if not key or not value → skip
        String md = "---\nno-colon-line\nname: ok\n: no-key\nempty-value:\ndescription: d\n---\nbody";
        var fm = SkillFrontmatter.parse(md);
        assertThat(fm.name()).isEqualTo("ok");
        assertThat(fm.description()).isEqualTo("d");
        assertThat(fm.body()).isEqualTo("body");
    }

    @Test
    void parseKeepsValueColonsAndStripsBothSides() {
        // partition(":") 只在第一个冒号切分，value 内的冒号保留
        var fm = SkillFrontmatter.parse("---\nname:  a:b:c  \n---\nx");
        assertThat(fm.name()).isEqualTo("a:b:c");
    }

    // ---------- 解析：块标量 >- / > / | ----------

    @Test
    void parseFoldedStripBlockScalarJoinsWithSpace() {
        String md = "---\n"
                + "name: skill\n"
                + "description: >-\n"
                + "  第一行内容\n"
                + "  第二行内容\n"
                + "   \n"                       // 缩进的空白行：被块消费、strip 后为空 → 丢弃
                + "  第四行\n"
                + "\n"                           // 完全空行：不缩进 → 终止块（Python startswith((" ","\t")) 同款）
                + "  块外行（无冒号被跳过）\n"
                + "---\n"
                + "body\n";
        var fm = SkillFrontmatter.parse(md);
        assertThat(fm.description()).isEqualTo("第一行内容 第二行内容 第四行");
        assertThat(fm.body()).isEqualTo("body\n");
    }

    @Test
    void parseFoldedBlockScalarWithoutChompJoinsWithSpaceToo() {
        // Python 解析器不区分 > 与 >-（joiner 只看前缀），本实现同款
        String md = "---\ndescription: >\n  a\n  b\n---\nbody";
        assertThat(SkillFrontmatter.parse(md).description()).isEqualTo("a b");
    }

    @Test
    void parseLiteralBlockScalarJoinsWithNewline() {
        String md = "---\ndescription: |\n  第一行\n  第二行\n---\nbody";
        assertThat(SkillFrontmatter.parse(md).description()).isEqualTo("第一行\n第二行");
    }

    @Test
    void parseLiteralStripBlockScalarJoinsWithNewline() {
        String md = "---\ndescription: |-\n  a\n  b\nname: n\n---\nbody";
        var fm = SkillFrontmatter.parse(md);
        assertThat(fm.description()).isEqualTo("a\nb");

        // 非缩进行终止块标量，后续 KV 继续解析
        assertThat(fm.name()).isEqualTo("n");
    }

    @Test
    void parseTabIndentedBlockLinesAreConsumed() {
        String md = "---\ndescription: >-\n\t制表符缩进行\n---\nbody";
        assertThat(SkillFrontmatter.parse(md).description()).isEqualTo("制表符缩进行");
    }

    // ---------- 解析：正文只剥前导 \n（Python lstrip("\n") 同款） ----------

    @Test
    void parseBodyStripsOnlyLeadingNewlines() {
        var fm = SkillFrontmatter.parse("---\nname: n\n---\n\n\n  indented body\n");
        assertThat(fm.body()).isEqualTo("  indented body\n");
    }

    // ---------- rebuild ----------

    @Test
    void rebuildInlineMatchesPythonFString() {
        // Python _build_skill_md: f"---\nname: {name}\ndescription: {description}\n---\n\n{content.strip()}\n"
        String out = SkillFrontmatter.rebuild("my-skill", "  desc  ", "\n\n# Body  \n\n");
        assertThat(out).isEqualTo("---\nname: my-skill\ndescription:   desc  \n---\n\n# Body\n");
    }
    @Test
    void rebuildMultiLineDescriptionUsesFoldedBlockAndRoundTrips() {
        String desc = "第一行\n第二行";
        String out = SkillFrontmatter.rebuild("my-skill", desc, "# Body");
        assertThat(out).contains("description: >-\n  第一行\n  第二行\n");
        var fm = SkillFrontmatter.parse(out);
        assertThat(fm.name()).isEqualTo("my-skill");

        // 折叠语义：换行 → 空格（往返后与原多行 description 语义等价）
        assertThat(fm.description()).isEqualTo("第一行 第二行");
        assertThat(fm.body()).isEqualTo("# Body\n");
    }

    @Test
    void rebuildMultiLineDescriptionDropsBlankLines() {
        String out = SkillFrontmatter.rebuild("s", "a\n\n  b  \n", "body");
        assertThat(out).contains("description: >-\n  a\n  b\n---");
        assertThat(SkillFrontmatter.parse(out).description()).isEqualTo("a b");
    }

    @Test
    void rebuildThenParseIsIdempotent() {
        String md = "---\nname: n\ndescription: >-\n  folded one\n  folded two\n---\n\ncontent here\n";
        var fm1 = SkillFrontmatter.parse(md);
        var fm2 = SkillFrontmatter.parse(SkillFrontmatter.rebuild(fm1.name(), fm1.description(), fm1.body()));
        var fm3 = SkillFrontmatter.parse(SkillFrontmatter.rebuild(fm2.name(), fm2.description(), fm2.body()));
        assertThat(fm3).isEqualTo(fm2);
    }
}
