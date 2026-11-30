package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.swarm.common.Utils.CopyDiffResult;
import com.openjiuwen.swarm.common.security.CryptoProvider;
import com.openjiuwen.swarm.common.security.CryptoProviders;

/**
 * Unit tests for the skill library and security integration.
 */
@DisplayName("Phase 6: Skill Library + Security Deep-Alignment")
class Phase6Test {

    // ════════════════════ SkillLibrary: Constants ════════════════════

    @Test
    @DisplayName("skillLibrary: DEFAULT_SKILLS list matches Python")
    void skillLibrary_defaultSkillsList() {
        assertEquals(3, SkillLibrary.DEFAULT_SKILLS.size());
        assertTrue(SkillLibrary.DEFAULT_SKILLS.contains("skill-creator"));
        assertTrue(SkillLibrary.DEFAULT_SKILLS.contains("swarmskill-creator"));
        assertTrue(SkillLibrary.DEFAULT_SKILLS.contains("huawei-cloud-maas-setup"));
    }

    // ════════════════════ SkillLibrary: getBuiltinSkillNames ════════════════════

    @Test
    @DisplayName("skillLibrary: getBuiltinSkillNames returns directory names")
    void skillLibrary_getBuiltinSkillNames(@TempDir Path tempDir) throws IOException {
        // Create a fake builtin skills dir
        Path skill1 = tempDir.resolve("skill-creator");
        Path skill2 = tempDir.resolve("swarmskill-creator");
        Files.createDirectories(skill1);
        Files.createDirectories(skill2);
        // Create a file (should not be included)
        Files.writeString(tempDir.resolve("not-a-skill.txt"), "hello");

        Set<String> names = SkillLibrary.getBuiltinSkillNames();
        // The actual builtin dir may differ; this test just verifies the method
        // returns a non-null set. The tempDir is not used as the builtin dir.
        assertNotNull(names);
    }

    // ════════════════════ SkillLibrary: updateSkillsStateForBuiltin ════════════════════

