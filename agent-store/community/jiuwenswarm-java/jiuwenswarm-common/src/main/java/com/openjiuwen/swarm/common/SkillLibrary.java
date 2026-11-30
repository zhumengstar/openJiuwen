/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.DosFileAttributes;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.SimpleFileVisitor;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.openjiuwen.swarm.common.Utils.CopyDiffResult;
import com.openjiuwen.swarm.common.Utils.TrackCopyDiff;

/**
 * Skill library management — default built-in skill installation and legacy
 * per-workspace skill view migration.
 *
 * <p>Implements the skill-library behavior from {@code jiuwenswarm/common/utils.py}
 * as a dedicated Java service.
 *
 * <p>The class has two functional groups:
 * <ul>
 *   <li><b>Default built-in skills</b> — {@link #ensureDefaultBuiltinSkills()}
 *       and {@link #installDefaultBuiltinSkills} copy the three default skills
 *       ({@code skill-creator}, {@code swarmskill-creator},
 *       {@code huawei-cloud-maas-setup}) from the package resources into the
 *       user skills directory and record them in {@code skills_state.json}.
 *   <li><b>Skill view migration</b> — helpers remove legacy per-workspace
 *       {@code skills/} views. Process-wide discovery and visibility metadata
 *       require the optional agent-teams integration.
 * </ul>
 *
 * @since 0.2.0
 */
public final class SkillLibrary {

    private static final Logger log = LoggerFactory.getLogger(SkillLibrary.class);

    /** The three default skills installed on first run. */
    public static final List<String> DEFAULT_SKILLS = List.of(
            "skill-creator", "swarmskill-creator", "huawei-cloud-maas-setup");

    /** Cached process-wide library directory. */
    private static Path cachedLibraryDir = null;

