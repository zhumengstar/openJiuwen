/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog.SkillCatalogException;
import com.openjiuwen.swarm.server.runtime.skill.SkillCatalog.Source;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

class SkillCatalogTest {
    @TempDir
    Path temporary;

    @Test
    void directoryInstallPublishesSnapshotToggleAndUninstall() throws IOException {
        Path source = validSkill("demo-skill");
        SkillCatalog catalog = new SkillCatalog(temporary.resolve("workspace"));
        List<String> revisions = new ArrayList<>();
        catalog.setRevisionListener(revisions::add);

        SkillCatalog.Entry installed = catalog.installDirectory(source, false,
                new Source("local", "fixture", "", "local"));
        SkillCatalog.Entry disabled = catalog.setEnabled("demo-skill", false);

        assertThat(installed.name()).isEqualTo("demo-skill");
        assertThat(installed.revision()).hasSize(64);
        assertThat(disabled.enabled()).isFalse();
        assertThat(catalog.snapshot().entries()).hasSize(1);
        assertThat(catalog.uninstall("demo-skill")).isTrue();
        assertThat(catalog.snapshot().entries()).isEmpty();
        assertThat(revisions).hasSize(3);
    }

    @Test
    void installRejectsTraversalNameAndSymbolicLink() throws IOException {
        Path source = temporary.resolve("bad-source");
        Files.createDirectories(source);
        Files.writeString(source.resolve("SKILL.md"),
                "---\nname: ../escape\ndescription: bad\n---\nbody\n");
        SkillCatalog catalog = new SkillCatalog(temporary.resolve("workspace"));

        assertThatThrownBy(() -> catalog.installDirectory(source, false,
                new Source("local", "fixture", "", "local")))
                .isInstanceOf(SkillCatalogException.class)
                .extracting(exception -> ((SkillCatalogException) exception).code())
                .isEqualTo("SKILL_NAME_INVALID");

        Files.writeString(source.resolve("SKILL.md"),
                "---\nname: safe-skill\ndescription: safe\n---\nbody\n");
        Path outside = Files.writeString(temporary.resolve("outside"), "secret");
        Files.createSymbolicLink(source.resolve("link"), outside);
        assertThatThrownBy(() -> catalog.installDirectory(source, false,
                new Source("local", "fixture", "", "local")))
                .isInstanceOf(SkillCatalogException.class)
                .extracting(exception -> ((SkillCatalogException) exception).code())
                .isEqualTo("SYMLINK_REJECTED");
    }

    @Test
    void archiveInstallRejectsZipSlipAndDuplicateEntries() throws IOException {
        SkillCatalog catalog = new SkillCatalog(temporary.resolve("workspace"));
        Path traversal = temporary.resolve("traversal.zip");
        try (OutputStream output = Files.newOutputStream(traversal); ZipOutputStream zip = new ZipOutputStream(output)) {
            put(zip, "demo/SKILL.md", "---\nname: demo\ndescription: demo\n---\nbody\n");
            put(zip, "../escape", "bad");
        }

        assertThatThrownBy(() -> catalog.installArchive(traversal, false,
                new Source("local-archive", "fixture", "", "local")))
                .isInstanceOf(SkillCatalogException.class)
                .extracting(exception -> ((SkillCatalogException) exception).code())
                .isEqualTo("ARCHIVE_PATH_UNSAFE");
        assertThat(temporary.resolve("escape")).doesNotExist();
    }

    @Test
    void archiveWithSingleRootIsFlattenedAndInstalled() throws IOException {
        Path archive = temporary.resolve("skill.zip");
        try (OutputStream output = Files.newOutputStream(archive); ZipOutputStream zip = new ZipOutputStream(output)) {
            put(zip, "nested/SKILL.md", "---\nname: zipped-skill\ndescription: demo\nversion: 1.2.3\n---\nbody\n");
            put(zip, "nested/scripts/run.py", "print('ok')\n");
        }
        SkillCatalog catalog = new SkillCatalog(temporary.resolve("workspace"));

        SkillCatalog.Entry entry = catalog.installArchive(archive, false,
                new Source("local-archive", "fixture", "abc", "local"));

        assertThat(entry.version()).isEqualTo("1.2.3");
        assertThat(catalog.skillsRoot().resolve("zipped-skill/scripts/run.py")).isRegularFile();
    }

    @Test
    void rejectedReplacementLeavesPublishedSkillUntouched() throws IOException {
        SkillCatalog catalog = new SkillCatalog(temporary.resolve("workspace"));
        Path original = validSkill("stable-skill");
        catalog.installDirectory(original, false, new Source("local", "original", "", "local"));
        Path invalid = temporary.resolve("invalid-replacement");
        Files.createDirectories(invalid);
        Files.writeString(invalid.resolve("SKILL.md"), "not frontmatter\n");

        assertThatThrownBy(() -> catalog.installDirectory(invalid, true,
                new Source("local", "replacement", "", "local")))
                .isInstanceOf(SkillCatalogException.class);
        assertThat(catalog.get("stable-skill").origin()).isEqualTo("original");
        assertThat(Files.readString(catalog.skillsRoot().resolve("stable-skill/SKILL.md")))
                .contains("stable-skill");
    }

    private Path validSkill(String name) throws IOException {
        Path source = temporary.resolve("source-" + name);
        Files.createDirectories(source);
        Files.writeString(source.resolve("SKILL.md"),
                "---\nname: " + name + "\ndescription: deterministic fixture\nversion: 1.0.0\n---\nbody\n");
        return source;
    }

    private static void put(ZipOutputStream zip, String name, String value) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
