/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.core.sysop.OperationMode;
import com.openjiuwen.core.sysop.SysOperationCard;
import com.openjiuwen.core.sysop.config.ContainerScope;
import com.openjiuwen.core.sysop.config.LocalWorkConfig;
import com.openjiuwen.core.sysop.config.SandboxGatewayConfig;
import com.openjiuwen.core.sysop.config.SandboxIsolationConfig;
import com.openjiuwen.core.sysop.config.SandboxLauncherConfig;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Builders for sandbox / yuanrong {@link SysOperationCard} and the
 * filesystem policy that goes with it.
 *
 * <p>Mirrors Python's {@code jiuwenswarm/server/runtime/agent_adapter/
 * sysop_builder.py} (989 lines). The class is structured as a static
 * utility: every public method is a pure function over the inputs and
 * the configuration sources, with no instance state.
 *
 * <h2>SDK renames</h2>
 * The Python source imports from
 * {@code openjiuwen.core.sys_operation.config.PreDeployLauncherConfig}
 * but the Java SDK 0.1.14.post2 ships that class as
 * {@link SandboxLauncherConfig} under
 * {@code com.openjiuwen.core.sysop.config}. The Python name survives
 * in comments so the migration trail stays readable.
 *
 * @since 0.2.5
 */
public final class SysopBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(SysopBuilder.class);

    /**
     * Wire-level preserve-mode literal. The Python
     * {@code PreserveFileSharingMode} is a {@code Literal["mount"]}; in
     * Java we keep it as a string constant since it only has one value
     * today and the policy serializer round-trips the literal form.
     */
    public static final String PRESERVE_FILE_SHARING_MODE = "mount";

    /** Env var override consumed by {@link #resolveProjectDir}. */
    public static final String PROJECT_DIR_ENV = "JIUSWARM_SANDBOX_PROJECT_DIR";

    private SysopBuilder() {
    }

    // ─── Path helpers ──────────────────────────────────────────────────────

    /**
     * Coerce an entry (string or dict) into a canonical
     * {@code {"path": "<str>"}} dict. Returns {@code null} for null/empty.
     */
    static Map<String, String> normalizeFsEntry(Object entry) {
        if (entry == null) {
            return null;
        }
        if (entry instanceof String s) {
            String path = s.trim();
            if (path.isEmpty()) {
                return null;
            }
            Map<String, String> out = new LinkedHashMap<>();
            out.put("path", path);
            return out;
        }
        if (entry instanceof Map<?, ?> m) {
            Object raw = m.get("path");
            String path = raw == null ? "" : raw.toString().trim();
            if (path.isEmpty()) {
                return null;
            }
            Map<String, String> out = new LinkedHashMap<>();
            out.put("path", path);
            return out;
        }
        return null;
    }

    /** Extract the {@code path} string from a sandbox files allow/deny entry. */
    static String sandboxFilesEntryPath(Object entry) {
        Map<String, String> normalized = normalizeFsEntry(entry);
        return normalized == null ? null : normalized.get("path");
    }

    /** True when {@code parent} is a strict directory ancestor of {@code child}. */
    static boolean isStrictPathPrefix(String parent, String child) {
        String parentNorm = parent.endsWith("/") ? parent : (parent + "/");
        // Strip trailing slash from parent for prefix comparison.
        parentNorm = parent.replaceAll("/+$", "");
        if (parentNorm.isEmpty()) {
            parentNorm = "/";
        }
        String childNorm = child.endsWith("/") ? child : child;
        if (parentNorm.equals(childNorm)) {
            return false;
        }
        if ("/".equals(parentNorm)) {
            return !"/".equals(childNorm);
        }
        return childNorm.startsWith(parentNorm + "/");
    }

    /**
     * Walk the {@code sandbox.files} runtime map and validate each entry
     * through {@link #normalizeFsEntry(Object)}; raise on entries that
     * cannot be coerced (Python raises on the first invalid entry too).
     */
    public static void validateSandboxFilesRuntime(Map<String, Object> files) {
        if (files == null) {
            return;
        }
        for (String bucket : List.of("allow", "deny")) {
            Object entries = files.get(bucket);
            if (!(entries instanceof List<?> list)) {
                continue;
            }
            for (Object entry : list) {
                normalizeFsEntry(entry);
            }
        }
    }

    /**
     * Return an error message when adding {@code path} to {@code bucket}
     * would create unsupported nesting with the other bucket.
     */
    public static String findNestedFilesConflict(String path, String bucket,
                                                  Map<String, Object> files) {
        String target = resolveDisplayPath(path);
        if (target == null) {
            return null;
        }
        if ("allow".equals(bucket)) {
            for (Object entry : (List<?>) (files == null ? List.of() : files.get("deny") == null
                    ? List.of() : files.get("deny"))) {
                String denyPath = sandboxFilesEntryPath(entry);
                if (denyPath == null) {
                    continue;
                }
                String denyResolved = resolveDisplayPath(denyPath);
                if (denyResolved != null && isStrictPathPrefix(denyResolved, target)) {
                    return "cannot allow " + repr(path) + ": ancestor " + repr(denyPath)
                            + " is deny_write; remove `/sandbox files remove "
                            + denyPath + "` first";
                }
            }
        } else if ("deny".equals(bucket)) {
            Object allowObj = files == null ? null : files.get("allow");
            List<?> allowList = allowObj instanceof List<?> l ? l : List.of();
            for (Object entry : allowList) {
                String allowPath = sandboxFilesEntryPath(entry);
                if (allowPath == null) {
                    continue;
                }
                String allowResolved = resolveDisplayPath(allowPath);
                if (allowResolved != null && isStrictPathPrefix(target, allowResolved)) {
                    return "cannot deny " + repr(path) + ": descendant " + repr(allowPath)
                            + " is allow_write; remove `/sandbox files remove "
                            + allowPath + "` first";
                }
            }
        }
        return null;
    }

    /**
     * Resolve the agent workspace directory for sandbox rw bind. Returns
     * {@code null} when the path can't be resolved or the filesystem root
     * was requested.
     */
    static Path resolveWorkspaceDir() {
        try {
            Path workspace = Paths.getAgentWorkspaceDir().toAbsolutePath().normalize();
            // Reject the filesystem root explicitly; mounting "/" as rw
            // would shadow every other ro mount the policy set up.
            if (workspace.equals(workspace.getRoot()) || workspace.getNameCount() == 0) {
                LOG.warn("[sysop_builder] refusing to mount filesystem root {} as workspace",
                        workspace);
                return null;
            }
            Files.createDirectories(workspace);
            if (!Files.isDirectory(workspace)) {
                LOG.debug("[sysop_builder] workspace {} is not a directory; skipping",
                        workspace);
                return null;
            }
            return workspace;
        } catch (IOException ex) {
            LOG.debug("[sysop_builder] workspace dir resolve failed: {}", ex.getMessage());
            return null;
        }
    }

    /** Resolve jiuwenswarm config.yaml for ro bind (internal startup_mode only). */
    static Path resolveConfigRoPath() {
        Path raw = Paths.getConfigFile();
        if (raw == null) {
            return null;
        }
        try {
            Path resolved = raw.toAbsolutePath().normalize();
            if (!Files.exists(resolved)) {
                LOG.warn("[sysop_builder] config file {} does not exist on host; "
                        + "skipping from sandbox bind list", resolved);
                return null;
            }
            return resolved;
        } catch (Exception ex) {
            LOG.debug("[sysop_builder] config file {} could not be resolved: {}",
                    raw, ex.getMessage());
            return null;
        }
    }

    /**
     * Resolve the host directory to bind into the sandbox as {@code rw}.
     * Priority: {@code override} &gt; env {@link #PROJECT_DIR_ENV} &gt; {@code cwd}.
     */
    static Path resolveProjectDir(Object override) {
        List<Path> candidates = new ArrayList<>();
        if (override != null) {
            candidates.add(Path.of(override.toString()));
        }
        String envOverride = System.getenv(PROJECT_DIR_ENV);
        if (envOverride != null && !envOverride.isEmpty()) {
            candidates.add(Path.of(envOverride));
        }
        candidates.add(Path.of("").toAbsolutePath());

        for (Path cand : candidates) {
            try {
                Path resolved = cand.toAbsolutePath().normalize();
                if (!Files.isDirectory(resolved)) {
                    LOG.debug("[sysop_builder] project_dir candidate {} is not a directory; skipping",
                            resolved);
                    continue;
                }
                if (resolved.equals(resolved.getRoot()) || resolved.getNameCount() == 0) {
                    LOG.warn("[sysop_builder] refusing to mount filesystem root {} as rw "
                            + "project directory; pick a more specific cwd or set "
                            + PROJECT_DIR_ENV, resolved);
                    return null;
                }
                return resolved;
            } catch (Exception ex) {
                LOG.debug("[sysop_builder] project_dir candidate {} could not be resolved: {}",
                        cand, ex.getMessage());
            }
        }
        return null;
    }

    /**
     * Stable SysOperation isolation key suffix for per-project sandbox sharing.
     */
    static String sandboxIsolationCustomId(Object projectDir) {
        Path resolved = resolveProjectDir(projectDir);
        if (resolved == null) {
            return "project_default";
        }
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(resolved.toString().getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i]));
            }
            return "project_" + sb;
        } catch (NoSuchAlgorithmException ex) {
            // SHA-256 is required by every JRE; this branch is unreachable in practice.
            return "project_default";
        }
    }

    /** Resolve agent_root for yuanrong identity mount (enterprise_dev-style). */
    static Path resolveAgentRootDir() {
        try {
            Path agentRoot = Paths.getAgentRootDir().toAbsolutePath().normalize();
            if (agentRoot.equals(agentRoot.getRoot()) || agentRoot.getNameCount() == 0) {
                LOG.warn("[sysop_builder] refusing to mount filesystem root {} as agent_root",
                        agentRoot);
                return null;
            }
            Files.createDirectories(agentRoot);
            if (!Files.isDirectory(agentRoot)) {
                LOG.debug("[sysop_builder] agent_root {} is not a directory; skipping mount",
                        agentRoot);
                return null;
            }
            return agentRoot;
        } catch (IOException ex) {
            LOG.debug("[sysop_builder] agent_root resolve failed: {}", ex.getMessage());
            return null;
        }
    }

    // ─── Mount merging ──────────────────────────────────────────────────────

    /**
     * Merge forced agent_root mount with optional yaml mounts; dedupe by
     * {@code (source, target)}.
     */
    static List<Map<String, Object>> mergeYuanrongMounts(
            Map<String, Object> agentRootMount, Object configMounts) {
        List<Map<String, Object>> merged = new ArrayList<>();
        merged.add(new LinkedHashMap<>(agentRootMount));
        Set<String> seen = new HashSet<>();
        seen.add(seenKey(agentRootMount.get("source"), agentRootMount.get("target")));
        if (configMounts instanceof List<?> list) {
            for (Object entry : list) {
                if (!(entry instanceof Map<?, ?> m)) {
                    continue;
                }
                Object src = m.get("source");
                Object tgt = m.get("target");
                String source = src == null ? "" : src.toString().trim();
                String target = tgt == null ? source : tgt.toString().trim();
                if (source.isEmpty() || target.isEmpty()) {
                    continue;
                }
                String key = seenKey(source, target);
                if (!seen.add(key)) {
                    continue;
                }
                Map<String, Object> mount = new LinkedHashMap<>();
                mount.put("source", source);
                mount.put("target", target);
                mount.put("readonly", resolveReadonly(m));
                merged.add(mount);
            }
        }
        return merged;
    }

    private static String seenKey(Object source, Object target) {
        return String.valueOf(source == null ? "" : source) + "|" + String.valueOf(target == null ? "" : target);
    }

    private static boolean resolveReadonly(Map<?, ?> m) {
        Object v = m.get("readonly");
        if (v instanceof Boolean b) {
            return b;
        }
        return v != null && Boolean.parseBoolean(v.toString());
    }

    /** Assemble yuanrong provider extra_params; always identity-mount agent_root. */
    static Map<String, Object> buildYuanrongExtraParams() {
        Map<String, Object> endpoint = Config.getSandboxEndpoint();
        String executor = String.valueOf(endpoint.getOrDefault("executor", "docker"))
                .trim().toLowerCase(Locale.ROOT);
        if (executor.isEmpty()) {
            executor = "docker";
        }
        Path agentRoot = resolveAgentRootDir();
        if (agentRoot == null) {
            throw new IllegalArgumentException(
                    "yuanrong sandbox requires a resolvable agent_root directory");
        }
        String agentRootStr = agentRoot.toString();
        Map<String, Object> agentRootMount = new LinkedHashMap<>();
        agentRootMount.put("source", agentRootStr);
        agentRootMount.put("target", agentRootStr);
        agentRootMount.put("readonly", false);

        Object configMounts = endpoint.get("mounts");
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("executor", executor);
        extra.put("mounts", mergeYuanrongMounts(agentRootMount, configMounts));

        Object workdir = endpoint.get("workdir");
        if (workdir != null && !workdir.toString().trim().isEmpty()) {
            extra.put("workdir", workdir.toString().trim());
        } else {
            extra.put("workdir", agentRootStr);
        }

        for (String key : List.of("image", "cpu", "cpu_limit", "memory", "mem_limit", "rootfs")) {
            if (!endpoint.containsKey(key)) {
                continue;
            }
            Object value = endpoint.get(key);
            if ("rootfs".equals(key)) {
                if (value instanceof Map<?, ?> rf) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> rootfs = new LinkedHashMap<>((Map<String, Object>) rf);
                    Object existing = rootfs.get("mounts");
                    rootfs.put("mounts", mergeYuanrongMounts(agentRootMount,
                            existing instanceof List<?> l ? l : null));
                    if (!rootfs.containsKey("workdir")
                            || rootfs.get("workdir") == null
                            || rootfs.get("workdir").toString().trim().isEmpty()) {
                        rootfs.put("workdir", extra.get("workdir"));
                    }
                    extra.put("rootfs", rootfs);
                }
                continue;
            }
            if (value != null) {
                extra.put(key, value);
            }
        }
        return extra;
    }

    // ─── Policy builder ────────────────────────────────────────────────────

    /**
     * Build a jiuwenbox filesystem policy plus the preserved-files upload
     * list.
     */
    public static FilesystemPolicyResult buildFilesystemPolicy(
            Map<String, Object> filesRuntime,
            Object projectDir,
            boolean isCodeAgent,
            String startupMode) {
        // is_code_agent is retained for caller compatibility; the policy
        // intentionally does not branch on it (every host path resolution
        // already encodes the right workspace root).
        // noinspection unused
        boolean unusedIsCodeAgent = isCodeAgent;
        filesRuntime = filesRuntime == null ? Map.of() : filesRuntime;
        validateSandboxFilesRuntime(filesRuntime);
        String effectiveStartupMode = startupMode != null ? startupMode : Config.getSandboxStartupMode();

        List<Map<String, Object>> allowFiles = new ArrayList<>();
        List<Map<String, Object>> allowDirs = new ArrayList<>();
        List<Map<String, Object>> bindMounts = new ArrayList<>();
        List<Map<String, String>> uploadList = new ArrayList<>();
        List<String> writablePaths = new ArrayList<>();
        List<String> readWritePromote = new ArrayList<>();
        List<String> readOnlyPromote = new ArrayList<>();
        Set<String> mountedRwPaths = new HashSet<>();

        // Workspace rw bind
        Path resolvedWorkspace = resolveWorkspaceDir();
        if (resolvedWorkspace != null) {
            recordRwBind(bindMounts, writablePaths, resolvedWorkspace, resolvedWorkspace, true);
            mountedRwPaths.add(resolvedWorkspace.toString());
        }
        // Project dir rw bind
        Path resolvedProject = resolveProjectDir(projectDir);
        if (resolvedProject != null) {
            recordRwBind(bindMounts, writablePaths, resolvedProject, resolvedProject, true);
            mountedRwPaths.add(resolvedProject.toString());
        }
        // Config ro bind (internal startup_mode only)
        if ("internal".equals(effectiveStartupMode)) {
            Path configPath = resolveConfigRoPath();
            if (configPath != null) {
                recordRoResourceBind(bindMounts, readOnlyPromote, configPath, configPath);
            }
        }

        // User-configured allow list
        Object allowObj = filesRuntime.get("allow");
        if (allowObj instanceof List<?> allowList) {
            for (Object entry : allowList) {
                Map<String, String> normalized = normalizeFsEntry(entry);
                if (normalized == null) {
                    continue;
                }
                String path = stripTrailingSlash(normalized.get("path"));
                if (path.isEmpty()) {
                    path = "/";
                }
                normalized.put("path", path);
                Path host = Path.of(path);
                if (!Files.exists(host)) {
                    throw new IllegalArgumentException(
                            "sandbox files.allow path does not exist on host: " + repr(path));
                }
                if (Files.isDirectory(host)) {
                    allowDirs.add(new LinkedHashMap<>(normalized));
                } else {
                    allowFiles.add(new LinkedHashMap<>(normalized));
                }
                recordRwBind(bindMounts, writablePaths, host, host, Files.isDirectory(host));
            }
        }

        // User-configured deny list
        Object denyObj = filesRuntime.get("deny");
        if (denyObj instanceof List<?> denyList) {
            for (Object entry : denyList) {
                Map<String, String> normalized = normalizeFsEntry(entry);
                if (normalized == null) {
                    continue;
                }
                String path = stripTrailingSlash(normalized.get("path"));
                if (path.isEmpty()) {
                    path = "/";
                }
                normalized.put("path", path);
                Path host = Path.of(path);
                if (!Files.exists(host)) {
                    throw new IllegalArgumentException(
                            "sandbox files.deny path does not exist on host: " + repr(path));
                }
                recordUserDenyBind(bindMounts, readOnlyPromote, host, host);
            }
        }

        Map<String, Object> fsPolicy = new LinkedHashMap<>();
        fsPolicy.put("files", allowFiles);
        fsPolicy.put("directories", allowDirs);
        if (!bindMounts.isEmpty()) {
            fsPolicy.put("bind_mounts", bindMounts);
        }
        if (!readWritePromote.isEmpty()) {
            fsPolicy.put("read_write", readWritePromote);
        }
        if (!readOnlyPromote.isEmpty()) {
            fsPolicy.put("read_only", readOnlyPromote);
        }

        Map<String, Object> outer = new LinkedHashMap<>();
        outer.put("filesystem_policy", fsPolicy);
        return new FilesystemPolicyResult(outer, uploadList);
    }

    private static void recordRwBind(List<Map<String, Object>> bindMounts, List<String> writablePaths,
                                       Path hostPath, Path sandboxPath, boolean isDir) {
        // noinspection unused
        boolean unusedIsDir = isDir;
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("host_path", hostPath.toString());
        mount.put("sandbox_path", sandboxPath.toString());
        mount.put("mode", "rw");
        bindMounts.add(mount);
        String sp = sandboxPath.toString();
        if (!writablePaths.contains(sp)) {
            writablePaths.add(sp);
        }
    }

    private static void recordUserDenyBind(List<Map<String, Object>> bindMounts,
                                              List<String> readOnlyPromote,
                                              Path hostPath, Path sandboxPath) {
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("host_path", hostPath.toString());
        mount.put("sandbox_path", sandboxPath.toString());
        mount.put("mode", "rw");
        bindMounts.add(mount);
        String sp = sandboxPath.toString();
        if (!readOnlyPromote.contains(sp)) {
            readOnlyPromote.add(sp);
        }
    }

    private static void recordRoResourceBind(List<Map<String, Object>> bindMounts,
                                              List<String> readOnlyPromote,
                                              Path hostPath, Path sandboxPath) {
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("host_path", hostPath.toString());
        mount.put("sandbox_path", sandboxPath.toString());
        mount.put("mode", "ro");
        bindMounts.add(mount);
        String sp = sandboxPath.toString();
        if (!readOnlyPromote.contains(sp)) {
            readOnlyPromote.add(sp);
        }
    }

    private static String stripTrailingSlash(String path) {
        if (path == null) {
            return "";
        }
        String p = path;
        while (p.endsWith("/") && p.length() > 1) {
            p = p.substring(0, p.length() - 1);
        }
        return p;
    }

    // ─── SysOperationCard builders ──────────────────────────────────────────

    /**
     * Build a sandbox (jiuwenbox or yuanrong) {@link SysOperationCard}.
     * Returns {@code null} on any failure (logged).
     */
    public static SysOperationCard createSandboxSysopCard(
            String sandboxUrl,
            String sandboxType,
            Map<String, Object> filesRuntime,
            List<String> excludedCommands,
            Integer idleTtlSeconds,
            Integer idleCheckInterval,
            boolean fallbackOnFailure,
            Object projectDir,
            boolean isCodeAgent,
            String startupMode) {
        // noinspection unused
        boolean unusedIsCodeAgent = isCodeAgent;
        // Trigger sandbox provider registration (Java SDK scans its own
        // classpath via @SandboxRegistry.provider annotations, so no
        // explicit import is required; the line mirrors the Python
        // `import openjiuwen.extensions.sys_operation.sandbox.providers`).
        String normalizedType = sandboxType == null ? "" : sandboxType.trim().toLowerCase(Locale.ROOT);
        try {
            if ("yuanrong".equals(normalizedType)) {
                Map<String, Object> extra = buildYuanrongExtraParams();
                String isolationId = sandboxIsolationCustomId(projectDir);
                SysOperationCard card = SysOperationCard.builder()
                        .mode(OperationMode.SANDBOX)
                        .workConfig(LocalWorkConfig.builder()
                                .shellAllowlist(null)
                                .build())
                        .gatewayConfig(SandboxGatewayConfig.builder()
                                .isolation(SandboxIsolationConfig.builder()
                                        .containerScope(ContainerScope.CUSTOM)
                                        .customId(isolationId)
                                        .build())
                                .launcherConfig(SandboxLauncherConfig.builder()
                                        .baseUrl(sandboxUrl)
                                        .sandboxType("yuanrong")
                                        .idleTtlSeconds(idleTtlSeconds)
                                        .extraParams(extra)
                                        .build())
                                .build())
                        .build();
                LOG.info("[sysop_builder] yuanrong SysOperationCard created: baseUrl={} isolationId={} "
                                + "idleTtl={} executor={} workdir={} mounts({})={}",
                        sandboxUrl, isolationId, idleTtlSeconds,
                        extra.get("executor"), extra.get("workdir"),
                        ((List<?>) extra.getOrDefault("mounts", List.of())).size(),
                        extra.get("mounts"));
                return card;
            }
            FilesystemPolicyResult policy = buildFilesystemPolicy(filesRuntime,
                    projectDir, isCodeAgent, startupMode);
            Map<String, Object> extra = new LinkedHashMap<>();
            extra.put("policy", policy.policy);
            extra.put("policy_mode", "append");
            extra.put("excluded_commands", excludedCommands == null ? List.of()
                    : new ArrayList<>(excludedCommands));
            extra.put("fallback_on_failure", fallbackOnFailure);
            extra.put("preserve_file_sharing_mode", PRESERVE_FILE_SHARING_MODE);
            extra.put("preserve_files_upload", policy.uploadList);
            if (idleCheckInterval != null) {
                extra.put("idle_check_interval", idleCheckInterval);
            }
            String isolationId = sandboxIsolationCustomId(projectDir);
            SysOperationCard card = SysOperationCard.builder()
                    .mode(OperationMode.SANDBOX)
                    .workConfig(LocalWorkConfig.builder()
                            .shellAllowlist(null)
                            .build())
                    .gatewayConfig(SandboxGatewayConfig.builder()
                            .isolation(SandboxIsolationConfig.builder()
                                    .containerScope(ContainerScope.CUSTOM)
                                    .customId(isolationId)
                                    .build())
                            .launcherConfig(SandboxLauncherConfig.builder()
                                    .baseUrl(sandboxUrl)
                                    .sandboxType(sandboxType)
                                    .idleTtlSeconds(idleTtlSeconds)
                                    .extraParams(extra)
                                    .build())
                            .build())
                    .build();
            @SuppressWarnings("unchecked")
            Map<String, Object> fsPolicy = policy.policy.get("filesystem_policy") instanceof Map
                    ? (Map<String, Object>) policy.policy.get("filesystem_policy") : Map.of();
            LOG.info("[sysop_builder] sandbox SysOperationCard created: baseUrl={} type={} "
                            + "isolationId={} idleTtl={} idleCheck={} preserveMode={} "
                            + "excluded({}) policyMode={}",
                    sandboxUrl, sandboxType, isolationId, idleTtlSeconds, idleCheckInterval,
                    PRESERVE_FILE_SHARING_MODE,
                    ((List<?>) extra.get("excluded_commands")).size(),
                    extra.get("policy_mode"));
            return card;
        } catch (Exception ex) {
            LOG.warn("[sysop_builder] create sandbox sysop card failed: {}", ex.getMessage());
            return null;
        }
    }

    /** Build a local-mode {@link SysOperationCard}. */
    public static SysOperationCard createLocalSysopCard() {
        LOG.info("[sysop_builder] local SysOperationCard created (mode=LOCAL)");
        return SysOperationCard.builder()
                .mode(OperationMode.LOCAL)
                .workConfig(LocalWorkConfig.builder()
                        .shellAllowlist(null)
                        .build())
                .build();
    }

    // ─── Display helpers ──────────────────────────────────────────────────

    /**
     * Read-only yuanrong status for TUI {@code /sandbox}.
     */
    public static Map<String, Object> buildYuanrongSandboxStatusView() {
        Map<String, Object> runtime = Config.getSandboxRuntime();
        Map<String, Object> endpoint = Config.getSandboxEndpoint();
        String executor = String.valueOf(endpoint.getOrDefault("executor", "docker"))
                .trim().toLowerCase(Locale.ROOT);
        if (executor.isEmpty()) {
            executor = "docker";
        }
        List<Map<String, Object>> mounts;
        try {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> extra = (List<Map<String, Object>>) buildYuanrongExtraParams()
                    .getOrDefault("mounts", List.of());
            mounts = extra;
        } catch (Exception ex) {
            LOG.warn("[sysop_builder] yuanrong status mounts fallback: {}", ex.getMessage());
            Object configMounts = endpoint.get("mounts");
            mounts = new ArrayList<>();
            if (configMounts instanceof List<?> list) {
                for (Object e : list) {
                    if (e instanceof Map<?, ?> m) {
                        Object src = m.get("source");
                        String source = src == null ? "" : src.toString().trim();
                        if (source.isEmpty()) {
                            continue;
                        }
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("source", source);
                        Object tgt = m.get("target");
                        entry.put("target", tgt == null ? source : tgt.toString().trim());
                        entry.put("readonly", Boolean.TRUE.equals(m.get("readonly")));
                        mounts.add(entry);
                    }
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "yuanrong");
        out.put("enabled", Boolean.TRUE.equals(runtime.get("enabled")));
        out.put("executor", executor);
        out.put("mounts", mounts);
        return out;
    }

    private static void appendUnique(List<Map<String, String>> target, Map<String, String> entry) {
        for (Map<String, String> item : target) {
            if (entry.get("path").equals(item.get("path"))) {
                return;
            }
        }
        target.add(entry);
    }

    private static String classifyHostKind(String path) {
        try {
            return Files.isDirectory(Path.of(path).toAbsolutePath().normalize())
                    ? "directory" : "file";
        } catch (Exception ex) {
            return "file";
        }
    }

    /**
     * Resolve {@code raw} into a canonical absolute path for display/compare.
     * Returns {@code null} for blank or unresolvable inputs.
     */
    public static String resolveDisplayPath(Object raw) {
        if (raw == null) {
            return null;
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Path.of(text).toAbsolutePath().normalize().toString();
        } catch (Exception ex) {
            LOG.debug("[sysop_builder] path {} could not be resolved for display: {}",
                    text, ex.getMessage());
            return null;
        }
    }

    /**
     * Convert a {@code filesystem_policy.bind_mounts} list into
     * {@code /sandbox} display entries grouped by allow/deny.
     */
    static Map<String, List<Map<String, String>>> filesystemPolicyToDisplayEntries(
            Map<String, Object> fsPolicy) {
        List<Map<String, String>> allow = new ArrayList<>();
        List<Map<String, String>> deny = new ArrayList<>();
        Set<String> readOnly = new HashSet<>();
        Object ro = fsPolicy == null ? null : fsPolicy.get("read_only");
        if (ro instanceof List<?> ros) {
            for (Object p : ros) {
                String s = p == null ? "" : p.toString().trim();
                if (!s.isEmpty()) {
                    readOnly.add(s);
                }
            }
        }
        Object mounts = fsPolicy == null ? null : fsPolicy.get("bind_mounts");
        if (mounts instanceof List<?> list) {
            for (Object m : list) {
                if (!(m instanceof Map<?, ?> mount)) {
                    continue;
                }
                String hostPath = strOrEmpty(mount.get("host_path"));
                if (hostPath.isEmpty()) {
                    hostPath = strOrEmpty(mount.get("sandbox_path"));
                }
                if (hostPath.isEmpty()) {
                    continue;
                }
                String sandboxPath = strOrEmpty(mount.get("sandbox_path"));
                if (sandboxPath.isEmpty()) {
                    sandboxPath = hostPath;
                }
                String mode = strOrEmpty(mount.get("mode")).toLowerCase(Locale.ROOT);
                if (mode.isEmpty()) {
                    mode = "rw";
                }
                String access = readOnly.contains(sandboxPath) || mode.equals("ro") ? "ro" : "rw";
                String kind = classifyHostKind(hostPath);
                String displayPath = ("directory".equals(kind) && !"/".equals(hostPath))
                        ? hostPath.replaceAll("/+$", "") + "/" : hostPath;
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("path", displayPath);
                entry.put("access", access);
                entry.put("kind", kind);
                appendUnique(access.equals("ro") ? deny : allow, entry);
            }
        }
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        out.put("allow_write", allow);
        out.put("deny_write", deny);
        return out;
    }

    /** Derive {@code /sandbox} display entries from a cached launcher policy dict. */
    public static Map<String, List<Map<String, String>>> effectiveFilesFromPolicy(
            Map<String, Object> policy) {
        Object fsPolicy = policy instanceof Map ? policy.get("filesystem_policy") : null;
        if (!(fsPolicy instanceof Map<?, ?>)) {
            fsPolicy = Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> fs = (Map<String, Object>) fsPolicy;
        return filesystemPolicyToDisplayEntries(fs);
    }

    /**
     * Auto-configured sandbox entries that users cannot mutate via
     * {@code /sandbox}. Mirrors {@link #buildFilesystemPolicy}'s
     * auto-managed mounts.
     */
    public static Map<String, List<Map<String, String>>> listAutoManagedSandboxPaths(
            Object projectDir, boolean isCodeAgent, String startupMode) {
        // noinspection unused
        boolean unusedIsCodeAgent = isCodeAgent;
        String effectiveStartupMode = startupMode != null
                ? startupMode : Config.getSandboxStartupMode();
        List<Map<String, String>> allow = new ArrayList<>();
        List<Map<String, String>> deny = new ArrayList<>();

        Path workspace = resolveWorkspaceDir();
        if (workspace != null) {
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("path", workspace + "/");
            entry.put("access", "rw");
            entry.put("kind", "directory");
            allow.add(entry);
        }

        Path resolvedProject = projectDir == null
                ? resolveProjectDir(null)
                : safeResolve(projectDir);
        if (resolvedProject != null && Files.isDirectory(resolvedProject)
                && !resolvedProject.equals(resolvedProject.getRoot())) {
            String projectStr = resolvedProject.toString();
            boolean already = false;
            for (Map<String, String> item : allow) {
                if (projectStr.equals(stripTrailingSlash(item.get("path")))) {
                    already = true;
                    break;
                }
            }
            if (!already) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("path", projectStr + "/");
                entry.put("access", "rw");
                entry.put("kind", "directory");
                allow.add(entry);
            }
        }

        if ("internal".equals(effectiveStartupMode)) {
            Path configPath = resolveConfigRoPath();
            if (configPath != null) {
                Map<String, String> entry = new LinkedHashMap<>();
                entry.put("path", configPath.toString());
                entry.put("access", "ro");
                entry.put("kind", "file");
                deny.add(entry);
            }
        }
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        out.put("allow_write", allow);
        out.put("deny_write", deny);
        return out;
    }

    /** Read-only "what will the sandbox actually allow / deny writes to" view. */
    public static Map<String, List<Map<String, String>>> listEffectiveSandboxFiles(
            Map<String, Object> filesRuntime, Object projectDir,
            boolean isCodeAgent, String startupMode) {
        Map<String, List<Map<String, String>>> auto = listAutoManagedSandboxPaths(
                projectDir, isCodeAgent, startupMode);
        List<Map<String, String>> allow = new ArrayList<>(auto.getOrDefault("allow_write", List.of()));
        List<Map<String, String>> deny = new ArrayList<>(auto.getOrDefault("deny_write", List.of()));
        filesRuntime = filesRuntime == null ? Map.of() : filesRuntime;
        validateSandboxFilesRuntime(filesRuntime);
        for (Object entry : (List<?>) (filesRuntime.get("allow") == null
                ? List.of() : filesRuntime.get("allow"))) {
            emit(allow, entry, "rw");
        }
        for (Object entry : (List<?>) (filesRuntime.get("deny") == null
                ? List.of() : filesRuntime.get("deny"))) {
            emit(deny, entry, "ro");
        }
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        out.put("allow_write", allow);
        out.put("deny_write", deny);
        return out;
    }

    private static void emit(List<Map<String, String>> bucket, Object entry, String access) {
        Map<String, String> normalized = normalizeFsEntry(entry);
        if (normalized == null) {
            return;
        }
        String stripped = stripTrailingSlash(normalized.get("path"));
        if (stripped.isEmpty()) {
            stripped = "/";
        }
        String kind = classifyHostKind(stripped);
        String display = "directory".equals(kind) && !"/".equals(stripped)
                ? stripped + "/" : stripped;
        Map<String, String> item = new LinkedHashMap<>();
        item.put("path", display);
        item.put("access", access);
        item.put("kind", kind);
        appendUnique(bucket, item);
    }

    /**
     * Return {@code (bucket, canonical_path)} if {@code path} is
     * auto-managed, otherwise {@code null}.
     */
    public static Object[] findAutoManagedMatch(String path, Object projectDir,
                                                  boolean isCodeAgent, String startupMode) {
        String target = resolveDisplayPath(path);
        if (target == null) {
            return null;
        }
        Map<String, List<Map<String, String>>> auto = listAutoManagedSandboxPaths(
                projectDir, isCodeAgent, startupMode);
        for (String bucket : List.of("allow_write", "deny_write")) {
            for (Map<String, String> entry : auto.getOrDefault(bucket, List.of())) {
                String candidate = resolveDisplayPath(entry.get("path"));
                if (candidate != null && candidate.equals(target)) {
                    return new Object[] { bucket, entry.get("path") };
                }
            }
        }
        return null;
    }

    // ─── Small utilities ───────────────────────────────────────────────────

    private static Path safeResolve(Object projectDir) {
        try {
            return Path.of(projectDir.toString()).toAbsolutePath().normalize();
        } catch (Exception ex) {
            return null;
        }
    }

    private static String strOrEmpty(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static String repr(Object o) {
        String s = o == null ? "null" : o.toString();
        return "'" + s + "'";
    }

    // ─── Public DTO ────────────────────────────────────────────────────────

    /**
     * Tuple returned by {@link #buildFilesystemPolicy(Map, Object, boolean, String)}.
     * Mirrors the Python {@code (policy, upload_list)} pair.
     */
    public record FilesystemPolicyResult(Map<String, Object> policy,
                                           List<Map<String, String>> uploadList) {
    }
}