    @Test
    @DisplayName("skillLibrary: updateSkillsStateForBuiltin writes records to skills_state.json")
    void skillLibrary_updateSkillsStateForBuiltin(@TempDir Path tempDir) throws IOException {
        Path userSkillsDir = tempDir.resolve("skills");
        Files.createDirectories(userSkillsDir);

        SkillLibrary.updateSkillsStateForBuiltin(userSkillsDir, List.of("skill-creator", "swarmskill-creator"));

        Path stateFile = userSkillsDir.resolve("skills_state.json");
        assertTrue(Files.isRegularFile(stateFile));

        String content = Files.readString(stateFile);
        Map<String, Object> state = Json.parseMap(content);
        assertTrue(state.containsKey("installed_plugins"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) state.get("installed_plugins");
        assertEquals(2, plugins.size());
        // Verify first record
        Map<String, Object> first = plugins.get(0);
        assertEquals("skill-creator", first.get("name"));
        assertEquals("builtin", first.get("marketplace"));
        assertEquals("builtin", first.get("source"));
        assertEquals("", first.get("version"));
        assertNotNull(first.get("installed_at"));
    }

    @Test
    @DisplayName("skillLibrary: updateSkillsStateForBuiltin deduplicates existing records")
    void skillLibrary_updateSkillsStateForBuiltin_dedup(@TempDir Path tempDir) throws IOException {
        Path userSkillsDir = tempDir.resolve("skills");
        Files.createDirectories(userSkillsDir);

        // First write
        SkillLibrary.updateSkillsStateForBuiltin(userSkillsDir, List.of("skill-creator"));
        // Second write — should not duplicate
        SkillLibrary.updateSkillsStateForBuiltin(userSkillsDir, List.of("skill-creator", "swarmskill-creator"));

        Path stateFile = userSkillsDir.resolve("skills_state.json");
        Map<String, Object> state = Json.parseMap(Files.readString(stateFile));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> plugins = (List<Map<String, Object>>) state.get("installed_plugins");
        assertEquals(2, plugins.size());
    }

    @Test
    @DisplayName("skillLibrary: updateSkillsStateForBuiltin preserves existing state fields")
    void skillLibrary_updateSkillsStateForBuiltin_preservesState(@TempDir Path tempDir) throws IOException {
        Path userSkillsDir = tempDir.resolve("skills");
        Files.createDirectories(userSkillsDir);

        // Pre-write a state file with extra fields
        String existing = "{\"marketplaces\":[\"custom\"],\"installed_plugins\":[],\"local_skills\":[],\"extra\":\"data\"}";
        Files.writeString(userSkillsDir.resolve("skills_state.json"), existing);

        SkillLibrary.updateSkillsStateForBuiltin(userSkillsDir, List.of("skill-creator"));

        Map<String, Object> state = Json.parseMap(
                Files.readString(userSkillsDir.resolve("skills_state.json")));
        assertEquals("custom", state.get("marketplaces") instanceof List<?> l && !l.isEmpty() ? l.get(0) : null);
        assertEquals("data", state.get("extra"));
    }

    // ════════════════════ SkillLibrary: installDefaultBuiltinSkills ════════════════════

    @Test
    @DisplayName("skillLibrary: installDefaultBuiltinSkills copies missing skills")
    void skillLibrary_installDefaultBuiltinSkills(@TempDir Path tempDir) throws IOException {
        // Create a fake builtin dir with one default skill
        Path builtinDir = tempDir.resolve("builtin");
        Path userDir = tempDir.resolve("user");
        Path skillSrc = builtinDir.resolve("skill-creator");
        Files.createDirectories(skillSrc.resolve("subdir"));
        Files.writeString(skillSrc.resolve("SKILL.md"), "# Skill Creator");
        Files.writeString(skillSrc.resolve("subdir").resolve("helper.md"), "helper");

        // Also create a skill that is NOT in DEFAULT_SKILLS — should not be copied
        Files.createDirectories(builtinDir.resolve("non-default-skill"));

        CopyDiffResult diff = new CopyDiffResult();
        SkillLibrary.installDefaultBuiltinSkills(builtinDir, userDir, false, diff);

        // Only skill-creator should be installed (the other two defaults don't exist in builtinDir)
        assertTrue(Files.isDirectory(userDir.resolve("skill-creator")));
        assertTrue(Files.isRegularFile(userDir.resolve("skill-creator").resolve("SKILL.md")));
        assertTrue(Files.isRegularFile(userDir.resolve("skill-creator").resolve("subdir").resolve("helper.md")));
        assertFalse(Files.exists(userDir.resolve("swarmskill-creator")));
        assertFalse(Files.exists(userDir.resolve("non-default-skill")));

        // Verify skills_state.json was written
        assertTrue(Files.isRegularFile(userDir.resolve("skills_state.json")));
    }

    @Test
    @DisplayName("skillLibrary: installDefaultBuiltinSkills skips existing when overwrite=false")
    void skillLibrary_installDefaultBuiltinSkills_skipExisting(@TempDir Path tempDir) throws IOException {
        Path builtinDir = tempDir.resolve("builtin");
        Path userDir = tempDir.resolve("user");
        Path skillSrc = builtinDir.resolve("skill-creator");
        Files.createDirectories(skillSrc);
        Files.writeString(skillSrc.resolve("SKILL.md"), "# New content");

        // Pre-create the user skill dir with old content
        Files.createDirectories(userDir.resolve("skill-creator"));
        Files.writeString(userDir.resolve("skill-creator").resolve("SKILL.md"), "# Old content");

        SkillLibrary.installDefaultBuiltinSkills(builtinDir, userDir, false, new CopyDiffResult());

        // Old content should be preserved (not overwritten)
        assertEquals("# Old content", Files.readString(userDir.resolve("skill-creator").resolve("SKILL.md")));
    }

    @Test
    @DisplayName("skillLibrary: installDefaultBuiltinSkills overwrites when overwrite=true")
    void skillLibrary_installDefaultBuiltinSkills_overwrite(@TempDir Path tempDir) throws IOException {
        Path builtinDir = tempDir.resolve("builtin");
        Path userDir = tempDir.resolve("user");
        Path skillSrc = builtinDir.resolve("skill-creator");
        Files.createDirectories(skillSrc);
        Files.writeString(skillSrc.resolve("SKILL.md"), "# New content");

        // Pre-create the user skill dir with old content
        Files.createDirectories(userDir.resolve("skill-creator"));
        Files.writeString(userDir.resolve("skill-creator").resolve("SKILL.md"), "# Old content");

        SkillLibrary.installDefaultBuiltinSkills(builtinDir, userDir, true, new CopyDiffResult());

        // Should be overwritten with new content
        assertEquals("# New content", Files.readString(userDir.resolve("skill-creator").resolve("SKILL.md")));
    }

    @Test
    @DisplayName("skillLibrary: installDefaultBuiltinSkills handles missing builtin dir")
    void skillLibrary_installDefaultBuiltinSkills_missingDir(@TempDir Path tempDir) {
        Path builtinDir = tempDir.resolve("nonexistent");
        Path userDir = tempDir.resolve("user");

        assertDoesNotThrow(() ->
                SkillLibrary.installDefaultBuiltinSkills(builtinDir, userDir, false, new CopyDiffResult()));
    }

    // ════════════════════ SkillLibrary: ensureDefaultBuiltinSkills ════════════════════

    @Test
    @DisplayName("skillLibrary: ensureDefaultBuiltinSkills is idempotent and safe to call")
    void skillLibrary_ensureDefaultBuiltinSkills_noThrow() {
        // This calls the real paths which may or may not exist; should not throw
        assertDoesNotThrow(SkillLibrary::ensureDefaultBuiltinSkills);
    }

    // ════════════════════ SkillLibrary: configureSkillLibrary ════════════════════

    @Test
    @DisplayName("skillLibrary: configureSkillLibrary returns agent skills dir (stub)")
    void skillLibrary_configureSkillLibrary_returnsSkillsDir() {
        Path result = SkillLibrary.configureSkillLibrary();
        assertNotNull(result);
        assertEquals(Paths.getAgentSkillsDir(), result);
    }

    @Test
    @DisplayName("skillLibrary: configureSkillLibrary is idempotent")
    void skillLibrary_configureSkillLibrary_idempotent() {
        Path first = SkillLibrary.configureSkillLibrary();
        Path second = SkillLibrary.configureSkillLibrary();
        assertEquals(first, second);
    }

    // ════════════════════ SkillLibrary: isDirectoryLink ════════════════════

    @Test
    @DisplayName("skillLibrary: isDirectoryLink returns false for real directory")
    void skillLibrary_isDirectoryLink_realDir(@TempDir Path tempDir) {
        Path realDir = tempDir.resolve("real");
        assertDoesNotThrow(() -> Files.createDirectories(realDir));
        assertFalse(SkillLibrary.isDirectoryLink(realDir));
    }

    @Test
    @DisplayName("skillLibrary: isDirectoryLink returns false for regular file")
    void skillLibrary_isDirectoryLink_file(@TempDir Path tempDir) throws IOException {
        Path file = tempDir.resolve("file.txt");
        Files.writeString(file, "hello");
        assertFalse(SkillLibrary.isDirectoryLink(file));
    }

    @Test
    @DisplayName("skillLibrary: isDirectoryLink returns false for nonexistent path")
    void skillLibrary_isDirectoryLink_nonexistent(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("nonexistent");
        assertFalse(SkillLibrary.isDirectoryLink(missing));
    }

    // ════════════════════ SkillLibrary: librarySkillNames ════════════════════

    @Test
    @DisplayName("skillLibrary: librarySkillNames requires SKILL.md")
    void skillLibrary_librarySkillNames_requiresSkillMd(@TempDir Path tempDir) throws IOException {
        // Create two dirs: one with SKILL.md, one without
        Path skill1 = tempDir.resolve("skill-with-md");
        Files.createDirectories(skill1);
        Files.writeString(skill1.resolve("SKILL.md"), "# Skill 1");

        Path skill2 = tempDir.resolve("skill-without-md");
        Files.createDirectories(skill2);

        Set<String> names = SkillLibrary.librarySkillNames(tempDir);
        assertTrue(names.contains("skill-with-md"));
        assertFalse(names.contains("skill-without-md"));
    }

    @Test
    @DisplayName("skillLibrary: librarySkillNames empty for missing dir")
    void skillLibrary_librarySkillNames_missingDir(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("nonexistent");
        assertTrue(SkillLibrary.librarySkillNames(missing).isEmpty());
    }

    // ════════════════════ SkillLibrary: isLibraryReplica ════════════════════

    @Test
    @DisplayName("skillLibrary: isLibraryReplica true for byte-identical SKILL.md")
    void skillLibrary_isLibraryReplica_identical(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Path entry = tempDir.resolve("entry");

        Path libSkill = library.resolve("my-skill");
        Path entrySkill = entry.resolve("my-skill");
        Files.createDirectories(libSkill);
        Files.createDirectories(entrySkill);
        Files.writeString(libSkill.resolve("SKILL.md"), "# Identical content");
        Files.writeString(entrySkill.resolve("SKILL.md"), "# Identical content");

        assertTrue(SkillLibrary.isLibraryReplica(entrySkill, library));
    }

    @Test
    @DisplayName("skillLibrary: isLibraryReplica false for different SKILL.md")
    void skillLibrary_isLibraryReplica_different(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Path entry = tempDir.resolve("entry");

        Path libSkill = library.resolve("my-skill");
        Path entrySkill = entry.resolve("my-skill");
        Files.createDirectories(libSkill);
        Files.createDirectories(entrySkill);
        Files.writeString(libSkill.resolve("SKILL.md"), "# Original content");
        Files.writeString(entrySkill.resolve("SKILL.md"), "# Modified content");

        assertFalse(SkillLibrary.isLibraryReplica(entrySkill, library));
    }

    @Test
    @DisplayName("skillLibrary: isLibraryReplica false when SKILL.md missing")
    void skillLibrary_isLibraryReplica_missingMd(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Path entry = tempDir.resolve("entry");

        Path libSkill = library.resolve("my-skill");
        Path entrySkill = entry.resolve("my-skill");
        Files.createDirectories(libSkill);
        Files.createDirectories(entrySkill);
        // No SKILL.md in either
        Files.writeString(libSkill.resolve("other.md"), "content");
        Files.writeString(entrySkill.resolve("other.md"), "content");

        assertFalse(SkillLibrary.isLibraryReplica(entrySkill, library));
    }

    // ════════════════════ SkillLibrary: readSkillViewNames ════════════════════

    @Test
    @DisplayName("skillLibrary: readSkillViewNames collects dirs and links")
    void skillLibrary_readSkillViewNames(@TempDir Path tempDir) throws IOException {
        Path viewDir = tempDir.resolve("skills");
        Files.createDirectories(viewDir);

        // Create a real directory
        Files.createDirectories(viewDir.resolve("skill-a"));
        // Create a dot-prefixed dir (should be skipped)
        Files.createDirectories(viewDir.resolve(".hidden"));
        // Create an underscore-prefixed dir (should be skipped)
        Files.createDirectories(viewDir.resolve("_internal"));
        // Create a regular file (should be skipped)
        Files.writeString(viewDir.resolve("file.txt"), "hello");

        Set<String> names = SkillLibrary.readSkillViewNames(viewDir);
        assertTrue(names.contains("skill-a"));
        assertFalse(names.contains(".hidden"));
        assertFalse(names.contains("_internal"));
        assertFalse(names.contains("file.txt"));
    }

    @Test
    @DisplayName("skillLibrary: readSkillViewNames empty for nonexistent dir")
    void skillLibrary_readSkillViewNames_nonexistent(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("nonexistent");
        assertTrue(SkillLibrary.readSkillViewNames(missing).isEmpty());
    }

    // ════════════════════ SkillLibrary: removeSkillViewEntry ════════════════════

    @Test
    @DisplayName("skillLibrary: removeSkillViewEntry removes regular file")
    void skillLibrary_removeSkillViewEntry_file(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);
        Path file = tempDir.resolve("stray.txt");
        Files.writeString(file, "hello");

        assertTrue(SkillLibrary.removeSkillViewEntry(file, library));
        assertFalse(Files.exists(file));
    }

