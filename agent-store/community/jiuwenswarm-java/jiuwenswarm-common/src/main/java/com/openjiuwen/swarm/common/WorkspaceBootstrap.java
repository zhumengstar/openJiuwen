/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.function.Predicate;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initialize and migrate the JiuWenSwarm user workspace, mirroring
 * {@code prepare_workspace} and {@code init_user_workspace} in
 * {@code jiuwenswarm/common/utils.py}.
 *
 * <p>Templates are sourced from classpath resources ({@code /config.yaml},
 * {@code /agent/...}); in development (resources on disk) they are read from the
 * filesystem for parity with the Python package layout.
 *
 * @since 0.2.0
 */
public final class WorkspaceBootstrap {
    private WorkspaceBootstrap() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(WorkspaceBootstrap.class);
    private static final ResourceCatalog RESOURCE_CATALOG = new ResourceCatalog();
    private static final ResourceInstaller RESOURCE_INSTALLER = new ResourceInstaller(RESOURCE_CATALOG);

    /**
     * Bootstrap the user workspace from package resources.
     *
     * @param overwrite         {@code true} to force-clean legacy directories;
     *                          {@code false} to migrate/merge
     * @param preferredLanguage preferred language code ({@code zh}/{@code en}); may be {@code null}
     * @param workspaceDir      explicit workspace directory, or {@code null} for the default
     */
    public static void prepareWorkspace(boolean overwrite, String preferredLanguage, Path workspaceDir) {
        if (workspaceDir == null) {
            workspaceDir = Paths.getUserWorkspaceDir();
        }
        try {
            Files.createDirectories(workspaceDir);
        } catch (IOException e) {
            throw new SwarmException("Failed to create workspace dir " + workspaceDir, e);
        }

        LegacyMigration.migrateJiuwenclawWorkspaceToWorkspace(workspaceDir);

        Path oldHome = workspaceDir.resolve("agent").resolve("home");
        Path oldSkills = workspaceDir.resolve("agent").resolve("skills");
        Path oldMemory = workspaceDir.resolve("agent").resolve("memory");

        boolean legacyDirsExist = Files.exists(oldHome) || Files.exists(oldSkills) || Files.exists(oldMemory);
        if (legacyDirsExist && !overwrite) {
            LegacyMigration.migrateLegacyWorkspace(workspaceDir, preferredLanguage);
        } else if (overwrite) {
            deleteIfExists(oldHome);
            deleteIfExists(oldSkills);
            deleteIfExists(oldMemory);
        }

        Path configDestDir = workspaceDir.resolve("config");
        try {
            Files.createDirectories(configDestDir);
        } catch (IOException e) {
            throw new SwarmException("Failed to create config dir " + configDestDir, e);
        }

        copyResourceTo("config.yaml", configDestDir.resolve("config.yaml"), overwrite);
        copyResourceTo("builtin_rules.yaml", configDestDir.resolve("builtin_rules.yaml"), overwrite);

        String resolvedLang = resolvePreferredLanguage(configDestDir.resolve("config.yaml"), preferredLanguage);
        // Never overwrite a user's environment file, even during a template refresh.
        copyResourceTo(".env.template", configDestDir.resolve(".env"), false);

        Path agentRoot = workspaceDir.resolve("agent");
        mkdirsQuiet(agentRoot.resolve(".checkpoint"));
        mkdirsQuiet(agentRoot.resolve(".logs"));
        Path deepagentWorkspace = agentRoot.resolve("workspace");
        Path agentSkills = deepagentWorkspace.resolve("skills");
        Path agentMemory = deepagentWorkspace.resolve("memory");

        copyResourceTree("agent/workspace", deepagentWorkspace, overwrite,
                relative -> !fileName(relative).matches(".*_(ZH|EN)\\.md$")
                        && !relative.equals("skills")
                        && !relative.startsWith("skills/"));
        copyResourceTree("agent/workspace/memory", agentMemory, overwrite,
                relative -> !fileName(relative).matches(".*_(ZH|EN)\\.md$"));
        copyResourceTree("agent/workspace/skills", agentSkills, overwrite, ignored -> true);

        String suffix = "zh".equals(resolvedLang) ? "_ZH" : "_EN";
        copyMultilang(deepagentWorkspace, suffix);

        copyResourceTo("skills_state.json", agentSkills.resolve("skills_state.json"), false);
        try {
            Files.createDirectories(agentRoot.resolve("sessions"));
        } catch (IOException e) {
            LOG.warn("Failed to create sessions dir: {}", e.getMessage());
        }

        migrateConfigFromTemplate(configDestDir.resolve("config.yaml"));
        Config.setPreferredLanguageInConfigFile(configDestDir.resolve("config.yaml"), resolvedLang);
    }

