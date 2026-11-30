/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;

/**
 * Path escapes and links are rejected, the content digest ignores mtime but detects content and
 * tree changes, and republishing advances the markdown mtime.
 *
 * @since 2026-10-23
 */
class SkillPathSafetyTest {
    @TempDir
    Path temporary;

    @Test
    void derivesPortableStableNamesFromUntrustedIdsAndDisplayNames() {
        SkillPathSafety safety = new SkillPathSafety();
        String key = safety.directoryKey("test", "../../CON:untrusted-id");
        for (String display : new String[] {"CON", "..", "TEMP", "中文技能", "Very long ".repeat(40)}) {
            String name = safety.localName(display, key);
            assertTrue(name.matches("[a-z0-9-]+"));
            assertTrue(name.length() <= 64);
            assertTrue(name.endsWith(key));
            assertTrue(name.startsWith("sk-"));
        }
        assertNotEquals(key, safety.directoryKey("different-adapter", "../../CON:untrusted-id"));
        assertNotEquals(
                safety.localName("same", key), safety.localName("same", safety.directoryKey("test", "another-id")));
    }

    @Test
    void rejectsPortableTraversalAbsolutePathsAndOutsidePrefixes() {
        SkillPathSafety safety = new SkillPathSafety();
        for (
                String name
                : new String[] {"../escape", "a/../../escape", "/etc/passwd", "C:/Windows", "\\\\server\\share",
                "a\\..\\escape"}) {
            assertThrows(IllegalArgumentException.class, () -> safety.resolveRelative(temporary, name));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> safety.requireUnder(temporary, Path.of(temporary + "-outside").resolve("file")));
    }

    @Test
    void contentDigestIgnoresMtimeButDetectsTreeChanges() throws Exception {
        SkillPathSafety safety = new SkillPathSafety();
        Path root = SkillManifestStoreTest.skill(temporary.resolve("skill"), "description");
        String before = safety.inspectSkill(root).contentDigest();
        Files.setLastModifiedTime(root.resolve("SKILL.md"), FileTime.fromMillis(1000));
        assertEquals(before, safety.contentDigest(root));
        Files.createDirectory(root.resolve("resources"));
        assertNotEquals(before, safety.contentDigest(root));
        Files.delete(root.resolve("resources"));
        Files.writeString(root.resolve("script.txt"), "changed resource");
        assertNotEquals(before, safety.contentDigest(root));
    }

    @Test
    void contentDigestDetectsScriptExecutionPermissionChanges() throws Exception {
        Assumptions.assumeTrue(
                Files.getFileStore(temporary).supportsFileAttributeView("posix"),
                "Executable permission verification requires a POSIX filesystem");
        SkillPathSafety safety = new SkillPathSafety();
        Path root = SkillManifestStoreTest.skill(temporary.resolve("executable-skill"), "description");
        Path script = Files.writeString(root.resolve("script.sh"), "#!/bin/sh\necho hello\n");
        var permissions = EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE);
        Files.setPosixFilePermissions(script, permissions);
        String nonExecutable = safety.contentDigest(root);
        permissions.add(PosixFilePermission.OWNER_EXECUTE);
        Files.setPosixFilePermissions(script, permissions);
        String ownerExecutable = safety.contentDigest(root);
        assertNotEquals(nonExecutable, ownerExecutable);
        permissions.add(PosixFilePermission.GROUP_EXECUTE);
        Files.setPosixFilePermissions(script, permissions);
        assertNotEquals(ownerExecutable, safety.contentDigest(root));
        permissions.remove(PosixFilePermission.OWNER_EXECUTE);
        permissions.remove(PosixFilePermission.GROUP_EXECUTE);
        Files.setPosixFilePermissions(script, permissions);
        assertEquals(nonExecutable, safety.contentDigest(root));
    }

    @Test
    void rejectsNestedSkillRootsAndUnsafeYaml() throws Exception {
        SkillPathSafety safety = new SkillPathSafety();
        Path root = SkillManifestStoreTest.skill(temporary.resolve("skill"), "description");
        SkillManifestStoreTest.skill(root.resolve("nested"), "nested");
        assertThrows(IOException.class, () -> safety.inspectSkill(root));
        Path malformed = Files.createDirectory(temporary.resolve("malformed"));
        Files.writeString(malformed.resolve("SKILL.md"), "---\ndescription: []\n---\n");
        assertThrows(IOException.class, () -> safety.inspectSkill(malformed));
    }

    @Test
    void rejectsLinksEvenWhenTheirLexicalPathsRemainInsideTheRoot() throws Exception {
        SkillPathSafety safety = new SkillPathSafety();
        Path outside = Files.createDirectory(temporary.resolve("outside"));
        Path link = temporary.resolve("link");
        try {
            Files.createSymbolicLink(link, outside);
        } catch (IOException | UnsupportedOperationException error) {
            Assumptions.assumeTrue(false, "Symbolic link creation is unavailable on this host");
        }
        assertThrows(IllegalArgumentException.class, () -> safety.requireUnder(temporary, link.resolve("file")));
    }
}
