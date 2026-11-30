/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness;

import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * Service for auto_harness mode integration with JiuwenSwarm Web.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.service.AutoHarnessService}.
 *
 * <p>Handles: repo URL resolution and cloning/updating, AutoHarnessConfig
 * construction, orchestrator creation and session streaming, chunk to
 * WebSocket event mapping, active run management with cancel support.
 *
 * <p>Risk decision 9: {@code openjiuwen.rsi.auto_harness} APIs
 * ({@code AutoHarnessConfig}, {@code AutoHarnessOrchestrator},
 * {@code create_auto_harness_orchestrator}, {@code ExtensionDesign},
 * {@code OptimizationTask}, {@code RuntimeExtensionArtifact}, etc.) are
 * not yet available in agent-core-java. The orchestrator, pipeline, and
 * streaming methods are stubbed with TODO markers. The self-contained parts
 * (config management, package operations, active run tracking, scheduled
 * task lifecycle) are fully translated.
 *
 * <p>Instantiated as member variable of JiuWenSwarmDeepAdapter for proper
 * lifecycle management.
 */
public class AutoHarnessService {

    private static final Logger LOG = LoggerFactory.getLogger(AutoHarnessService.class);

    private static final Path AUTO_HARNESS_DATA_DIR = Paths.getUserWorkspaceDir().resolve("auto-harness");
    private static final Path HARNESS_PACKAGES_FILE = AUTO_HARNESS_DATA_DIR.resolve("harness-packages.json");
    private static final String DEFAULT_REPO_URL = "https://gitcode.com/openJiuwen/agent-core.git";
    private static final Path DEFAULT_LOCAL_REPO = AUTO_HARNESS_DATA_DIR.resolve("repo").resolve("openJiuwen--agent-core");
    private static final String DEFAULT_CI_GATE_INSTALL_COMMAND = "uv sync --active --group dev --extra cli";