    /**
     * Initialize {@code ~/.jiuwenswarm-java} from package or source resources.
     *
     * @param overwrite    {@code true} to force-clean the entire workspace; {@code false} to merge
     * @param workspaceDir explicit workspace directory, or {@code null} for the default
     * @return the initialized workspace directory, or {@code null} if cancelled
     */
    public static Path initUserWorkspace(boolean overwrite, Path workspaceDir) {
        if (workspaceDir == null) {
            workspaceDir = Paths.getUserWorkspaceDir();
        }
        // Non-interactive overwrite: caller must confirm externally.
        if (Files.exists(workspaceDir) && overwrite) {
            try {
                deleteTree(workspaceDir);
            } catch (IOException e) {
                LOG.error("[jiuwenswarm-init] Failed to remove workspace: {}", e.getMessage());
                return null;
            }
        }
        prepareWorkspace(overwrite, null, workspaceDir);
        return workspaceDir;
    }

    // ---------- helpers ----------

    private static String resolvePreferredLanguage(Path configYamlDest, String explicit) {
        if (explicit != null) {
            String lang = explicit.trim().toLowerCase();
            return "zh".equals(lang) || "en".equals(lang) ? lang : "zh";
        }
        if (Files.exists(configYamlDest)) {
            try {
                org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
                try (InputStream in = Files.newInputStream(configYamlDest)) {
                    Object loaded = yaml.load(in);
                    if (loaded instanceof java.util.Map<?, ?> map) {
                        Object v = map.get("preferred_language");
                        if (v != null) {
                            String lang = String.valueOf(v).trim().toLowerCase();
                            if ("zh".equals(lang) || "en".equals(lang)) {
                                return lang;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                LOG.error("Failed to load config.yaml: {}", e.getMessage());
            }
        }
        return "zh";
    }

    private static void copyMultilang(Path deepagentWorkspace, String suffix) {
        String[][] files = {
                {"AGENT" + suffix + ".md", "AGENT.md"},
                {"HEARTBEAT" + suffix + ".md", "HEARTBEAT.md"},
                {"IDENTITY" + suffix + ".md", "IDENTITY.md"},
                {"SOUL" + suffix + ".md", "SOUL.md"},
                {"memory/MEMORY" + suffix + ".md", "memory/MEMORY.md"},
        };
        for (String[] entry : files) {
            String resourcePath = "agent/workspace/" + entry[0];
            Path dest = deepagentWorkspace.resolve(entry[1]);
            if (!Files.exists(dest)) {
                copyResourceTo(resourcePath, dest, false);
            }
        }
    }

    static void copyResourceTo(String resourcePath, Path dest, boolean overwrite) {
        try {
            RESOURCE_INSTALLER.install(resourcePath, dest, overwrite);
        } catch (IOException e) {
            LOG.warn("Failed to copy classpath resource {} -> {}: {}", resourcePath, dest, e.getMessage());
        }
    }

    private static void copyResourceTree(String resourceDir, Path destDir, boolean overwrite,
            Predicate<String> includeRelativePath) {
        try {
            RESOURCE_INSTALLER.installTree(resourceDir, destDir, overwrite, includeRelativePath);
        } catch (IOException e) {
            LOG.warn("Failed to copy resource tree {} -> {}: {}", resourceDir, destDir, e.getMessage());
        }
    }

    private static void migrateConfigFromTemplate(Path userConfig) {
        Path temporary = null;
        try {
            temporary = Files.createTempFile(userConfig.getParent(), ".config-template-", ".yaml");
            RESOURCE_INSTALLER.install("config.yaml", temporary, true);
            Config.migrateConfigFromTemplate(temporary, userConfig);
        } catch (IOException e) {
            LOG.warn("Failed to migrate config from packaged template: {}", e.getMessage());
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException e) {
                    LOG.debug("Failed to remove temporary config template: {}", e.getMessage());
                }
            }
        }
    }

    private static String fileName(String relativePath) {
        int slash = relativePath.lastIndexOf('/');
        return slash < 0 ? relativePath : relativePath.substring(slash + 1);
    }

    private static void mkdirsQuiet(Path dir) {
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warn("Failed to create dir {}: {}", dir, e.getMessage());
        }
    }

    private static void deleteIfExists(Path p) {
        if (Files.exists(p)) {
            try {
                deleteTree(p);
                LOG.info("Removed old {}", p);
            } catch (IOException e) {
                LOG.warn("Failed to remove {}: {}", p, e.getMessage());
            }
        }
    }

    private static void deleteTree(Path dir) throws IOException {
        Files.walkFileTree(dir, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException exc) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes attrs) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    /** For test injection of an alternative home. */
    static Path requireNonNullElse(Path a, Path b) {
        return Objects.requireNonNullElse(a, b);
    }
}