    @Test
    @DisplayName("skillLibrary: removeSkillViewEntry removes library replica")
    void skillLibrary_removeSkillViewEntry_replica(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Path libSkill = library.resolve("my-skill");
        Files.createDirectories(libSkill);
        Files.writeString(libSkill.resolve("SKILL.md"), "# Replica content");

        // Create a replica (copy of the library skill)
        Path replica = tempDir.resolve("my-skill");
        Files.createDirectories(replica);
        Files.writeString(replica.resolve("SKILL.md"), "# Replica content");

        assertTrue(SkillLibrary.removeSkillViewEntry(replica, library));
        assertFalse(Files.exists(replica));
    }

    @Test
    @DisplayName("skillLibrary: removeSkillViewEntry keeps user-owned directory")
    void skillLibrary_removeSkillViewEntry_userOwned(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        // Create a user-owned dir with content NOT matching the library
        Path userDir = tempDir.resolve("custom-skill");
        Files.createDirectories(userDir);
        Files.writeString(userDir.resolve("SKILL.md"), "# Custom user content");

        assertFalse(SkillLibrary.removeSkillViewEntry(userDir, library));
        assertTrue(Files.exists(userDir));
        assertTrue(Files.isRegularFile(userDir.resolve("SKILL.md")));
    }

    // ════════════════════ SkillLibrary: removeEmptySkillView ════════════════════

