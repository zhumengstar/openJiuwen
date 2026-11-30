/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.otel;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.spec.ext.skill.SkillDirectoryBridge;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

/**
 * SkillAttributionResolver 的单元测试：两种 skill 目录形态、路径归属、分隔符归一、
 * 索引随桥快照重建。
 */
class SkillAttributionResolverTest {
    @TempDir
    Path tempDir;

    private final SkillAttributionResolver resolver = new SkillAttributionResolver();

    @AfterEach
    void clearBridge() {
        SkillDirectoryBridge.clear();
    }

    @Test
    void loadedSkillNames_containerRootListsSkillSubdirs() throws IOException {
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-a");
        makeSkill(skills, "dp-b");
        Files.createDirectories(skills.resolve("not-a-skill"));
        SkillDirectoryBridge.register(skills);
        assertThat(resolver.loadedSkillNames()).containsExactly("dp-a", "dp-b");
    }

    @Test
    void loadedSkillNames_concreteSkillDirUsesDirName() throws IOException {
        Path solo = tempDir.resolve("dp-solo");
        Files.createDirectories(solo);
        Files.writeString(solo.resolve("SKILL.md"), "---\ndescription: solo\n---\n");
        SkillDirectoryBridge.register(solo);
        assertThat(resolver.loadedSkillNames()).containsExactly("dp-solo");
    }

    @Test
    void resolve_matchesScriptPathUnderSkillDir() throws IOException {
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-knapsack");
        SkillDirectoryBridge.register(skills);
        String command = "python " + skills.toString().replace('\\', '/')
                + "/dp-knapsack/scripts/solve.py --capacity 50";
        assertThat(resolver.resolve(command)).contains("dp-knapsack");
    }

    @Test
    void resolve_backslashPathIsNormalized() throws IOException {
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-lis");
        SkillDirectoryBridge.register(skills);
        String command = "python " + skills + "\\dp-lis\\scripts\\solve.py";
        assertThat(resolver.resolve(command)).contains("dp-lis");
    }

    @Test
    void resolve_pathOutsideSkillDirsReturnsEmpty() throws IOException {
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-a");
        SkillDirectoryBridge.register(skills);
        assertThat(resolver.resolve("python /tmp/other/scripts/solve.py")).isEmpty();
        assertThat(resolver.resolve("no path here")).isEmpty();
    }

    @Test
    void resolve_nullAndBlankReturnEmpty() {
        assertThat(resolver.resolve(null)).isEmpty();
        assertThat(resolver.resolve("  ")).isEmpty();
    }

    @Test
    void indexRebuildsWhenBridgeSnapshotChanges() throws IOException {
        assertThat(resolver.loadedSkillNames()).isEmpty();
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "late-skill");
        SkillDirectoryBridge.register(skills);
        assertThat(resolver.loadedSkillNames()).containsExactly("late-skill");
        SkillDirectoryBridge.clear();
        assertThat(resolver.loadedSkillNames()).isEmpty();
    }

    @Test
    void resolve_firstMatchIsDeterministicAcrossSortedRoots() throws IOException {
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-a");
        makeSkill(skills, "dp-b");
        SkillDirectoryBridge.register(skills);
        String command = "python " + skills.toString().replace('\\', '/') + "/dp-b/scripts/solve.py";
        Optional<String> first = resolver.resolve(command);
        Optional<String> second = resolver.resolve(command);
        assertThat(first).isPresent();
        assertThat(first).isEqualTo(second);
    }

    @Test
    void staleIndexRescansAfterTtl() throws IOException {
        SkillAttributionResolver liveResolver = new SkillAttributionResolver(0L);
        Path skills = tempDir.resolve("skills");
        makeSkill(skills, "dp-a");
        SkillDirectoryBridge.register(skills);
        assertThat(liveResolver.loadedSkillNames()).containsExactly("dp-a");
        makeSkill(skills, "dp-late");
        assertThat(liveResolver.loadedSkillNames()).containsExactly("dp-a", "dp-late");
    }

    @Test
    void resolve_rootQualifiedAcrossInstanceRoots() throws IOException {
        Path skillsA = tempDir.resolve("scenario-a/skills");
        Path skillsB = tempDir.resolve("scenario-b/skills");
        makeSkill(skillsA, "dp-a");
        makeSkill(skillsB, "dp-b");
        SkillDirectoryBridge.register(skillsA);
        SkillDirectoryBridge.register(skillsB);
        String callB = "python " + skillsB.toString().replace('\\', '/') + "/dp-b/scripts/solve.py";
        assertThat(resolver.resolve(callB)).contains("dp-b");
        String callA = "python " + skillsA.toString().replace('\\', '/') + "/dp-a/scripts/solve.py";
        assertThat(resolver.resolve(callA)).contains("dp-a");
    }

    private static void makeSkill(Path root, String name) throws IOException {
        Path dir = root.resolve(name);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("SKILL.md"), "---\ndescription: " + name + "\n---\n");
    }
}
