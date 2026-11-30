/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import java.io.IOException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Filesystem path primitives for the JiuWenSwarm workspace, mirroring
 * {@code jiuwenswarm/common/utils.py}.
 *
 * <p>The root directory lives under {@code ~/.jiuwenswarm-java} (overridable via the
 * {@code JIUWENSWARM_JAVA_DATA_DIR} environment variable); the user home directory is
 * overridable via {@code JIUWENCLAW_HOME}. All getters cache after first
 * resolution.
 *
 * <p>Python's two-mode resolution (read config from the package when the user
 * workspace is not yet initialised) is preserved by anchoring every path under
 * the user workspace and letting {@link Config} / {@link LoggingSetup} fall back
 * to classpath resources when the corresponding file is absent.
 *
 * @since 0.2.0
 */
public final class Paths {
    private Paths() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(Paths.class);

    private static final String USER_HOME_ENV = "JIUWENCLAW_HOME";
    private static final String DATA_DIR_ENV = "JIUWENSWARM_JAVA_DATA_DIR";
    private static final String SWARM_DIR_NAME = ".jiuwenswarm-java";

    private static volatile Path userHome;
    private static volatile Path workspaceBaseDir;
    private static volatile Path configDir;
    private static volatile Path workspaceDir;
    private static volatile Path rootDir;
    private static volatile boolean initialized;
    private static volatile Boolean packageInstallation;

    // ---------- user home ----------

    /**
     * Get the current user home directory.
     *
     * <p>Priority: cached value, then {@code JIUWENCLAW_HOME}, then the JVM
     * {@code user.home} system property.
     *
     * @return the user home directory
     */
    public static Path getUserHome() {
        if (userHome != null) {
            return userHome;
        }
        String envHome = System.getenv(USER_HOME_ENV);
        if (envHome != null && !envHome.isEmpty()) {
            userHome = Path.of(envHome);
            return userHome;
        }
        userHome = Path.of(System.getProperty("user.home"));
        return userHome;
    }

    /**
     * Set a custom user home directory; subsequent path getters re-resolve.
     *
     * @param path        the new user home directory
     * @param initialized if {@code true}, skip cache reset (paths already set elsewhere)
     */
    public static void setUserHome(Path path, boolean initialized) {
        userHome = path;
        if (initialized) {
            return;
        }
        // All derived caches must be invalidated so getters re-resolve against
        // the new home (otherwise stale workspace/config dirs would leak across
        // a home override — important for tests and any runtime re-pointing).
        Paths.initialized = false;
        workspaceBaseDir = null;
        configDir = null;
        workspaceDir = null;
        rootDir = null;
    }

    // ---------- workspace base dir ----------

    /**
     * Get the user workspace directory ({@code ~/.jiuwenswarm-java} or custom path).
     *
     * <p>Priority: cached value, {@code JIUWENSWARM_JAVA_DATA_DIR}, then
     * {@code getUserHome()/.jiuwenswarm-java}. Also performs a one-time migration
     * from the legacy {@code ~/.jiuwenclaw} location when the new workspace is absent.
     *
     * @return the workspace base directory
     */
    public static Path getUserWorkspaceDir() {
        if (workspaceBaseDir != null) {
            return workspaceBaseDir;
        }
        String envWorkspace = System.getenv(DATA_DIR_ENV);
        if (envWorkspace != null && !envWorkspace.isEmpty()) {
            workspaceBaseDir = Path.of(envWorkspace);
            return workspaceBaseDir;
        }
        LegacyMigration.migrateFromJiuwenclawRoot();
        workspaceBaseDir = getUserHome().resolve(SWARM_DIR_NAME);
        return workspaceBaseDir;
    }

    // ---------- path resolution ----------

    private static synchronized void resolvePaths() {
        if (initialized) {
            return;
        }
        Path workspaceDirPath = getUserWorkspaceDir();
        LegacyMigration.migrateJiuwenclawWorkspaceToWorkspace(workspaceDirPath);

        Path userConfigDir = workspaceDirPath.resolve("config");
        Path userWorkspaceDir = workspaceDirPath.resolve("agent").resolve("workspace");
        rootDir = workspaceDirPath;
        configDir = userConfigDir;
        workspaceDir = userWorkspaceDir;
        try {
            Files.createDirectories(workspaceDir);
        } catch (IOException e) {
            LOG.warn("Failed to create agent workspace dir {}: {}", workspaceDir, e.getMessage());
        }
        initialized = true;
    }

    /** Get the config directory path ({@code ~/.jiuwenswarm-java/config}). */
    public static Path getConfigDir() {
        resolvePaths();
        return configDir;
    }

