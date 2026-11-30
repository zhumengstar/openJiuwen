/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.domain.skill;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SkillZipService 单测（对齐 Python admin_skills.py import/export：
 * 往返幂等、zip-slip 向量表驱动、20MB/200 条目上限、无 SKILL.md skipped、overwrite 语义）。
 */
class SkillZipServiceTest {
    @TempDir
    Path exportRoot;

    @TempDir
    Path importRoot;

    FileSkillStore exportStore;
    FileSkillStore importStore;
    SkillZipService exportService;
    SkillZipService importService;

    @BeforeEach
    void setUp() {
        exportStore = new FileSkillStore(exportRoot);
        importStore = new FileSkillStore(importRoot);
        exportService = new SkillZipService(exportStore);
        importService = new SkillZipService(importStore);
    }

    /**
     * 手工构造 zip（条目名原样写入，供 zip-slip 向量测试）
     *
     * @param entries entries
     * @return result
     * @throws IOException when error
     */
    private static byte[] zipOf(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytesOut = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bytesOut)) {
            for (Map.Entry<String, byte[]> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue());
                zos.closeEntry();
            }
        }
        return bytesOut.toByteArray();
    }

    private static List<String> entryNames(byte[] zip) throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zis = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry e;
            while ((e = zis.getNextEntry()) != null) {
                names.add(e.getName());
            }
        }
        return names;
    }

    private static Map<String, byte[]> oneEntry(String name, String content) {
        return oneEntry(name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, byte[]> oneEntry(String name, byte[] content) {
        Map<String, byte[]> m = new LinkedHashMap<>();
        m.put(name, content);
        return m;
    }

    // ---------- 导出 ----------

    @Test
    void exportAllOnEmptyDirThrowsNotFound() {
        assertThatThrownBy(() -> exportService.exportAll())
                .isInstanceOf(SkillNotFoundException.class)
                .hasMessage("没有可导出的技能");
    }

    @Test
    void exportAllContainsSlugPrefixedEntriesWithAttachments() throws IOException {
        exportStore.create("skill-a", "desc a", "# A body");
        Files.createDirectories(exportRoot.resolve("skill-a").resolve("assets"));
        Files.writeString(exportRoot.resolve("skill-a").resolve("assets").resolve("data.csv"), "x,y");

        byte[] zip = exportService.exportAll();
        assertThat(entryNames(zip))
                .containsExactlyInAnyOrder("skill-a/SKILL.md", "skill-a/assets/data.csv");
    }

    @Test
    void exportOneMissingOrInvalidSlugThrows() {
        assertThatThrownBy(() -> exportService.exportOne("ghost"))
                .isInstanceOf(SkillNotFoundException.class)
                .hasMessage("技能不存在");
        assertThatThrownBy(() -> exportService.exportOne("../ghost"))
                .isInstanceOf(SkillValidationException.class);
    }

    @Test
    void exportOneContainsOnlyThatSkill() throws IOException {
        exportStore.create("skill-a", "d", "a");
        exportStore.create("skill-b", "d", "b");
        assertThat(entryNames(exportService.exportOne("skill-a"))).containsExactly("skill-a/SKILL.md");
    }

    // ---------- export → import 往返幂等 ----------

    @Test
    void exportImportRoundTripIsLosslessAndIdempotent() throws IOException {
        exportStore.create("skill-a", "desc a", "# A body");
        Files.createDirectories(exportRoot.resolve("skill-a").resolve("assets"));
        Files.writeString(exportRoot.resolve("skill-a").resolve("assets").resolve("data.csv"), "x,y");
        byte[] zip = exportService.exportAll();

        SkillZipService.ImportResult first = importService.importZip(zip, false);
        assertThat(first.imported()).containsExactly("skill-a");
        assertThat(first.skipped()).isEmpty();
        assertThat(Files.readString(importRoot.resolve("skill-a").resolve("SKILL.md"), StandardCharsets.UTF_8))
                .isEqualTo(Files.readString(exportRoot.resolve("skill-a").resolve("SKILL.md"), StandardCharsets.UTF_8));
        assertThat(Files.readString(importRoot.resolve("skill-a").resolve("assets").resolve("data.csv")))
                .isEqualTo("x,y");

        // 幂等：overwrite=false 重复导入 → skipped，文件不动
        SkillZipService.ImportResult second = importService.importZip(zip, false);
        assertThat(second.imported()).isEmpty();
        assertThat(second.skipped()).containsExactly("skill-a");

        // 从导入侧再导出 → 字节级同构（条目与内容一致）
        byte[] reExported = importService.exportAll();
        assertThat(entryNames(reExported)).containsExactlyInAnyOrderElementsOf(entryNames(zip));
        SkillZipService.ImportResult third = importService.importZip(reExported, true);
        assertThat(third.imported()).containsExactly("skill-a");
    }

    // ---------- zip-slip 向量（表驱动） ----------

    @ParameterizedTest
    @ValueSource(strings = {
            "../evil/SKILL.md",            // 父目录穿越
            "a/../../escape/SKILL.md",     // 中段穿越
            "/abs/SKILL.md",               // posix 绝对路径
            "C:/drive/SKILL.md",           // Windows 盘符（冒号）
            "skill\\sub\\SKILL.md",        // 反斜杠
            "\\\\unc\\share\\SKILL.md",    // UNC 反斜杠
    })
    void zipSlipVectorsAreRejectedAsWhole(String entryName) throws IOException {
        byte[] zip = zipOf(oneEntry(entryName, "---\nname: x\ndescription: d\n---\nbody"));
        assertThatThrownBy(() -> importService.importZip(zip, true))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("不安全路径");

        // 整体拒绝：不落盘任何文件
        try (var dirs = Files.list(importRoot)) {
            assertThat(dirs.findAny()).isEmpty();
        }
    }

    @Test
    void topLevelFileWithoutSkillDirIsRejected() throws IOException {
        byte[] zip = zipOf(oneEntry("SKILL.md", "content"));
        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("文件必须位于技能子目录内");
    }

    @Test
    void invalidSlugDirInZipIsRejected() throws IOException {
        byte[] zip = zipOf(oneEntry("Bad!Dir/SKILL.md", "content"));
        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("技能名不合法");
    }

    // ---------- 上限 ----------

    @Test
    void entryCountOver200IsRejected() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("s/SKILL.md", "---\nname: s\ndescription: d\n---\nbody".getBytes(StandardCharsets.UTF_8));
        for (int i = 1; i <= SkillZipService.MAX_IMPORT_ENTRIES; i++) {
            entries.put(String.format("s/f%03d.txt", i), new byte[]{1});
        }
        byte[] zip = zipOf(entries); // 共 201 条目
        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("条目超过 200 个上限");
    }

    @Test
    void bodyOver20MbIsRejected() {
        byte[] oversize = new byte[(int) SkillZipService.MAX_IMPORT_BYTES + 1];
        assertThatThrownBy(() -> importService.importZip(oversize, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("压缩包超过 20MB 上限");
    }

    // ---------- zip 炸弹防护（发现 #3 回归：先限后解） ----------

    /**
     * 单条目解压后超 20MB 上限（压缩后很小、通过 20MB 包体检查）→ 400，且不落盘。
     * 旧实现在此场景会把整个条目 readAllBytes 进堆（20MB 压缩包可解出 >10GB → OOM）。
     */
    @Test
    void singleEntryUncompressedOverLimitIsRejected() throws IOException {
        byte[] zeros = new byte[(int) SkillZipService.MAX_ENTRY_UNCOMPRESSED_BYTES + 1]; // 全零 → DEFLATE 压缩比极高
        byte[] zip = zipOf(oneEntry("bomb/SKILL.md", zeros));
        assertThat(zip.length).isLessThanOrEqualTo((int) SkillZipService.MAX_IMPORT_BYTES); // 压缩后体积合法

        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("解压后体积超过上限");
        try (var dirs = Files.list(importRoot)) {
            assertThat(dirs.findAny()).isEmpty(); // 整体拒绝：不落盘任何文件
        }
    }

    /**
     * 解压上限在流式读取阶段生效、先于路径校验：首条目为炸弹 + 次条目为 zip-slip 路径
     * → 抛「解压后体积超过上限」而非「不安全路径」（旧实现先整包解压完才可能报路径错）。
     */
    @Test
    void uncompressedLimitEnforcedBeforePathValidation() throws IOException {
        byte[] zeros = new byte[(int) SkillZipService.MAX_ENTRY_UNCOMPRESSED_BYTES + 1];
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("bomb/SKILL.md", zeros);
        entries.put("../evil/SKILL.md", "x".getBytes(StandardCharsets.UTF_8));
        byte[] zip = zipOf(entries);

        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("解压后体积超过上限");
    }

    /**
     * 恰好等于单条目上限（20MB）不误杀：上限为「超过才拒绝」，与包体 20MB 检查同语义
     */
    @Test
    void singleEntryExactlyAtUncompressedLimitPasses() throws IOException {
        byte[] zeros = new byte[(int) SkillZipService.MAX_ENTRY_UNCOMPRESSED_BYTES];
        byte[] zip = zipOf(oneEntry("big/SKILL.md", zeros));
        SkillZipService.ImportResult result = importService.importZip(zip, false);
        assertThat(result.imported()).containsExactly("big");
        assertThat(Files.size(importRoot.resolve("big").resolve("SKILL.md")))
                .isEqualTo(SkillZipService.MAX_ENTRY_UNCOMPRESSED_BYTES);
    }

    @Test
    void emptyBodyIsRejected() {
        assertThatThrownBy(() -> importService.importZip(null, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessage("请求体为空（应为 zip 文件）");
        assertThatThrownBy(() -> importService.importZip(new byte[0], false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessage("请求体为空（应为 zip 文件）");
    }

    @Test
    void garbageBytesAreRejectedAsInvalidZip() {
        assertThatThrownBy(() -> importService.importZip("this is not a zip".getBytes(StandardCharsets.UTF_8), false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessage("不是有效的 zip 文件");
    }

    @Test
    void emptyButValidZipHasNoSkillDirs() throws IOException {
        byte[] zip = zipOf(Map.of()); // 合法空归档（仅 EOCD）
        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("压缩包中没有技能目录");
    }

    // ---------- SKILL.md 缺失 / overwrite 语义 ----------

    @Test
    void dirWithoutSkillMdIsSkippedNotImported() throws IOException {
        byte[] zip = zipOf(oneEntry("noskill/readme.txt", "hello"));
        SkillZipService.ImportResult result = importService.importZip(zip, false);
        assertThat(result.imported()).isEmpty();
        assertThat(result.skipped()).containsExactly("noskill");

        // skipped 的技能目录完全不落盘（任务书语义；Python 原版为整体 400）
        assertThat(Files.exists(importRoot.resolve("noskill"))).isFalse();
    }

    @Test
    void existingSkillSkippedWithoutOverwriteAndReplacedWithOverwrite() throws IOException {
        importStore.create("skill-a", "OLD desc", "OLD body");
        Files.writeString(importRoot.resolve("skill-a").resolve("stale.txt"), "stale");
        byte[] zip = zipOf(oneEntry("skill-a/SKILL.md",
                "---\nname: skill-a\ndescription: NEW desc\n---\n\nNEW body\n"));

        SkillZipService.ImportResult skipped = importService.importZip(zip, false);
        assertThat(skipped.imported()).isEmpty();
        assertThat(skipped.skipped()).containsExactly("skill-a");
        assertThat(importStore.get("skill-a").description()).isEqualTo("OLD desc");
        assertThat(Files.exists(importRoot.resolve("skill-a").resolve("stale.txt"))).isTrue();

        SkillZipService.ImportResult replaced = importService.importZip(zip, true);
        assertThat(replaced.imported()).containsExactly("skill-a");
        assertThat(importStore.get("skill-a").description()).isEqualTo("NEW desc");
        assertThat(importStore.get("skill-a").content()).isEqualTo("NEW body\n");

        // 整体替换（Python shutil.rmtree 后重建）：旧附件被清除
        assertThat(Files.exists(importRoot.resolve("skill-a").resolve("stale.txt"))).isFalse();
    }

    @Test
    void importResultPreservesZipGroupOrder() throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        entries.put("zeta/SKILL.md", "---\nname: zeta\ndescription: d\n---\nb".getBytes(StandardCharsets.UTF_8));
        entries.put("alpha/SKILL.md", "---\nname: alpha\ndescription: d\n---\nb".getBytes(StandardCharsets.UTF_8));
        SkillZipService.ImportResult result = importService.importZip(zipOf(entries), false);
        assertThat(result.imported()).containsExactly("zeta", "alpha");
    }

    @Test
    void directoryEntriesAloneAreIgnored() throws IOException {
        byte[] zip = zipOf(oneEntry("onlydir/", "")); // 仅目录条目
        assertThatThrownBy(() -> importService.importZip(zip, false))
                .isInstanceOf(SkillValidationException.class)
                .hasMessageContaining("压缩包中没有技能目录");
    }
}