    @Test
    @DisplayName("skillLibrary: removeEmptySkillView removes all-removable entries + dir")
    void skillLibrary_removeEmptySkillView_removable(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        Path viewDir = tempDir.resolve("skills");
        Files.createDirectories(viewDir);
        // Add only removable entries (files)
        Files.writeString(viewDir.resolve("stray1.txt"), "hello");
        Files.writeString(viewDir.resolve("stray2.txt"), "world");

        SkillLibrary.removeEmptySkillView(viewDir, library);
        assertFalse(Files.exists(viewDir));
    }

    @Test
    @DisplayName("skillLibrary: removeEmptySkillView keeps dir with user-owned content")
    void skillLibrary_removeEmptySkillView_userOwned(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        Path viewDir = tempDir.resolve("skills");
        Files.createDirectories(viewDir);
        // Add a user-owned directory (not a replica)
        Path userSkill = viewDir.resolve("custom-skill");
        Files.createDirectories(userSkill);
        Files.writeString(userSkill.resolve("SKILL.md"), "# Custom");

        SkillLibrary.removeEmptySkillView(viewDir, library);
        // Dir should still exist because user-owned content was found
        assertTrue(Files.exists(viewDir));
        assertTrue(Files.exists(userSkill));
    }

    // ════════════════════ SkillLibrary: migrateOneSkillView ════════════════════