    /** Get the workspace directory path ({@code ~/.jiuwenswarm-java/agent/workspace}). */
    public static Path getWorkspaceDir() {
        resolvePaths();
        return workspaceDir;
    }

    /** Get the root directory path ({@code ~/.jiuwenswarm-java}). */
    public static Path getRootDir() {
        resolvePaths();
        return rootDir;
    }

    /** Get the agent root directory ({@code ~/.jiuwenswarm-java/agent}). */
    public static Path getAgentRootDir() {
        return getUserWorkspaceDir().resolve("agent");
    }

    /** Get the DeepAgent standard workspace ({@code agent/workspace}). */
    public static Path getAgentWorkspaceDir() {
        return getAgentRootDir().resolve("workspace");
    }

    /** Get the legacy agent home directory ({@code agent/home}). */
    public static Path getAgentHomeDir() {
        return getAgentRootDir().resolve("home");
    }

    /** Get the agent memory directory ({@code agent/workspace/memory}). */
    public static Path getAgentMemoryDir() {
        return getAgentWorkspaceDir().resolve("memory");
    }

    /** Get the agent skills directory ({@code agent/workspace/skills}). */
    public static Path getAgentSkillsDir() {
        return getAgentWorkspaceDir().resolve("skills");
    }

    /**
     * Get the fallback task workspace used when no project is bound.
     *
     * <p>Agent-owned data such as memory, skills, todo, and sessions stays directly
     * under {@link #getAgentWorkspaceDir()}. This directory is only the default cwd
     * / workspace boundary for user task artifacts when no project is selected.
     */
    public static Path getDefaultProjectWorkspaceDir() {
        return getAgentWorkspaceDir().resolve("projects");
    }

    /**
     * Get the no-project task workspace for a single conversation session.
     *
     * <p>Layout: {@code <agent-workspace>/projects/<session_id>}
     *
     * <p>{@code sessionId} is used when available so the same conversation keeps a
     * stable workspace. If it is missing during early adapter initialization, the
     * shared projects root is returned so no throwaway session directory is created.
     */
    public static Path getDefaultProjectSessionWorkspaceDir(String sessionId) {
        Path base = getDefaultProjectWorkspaceDir();
        String rawSession = sessionId == null ? "" : sessionId.trim();
        if (rawSession.isEmpty()) {
            try {
                Files.createDirectories(base);
            } catch (IOException e) {
                // best-effort
            }
            return base;
        }
        String safeSession = rawSession.replaceAll("[^A-Za-z0-9_.-]+", "_")
                .replaceAll("^[._-]+|[._-]+$", "");
        if (safeSession.isEmpty()) {
            try {
                Files.createDirectories(base);
            } catch (IOException e) {
                // best-effort
            }
            return base;
        }
        Path workspace = base.resolve(safeSession);
        try {
            Files.createDirectories(workspace);
        } catch (IOException e) {
            // best-effort
        }
        return workspace;
    }

    /**
     * Per-session runtime_state.yaml path under config dir.
     *
     * <p>Each session gets its own file to avoid concurrent sessions overwriting
     * each other's channel/mode/model/git fields. Falls back to {@code default}
     * when {@code sessionId} is blank.
     */
    public static Path getRuntimeStatePath(String sessionId) {
        String sid = (sessionId == null ? "" : sessionId.trim())
                .replaceAll("[^A-Za-z0-9_.-]", "_");
        if (sid.length() > 128) {
            sid = sid.substring(0, 128);
        }
        if (sid.isEmpty()) {
            sid = "default";
        }
        return getConfigDir().resolve("runtime_state").resolve(sid + ".yaml");
    }

    /** Get the interactions directory ({@code agent/workspace/interactions}). */
    public static Path getInteractionsDir() {
        return getAgentWorkspaceDir().resolve("interactions");
    }

    /** Canonical path for {@code cron_jobs.json} shared by gateway and agent server. */
    public static Path getCronJobsPath() {
        return getUserWorkspaceDir().resolve("agent").resolve("home").resolve("cron_jobs.json");
    }

    /** Get the DeepAgent todo directory ({@code agent/workspace/todo}). */
    public static Path getDeepagentTodoDir() {
        return getAgentWorkspaceDir().resolve("todo");
    }

    /** Get the DeepAgent messages directory ({@code agent/workspace/messages}). */
    public static Path getDeepagentMessagesDir() {
        return getAgentWorkspaceDir().resolve("messages");
    }

    /** Get the DeepAgent sub-agent directory ({@code agent/workspace/agents}). */
    public static Path getDeepagentAgentsDir() {
        return getAgentWorkspaceDir().resolve("agents");
    }

