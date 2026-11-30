/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.Comparator;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Migrations from legacy JiuwenClaw layouts to the current DeepAgent workspace
 * layout, mirroring {@code _migrate_*} helpers in
 * {@code jiuwenclaw/common/utils.py}.
 *
 * <p>All methods are idempotent and safe to call on the new layout.
 *
 * @since 0.2.0
 */
final class LegacyMigration {
    private LegacyMigration() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(LegacyMigration.class);

    private static final Pattern DATE_MD_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}\\.md$");
    private static volatile boolean legacyMigrationDone;

    // ---------- root migration ----------

    /**
     * One-time migration from {@code ~/.jiuwenclaw} to {@code ~/.jiuwenswarm-java}.
     *
     * <p>Skipped if either the old root is absent or the new root already exists.
     *
     * @return {@code true} if the migration was performed
     */
    static synchronized boolean migrateFromJiuwenclawRoot() {
        Path oldRoot = Paths.getUserHome().resolve(".jiuwenclaw");
        Path newRoot = Paths.getUserHome().resolve(".jiuwenswarm-java");
        if (!Files.exists(oldRoot)) {
            return false;
        }
        if (Files.exists(newRoot)) {
            LOG.info("[migration] Both .jiuwenclaw and .jiuwenswarm-java exist, skipping migration");
            return false;
        }
        LOG.info("[migration] Migrating from {} to {}", oldRoot, newRoot);
        try {
            moveTree(oldRoot, newRoot);
            LOG.info("[migration] Migration completed: {} -> {}", oldRoot, newRoot);
            return true;
        } catch (IOException e) {
            LOG.error("[migration] Failed to migrate from .jiuwenclaw to .jiuwenswarm-java: {}", e.getMessage());
            return false;
        }
    }

    // ---------- jiuwenclaw_workspace → workspace ----------

    /**
     * Migrate the legacy {@code agent/jiuwenclaw_workspace} directory to
     * {@code agent/workspace}, merging when both exist.
     *
     * @param workspaceDir the workspace root ({@code ~/.jiuwenswarm-java})
     */
    static void migrateJiuwenclawWorkspaceToWorkspace(Path workspaceDir) {
        Path oldWorkspace = workspaceDir.resolve("agent").resolve("jiuwenclaw_workspace");
        Path newWorkspace = workspaceDir.resolve("agent").resolve("workspace");
        if (!Files.exists(oldWorkspace)) {
            return;
        }
        try {
            if (Files.exists(newWorkspace)) {
                LOG.info("[migration] Both jiuwenclaw_workspace and workspace exist, merging...");
                mergeTree(oldWorkspace, newWorkspace);
                deleteTree(oldWorkspace);
                LOG.info("[migration] Merged and removed: {}", oldWorkspace);
            } else {
                moveTree(oldWorkspace, newWorkspace);
                LOG.info("[migration] Renamed: {} -> {}", oldWorkspace, newWorkspace);
            }
        } catch (IOException e) {
            LOG.warn("[migration] Failed jiuwenclaw_workspace migration: {}", e.getMessage());
        }
    }

    // ---------- legacy workspace (pre-DeepAgent) ----------

    /**
     * Migrate from the pre-DeepAgent layout (home/skills/memory scattered under
     * {@code agent/}) into the unified {@code agent/workspace}.
     *
     * @param workspaceDir      the workspace root ({@code ~/.jiuwenswarm-java})
     * @param preferredLanguage  preferred language code ({@code zh}/{@code en})
     */
    static void migrateLegacyWorkspace(Path workspaceDir, String preferredLanguage) {
        LOG.info("Migrating from legacy layout: {}", workspaceDir);
        Path oldHome = workspaceDir.resolve("agent").resolve("home");
        Path oldSkills = workspaceDir.resolve("agent").resolve("skills");
        Path oldMemory = workspaceDir.resolve("agent").resolve("memory");
        Path newWorkspace = workspaceDir.resolve("agent").resolve("workspace");
        try {
            Files.createDirectories(newWorkspace);
        } catch (IOException e) {
            LOG.warn("Failed to create new workspace: {}", e.getMessage());
        }

        try {
            migrateHomeFiles(oldHome, newWorkspace);
        } catch (IOException e) {
            LOG.warn("Failed to migrate home files: {}", e.getMessage());
        }
        try {
            migrateSkills(oldSkills, newWorkspace);
        } catch (IOException e) {
            LOG.warn("Failed to migrate skills: {}", e.getMessage());
        }
        try {
            migrateMemory(oldMemory, newWorkspace);
        } catch (IOException e) {
            LOG.warn("Failed to migrate memory: {}", e.getMessage());
        }
        try {
            migrateCronJobs(oldHome, workspaceDir);
        } catch (IOException e) {
            LOG.warn("Failed to migrate cron_jobs.json: {}", e.getMessage());
        }

        try {
            if (Files.exists(oldHome)) {
                deleteTree(oldHome);
                LOG.info("Removed old home: {}", oldHome);
            }
            if (Files.exists(oldSkills)) {
                deleteTree(oldSkills);
                LOG.info("Removed old skills: {}", oldSkills);
            }
            if (Files.exists(oldMemory)) {
                deleteTree(oldMemory);
                LOG.info("Removed old memory: {}", oldMemory);
            }
        } catch (IOException e) {
            LOG.warn("Failed to remove some old directories: {}", e.getMessage());
        }
        LOG.info("Migration completed: {}", newWorkspace);
    }

    private static void migrateHomeFiles(Path oldHome, Path newWorkspace) throws IOException {
        if (!Files.exists(oldHome)) {
            return;
        }
        Path oldHeartbeat = oldHome.resolve("HEARTBEAT.md");
        Path newHeartbeat = newWorkspace.resolve("HEARTBEAT.md");
        if (Files.exists(oldHeartbeat) && !Files.exists(newHeartbeat)) {
            Files.copy(oldHeartbeat, newHeartbeat);
            LOG.info("Migrated HEARTBEAT.md from home");
        }

        Path oldPrinciple = oldHome.resolve("PRINCIPLE.md");
        Path oldTone = oldHome.resolve("TONE.md");
        Path newSoul = newWorkspace.resolve("SOUL.md");
        if (!Files.exists(newSoul) && (Files.exists(oldPrinciple) || Files.exists(oldTone))) {
            StringBuilder soul = new StringBuilder("# Agent Soul\n\n");
            if (Files.exists(oldPrinciple)) {
                soul.append("## Principles\n\n")
                        .append(Files.readString(oldPrinciple))
                        .append("\n\n");
            }
            if (Files.exists(oldTone)) {
                soul.append("## Tone\n\n")
                        .append(Files.readString(oldTone))
                        .append("\n\n");
            }
            Files.writeString(newSoul, soul.toString());
            LOG.info("Merged PRINCIPLE.md and TONE.md into SOUL.md");
        }
    }

    private static void migrateSkills(Path oldSkills, Path newWorkspace) throws IOException {
        Path newSkills = newWorkspace.resolve("skills");
        if (!Files.exists(oldSkills)) {
            return;
        }
        if (Files.exists(newSkills)) {
            deleteTree(newSkills);
        }
        mergeTree(oldSkills, newSkills);
        LOG.info("Migrated skills: {} -> {}", oldSkills, newSkills);

        // Remove stale built-in skill templates that should not survive into the migrated
        // workspace (mirrors _get_builtin_skill_names() in utils.py).
        java.util.Set<String> builtinNames = getBuiltinSkillNames();
        if (builtinNames.isEmpty()) {
            return;
        }
        java.util.Set<String> extra = java.util.Set.of("daily-report", "skill-creation");
        if (Files.isDirectory(newSkills)) {
            try (java.util.stream.Stream<Path> entries = Files.list(newSkills)) {
                for (Path skillDir : (Iterable<Path>) entries::iterator) {
                    String name = skillDir.getFileName().toString();
                    if (Files.isDirectory(skillDir) && (builtinNames.contains(name) || extra.contains(name))) {
                        deleteTree(skillDir);
                    }
                }
            }
        }
    }

    /**
     * Names of built-in skill directories shipped in package resources.
     *
     * <p>Mirrors Python {@code _get_builtin_skill_names()}.
     */
    private static java.util.Set<String> getBuiltinSkillNames() {
        Path dir = Paths.getBuiltinSkillsDir();
        java.util.Set<String> names = new java.util.HashSet<>();
        if (dir == null || !Files.isDirectory(dir)) {
            return names;
        }
        try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
            for (Path entry : (Iterable<Path>) entries::iterator) {
                if (Files.isDirectory(entry)) {
                    names.add(entry.getFileName().toString());
                }
            }
        } catch (IOException e) {
            LOG.warn("Failed to enumerate builtin skills at {}: {}", dir, e.getMessage());
        }
        return names;
    }

    private static void migrateMemory(Path oldMemory, Path newWorkspace) throws IOException {
        Path newMemory = newWorkspace.resolve("memory");
        Files.createDirectories(newMemory);
        if (!Files.exists(oldMemory)) {
            return;
        }
        Path oldUser = oldMemory.resolve("USER.md");
        Path newUser = newWorkspace.resolve("USER.md");
        if (Files.exists(oldUser) && !Files.exists(newUser)) {
            Files.copy(oldUser, newUser);
            LOG.info("Migrated USER.md from memory/ to workspace root");
        }

        Path dailyMemory = newMemory.resolve("daily_memory");
        Files.createDirectories(dailyMemory);

        if (Files.isDirectory(oldMemory)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(oldMemory)) {
                for (Path item : ds) {
                    String name = item.getFileName().toString();
                    if (name.equals("USER.md")) {
                        continue;
                    }
                    if (name.equals("MEMORY.md")) {
                        Path dest = newMemory.resolve("MEMORY.md");
                        if (!Files.exists(dest)) {
                            Files.copy(item, dest);
                            LOG.info("Migrated MEMORY.md");
                        }
                    } else if (Files.isRegularFile(item)) {
                        Path dest = DATE_MD_PATTERN.matcher(name).matches()
                                ? dailyMemory.resolve(name)
                                : newMemory.resolve(name);
                        if (!Files.exists(dest)) {
                            Files.copy(item, dest);
                            LOG.info("Migrated memory file: {}", name);
                        }
                    } else if (Files.isDirectory(item)) {
                        Path dest = newMemory.resolve(name);
                        if (!Files.exists(dest)) {
                            mergeTree(item, dest);
                            LOG.info("Migrated memory directory: {}", name);
                        }
                    }
                }
            }
        }
        LOG.info("Migrated memory: {} -> {}", oldMemory, newMemory);
    }

    private static void migrateCronJobs(Path oldHome, Path workspaceDir) throws IOException {
        Path oldCronJobs = oldHome.resolve("cron_jobs.json");
        Path gatewayDir = workspaceDir.resolve("gateway");
        Path newCronJobs = gatewayDir.resolve("cron_jobs.json");
        if (!Files.exists(oldCronJobs)) {
            return;
        }
        Files.createDirectories(gatewayDir);
        if (!Files.exists(newCronJobs)) {
            com.fasterxml.jackson.databind.ObjectMapper mapper = Json.MAPPER;
            try {
                Object data = mapper.readValue(oldCronJobs.toFile(), Object.class);
                if (data instanceof java.util.Map<?, ?> map) {
                    Object jobs = map.get("jobs");
                    if (jobs instanceof java.util.List<?> list) {
                        for (Object job : list) {
                            if (job instanceof java.util.Map<?, ?> jobMap
                                    && !jobMap.containsKey("expired")) {
                                @SuppressWarnings("unchecked")
                                java.util.Map<String, Object> mutable = (java.util.Map<String, Object>) job;
                                mutable.put("expired", false);
                            }
                        }
                    }
                }
                mapper.writerWithDefaultPrettyPrinter().writeValue(newCronJobs.toFile(), data);
                LOG.info("Migrated cron_jobs.json: {} -> {}", oldCronJobs, newCronJobs);
            } catch (IOException e) {
                Path backup = gatewayDir.resolve("cron_jobs.json.backup." + Instant.now().getEpochSecond());
                Files.copy(oldCronJobs, backup);
                LOG.warn("Both old and new cron_jobs.json exist. Kept new version, backed up old to {}", backup);
            }
        } else {
            Path backup = gatewayDir.resolve("cron_jobs.json.backup." + Instant.now().getEpochSecond());
            Files.copy(oldCronJobs, backup);
            LOG.warn("Both old and new cron_jobs.json exist. Kept new version, backed up old to {}", backup);
        }
    }

    // ---------- team file cleanup ----------

    /**
     * Clean up legacy Team-version files and directories.
     *
     * @param workspaceDir the workspace root ({@code ~/.jiuwenswarm-java})
     */
    static void cleanupTeamFiles(Path workspaceDir) {
        Path agentDir = workspaceDir.resolve("agent");
        Path legacyWorkspace = workspaceDir.resolve("workspace");
        if (Files.exists(legacyWorkspace)) {
            try {
                deleteTree(legacyWorkspace);
                LOG.info("[Cleanup] Removed legacy workspace directory: {}", legacyWorkspace);
            } catch (IOException e) {
                LOG.warn("[Cleanup] Failed to remove legacy workspace directory: {}", e.getMessage());
            }
        }
        Path legacyTeamData = agentDir.resolve("team_data");
        if (Files.exists(legacyTeamData)) {
            try {
                deleteTree(legacyTeamData);
                LOG.info("[Cleanup] Removed legacy team_data directory: {}", legacyTeamData);
            } catch (IOException e) {
                LOG.warn("[Cleanup] Failed to remove legacy team_data directory: {}", e.getMessage());
            }
        }
        deleteDbVariants(workspaceDir.resolve("team.db"));
        deleteDbVariants(agentDir.resolve("team.db"));
    }

    private static void deleteDbVariants(Path base) {
        for (String suffix : new String[]{"", "-wal", "-shm"}) {
            Path dbFile = base.resolveSibling(base.getFileName() + suffix);
            if (Files.exists(dbFile)) {
                try {
                    Files.deleteIfExists(dbFile);
                    LOG.info("[Cleanup] Removed legacy team database file: {}", dbFile);
                } catch (IOException e) {
                    LOG.warn("[Cleanup] Failed to remove legacy team database file: {}", e.getMessage());
                }
            }
        }
    }

    // ---------- checkpoint / logs migration ----------

    /**
     * One-time migration of {@code .checkpoint} and {@code .logs} from the
     * workspace root to {@code agent/}.
     */
    static synchronized void migrateLegacyCheckpointAndLogs() {
        if (legacyMigrationDone) {
            return;
        }
        legacyMigrationDone = true;
        Path workspace = Paths.getUserWorkspaceDir();
        Path agentRoot = workspace.resolve("agent");
        for (String name : new String[]{".checkpoint", ".logs"}) {
            Path legacy = workspace.resolve(name);
            Path newPath = agentRoot.resolve(name);
            if (Files.exists(legacy) && !Files.exists(newPath)) {
                try {
                    Files.createDirectories(agentRoot);
                    moveTree(legacy, newPath);
                } catch (IOException e) {
                    LOG.warn("Failed to migrate {} to agent/: {}", name, e.getMessage());
                }
            }
        }
    }

    // ---------- file tree helpers ----------

    private static void moveTree(Path src, Path dst) throws IOException {
        Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void deleteTree(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private static void mergeTree(Path src, Path dst) throws IOException {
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
                if (!Files.exists(target)) {
                    Files.copy(file, target);
                }
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