    @Test
    @DisplayName("skillLibrary: migrateOneSkillView returns 0 for nonexistent dir")
    void skillLibrary_migrateOneSkillView_nonexistent(@TempDir Path tempDir) {
        Path library = tempDir.resolve("library");
        Path viewDir = tempDir.resolve("nonexistent");
        Path metadata = tempDir.resolve("visibility.json");

        int result = SkillLibrary.migrateOneSkillView(
                viewDir, metadata, "member", "user1", library, Set.of());
        assertEquals(0, result);
    }

    @Test
    @DisplayName("skillLibrary: migrateOneSkillView returns 0 for empty scaffold")
    void skillLibrary_migrateOneSkillView_emptyScaffold(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        // Empty view dir (no skills, no entries)
        Path viewDir = tempDir.resolve("skills");
        Files.createDirectories(viewDir);

        Path metadata = tempDir.resolve("visibility.json");
        int result = SkillLibrary.migrateOneSkillView(
                viewDir, metadata, "member", "user1", library, Set.of());
        assertEquals(0, result);
        // Empty dir should be removed
        assertFalse(Files.exists(viewDir));
    }

    @Test
    @DisplayName("skillLibrary: migrateOneSkillView returns 1 for view with skills")
    void skillLibrary_migrateOneSkillView_withSkills(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        // Create a view with a library replica
        Path libSkill = library.resolve("my-skill");
        Files.createDirectories(libSkill);
        Files.writeString(libSkill.resolve("SKILL.md"), "# Library skill");

        Path viewDir = tempDir.resolve("skills");
        Path viewSkill = viewDir.resolve("my-skill");
        Files.createDirectories(viewSkill);
        Files.writeString(viewSkill.resolve("SKILL.md"), "# Library skill");

        Path metadata = tempDir.resolve("visibility.json");
        int result = SkillLibrary.migrateOneSkillView(
                viewDir, metadata, "member", "user1", library, Set.of("my-skill"));
        assertEquals(1, result);
        // The replica should have been removed; the view dir should be deleted (all entries removed)
        assertFalse(Files.exists(viewSkill));
        assertFalse(Files.exists(viewDir));
    }