    private static final Set<String> ALLOWED_HARNESS_CONFIG_FIELDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "schema_version", "id", "source", "name", "description", "tools",
            "rails", "skills", "prompt_sections", "metadata", "extension_name", "resources")));
    private static final Set<String> ALLOWED_RESOURCES_SUBFIELDS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "tools", "rails", "skills", "prompt_sections")));

    // Directory paths
    final Path dataDir;
    final Path repoCacheDir;
    final Path experienceDir;
    final Path runsDir;
    final Path configPath;

    private Object streamEventRail;
    private Object agent;
    private Object agentManager;

    private final Map<String, ActiveAutoHarnessRun> activeRuns = new ConcurrentHashMap<>();

    private Object baseConfig;
    private Scheduler scheduler;
    private TaskStore taskStore;
    private ConfigValidator configValidator;
    private Capabilities.AutoHarnessCapabilityRegistry capabilities;

    public AutoHarnessService(Object rail, Object agent, Object agentManager) {
        this.dataDir = AUTO_HARNESS_DATA_DIR;
        this.repoCacheDir = dataDir.resolve("repo");
        this.experienceDir = dataDir.resolve("experience");
        this.runsDir = dataDir.resolve("runs");
        this.configPath = dataDir.resolve("config.yaml");

        this.streamEventRail = rail;
        this.agent = agent;
        this.agentManager = agentManager;

        ensureDataDirs();
        loadBaseConfig();
        initScheduler();
    }

    public AutoHarnessService(Object rail) {
        this(rail, null, null);
    }

    // ── Init / lifecycle ──────────────────────────────────────────────

    void ensureDataDirs() {
        try {
            Files.createDirectories(dataDir);
            Files.createDirectories(repoCacheDir);
            Files.createDirectories(experienceDir);
            Files.createDirectories(runsDir);
            Path tempDir = dataDir.resolve("temp");
            Files.createDirectories(tempDir);
            Files.createDirectories(tempDir.resolve("exports"));
            Files.createDirectories(tempDir.resolve("uploads"));
            Files.createDirectories(tempDir.resolve("extracts"));
        } catch (IOException e) {
            LOG.warn("[AutoHarnessService] Failed to create data directories: {}", e.getMessage());
        }
    }

    static void fillConfigDefaults(Path configPath) {
        Map<String, Object> configDict = new LinkedHashMap<>();
        if (Files.exists(configPath)) {
            try {
                String yamlText = Files.readString(configPath, StandardCharsets.UTF_8);
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(yamlText);
                if (loaded instanceof Map) {
                    configDict = (Map<String, Object>) loaded;
                }
            } catch (Exception e) {
                LOG.warn("[AutoHarnessService] Failed to parse config.yaml: {}", e.getMessage());
            }
        }

        boolean needsSave = false;

        Object localRepo = configDict.get("local_repo");
        if (localRepo == null || localRepo.toString().isEmpty()) {
            configDict.put("local_repo", DEFAULT_LOCAL_REPO.toString());
            needsSave = true;
        } else if (!(localRepo instanceof String)) {
            configDict.put("local_repo", localRepo.toString());
            needsSave = true;
        }

        Map<String, Object> ciGate = asMap(configDict.get("ci_gate"));
        if (!ciGate.containsKey("python_executable") || ciGate.get("python_executable") == null
                || ciGate.get("python_executable").toString().isEmpty()) {
            ciGate.put("python_executable", System.getProperty("java.home") + "/bin/java");
            needsSave = true;
        }
        if (!ciGate.containsKey("install_command") || ciGate.get("install_command") == null
                || ciGate.get("install_command").toString().isEmpty()) {
            ciGate.put("install_command", DEFAULT_CI_GATE_INSTALL_COMMAND);
            needsSave = true;
        }

        Map<String, Object> budget = asMap(configDict.get("budget"));
        Object maxTasksObj = budget.get("max_tasks_per_session");
        int maxTasks = maxTasksObj instanceof Number ? ((Number) maxTasksObj).intValue() : 5;
        if (maxTasks > 5) {
            budget.put("max_tasks_per_session", 5);
            needsSave = true;
        }

        if (needsSave) {
            configDict.put("ci_gate", ciGate);
            configDict.put("budget", budget);
            try {
                Files.createDirectories(configPath.getParent());
                Yaml yaml = new Yaml();
                String dumped = yaml.dumpAsMap(configDict);
                Files.writeString(configPath, dumped, StandardCharsets.UTF_8);
                LOG.info("[AutoHarnessService] Auto-filled config defaults: local_repo={}, python_executable={}, install_command={}",
                        configDict.get("local_repo"), ciGate.get("python_executable"), ciGate.get("install_command"));
            } catch (IOException e) {
                LOG.warn("[AutoHarnessService] Failed to write config defaults: {}", e.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    void loadBaseConfig() {
        try {
            LOG.info("[AutoHarnessService] Loading base config from: {}", configPath);
            boolean configExists = Files.exists(configPath);

            // TODO: wire openjiuwen.rsi.auto_harness.schema.load_auto_harness_config
            // For now, load YAML directly as a Map
            if (configExists) {
                String yamlText = Files.readString(configPath, StandardCharsets.UTF_8);
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(yamlText);
                if (loaded instanceof Map) {
                    this.baseConfig = loaded;
                }
            } else {
                fillConfigDefaults(configPath);
                String yamlText = Files.readString(configPath, StandardCharsets.UTF_8);
                Yaml yaml = new Yaml();
                Object loaded = yaml.load(yamlText);
                if (loaded instanceof Map) {
                    this.baseConfig = loaded;
                }
            }
            LOG.info("[AutoHarnessService] Base config loaded successfully");
        } catch (Exception e) {
            LOG.warn("[AutoHarnessService] Failed to load base config: {}, will bootstrap per-request", e.getMessage());
            this.baseConfig = null;
        }
    }

    void initScheduler() {
        try {
            this.taskStore = new TaskStore(dataDir);
            this.configValidator = new ConfigValidator(configPath, baseConfig);
            this.scheduler = new Scheduler(this, taskStore);
            this.capabilities = Capabilities.createDefaultCapabilityRegistry(
                    dataDir, taskStore, this, () -> baseConfig, DEFAULT_REPO_URL);
            LOG.info("[AutoHarnessService] Scheduler components initialized");
        } catch (Exception e) {
            LOG.warn("[AutoHarnessService] Failed to init scheduler: {}", e.getMessage());
        }
    }

    public void updateAgentInstance(Object agent) {
        // TODO: wire agent.ensure_instance() — risk decision 9
        this.agent = agent;
        LOG.info("[AutoHarnessService] Agent instance updated (ensure_instance stubbed)");
    }

    public void startScheduler() {
        if (scheduler == null) {
            initScheduler();
        }
        if (taskStore != null) {
            int corrected = taskStore.reconcileTaskStatuses();
            if (corrected > 0) {
                LOG.info("[AutoHarnessService] Reconciled {} stale task statuses", corrected);
            }
        }
        if (scheduler != null) {
            scheduler.start();
            LOG.info("[AutoHarnessService] Scheduler started");
        }
    }

    public void stopScheduler() {
        if (scheduler != null) {
            scheduler.stop();
            LOG.info("[AutoHarnessService] Scheduler stopped");
        }
    }

    // ── Config management ────────────────────────────────────────────

    public Map<String, Object> checkScheduleConfig() {
        if (configValidator == null) {
            initScheduler();
        }
        if (configValidator == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("valid", false);
            r.put("error", "配置校验器未初始化");
            return r;
        }
        return configValidator.checkConfig();
    }

    public Map<String, Object> updateScheduleConfig(Map<String, Object> fields) {
        if (configValidator == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("success", false);
            r.put("error", "配置校验器未初始化");
            return r;
        }
        Map<String, Object> result = configValidator.updateConfig(fields);
        if (toBool(result.get("success"))) {
            loadBaseConfig();
        }
        return result;
    }

    // ── Capability dispatch ───────────────────────────────────────────

    public Map<String, Object> handleCapability(String capability, String action,
                                                 Map<String, Object> params, Object model) {
        if (capabilities == null) {
            initScheduler();
        }
        if (capabilities == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "auto-harness 能力服务未初始化");
            return r;
        }
        return capabilities.handle(capability, action, params, model);
    }

    public Map<String, Object> processGitcodeIssuesOnce(Map<String, Object> params, Object model) {
        return handleCapability("issue", "process_once", params, model);
    }

    public Map<String, Object> watchGitcodeIssuesOnce(Map<String, Object> params, Object model) {
        return processGitcodeIssuesOnce(params, model);
    }

    public Map<String, Object> listGitcodeIssueStates() {
        Map<String, Object> result = handleCapability("issue", "state_list", new HashMap<>(), null);
        if (!result.containsKey("issues")) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("issues", new ArrayList<>());
            r.putAll(result);
            return r;
        }
        return result;
    }

    public Map<String, Object> deleteIssueStates(Map<String, Object> params) {
        return handleCapability("issue", "delete", params, null);
    }

    public Map<String, Object> refreshIssueMatrix(Map<String, Object> params) {
        return handleCapability("issue", "matrix", params, null);
    }

    // ── Repo management ───────────────────────────────────────────────

    static String extractRepoName(String repoUrl) {
        String url = repoUrl.replaceAll("/+$", "");
        if (url.endsWith(".git")) {
            url = url.substring(0, url.length() - 4);
        }
        String[] parts = url.split("/");
        if (parts.length >= 2) {
            String org = parts[parts.length - 2];
            String repo = parts[parts.length - 1];
            return org + "--" + repo;
        }
        return parts.length > 0 ? parts[parts.length - 1] : "repository";
    }

    /**
     * Clone or update remote repository to local cache.
     *
     * <p>Uses {@code git} CLI via {@code ProcessBuilder}.
     */
    public Path cloneOrUpdateRepo(String repoUrl, Object harnessConfig) {
        // TODO: wire AutoHarnessConfig for git_remote, gitcode_username, token, etc.
        String repoName = extractRepoName(repoUrl);
        Path localPath = repoCacheDir.resolve(repoName);

        if (Files.isDirectory(localPath) && Files.isDirectory(localPath.resolve(".git"))) {
            LOG.info("[AutoHarnessService] Updating existing repo: {}", localPath);
            runGitCommand(List.of("fetch", "origin"), localPath, null);
            runGitCommand(List.of("reset", "--hard", "origin/HEAD"), localPath, null);
        } else {
            LOG.info("[AutoHarnessService] Cloning repo: {} -> {}", repoUrl, localPath);
            if (Files.exists(localPath)) {
                deleteRecursively(localPath);
            }
            Map<String, Integer> result = runGitCommand(List.of("clone", repoUrl, localPath.toString()), null, null);
            if (result.get("exitCode") != 0) {
                throw new RuntimeException("Failed to clone repository " + repoUrl + ": " + result.get("stderr"));
            }
        }
        return localPath;
    }

    private Map<String, Integer> runGitCommand(List<String> args, Path cwd, Map<String, String> env) {
        List<String> cmd = new ArrayList<>();
        cmd.add("git");
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null) pb.directory(cwd.toFile());
        if (env != null) pb.environment().putAll(env);
        pb.redirectErrorStream(false);
        try {
            Process process = pb.start();
            String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String stderr = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
            int exitCode = process.waitFor();
            Map<String, Integer> result = new LinkedHashMap<>();
            result.put("exitCode", exitCode);
            result.put("stdoutLen", stdout.length());
            result.put("stderrLen", stderr.length());
            if (exitCode != 0) {
                LOG.error("[AutoHarnessService] Git command failed: git {}, stderr={}", String.join(" ", args), stderr);
            }
            return result;
        } catch (Exception e) {
            LOG.error("[AutoHarnessService] Git command failed: git {}, error={}", String.join(" ", args), e.getMessage());
            Map<String, Integer> result = new LinkedHashMap<>();
            result.put("exitCode", 1);
            result.put("stdoutLen", 0);
            result.put("stderrLen", e.getMessage().length());
            return result;
        }
    }

    // ── Active run management ────────────────────────────────────────

    public boolean cancelSessionRun(String sessionId) {
        ActiveAutoHarnessRun activeRun = activeRuns.get(sessionId);
        if (activeRun == null) {
            LOG.info("[AutoHarnessService] No active run for session {}", sessionId);
            return false;
        }
        LOG.info("[AutoHarnessService] Cancelling run for session {}", sessionId);
        activeRun.cancelled = true;
        // TODO: wire orchestrator.cancel() — risk decision 9
        if (activeRun.executionThread != null && activeRun.executionThread.isAlive()) {
            activeRun.executionThread.interrupt();
        }
        return true;
    }

    public ActiveAutoHarnessRun getActiveRun(String sessionId) {
        return activeRuns.get(sessionId);
    }

    public boolean hasActiveRun(String sessionId) {
        return activeRuns.containsKey(sessionId);
    }

    public int cancelAllRuns() {
        int count = 0;
        for (Map.Entry<String, ActiveAutoHarnessRun> entry : new ArrayList<>(activeRuns.entrySet())) {
            ActiveAutoHarnessRun run = entry.getValue();
            if (run.executionThread != null && run.executionThread.isAlive()) {
                run.cancelled = true;
                run.executionThread.interrupt();
                count++;
            }
        }
        activeRuns.clear();
        return count;
    }

    // ── Package management ────────────────────────────────────────────

    static String generatePackageId(Path runtimePath) {
        String parentDir = runtimePath.getParent() != null ? runtimePath.getParent().getFileName().toString() : "";
        String extName = runtimePath.getFileName().toString();
        String timestamp = OffsetDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        String parentHash = parentDir.length() >= 8 ? parentDir.substring(0, 8) : parentDir;
        return "pkg_" + parentHash + "_" + extName + "_" + timestamp;
    }

    static String getCreatedTime(Path path) {
        try {
            java.nio.file.attribute.BasicFileAttributes attrs =
                    Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
            return Instant.ofEpochMilli(attrs.lastModifiedTime().toMillis())
                    .atOffset(ZoneOffset.UTC).toString();
        } catch (IOException e) {
            return OffsetDateTime.now(ZoneOffset.UTC).toString();
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> scanRuntimeExtensions(boolean skipLoad) {
        Path runtimeRoot = dataDir.resolve("runtime_extensions");

        Map<String, Object> existingData;
        if (skipLoad) {
            existingData = new LinkedHashMap<>();
            existingData.put("packages", new ArrayList<>());
            existingData.put("active_package_ids", new ArrayList<>());
            Map<String, Object> nativeVersion = new LinkedHashMap<>();
            nativeVersion.put("id", "native");
            nativeVersion.put("extension_name", "Native Agent");
            nativeVersion.put("is_active", true);
            existingData.put("native_version", nativeVersion);
        } else {
            existingData = loadPackagesNoFallback();
            if (existingData == null) {
                existingData = new LinkedHashMap<>();
                existingData.put("packages", new ArrayList<>());
                existingData.put("active_package_ids", new ArrayList<>());
                Map<String, Object> nativeVersion = new LinkedHashMap<>();
                nativeVersion.put("id", "native");
                nativeVersion.put("extension_name", "Native Agent");
                nativeVersion.put("is_active", true);
                existingData.put("native_version", nativeVersion);
            }
        }

        List<Map<String, Object>> existingPackages = asList(existingData.get("packages"));
        List<String> activePackageIds = asList(existingData.get("active_package_ids"));

        Map<String, Map<String, Object>> existingByPath = new HashMap<>();
        for (Map<String, Object> pkg : existingPackages) {
            String pathKey = String.valueOf(pkg.getOrDefault("runtime_path", ""));
            if (!pathKey.isEmpty()) {
                existingByPath.put(pathKey, new LinkedHashMap<>(pkg));
            }
        }

        List<Map<String, Object>> packages = new ArrayList<>();
        Set<String> discoveredPaths = new HashSet<>();

        try (java.util.stream.Stream<Path> stream = Files.walk(runtimeRoot, 2)) {
            List<Path> dirs = new ArrayList<>();
            stream.filter(Files::isDirectory)
                    .filter(p -> Files.isRegularFile(p.resolve("harness_config.yaml")))
                    .forEach(dirs::add);
            for (Path path : dirs) {
                String resolvedPath = path.toAbsolutePath().normalize().toString();
                discoveredPaths.add(resolvedPath);

                Map<String, Object> existingPkg = existingByPath.get(resolvedPath);
                if (existingPkg != null) {
                    packages.add(existingPkg);
                } else {
                    Map<String, Object> pkg = new LinkedHashMap<>();
                    pkg.put("id", generatePackageId(path));
                    pkg.put("extension_name", path.getFileName().toString());
                    pkg.put("runtime_path", resolvedPath);
                    pkg.put("config_path", path.resolve("harness_config.yaml").toAbsolutePath().normalize().toString());
                    pkg.put("created_at", getCreatedTime(path));
                    pkg.put("is_active", false);
                    pkg.put("version_label", "");
                    pkg.put("description", "");
                    packages.add(pkg);
                    LOG.info("[AutoHarnessService] Discovered new package: {}", pkg.get("extension_name"));
                }
            }
        } catch (IOException e) {
            LOG.warn("[AutoHarnessService] Failed to scan runtime_extensions: {}", e.getMessage());
        }

        // Filter active_package_ids: keep only those that still exist on disk
        List<String> validActiveIds = new ArrayList<>();
        for (String pkgId : activePackageIds) {
            for (Map<String, Object> pkg : packages) {
                if (pkgId.equals(pkg.get("id"))) {
                    validActiveIds.add(pkgId);
                    break;
                }
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("packages", packages);
        result.put("active_package_ids", validActiveIds);
        result.put("native_version", existingData.getOrDefault("native_version", new LinkedHashMap<>()));
        return result;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> loadPackagesNoFallback() {
        if (!Files.exists(HARNESS_PACKAGES_FILE)) {
            return null;
        }
        try {
            String text = Files.readString(HARNESS_PACKAGES_FILE, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            return data != null ? data : null;
        } catch (Exception e) {
            LOG.warn("[AutoHarnessService] Failed to parse harness-packages.json: {}", e.getMessage());
            return null;
        }
    }

    public Map<String, Object> loadPackages() {
        Map<String, Object> data = loadPackagesNoFallback();
        if (data != null) {
            return data;
        }
        // Fallback: scan and save
        data = scanRuntimeExtensions(false);
        savePackages(data);
        return data;
    }

    static void savePackages(Map<String, Object> data) {
        try {
            Files.createDirectories(HARNESS_PACKAGES_FILE.getParent());
            Files.writeString(HARNESS_PACKAGES_FILE, Json.stringifyPretty(data), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[AutoHarnessService] Failed to save harness-packages.json: {}", e.getMessage());
        }
    }

    public Map<String, Object> addPackage(String extensionName, String runtimePath, String configPath) {
        Map<String, Object> data = loadPackages();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> packages = asList(data.get("packages"));

        Path runtimePathObj = java.nio.file.Paths.get(runtimePath);
        Map<String, Object> pkg = new LinkedHashMap<>();
        pkg.put("id", generatePackageId(runtimePathObj));
        pkg.put("extension_name", extensionName);
        pkg.put("runtime_path", runtimePath);
        pkg.put("config_path", configPath);
        pkg.put("created_at", getCreatedTime(runtimePathObj));
        pkg.put("is_active", false);
        pkg.put("version_label", "");
        pkg.put("description", "");
        packages.add(pkg);

        data.put("packages", packages);
        savePackages(data);
        return pkg;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> findPackageById(Map<String, Object> packages, String packageId) {
        List<Map<String, Object>> pkgList = asList(packages.get("packages"));
        for (Map<String, Object> pkg : pkgList) {
            if (packageId.equals(pkg.get("id"))) {
                return pkg;
            }
        }
        return null;
    }

    // ── Export / Import ───────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public Path exportPackage(String packageId) {
        if ("native".equals(packageId)) {
            throw new IllegalArgumentException("Cannot export native version");
        }
        Map<String, Object> data = loadPackages();
        Map<String, Object> pkg = findPackageById(data, packageId);
        if (pkg == null) {
            throw new IllegalArgumentException("Package not found: " + packageId);
        }
        String runtimePathStr = String.valueOf(pkg.getOrDefault("runtime_path", ""));
        if (runtimePathStr.isEmpty()) {
            throw new IllegalArgumentException("Package " + packageId + " has no runtime_path");
        }
        Path runtimePath = java.nio.file.Paths.get(runtimePathStr);
        if (!Files.isDirectory(runtimePath)) {
            throw new IllegalArgumentException("Package runtime directory not found: " + runtimePath);
        }

        String extensionName = String.valueOf(pkg.getOrDefault("extension_name", "unknown"));
        String timestamp = OffsetDateTime.now(ZoneOffset.UTC).format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss"));
        String zipFilename = extensionName + "_" + timestamp + ".zip";

        Path exportsDir = dataDir.resolve("temp").resolve("exports");
        try { Files.createDirectories(exportsDir); } catch (IOException e) { /* ignore */ }
        Path zipPath = exportsDir.resolve(zipFilename);

        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            Path root = runtimePath.getParent();
            String baseName = runtimePath.getFileName().toString();
            try (java.util.stream.Stream<Path> stream = Files.walk(runtimePath)) {
                List<Path> files = new ArrayList<>();
                stream.filter(Files::isRegularFile).forEach(files::add);
                for (Path file : files) {
                    String relative = root.relativize(file).toString().replace("\\", "/");
                    ZipEntry entry = new ZipEntry(relative);
                    zos.putNextEntry(entry);
                    Files.copy(file, zos);
                    zos.closeEntry();
                }
            }
            LOG.info("[AutoHarnessService] Exported package {} to {}", packageId, zipPath);
            return zipPath;
        } catch (IOException e) {
            LOG.error("[AutoHarnessService] Failed to create zip archive: {}", e.getMessage());
            throw new RuntimeException("Failed to create export archive: " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> importPackage(Path zipPath) {
        if (!Files.isRegularFile(zipPath)) {
            throw new IllegalArgumentException("Zip file not found: " + zipPath);
        }

        Path tempExtractDir = dataDir.resolve("temp").resolve("extracts");
        try { Files.createDirectories(tempExtractDir); } catch (IOException e) { /* ignore */ }
        Path extractTarget = tempExtractDir.resolve("extract_" + UUID.randomUUID().toString().substring(0, 8));

        try (ZipFile zf = new ZipFile(zipPath.toFile())) {
            if (!zf.entries().hasMoreElements()) {
                throw new IllegalArgumentException("Zip file is empty");
            }
            // Validate all paths for Zip Slip
            java.util.Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (!isSafeZipPath(extractTarget, entry.getName())) {
                    throw new IllegalArgumentException("Unsafe path in zip file: " + entry.getName());
                }
            }
            // Extract
            entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                Path destPath = extractTarget.resolve(entry.getName()).normalize();
                if (entry.isDirectory()) {
                    Files.createDirectories(destPath);
                } else {
                    Files.createDirectories(destPath.getParent());
                    try (java.io.InputStream is = zf.getInputStream(entry)) {
                        Files.copy(is, destPath, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to extract zip: " + e.getMessage(), e);
        }

        // Find the extension directory (must contain harness_config.yaml)
        Path extensionDir = null;
        try (java.util.stream.Stream<Path> stream = Files.walk(extractTarget, 2)) {
            List<Path> configs = new ArrayList<>();
            stream.filter(p -> p.getFileName() != null && "harness_config.yaml".equals(p.getFileName().toString()))
                    .forEach(configs::add);
            if (configs.isEmpty()) {
                throw new IllegalArgumentException("No harness_config.yaml found in zip");
            }
            if (configs.size() > 1) {
                throw new IllegalArgumentException("Multiple harness_config.yaml found in zip");
            }
            extensionDir = configs.get(0).getParent();
        } catch (IOException e) {
            throw new RuntimeException("Failed to find extension directory: " + e.getMessage(), e);
        }

        // Validate harness_config.yaml fields and paths
        validateHarnessConfig(extensionDir.resolve("harness_config.yaml"), extensionDir);

        // Copy to runtime_extensions
        Path runtimeRoot = dataDir.resolve("runtime_extensions");
        String extName = extensionDir.getFileName().toString();
        Path targetDir = runtimeRoot.resolve(UUID.randomUUID().toString().substring(0, 12)).resolve(extName);
        try {
            copyRecursively(extensionDir, targetDir);
        } catch (IOException e) {
            throw new RuntimeException("Failed to copy extension to runtime: " + e.getMessage(), e);
        }

        Map<String, Object> pkg = addPackage(extName, targetDir.toString(),
                targetDir.resolve("harness_config.yaml").toString());
        LOG.info("[AutoHarnessService] Imported package: {}", pkg.get("id"));
        return pkg;
    }

    // ── Harness config validation ────────────────────────────────────

    @SuppressWarnings("unchecked")
    static void validateHarnessConfigFields(Path configPath) {
        Map<String, Object> configData;
        try {
            String yamlText = Files.readString(configPath, StandardCharsets.UTF_8);
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlText);
            if (!(loaded instanceof Map)) return;
            configData = (Map<String, Object>) loaded;
        } catch (Exception e) {
            return;
        }

        Set<String> extra = new HashSet<>(configData.keySet());
        extra.removeAll(ALLOWED_HARNESS_CONFIG_FIELDS);
        if (!extra.isEmpty()) {
            throw new IllegalArgumentException(
                    "harness_config.yaml 含不允许的字段: " + sortedList(extra) +
                    "。热加载仅允许字段: " + sortedList(ALLOWED_HARNESS_CONFIG_FIELDS) +
                    "。已拒绝导入该包。");
        }

        Object resourcesObj = configData.get("resources");
        if (resourcesObj instanceof Map) {
            Set<String> subExtra = new HashSet<>(((Map<String, Object>) resourcesObj).keySet());
            subExtra.removeAll(ALLOWED_RESOURCES_SUBFIELDS);
            if (!subExtra.isEmpty()) {
                throw new IllegalArgumentException(
                        "harness_config.yaml resources 含不允许的字段: " + sortedList(subExtra) +
                        "。已拒绝导入该包。");
            }
        }
    }

    @SuppressWarnings("unchecked")
    static void validateHarnessConfigPaths(Path configPath, Path packageDir) {
        Map<String, Object> configData;
        try {
            String yamlText = Files.readString(configPath, StandardCharsets.UTF_8);
            Yaml yaml = new Yaml();
            Object loaded = yaml.load(yamlText);
            if (!(loaded instanceof Map)) return;
            configData = (Map<String, Object>) loaded;
        } catch (Exception e) {
            return;
        }

        Path packageRoot = packageDir.toAbsolutePath().normalize();

        Map<String, Object> resources = configData.get("resources") instanceof Map
                ? (Map<String, Object>) configData.get("resources") : new HashMap<>();

        for (String kind : new String[]{"tools", "rails"}) {
            List<Map<String, Object>> items = asList(configData.get(kind));
            if (items.isEmpty()) items = asList(resources.get(kind));
            for (Map<String, Object> item : items) {
                String file = extractResourceFilePath(item);
                if (file != null && !file.isEmpty()) {
                    checkPath(file, kind, packageRoot);
                }
            }
        }

        List<Object> skills = asList(configData.get("skills"));
        if (skills.isEmpty()) skills = asList(resources.get("skills"));
        for (Object item : skills) {
            if (item instanceof Map) {
                Object dir = ((Map<String, Object>) item).get("dir");
                if (dir != null && !dir.toString().isEmpty()) {
                    checkPath(dir.toString(), "skills", packageRoot);
                }
            } else if (item instanceof String) {
                checkPath((String) item, "skills", packageRoot);
            }
        }
    }

    static void validateHarnessConfig(Path configPath, Path packageDir) {
        validateHarnessConfigFields(configPath);
        if (packageDir == null) {
            packageDir = configPath.getParent();
        }
        validateHarnessConfigPaths(configPath, packageDir);
    }

    @SuppressWarnings("unchecked")
    private static String extractResourceFilePath(Map<String, Object> item) {
        if (item == null) return null;
        String type = String.valueOf(item.getOrDefault("type", ""));
        if ("builtin".equals(type) || "entry_point".equals(type)) return null;
        if (type.startsWith("core.")) return null;
        if (item.get("module") instanceof String) return null;
        Object file = item.get("file");
        return file != null ? file.toString() : null;
    }

    private static void checkPath(String rawPath, String kind, Path packageRoot) {
        Path candidate = java.nio.file.Paths.get(rawPath);
        if (!candidate.isAbsolute()) {
            candidate = packageRoot.resolve(candidate);
        }
        Path resolved = candidate.toAbsolutePath().normalize();
        if (!resolved.startsWith(packageRoot)) {
            throw new IllegalArgumentException(
                    "harness_config.yaml " + kind + " 项解析到包目录外：" + resolved +
                    "（包根 " + packageRoot + "）。热加载只允许加载包内资源，" +
                    "禁止通过绝对路径或 .. 越界加载包外文件。已拒绝导入该包。");
        }
    }

    // ── Scheduled task lifecycle ─────────────────────────────────────

    public Map<String, Object> createScheduledTask(String query, int intervalHours,
                                                    boolean runImmediately, Object model,
                                                    String pipeline) {
        if (taskStore == null) initScheduler();
        if (taskStore == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "任务存储未初始化");
            return r;
        }

        String taskId = "sch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        OffsetDateTime nextRun = now.plusHours(intervalHours);

        String modelName = null;
        // TODO: wire model.model_config.model_name — risk decision 9

        Map<String, Object> taskData = new LinkedHashMap<>();
        taskData.put("task_id", taskId);
        taskData.put("query", query);
        taskData.put("interval_hours", intervalHours);
        taskData.put("status", "pending");
        taskData.put("created_at", now.toString());
        taskData.put("next_run_time", nextRun.toString());
        taskData.put("current_execution_id", null);
        taskData.put("execution_history", new ArrayList<>());
        taskData.put("model_name", modelName);
        taskData.put("pipeline", pipeline);

        taskStore.addTask(taskData);

        LOG.info("[AutoHarnessService] Created scheduled task: {}, interval={}h, next_run={}, run_immediately={}",
                taskId, intervalHours, nextRun, runImmediately);

        if (runImmediately && scheduler != null) {
            boolean triggered = scheduler.triggerImmediate(taskId);
            LOG.info("[AutoHarnessService] trigger_immediate result: {}", triggered);
        } else if (runImmediately) {
            LOG.warn("[AutoHarnessService] scheduler not initialized, cannot trigger immediate execution");
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", taskId);
        r.put("next_run_time", nextRun.toString());
        r.put("message", "定时任务已创建");
        return r;
    }

    public Map<String, Object> runTask(String query, Object model, String pipeline,
                                        Map<String, Object> optimizationTask, String repoUrl) {
        if (taskStore == null) initScheduler();
        if (taskStore == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "任务存储未初始化");
            return r;
        }

        String taskId = "sch_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        String modelName = null;
        // TODO: wire model.model_config.model_name — risk decision 9

        Map<String, Object> taskData = new LinkedHashMap<>();
        taskData.put("task_id", taskId);
        taskData.put("query", query);
        taskData.put("interval_hours", 0);
        taskData.put("is_one_time", true);
        taskData.put("status", "pending");
        taskData.put("created_at", now.toString());
        taskData.put("next_run_time", now.toString());
        taskData.put("current_execution_id", null);
        taskData.put("execution_history", new ArrayList<>());
        taskData.put("model_name", modelName);
        taskData.put("pipeline", pipeline);

        if (optimizationTask != null) {
            taskData.put("optimization_task", optimizationTask);
        }
        if (repoUrl != null && !repoUrl.isEmpty()) {
            taskData.put("repo_url", repoUrl);
        }

        taskStore.addTask(taskData);
        LOG.info("[AutoHarnessService] Created one-time task: {}, will execute immediately", taskId);

        if (scheduler != null) {
            boolean triggered = scheduler.triggerImmediate(taskId);
            LOG.info("[AutoHarnessService] run_task trigger_immediate result: {}", triggered);
        } else {
            LOG.warn("[AutoHarnessService] scheduler not initialized, cannot execute one-time task");
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", taskId);
        r.put("status", "running");
        r.put("message", "一次性任务已创建并开始执行");
        return r;
    }

    public Map<String, Object> cancelScheduledTask(String taskId) {
        if (taskStore == null || scheduler == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "调度器未初始化");
            return r;
        }
        scheduler.cancelExecution(taskId);
        taskStore.updateTask(taskId, Map.of("status", "cancelled"));
        LOG.info("[AutoHarnessService] Cancelled scheduled task: {}", taskId);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", taskId);
        r.put("status", "cancelled");
        return r;
    }

    public Map<String, Object> deleteScheduledTask(String taskId) {
        if (taskStore == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "任务存储未初始化");
            return r;
        }
        Map<String, Object> task = taskStore.getTask(taskId);
        if (task == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "任务不存在");
            r.put("task_id", taskId);
            return r;
        }
        if (scheduler != null && "running".equals(task.get("status"))) {
            scheduler.cancelExecution(taskId);
        }
        boolean deleted = taskStore.deleteTask(taskId);
        if (!deleted) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "删除失败");
            r.put("task_id", taskId);
            return r;
        }
        LOG.info("[AutoHarnessService] Deleted scheduled task: {}", taskId);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", taskId);
        return r;
    }

    public Map<String, Object> getScheduledTaskStatus(String taskId) {
        if (taskStore == null) return null;
        return taskStore.getTask(taskId);
    }

    public List<Map<String, Object>> listScheduledTasks() {
        if (taskStore == null) return new ArrayList<>();
        return taskStore.listTasks();
    }

    public Map<String, Object> getScheduledTaskLogs(String taskId, String logType,
                                                     int historyIndex, int offset, int limit) {
        if (taskStore == null) return Map.of("logs", new ArrayList<>());
        return taskStore.getLogs(taskId, logType, historyIndex, offset, limit);
    }

    // ── Package activation (stubs — risk decision 9) ─────────────────

    public Map<String, Object> activatePackage(String packageId) {
        // TODO: wire openjiuwen.rsi.auto_harness activation pipeline
        LOG.warn("[AutoHarnessService] activate_package: stubbed — openjiuwen.rsi not wired (risk 9)");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("error", "Package activation not yet wired");
        r.put("package_id", packageId);
        return r;
    }

    public Map<String, Object> deactivatePackage(String packageId) {
        // TODO: wire deactivation
        LOG.warn("[AutoHarnessService] deactivate_package: stubbed — openjiuwen.rsi not wired (risk 9)");
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("error", "Package deactivation not yet wired");
        r.put("package_id", packageId);
        return r;
    }

    public Map<String, Object> deletePackage(String packageId) {
        Map<String, Object> data = loadPackages();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> packages = asList(data.get("packages"));
        Map<String, Object> target = null;
        for (Map<String, Object> pkg : new ArrayList<>(packages)) {
            if (packageId.equals(pkg.get("id"))) {
                target = pkg;
                packages.remove(pkg);
                break;
            }
        }
        if (target == null) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("error", "Package not found: " + packageId);
            return r;
        }
        String runtimePathStr = String.valueOf(target.getOrDefault("runtime_path", ""));
        if (!runtimePathStr.isEmpty()) {
            try {
                deleteRecursively(java.nio.file.Paths.get(runtimePathStr));
            } catch (Exception e) {
                LOG.warn("[AutoHarnessService] Failed to delete package directory: {}", e.getMessage());
            }
        }
        data.put("packages", packages);
        savePackages(data);
        LOG.info("[AutoHarnessService] Deleted package: {}", packageId);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("package_id", packageId);
        return r;
    }

    public Map<String, Object> getPackagesInfo() {
        return loadPackages();
    }

    // ── Run orchestration (stubs — risk decision 9) ──────────────────

    public static boolean isActivateOnlyRequest(Object request, String query) {
        // TODO: wire request.params access
        String normalized = query != null ? query.strip() : "";
        return normalized.equals("activate-only")
                || normalized.startsWith("activate-only ")
                || normalized.startsWith("/auto-harness activate-only");
    }

    public static boolean isImplementOnlyRequest(Object request, String query) {
        String normalized = query != null ? query.strip() : "";
        return normalized.equals("implement-only")
                || normalized.startsWith("implement-only ")
                || normalized.startsWith("/auto-harness implement-only");
    }

    /**
     * Run the full auto-harness pipeline.
     *
     * <p>Risk decision 9: {@code create_auto_harness_orchestrator} and the
     * full streaming pipeline are not yet available. This method returns
     * an error stub until wired.
     */
    public List<Map<String, Object>> run(Object request, String sessionId, String requestId,
                                          String query, Object model) {
        LOG.warn("[AutoHarnessService] run: stubbed — orchestrator not wired (risk 9)");
        List<Map<String, Object>> chunks = new ArrayList<>();
        Map<String, Object> errorChunk = new LinkedHashMap<>();
        errorChunk.put("event_type", "chat.error");
        errorChunk.put("error", "Auto-harness orchestration not yet wired (risk 9)");
        chunks.add(errorChunk);
        return chunks;
    }

    // ── Helpers ───────────────────────────────────────────────────────

    private static boolean isSafeZipPath(Path baseDir, String memberPath) {
        Path resolved = baseDir.resolve(memberPath).normalize();
        return resolved.startsWith(baseDir.normalize());
    }

    private static void deleteRecursively(Path path) {
        try {
            if (Files.isDirectory(path)) {
                try (java.util.stream.Stream<Path> stream = Files.walk(path)) {
                    stream.sorted(java.util.Collections.reverseOrder())
                            .forEach(p -> {
                                try { Files.delete(p); } catch (IOException e) { /* ignore */ }
                            });
                }
            } else {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            LOG.warn("[AutoHarnessService] Failed to delete: {}", path);
        }
    }

    private static void copyRecursively(Path source, Path target) throws IOException {
        Files.createDirectories(target);
        try (java.util.stream.Stream<Path> stream = Files.walk(source)) {
            for (Path entry : (Iterable<Path>) stream::iterator) {
                Path dest = target.resolve(source.relativize(entry).toString());
                if (Files.isDirectory(entry)) {
                    Files.createDirectories(dest);
                } else {
                    Files.createDirectories(dest.getParent());
                    Files.copy(entry, dest, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : new LinkedHashMap<>();
    }

    @SuppressWarnings("unchecked")
    private static <T> List<T> asList(Object o) {
        return o instanceof List ? (List<T>) o : new ArrayList<>();
    }

    private static List<String> sortedList(Set<String> set) {
        List<String> list = new ArrayList<>(set);
        java.util.Collections.sort(list);
        return list;
    }

    private static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        return Boolean.parseBoolean(v.toString());
    }

    // ── Active run metadata ───────────────────────────────────────────

    /**
     * Active auto_harness run metadata (per §5.2).
     */
    public static final class ActiveAutoHarnessRun {
        public final String sessionId;
        public final String requestId;
        public final String repoUrl;
        public final Path localRepo;
        public Thread executionThread;
        public volatile boolean cancelled = false;
        public Object orchestrator;
        public volatile boolean suspended = false;
        public volatile boolean completed = false;
        public String currentStageName = "assess";
        public String pendingInteractionId = "";
        public String pipelinePreference = "";

        public ActiveAutoHarnessRun(String sessionId, String requestId, String repoUrl, Path localRepo) {
            this.sessionId = sessionId;
            this.requestId = requestId;
            this.repoUrl = repoUrl;
            this.localRepo = localRepo;
        }
    }

    // ── Reset harness packages state ──────────────────────────────────

    public static void resetHarnessPackagesState() {
        try {
            if (!Files.exists(HARNESS_PACKAGES_FILE)) {
                LOG.debug("[AutoHarnessService] No harness-packages.json, skip reset");
                return;
            }
            String text = Files.readString(HARNESS_PACKAGES_FILE, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            if (data == null) return;

            @SuppressWarnings("unchecked")
            List<String> activePackageIds = (List<String>) data.getOrDefault("active_package_ids", new ArrayList<>());
            if (activePackageIds == null || activePackageIds.isEmpty()) {
                LOG.debug("[AutoHarnessService] No active packages in metadata, already native");
                return;
            }

            LOG.info("[AutoHarnessService] Resetting to native agent, clearing previous: {}", activePackageIds);

            data.put("active_package_ids", new ArrayList<>());
            data.remove("active_package_id");
            data.remove("active_extension_name");

            Object nativeVersionObj = data.get("native_version");
            if (nativeVersionObj instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> nativeVersion = (Map<String, Object>) nativeVersionObj;
                if (nativeVersion.containsKey("is_active") && !toBool(nativeVersion.get("is_active"))) {
                    nativeVersion.put("is_active", true);
                }
            }

            @SuppressWarnings("unchecked")
            List<Map<String, Object>> packages = (List<Map<String, Object>>) data.getOrDefault("packages", new ArrayList<>());
            for (Map<String, Object> pkg : packages) {
                if (toBool(pkg.get("is_active"))) {
                    pkg.put("is_active", false);
                }
            }

            Files.writeString(HARNESS_PACKAGES_FILE, Json.stringifyPretty(data), StandardCharsets.UTF_8);
            LOG.info("[AutoHarnessService] Reset to native agent state, cleared active_package_ids");
        } catch (Exception e) {
            LOG.warn("[AutoHarnessService] Failed to reset harness package state: {}", e.getMessage());
        }
    }
}
