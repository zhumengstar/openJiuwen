/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * FileSkillStore 单测（@TempDir 隔离；行为对齐 Python admin_skills.py：
 * list_skills/get_skill/create_skill/update_skill/delete_skill/_validate_slug）。
 */
class FileSkillStoreTest {
    @TempDir
    Path tmp;

    FileSkillStore store;

    @BeforeEach
    void setUp() {
        store = new FileSkillStore(tmp);
    }

    // ---------- create / get ----------

    @Test
    void createWritesSkillMdAndNormalizesSlug() throws IOException {
        // Python _validate_slug：strip → lower → _/空格 转 -
        String slug = store.create("  My_Skill 2 ", "desc here", "# Body");
        assertThat(slug).isEqualTo("my-skill-2");
        Path md = tmp.resolve("my-skill-2").resolve("SKILL.md");
        assertThat(Files.isRegularFile(md)).isTrue();
        assertThat(Files.readString(md, StandardCharsets.UTF_8))
                .isEqualTo("---\nname: my-skill-2\ndescription: desc here\n---\n\n# Body\n");

        // 原子写不残留临时文件
        try (Stream<Path> files = Files.list(tmp.resolve("my-skill-2"))) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).containsExactly("SKILL.md");
        }
    }

    @Test
    void getReturnsParsedDetail() {
        store.create("my-skill", "d", "# Body");
        SkillDetail detail = store.get("my-skill");
        assertThat(detail.name()).isEqualTo("my-skill");
        assertThat(detail.description()).isEqualTo("d");
        assertThat(detail.content()).isEqualTo("# Body\n");
    }

    @Test
    void getFallsBackNameToSlugWhenFrontmatterNameMissing() throws IOException {
        Files.createDirectories(tmp.resolve("bare"));
        Files.writeString(tmp.resolve("bare").resolve("SKILL.md"), "---\ndescription: only desc\n---\nbody");
        SkillDetail detail = store.get("bare");
        assertThat(detail.name()).isEqualTo("bare"); // Python: meta.get("name") or slug
        assertThat(detail.description()).isEqualTo("only desc");
    }

    @Test
    void getMissingSkillThrowsNotFound() {
        assertThatThrownBy(() -> store.get("nope"))
                .isInstanceOf(SkillNotFoundException.class)
                .hasMessage("技能不存在");
    }

    @Test
    void createExistingDirThrowsConflict() {
        store.create("dup", "d", "c");
        assertThatThrownBy(() -> store.create("dup", "d2", "c2"))
                .isInstanceOf(SkillConflictException.class)
                .hasMessage("技能已存在：dup");
    }

    @Test
    void createOverExistingPlainFileAlsoConflicts() throws IOException {
        // Python create_skill: skill_dir.exists() 对同名普通文件也为真 → 409
        Files.writeString(tmp.resolve("blocked"), "not a dir");
        assertThatThrownBy(() -> store.create("blocked", "d", "c"))
                .isInstanceOf(SkillConflictException.class);
    }

    // ---------- update ----------

    @Test
    void updateRewritesSkillMd() throws IOException {
        store.create("s", "old desc", "old body");
        String slug = store.update("s", "new desc", "new body");
        assertThat(slug).isEqualTo("s");
        SkillDetail detail = store.get("s");
        assertThat(detail.description()).isEqualTo("new desc");
        assertThat(detail.content()).isEqualTo("new body\n");
        try (Stream<Path> files = Files.list(tmp.resolve("s"))) {
            assertThat(files.map(p -> p.getFileName().toString()).toList()).containsExactly("SKILL.md");
        }
    }

    @Test
    void updateMissingSkillThrowsNotFound() {
        assertThatThrownBy(() -> store.update("ghost", "d", "c"))
                .isInstanceOf(SkillNotFoundException.class)
                .hasMessage("技能不存在");
    }

    // ---------- delete ----------

    @Test
    void deleteRemovesWholeDirectoryTree() throws IOException {
        store.create("s", "d", "c");
        Files.createDirectories(tmp.resolve("s").resolve("assets"));
        Files.writeString(tmp.resolve("s").resolve("assets").resolve("a.txt"), "x");

        assertThat(store.delete("s")).isEqualTo("s");
        assertThat(Files.exists(tmp.resolve("s"))).isFalse();

        assertThatThrownBy(() -> store.delete("s"))
                .isInstanceOf(SkillNotFoundException.class)
                .hasMessage("技能不存在");
    }

    @Test
    void deletePlainFileIsNotFound() throws IOException {
        // Python delete_skill：is_dir() 为假 → 404（不会误删同名文件）
        Files.writeString(tmp.resolve("plain"), "x");
        assertThatThrownBy(() -> store.delete("plain"))
                .isInstanceOf(SkillNotFoundException.class);
        assertThat(Files.exists(tmp.resolve("plain"))).isTrue();
    }

    // ---------- list ----------

    @Test
    void listOnMissingRootReturnsEmpty() {
        FileSkillStore missing = new FileSkillStore(tmp.resolve("not-created"));
        assertThat(missing.list()).isEmpty();
    }

    @Test
    void listOnlyCountsDirsWithSkillMdSortedByName() throws IOException {
        store.create("zeta", "z desc", "z");
        store.create("alpha", "a desc", "a");
        Files.createDirectories(tmp.resolve("noskill")); // 无 SKILL.md → 不算
        Files.writeString(tmp.resolve("stray.txt"), "x"); // 普通文件 → 不算
        Files.createDirectories(tmp.resolve("manual")); // 无 frontmatter name → 回落目录名
        Files.writeString(tmp.resolve("manual").resolve("SKILL.md"), "no frontmatter at all");

        List<SkillRecord> records = store.list();
        assertThat(records).extracting(SkillRecord::description)
                .containsExactly("a desc", "", "z desc"); // alpha / manual / zeta 按目录名排序
        assertThat(records).extracting(r -> r.dir().getFileName().toString())
                .containsExactly("alpha", "manual", "zeta");
        assertThat(records.get(1).name()).isEqualTo("manual"); // Python: meta.get("name") or dir_.name
        assertThat(records.get(0).name()).isEqualTo("alpha");
        assertThat(records).allSatisfy(r -> assertThat(r.mtime()).isPositive());
    }

    @Test
    void listMtimeIsSkillMdLastModifiedInSeconds() throws IOException {
        store.create("s", "d", "c");
        Path md = tmp.resolve("s").resolve("SKILL.md");
        long epochMillis = 1_700_000_123_456L;
        Files.setLastModifiedTime(md, FileTime.fromMillis(epochMillis));
        assertThat(store.list()).singleElement()
                .satisfies(r -> assertThat(r.mtime()).isEqualTo(epochMillis / 1000L));
    }

    // ---------- slug 白名单与越界双保险 ----------

    @ParameterizedTest
    @ValueSource(strings = {"", "   ", "..", "../evil", "a/b", "a\\b", "C:x", "-lead", "_lead",
            "trail!", "UPPER!", "技能", "9- ok?"})
    void invalidSlugsAreRejected(String name) {
        // "_lead" → 归一化 "-lead"，首字符必须是 [a-z0-9] → 拒绝
        assertThatThrownBy(() -> store.get(name))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("技能名不合法");
    }

    @Test
    void resolveGuardRejectsTraversalEvenWithRegexBypass() {
        // 双保险之二：即便绕过白名单（包内直呼），normalize 后越出 skills-dir 仍拒绝
        assertThatThrownBy(() -> store.resolveSkillDir("../escape"))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("越界");
    }

    @Test
    void validateSlugNormalizesLikePython() {
        assertThat(FileSkillStore.validateSlug("  Wealth-KYC_2024  ")).isEqualTo("wealth-kyc-2024");
        assertThat(FileSkillStore.validateSlug("a b_c")).isEqualTo("a-b-c");
    }
}