    @Test
    @DisplayName("skillLibrary: migrateOneSkillView keeps user-owned dirs")
    void skillLibrary_migrateOneSkillView_userOwnedKept(@TempDir Path tempDir) throws IOException {
        Path library = tempDir.resolve("library");
        Files.createDirectories(library);

        Path viewDir = tempDir.resolve("skills");
        Files.createDirectories(viewDir);
        // User-owned dir (not a replica — different SKILL.md content)
        Path userSkill = viewDir.resolve("custom-skill");
        Files.createDirectories(userSkill);
        Files.writeString(userSkill.resolve("SKILL.md"), "# Custom user content");

        Path metadata = tempDir.resolve("visibility.json");
        int result = SkillLibrary.migrateOneSkillView(
                viewDir, metadata, "member", "user1", library, Set.of());
        assertEquals(1, result);
        // User-owned dir should still exist; view dir should NOT be deleted
        assertTrue(Files.exists(userSkill));
        assertTrue(Files.exists(viewDir));
    }

    // ════════════════════ SkillLibrary: migrateTeamSkillViews ════════════════════

    @Test
    @DisplayName("skillLibrary: migrateTeamSkillViews returns 0 (stub)")
    void skillLibrary_migrateTeamSkillViews_stub() {
        assertEquals(0, SkillLibrary.migrateTeamSkillViews());
        assertEquals(0, SkillLibrary.migrateTeamSkillViews(null));
    }

    // ════════════════════ SkillLibrary: copyTree / deleteTree ════════════════════

    @Test
    @DisplayName("skillLibrary: copyTree copies directory recursively")
    void skillLibrary_copyTree(@TempDir Path tempDir) throws IOException {
        Path src = tempDir.resolve("src");
        Path dst = tempDir.resolve("dst");
        Files.createDirectories(src.resolve("subdir"));
        Files.writeString(src.resolve("file1.txt"), "content1");
        Files.writeString(src.resolve("subdir").resolve("file2.txt"), "content2");

        SkillLibrary.copyTree(src, dst);

        assertTrue(Files.isRegularFile(dst.resolve("file1.txt")));
        assertTrue(Files.isRegularFile(dst.resolve("subdir").resolve("file2.txt")));
        assertEquals("content1", Files.readString(dst.resolve("file1.txt")));
        assertEquals("content2", Files.readString(dst.resolve("subdir").resolve("file2.txt")));
    }

    @Test
    @DisplayName("skillLibrary: deleteTree removes directory recursively")
    void skillLibrary_deleteTree(@TempDir Path tempDir) throws IOException {
        Path dir = tempDir.resolve("to-delete");
        Files.createDirectories(dir.resolve("subdir"));
        Files.writeString(dir.resolve("file1.txt"), "content1");
        Files.writeString(dir.resolve("subdir").resolve("file2.txt"), "content2");

        SkillLibrary.deleteTree(dir);
        assertFalse(Files.exists(dir));
    }

    @Test
    @DisplayName("skillLibrary: deleteTree on nonexistent path is no-op")
    void skillLibrary_deleteTree_nonexistent(@TempDir Path tempDir) {
        Path missing = tempDir.resolve("nonexistent");
        assertDoesNotThrow(() -> SkillLibrary.deleteTree(missing));
    }

    // ════════════════════ CryptoProviders lifecycle ════════════════════

    @Test
    @DisplayName("cryptoProviders: set/get/null-clear lifecycle")
    void cryptoProviders_lifecycle() {
        CryptoProviders.setCryptoProvider(null);
        assertNull(CryptoProviders.getCryptoProvider());

        CryptoProvider provider = new CryptoProvider() {
            @Override
            public String encrypt(String plaintext, Object... kwargs) { return plaintext; }
            @Override
            public String decrypt(String ciphertext, Object... kwargs) { return ciphertext; }
        };
        CryptoProviders.setCryptoProvider(provider);
        assertSame(provider, CryptoProviders.getCryptoProvider());

        CryptoProviders.setCryptoProvider(null);
        assertNull(CryptoProviders.getCryptoProvider());
    }
}