    /** Get the DeepAgent {@code HEARTBEAT.md} file path. */
    public static Path getDeepagentHeartbeatPath() {
        return getAgentWorkspaceDir().resolve("HEARTBEAT.md");
    }

    /** Get the DeepAgent {@code AGENT.md} file path. */
    public static Path getDeepagentAgentMdPath() {
        return getAgentWorkspaceDir().resolve("AGENT.md");
    }

    /** Get the DeepAgent {@code SOUL.md} file path. */
    public static Path getDeepagentSoulMdPath() {
        return getAgentWorkspaceDir().resolve("SOUL.md");
    }

    /** Get the DeepAgent {@code IDENTITY.md} file path. */
    public static Path getDeepagentIdentityMdPath() {
        return getAgentWorkspaceDir().resolve("IDENTITY.md");
    }

    /** Get the DeepAgent {@code USER.md} file path. */
    public static Path getDeepagentUserMdPath() {
        return getAgentWorkspaceDir().resolve("USER.md");
    }

    /** Get the built-in skills directory from package resources. */
    public static Path getBuiltinSkillsDir() {
        Path resourcesDir = findResourcesDir();
        if (resourcesDir != null) {
            Path primary = resourcesDir.resolve("agent").resolve("workspace").resolve("skills");
            if (Files.isDirectory(primary)) {
                return primary;
            }
            return resourcesDir.resolve("agent").resolve("skills");
        }
        // Packaged/JAR mode: best-effort installed skills directory.
        return getAgentWorkspaceDir().resolve("skills");
    }

    /** Get the agent sessions directory ({@code agent/sessions}). */
    public static Path getAgentSessionsDir() {
        return getAgentRootDir().resolve("sessions");
    }

    /** Get the checkpoint directory ({@code agent/.checkpoint}). */
    public static Path getCheckpointDir() {
        LegacyMigration.migrateLegacyCheckpointAndLogs();
        return getAgentRootDir().resolve(".checkpoint");
    }

    /** Get the logs directory ({@code agent/.logs}). */
    public static Path getLogsDir() {
        LegacyMigration.migrateLegacyCheckpointAndLogs();
        return getAgentRootDir().resolve(".logs");
    }

    /** Get the xiaoyi temp directory, creating it if absent. */
    public static Path getXyTmpDir() {
        Path xyTmpDir = getUserWorkspaceDir().resolve("tmp").resolve("xiaoyi");
        try {
            Files.createDirectories(xyTmpDir);
        } catch (IOException e) {
            LOG.warn("Failed to create xy tmp dir {}: {}", xyTmpDir, e.getMessage());
        }
        return xyTmpDir;
    }

    /** Get the {@code .env} file path ({@code config/.env}). */
    public static Path getEnvFile() {
        return getConfigDir().resolve(".env");
    }

    /** Get the {@code config.yaml} file path ({@code config/config.yaml}). */
    public static Path getConfigFile() {
        return getConfigDir().resolve("config.yaml");
    }

    /**
     * Start each process with free-search engines disabled unless reopened via
     * the config UI.
     */
    public static void resetFreeSearchRuntimeFlags() {
        System.setProperty("FREE_SEARCH_DDG_ENABLED", "false");
        System.setProperty("FREE_SEARCH_BING_ENABLED", "false");
    }

    // ---------- package / resources detection ----------

    /**
     * Detect whether the runtime is packaged (JAR) or running from sources.
     *
     * @return {@code true} when classpath resources live inside a JAR
     */
    public static boolean isPackageInstallation() {
        if (packageInstallation != null) {
            return packageInstallation;
        }
        URL url = classpathConfigResource();
        packageInstallation = (url != null && "jar".equals(url.getProtocol()));
        return packageInstallation;
    }

    /**
     * Locate the classpath resources directory on the filesystem.
     *
     * <p>In development mode (resources on disk under {@code target/classes})
     * this returns that directory; when packaged in a JAR it returns {@code null}
     * and callers must fall back to classpath stream reads.
     *
     * @return resources directory path, or {@code null} if unavailable
     */
    public static Path findResourcesDir() {
        URL url = classpathConfigResource();
        if (url == null || !"file".equals(url.getProtocol())) {
            return null;
        }
        try {
            return Path.of(url.toURI()).getParent();
        } catch (Exception e) {
            return null;
        }
    }

    private static URL classpathConfigResource() {
        URL url = Paths.class.getClassLoader().getResource("config.yaml");
        if (url == null) {
            url = Paths.class.getClassLoader().getResource("config/config.yaml");
        }
        return url;
    }
}