    private SkillLibrary() {
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Group 1: Default Built-in Skills Installation
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Get the set of built-in skill names (directory names in the built-in
     * skills directory, without checking for {@code SKILL.md}).
     *
     * <p>Mirrors {@code _get_builtin_skill_names} in {@code utils.py}.
     *
     * @return a set of skill directory names, or empty if the dir is missing
     */
    public static Set<String> getBuiltinSkillNames() {
        Path builtinDir = Paths.getBuiltinSkillsDir();
        Set<String> names = new HashSet<>();
        if (!Files.isDirectory(builtinDir)) {
            return names;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(builtinDir)) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry)) {
                    names.add(entry.getFileName().toString());
                }
            }
        } catch (IOException e) {
            // ignore — return what we have
        }
        return names;
    }

    /**
     * Update {@code skills_state.json} with records for newly installed
     * built-in skills.
     *
     * <p>Mirrors {@code _update_skills_state_for_builtin} in {@code utils.py}.
     * Reads (or creates) the state file, ensures an {@code installed_plugins}
     * list exists, appends a record for each skill not already present, then
     * writes back.
     *
     * @param userSkillsDir the user skills directory containing the state file
     * @param skillNames    the skill names to record
     */
    @SuppressWarnings("unchecked")
    public static void updateSkillsStateForBuiltin(Path userSkillsDir, List<String> skillNames) {
        Path stateFile = userSkillsDir.resolve("skills_state.json");

        Map<String, Object> state;
        if (Files.isRegularFile(stateFile)) {
            try {
                state = Json.parseMap(Files.readString(stateFile));
            } catch (Exception e) {
                log.warn("Failed to read skills state file, creating new: {}", e.getMessage());
                state = new LinkedHashMap<>();
                state.put("marketplaces", new ArrayList<>());
                state.put("installed_plugins", new ArrayList<>());
                state.put("local_skills", new ArrayList<>());
            }
        } else {
            state = new LinkedHashMap<>();
            state.put("marketplaces", new ArrayList<>());
            state.put("installed_plugins", new ArrayList<>());
            state.put("local_skills", new ArrayList<>());
        }

        // Ensure installed_plugins exists and is a list
        if (!(state.get("installed_plugins") instanceof List<?>)) {
            state.put("installed_plugins", new ArrayList<>());
        }

        List<Object> installedPlugins = (List<Object>) state.get("installed_plugins");
        Set<String> existingNames = new HashSet<>();
        for (Object item : installedPlugins) {
            if (item instanceof Map<?, ?> m && m.get("name") instanceof String n && !n.isEmpty()) {
                existingNames.add(n);
            }
        }

        String installedAt = Instant.now().toString();
        for (String skillName : skillNames) {
            if (!existingNames.contains(skillName)) {
                Map<String, Object> record = new LinkedHashMap<>();
                record.put("name", skillName);
                record.put("marketplace", "builtin");
                record.put("version", "");
                record.put("commit", "");
                record.put("source", "builtin");
                record.put("installed_at", installedAt);
                installedPlugins.add(record);
                log.info("Recorded default skill in state file: {}", skillName);
            }
        }

        try {
            Files.createDirectories(stateFile.getParent());
            String json = Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(state);
            Files.writeString(stateFile, json);
            log.info("Skills state file updated: {}", stateFile);
        } catch (IOException e) {
            log.error("Failed to save skills state file: {}", e.getMessage());
        }
    }

    /**
     * Install default built-in skills with optional overwrite and diff tracking.
     *
     * <p>Mirrors {@code _install_default_builtin_skills} in {@code utils.py}.
     * Copies each of the {@link #DEFAULT_SKILLS} from {@code builtinDir} to
     * {@code userSkillsDir}. When {@code overwrite} is true, existing dirs are
     * deleted and re-copied (tracked via {@link TrackCopyDiff}); otherwise
     * existing skills are skipped.
     *
     * @param builtinDir     source built-in skills directory
     * @param userSkillsDir  destination user skills directory
     * @param overwrite      whether to overwrite existing skills
     * @param cumulativeDiff cumulative diff to track (may be {@code null})
     */
    public static void installDefaultBuiltinSkills(
            Path builtinDir, Path userSkillsDir, boolean overwrite, CopyDiffResult cumulativeDiff) {
        if (!Files.isDirectory(builtinDir)) {
            log.warn("Built-in skills directory does not exist, skipping: {}", builtinDir);
            return;
        }

        try {
            Files.createDirectories(userSkillsDir);
        } catch (IOException e) {
            log.error("Failed to create user skills dir: {}", e.getMessage());
            return;
        }

        List<String> installedSkills = new ArrayList<>();

        for (String skillName : DEFAULT_SKILLS) {
            Path builtinSkillPath = builtinDir.resolve(skillName);
            Path userSkillPath = userSkillsDir.resolve(skillName);

            if (!Files.isDirectory(builtinSkillPath)) {
                log.warn("Built-in skill does not exist, skipping: {}", skillName);
                continue;
            }

            if (Files.exists(userSkillPath) && !overwrite) {
                log.info("Skill already exists, skipping: {}", skillName);
                continue;
            }

            try {
                TrackCopyDiff diff = new TrackCopyDiff(userSkillPath, cumulativeDiff, false, overwrite);
                diff.enter();
                try {
                    if (Files.exists(userSkillPath) && overwrite) {
                        deleteTree(userSkillPath);
                    }
                    copyTree(builtinSkillPath, userSkillPath);
                    log.info("Installed default skill: {}", skillName);
                    installedSkills.add(skillName);
                } finally {
                    diff.exit();
                }
            } catch (Exception e) {
                log.error("Failed to install default skill {}: {}", skillName, e.getMessage());
            }
        }

        if (!installedSkills.isEmpty()) {
            updateSkillsStateForBuiltin(userSkillsDir, installedSkills);
        }
    }

    /**
     * Ensure all default built-in skills are installed in the user skills
     * directory (idempotent, never overwrites).
     *
     * <p>Mirrors {@code ensure_default_builtin_skills} in {@code utils.py}.
     * Copies only skills that are missing; existing skills are never modified.
     * Safe to call on every startup.
     */
    public static void ensureDefaultBuiltinSkills() {
        Path builtinDir = Paths.getBuiltinSkillsDir();
        Path userSkillsDir = Paths.getAgentSkillsDir();

        if (!Files.isDirectory(builtinDir)) {
            log.warn("Built-in skills directory does not exist, skipping: {}", builtinDir);
            return;
        }

        try {
            Files.createDirectories(userSkillsDir);
        } catch (IOException e) {
            log.error("Failed to create user skills dir: {}", e.getMessage());
            return;
        }

        List<String> installedSkills = new ArrayList<>();
        for (String skillName : DEFAULT_SKILLS) {
            Path builtinSkillPath = builtinDir.resolve(skillName);
            Path userSkillPath = userSkillsDir.resolve(skillName);

            if (!Files.isDirectory(builtinSkillPath)) {
                log.warn("Built-in skill does not exist, skipping: {}", skillName);
                continue;
            }

            if (Files.exists(userSkillPath)) {
                continue;
            }

            try {
                copyTree(builtinSkillPath, userSkillPath);
                log.info("Backfilled default skill: {}", skillName);
                installedSkills.add(skillName);
            } catch (Exception e) {
                log.error("Failed to backfill default skill {}: {}", skillName, e.getMessage());
            }
        }

        if (!installedSkills.isEmpty()) {
            updateSkillsStateForBuiltin(userSkillsDir, installedSkills);
        }
    }

    // ═══════════════════════════════════════════════════════════════════
    //  Group 2: Skill View Migration
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Register the JiuWenSwarm skill library as the process-wide single library.
     *
     * <p>Returns {@link Paths#getAgentSkillsDir()} and caches the result. The
     * optional agent-teams integration may register the directory separately.
     *
     * @return the skills directory path
     */
    public static Path configureSkillLibrary() {
        Path skillsDir = Paths.getAgentSkillsDir();
        if (cachedLibraryDir != null && cachedLibraryDir.equals(skillsDir)) {
            return skillsDir;
        }
        log.warn("[SkillLibrary] openjiuwen paths unavailable, keeping default library");
        cachedLibraryDir = skillsDir;
        return skillsDir;
    }

    /**
     * Return whether a path entry is a symlink or a Windows reparse point
     * (junction).
     *
     * <p>Mirrors {@code _is_directory_link} in {@code utils.py}. Windows
     * directory junctions created by {@code mklink /J} are not detected by
     * {@link Files#isSymbolicLink} — they show up as ordinary directories
     * unless the reparse-point attribute is read.
     *
     * @param path the entry to inspect
     * @return true when the entry is a link rather than a real directory
     */
    public static boolean isDirectoryLink(Path path) {
        if (Files.isSymbolicLink(path)) {
            return true;
        }
        // Check Windows reparse point attribute (junctions)
        try {
            DosFileAttributes attrs = Files.readAttributes(path, DosFileAttributes.class,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS);
            return attrs.isOther(); // reparse points show as "other" on Windows
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Return the names of every valid skill directory in the shared library
     * (directories containing a {@code SKILL.md} file).
     *
     * <p>Mirrors {@code _library_skill_names} in {@code utils.py}. Note this
     * is stricter than {@link #getBuiltinSkillNames()} which does not check
     * for {@code SKILL.md}.
     *
     * @param library the skill library directory
     * @return a set of skill directory names; empty when the library is missing
     */
    public static Set<String> librarySkillNames(Path library) {
        Set<String> names = new HashSet<>();
        if (!Files.isDirectory(library)) {
            return names;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(library)) {
            for (Path entry : stream) {
                if (Files.isDirectory(entry) && Files.isRegularFile(entry.resolve("SKILL.md"))) {
                    names.add(entry.getFileName().toString());
                }
            }
        } catch (IOException e) {
            // Best-effort scan.
        }
        return names;
    }

    /**
     * Return whether a real directory is an untouched copy of a library skill.
     *
     * <p>Mirrors {@code _is_library_replica} in {@code utils.py}. Sandboxed
     * runtimes that forbid symlinks fall back to copying the skill directory;
     * those copies are indistinguishable from links except by content, and
     * they are the only real directories the migration is allowed to delete.
     *
     * @param entry   real directory inside a legacy view directory
     * @param library the single skill library directory
     * @return true when the library holds a skill of the same name and
     *         byte-identical {@code SKILL.md}
     */
    public static boolean isLibraryReplica(Path entry, Path library) {
        Path source = library.resolve(entry.getFileName());
        Path entryMd = entry.resolve("SKILL.md");
        Path sourceMd = source.resolve("SKILL.md");
        if (!Files.isRegularFile(entryMd) || !Files.isRegularFile(sourceMd)) {
            return false;
        }
        try {
            return Files.size(entryMd) == Files.size(sourceMd)
                    && java.util.Arrays.equals(Files.readAllBytes(entryMd), Files.readAllBytes(sourceMd));
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * Return the skill names a legacy view directory exposed.
     *
     * <p>Mirrors {@code _read_skill_view_names} in {@code utils.py}. Reports
     * every directory-shaped entry (links, junctions, and real dirs alike),
     * skipping dot/underscore-prefixed names.
     *
     * @param viewDir legacy {@code skills/} directory of a team or member workspace
     * @return a set of skill names
     */
    public static Set<String> readSkillViewNames(Path viewDir) {
        Set<String> names = new HashSet<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(viewDir)) {
            for (Path entry : stream) {
                String name = entry.getFileName().toString();
                if (name.startsWith(".") || name.startsWith("_")) {
                    continue;
                }
                if (isDirectoryLink(entry) || Files.isDirectory(entry)) {
                    names.add(name);
                }
            }
        } catch (IOException e) {
            // Best-effort scan.
        }
        return names;
    }

    /**
     * Remove one legacy view entry, never a real directory the user owns.
     *
     * <p>Mirrors {@code _remove_skill_view_entry} in {@code utils.py}. Only
     * symlinks, Windows junctions/reparse points, regular files, and
     * byte-identical library replicas are removable. Any other real directory
     * is kept — it's a skill somebody put there by hand.
     *
     * @param entry   entry inside a legacy view directory
     * @param library the single skill library directory
     * @return true when the entry was removed
     */
    public static boolean removeSkillViewEntry(Path entry, Path library) {
        try {
            if (Files.isSymbolicLink(entry)) {
                Files.delete(entry);
                return true;
            }
            if (isDirectoryLink(entry)) {
                // Junction: Files.delete detaches the link and leaves the target intact.
                Files.delete(entry);
                return true;
            }
            if (Files.isRegularFile(entry)) {
                Files.delete(entry);
                return true;
            }
            if (Files.isDirectory(entry) && isLibraryReplica(entry, library)) {
                deleteTree(entry);
                return true;
            }
        } catch (IOException e) {
            log.warn("[SkillViewMigration] failed to remove legacy view entry {}: {}", entry, e.getMessage());
            return false;
        }
        log.info("[SkillViewMigration] kept user-owned directory: {}", entry);
        return false;
    }

    /**
     * Drop a {@code skills/} directory that exposes no skill.
     *
     * <p>Mirrors {@code _remove_empty_skill_view} in {@code utils.py}. Removes
     * every entry via {@link #removeSkillViewEntry}; if any entry is
     * user-owned, stops early and leaves the view intact. If all entries were
     * removed, deletes the now-empty view directory.
     *
     * @param viewDir the {@code skills/} directory of a team or member workspace
     * @param library the single skill library directory
     */
    public static void removeEmptySkillView(Path viewDir, Path library) {
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(viewDir)) {
            stream.forEach(entries::add);
        } catch (IOException e) {
            log.warn("[SkillViewMigration] failed to scan {}: {}", viewDir, e.getMessage());
            return;
        }
        for (Path entry : entries) {
            if (!removeSkillViewEntry(entry, library)) {
                return;
            }
        }
        try {
            Files.delete(viewDir);
        } catch (IOException e) {
            log.warn("[SkillViewMigration] failed to remove empty view dir {}: {}", viewDir, e.getMessage());
        }
    }

    /**
     * Migrate one legacy view directory into visibility metadata and drop it.
     *
     * <p>Mirrors {@code _migrate_one_skill_view} in {@code utils.py}. Metadata
     * is written before anything is deleted: a partial cleanup then leaves a
     * correct document behind and the next run simply retries the removal.
     * A directory that exposes no skill at all is a bare scaffold — it is
     * still removed, but nothing is seeded from it and it is not counted as
     * a migrated view.
     *
     * <p>Visibility metadata seeding requires the optional agent-teams
     * integration. Without it, migration still removes obsolete view entries
     * and logs that metadata was not written.
     *
     * @param viewDir      legacy {@code skills/} directory of the workspace
     * @param metadataPath target {@code skills-visibility.json} path
     * @param scope        {@code "member"} or {@code "team"}
     * @param entityId     member name or team name
     * @param library      the single skill library directory
     * @param libraryNames skill names currently in the shared library
     * @return 1 when the workspace still carried a legacy view directory, 0 otherwise
     */
    public static int migrateOneSkillView(
            Path viewDir, Path metadataPath, String scope, String entityId,
            Path library, Set<String> libraryNames) {
        if (!Files.isDirectory(viewDir)) {
            return 0;
        }

        Set<String> viewNames = readSkillViewNames(viewDir);
        if (viewNames.isEmpty()) {
            removeEmptySkillView(viewDir, library);
            return 0;
        }

        // Visibility metadata requires the optional agent-teams integration.
        log.warn("[SkillViewMigration] visibility metadata seeding skipped (openjiuwen unavailable): {}",
                metadataPath);

        int kept = 0;
        List<Path> entries = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(viewDir)) {
            stream.forEach(entries::add);
        } catch (IOException e) {
            log.warn("[SkillViewMigration] failed to scan {}: {}", viewDir, e.getMessage());
            return 1;
        }
        for (Path entry : entries) {
            if (!removeSkillViewEntry(entry, library)) {
                kept++;
            }
        }
        if (kept == 0) {
            try {
                Files.delete(viewDir);
            } catch (IOException e) {
                log.warn("[SkillViewMigration] failed to remove empty view dir {}: {}", viewDir, e.getMessage());
            }
        }
        log.info("[SkillViewMigration] migrated {} view: names={} kept={} -> {}",
                scope, viewNames.size(), kept, metadataPath);
        return 1;
    }

    /**
     * Convert legacy per-workspace skill view directories into visibility
     * metadata.
     *
     * <p>Mirrors {@code migrate_team_skill_views} in {@code utils.py}. Scans
     * the teams home for team subdirectories, and for each team migrates the
     * team-scoped view ({@code team-workspace/skills}) and member-scoped views
     * ({@code workspaces/<member>_workspace/skills}).
     *
     * <p>Returns zero when the optional agent-teams home and visibility-path
     * providers are unavailable.
     *
     * @param libraryDir the single skill library, or {@code null} to default to
     *                   {@link Paths#getAgentSkillsDir()}
     * @return number of workspaces that carried a legacy view directory
     */
    public static int migrateTeamSkillViews(Path libraryDir) {
        Path library = libraryDir != null ? libraryDir : Paths.getAgentSkillsDir();
        log.warn("[SkillViewMigration] openjiuwen skill visibility unavailable");
        return 0;
    }

    /** Overload with {@code libraryDir = null}. */
    public static int migrateTeamSkillViews() {
        return migrateTeamSkillViews(null);
    }

    // ═══════════════════════════════════════════════════════════════════
    //  File tree helpers
    // ═══════════════════════════════════════════════════════════════════

    /**
     * Recursively copy a directory tree, creating parent directories as needed.
     *
     * @param src source directory (must exist)
     * @param dst destination directory (will be created)
     */
    static void copyTree(Path src, Path dst) throws IOException {
        Files.createDirectories(dst);
        Files.walkFileTree(src, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Path target = dst.resolve(src.relativize(dir));
                Files.createDirectories(target);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Path target = dst.resolve(src.relativize(file));
                Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /**
     * Recursively delete a directory tree, ignoring errors.
     *
     * @param dir the directory to delete
     */
    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                    Files.delete(d);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.delete(file);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // best effort
        }
    }
}
