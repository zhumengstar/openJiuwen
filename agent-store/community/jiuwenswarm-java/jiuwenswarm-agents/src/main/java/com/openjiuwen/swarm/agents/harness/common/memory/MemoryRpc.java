/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.memory;

import com.openjiuwen.swarm.common.CodingMemoryPaths;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.Paths;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * Memory RPC handlers for the memory management tool surface.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.memory_rpc}.
 *
 * <p>Handles memory.list / memory.edit / memory.status / memory.toggle /
 * memory.open RPC calls. Runtime memory (auto/coding) is read-only;
 * manual editing is rejected for those files.
 *
 * <p>Risk decision 2: {@code MemoryIndexManager} (SQLite + vector + FTS5)
 * is not translated. The detailed branch of memory.status that queries the
 * index manager returns a stub {@code index} block.
 */
public final class MemoryRpc {

    private static final Logger LOG = LoggerFactory.getLogger(MemoryRpc.class);

    private static final String[] NON_USER_AUTHORED_TAGS = {
            "<local-command-stdout>", "<local-command-stderr>",
            "<bash-stdout>", "<bash-stderr>",
            "<task-notification>", "<tick>", "<teammate-message"
    };

    private MemoryRpc() {
    }

    @SuppressWarnings("unchecked")
    private static boolean isForbiddenEnabled(Map<String, Object> config) {
        if (config == null) return false;
        Object memObj = config.get("memory");
        if (!(memObj instanceof Map)) return false;
        Object forbiddenObj = ((Map<String, Object>) memObj).get("forbidden_memory_definition");
        if (!(forbiddenObj instanceof Map)) return false;
        Object enabled = ((Map<String, Object>) forbiddenObj).get("enabled");
        return toBool(enabled);
    }

    private static String getCodingMemoryDir(String workspace, String projectDir) {
        return CodingMemoryPaths.resolveProjectCodingMemoryDir(
                Paths.getAgentWorkspaceDir().toString(), projectDir);
    }

    private static List<String> getAllowedDirs(String workspace, String projectDir) {
        List<String> dirs = new ArrayList<>();
        dirs.add(norm(workspace + "/memory"));
        dirs.add(norm(getCodingMemoryDir(workspace, projectDir)));
        dirs.add(norm(workspace + "/.jiuwen"));
        dirs.add(norm(System.getProperty("user.home") + "/.jiuwen"));
        if (projectDir != null && !projectDir.isEmpty()) {
            dirs.add(norm(projectDir));
            dirs.add(norm(projectDir + "/.jiuwen"));
        }
        return dirs;
    }

    private static boolean isInAllowedDirs(String absPath, String workspace, String projectDir) {
        String absLower = absPath.toLowerCase();
        for (String dir : getAllowedDirs(workspace, projectDir)) {
            String dirLower = dir.toLowerCase();
            if (absLower.equals(dirLower) || absLower.startsWith(dirLower + "/")) {
                return true;
            }
        }
        return false;
    }

    private static List<String> getRuntimeMemoryDirs(String workspace, String projectDir) {
        List<String> dirs = new ArrayList<>();
        dirs.add(norm(workspace + "/memory"));
        dirs.add(norm(Paths.getAgentWorkspaceDir().resolve("coding_memory").toString()));
        return dirs;
    }

    private static boolean isRuntimeMemoryPath(String absPath, String workspace, String projectDir) {
        String absLower = absPath.toLowerCase();
        for (String d : getRuntimeMemoryDirs(workspace, projectDir)) {
            String dLower = d.toLowerCase();
            if (absLower.equals(dLower) || absLower.startsWith(dLower + "/")) {
                return true;
            }
        }
        return false;
    }

    private static String[] validateEditPath(String rawPath, String workspace, String projectDir) {
        String normalized = rawPath.replace("\\", "/");
        String expanded = expandUser(normalized);

        String absPath;
        if (java.nio.file.Paths.get(expanded).isAbsolute()) {
            absPath = norm(expanded);
        } else {
            absPath = norm(workspace + "/" + expanded);
            if (projectDir != null && !projectDir.isEmpty()) {
                String projectResolved = norm(projectDir + "/" + expanded);
                if (isInAllowedDirs(projectResolved, workspace, projectDir)) {
                    absPath = projectResolved;
                }
            }
        }

        if (isRuntimeMemoryPath(absPath, workspace, projectDir)) {
            return new String[]{"false", "runtime memory is read-only, manual editing is not allowed"};
        }

        if (isInAllowedDirs(absPath, workspace, projectDir)) {
            return new String[]{"true", absPath};
        }

        String basename = "";
        int slash = absPath.lastIndexOf('/');
        if (slash >= 0) basename = absPath.substring(slash + 1);
        if ("JIUWENSWARM.md".equals(basename) || "JIUWENSWARM.local.md".equals(basename)) {
            String parent = slash >= 0 ? absPath.substring(0, slash) : "";
            String workspaceNorm = norm(workspace);
            if (parent.equalsIgnoreCase(workspaceNorm)) {
                return new String[]{"true", absPath};
            }
            if (projectDir != null && !projectDir.isEmpty() && parent.equalsIgnoreCase(norm(projectDir))) {
                return new String[]{"true", absPath};
            }
        }
        return new String[]{"false", "path not in allowed memory directories"};
    }

    private static String classifyMemoryFile(String path, String workspace) {
        if (path.contains("coding_memory")) return "coding";
        if (path.contains("/memory/")) return "auto";
        if (path.contains("/.jiuwen")) return "project";
        if (path.endsWith(".local.md")) return "local";
        String jiuwenDir = System.getProperty("user.home") + "/.jiuwen";
        if (path.startsWith(jiuwenDir)) return "user";
        return "project";
    }

    private static String relativePath(String absPath, String workspace, String projectDir) {
        try {
            if (projectDir != null && !projectDir.isEmpty()) {
                Path abs = java.nio.file.Paths.get(absPath).toAbsolutePath().normalize();
                Path proj = java.nio.file.Paths.get(projectDir).toAbsolutePath().normalize();
                if (abs.startsWith(proj)) {
                    return proj.relativize(abs).toString().replace("\\", "/");
                }
            }
            Path abs = java.nio.file.Paths.get(absPath).toAbsolutePath().normalize();
            Path ws = java.nio.file.Paths.get(workspace).toAbsolutePath().normalize();
            if (abs.startsWith(ws)) {
                return ws.relativize(abs).toString().replace("\\", "/");
            }
        } catch (RuntimeException e) {
            // fall through
        }
        return absPath;
    }

    private static Map<String, Object> safeStat(String path) {
        Map<String, Object> stat = new LinkedHashMap<>();
        try {
            BasicFileAttributes attrs = Files.readAttributes(java.nio.file.Paths.get(path), BasicFileAttributes.class);
            stat.put("size", attrs.size());
            stat.put("mtime", attrs.lastModifiedTime().toInstant().toEpochMilli() / 1000.0);
        } catch (IOException e) {
            stat.put("size", 0);
            stat.put("mtime", 0);
        }
        return stat;
    }

    private static int countLines(String path) {
        try (java.util.stream.Stream<String> lines = Files.lines(java.nio.file.Paths.get(path), StandardCharsets.UTF_8)) {
            return (int) lines.count();
        } catch (IOException e) {
            return 0;
        }
    }

    private static List<Map<String, Object>> scanMdFiles(String directory, String kind, String workspace, String projectDir) {
        List<Map<String, Object>> results = new ArrayList<>();
        Path dir = java.nio.file.Paths.get(directory);
        if (!Files.isDirectory(dir)) {
            return results;
        }
        List<Path> sorted;
        try (java.util.stream.Stream<Path> stream = Files.list(dir)) {
            sorted = new ArrayList<>();
            stream.filter(p -> p.getFileName().toString().endsWith(".md")).forEach(sorted::add);
            sorted.sort(java.util.Comparator.comparing(p -> p.getFileName().toString()));
        } catch (IOException e) {
            return results;
        }
        for (Path entry : sorted) {
            String entryPath = entry.toString();
            Map<String, Object> stat = safeStat(entryPath);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", entryPath);
            item.put("relative_path", relativePath(entryPath, workspace, projectDir));
            item.put("kind", kind);
            item.put("exists", true);
            item.put("size", stat.get("size"));
            item.put("mtime", stat.get("mtime"));
            item.put("lines", countLines(entryPath));
            results.add(item);
        }
        return results;
    }

    @SuppressWarnings("unchecked")
    private static boolean isCodeMode(String mode) {
        return mode != null && mode.startsWith("code");
    }

    @SuppressWarnings("unchecked")
    private static boolean isAgentMode(String mode) {
        return mode != null && mode.startsWith("agent");
    }

    /**
     * Handle memory.list RPC.
     */
    public static Map<String, Object> handleMemoryList(String workspace, String mode, Map<String, Object> params) {
        boolean includeProject = toBool(params.get("include_project"), true);
        String projectDir = getString(params, "project_dir");

        List<Map<String, Object>> files = new ArrayList<>();
        java.util.Set<String> seenPaths = new java.util.HashSet<>();

        if (includeProject) {
            // TODO: wire discover_and_load_memory_files from project_memory rail
            LOG.debug("[memory_rpc] memory.list: project memory discovery stubbed");
        }

        String codingDir = getCodingMemoryDir(workspace, projectDir);
        for (Map<String, Object> item : scanMdFiles(codingDir, "coding", workspace, projectDir)) {
            String path = (String) item.get("path");
            if (!seenPaths.contains(path)) {
                files.add(item);
                seenPaths.add(path);
            }
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("files", files);
        result.put("mode", mode);
        return result;
    }

    /**
     * Handle memory.edit RPC.
     */
    public static Map<String, Object> handleMemoryEdit(String workspace, Map<String, Object> params) {
        String rawPath = getString(params, "path", "");
        String projectDir = getString(params, "project_dir");
        String[] validation = validateEditPath(rawPath, workspace, projectDir);

        if (!"true".equals(validation[0])) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("path", rawPath);
            r.put("exists", false);
            r.put("content_preview", "");
            r.put("kind", "unknown");
            r.put("editable", false);
            r.put("reason", validation[1]);
            return r;
        }

        String resolved = validation[1];
        Path resolvedPath = java.nio.file.Paths.get(resolved);
        boolean exists = Files.isRegularFile(resolvedPath);
        String kind = classifyMemoryFile(resolved, workspace);

        if (!exists) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("path", resolved);
            r.put("exists", false);
            r.put("content_preview", "");
            r.put("kind", kind);
            r.put("editable", false);
            r.put("reason", "memory file does not exist");
            return r;
        }

        String contentPreview = "";
        try {
            String text = new String(Files.readAllBytes(resolvedPath), StandardCharsets.UTF_8);
            String[] lines = text.split("\\r?\\n");
            int previewLines = Math.min(lines.length, 20);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < previewLines; i++) {
                if (i > 0) sb.append("\n");
                sb.append(lines[i]);
            }
            if (lines.length > 20) {
                sb.append("\n... (truncated)");
            }
            contentPreview = sb.toString();
        } catch (IOException e) {
            LOG.debug("[memory_rpc] memory.edit: failed to read file: {}", e.getMessage());
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("path", resolved);
        r.put("exists", exists);
        r.put("content_preview", contentPreview);
        r.put("kind", kind);
        r.put("editable", true);
        return r;
    }

    /**
     * Handle memory.status RPC.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> handleMemoryStatus(String workspace, String mode, Map<String, Object> params) {
        boolean detailed = toBool(params.get("detailed"), false);
        Map<String, Object> config = Config.getConfig();

        boolean enabled = MemoryConfig.isMemoryEnabled(mode, config);
        boolean proactive = MemoryConfig.isProactiveMemory(mode, config);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("current_mode", mode);
        Object memMode = "local";
        Object memObj = config.get("memory");
        if (memObj instanceof Map) {
            Object m = ((Map<String, Object>) memObj).get("mode");
            if (m != null) memMode = m;
        }
        result.put("storage_mode", memMode);
        result.put("engine", ExternalMemoryConfig.getMemoryEngine(config));
        result.put("enabled", enabled);
        result.put("proactive", proactive);
        result.put("forbidden_enabled", isForbiddenEnabled(config));
        result.put("auto_memory_enabled", MemoryConfig.isAutoMemoryEnabled(mode, config));
        if (isCodeMode(mode)) {
            result.put("auto_coding_memory", MemoryConfig.isAutoMemoryEnabled(mode, config));
        } else {
            result.put("auto_coding_memory", null);
        }

        if (detailed) {
            // Risk decision 2: MemoryIndexManager not translated
            Map<String, Object> index = new LinkedHashMap<>();
            index.put("available", false);
            index.put("provider", null);
            index.put("model", null);
            index.put("files_count", 0);
            index.put("chunks_count", 0);
            index.put("dirty", false);
            result.put("index", index);

            String projectDir = getString(params, "project_dir");
            String codingDir = getCodingMemoryDir(workspace, projectDir);
            List<Map<String, Object>> codingFiles = scanMdFiles(codingDir, "coding", workspace, null);
            int codingTotalChars = 0;
            for (Map<String, Object> cf : codingFiles) {
                try {
                    String text = new String(Files.readAllBytes(java.nio.file.Paths.get((String) cf.get("path"))), StandardCharsets.UTF_8);
                    codingTotalChars += text.length();
                } catch (IOException e) {
                    // skip
                }
            }

            Map<String, Object> projectMemory = new LinkedHashMap<>();
            projectMemory.put("files_count", codingFiles.size());
            projectMemory.put("total_chars", codingTotalChars);
            projectMemory.put("max_chars", 60000);
            projectMemory.put("threshold", 40000);
            if (projectDir != null && !projectDir.isEmpty()) {
                projectMemory.put("project_dir", projectDir);
            }
            result.put("project_memory", projectMemory);
            result.put("large_files", new ArrayList<>());

            Map<String, Object> codingMemory = new LinkedHashMap<>();
            codingMemory.put("files_count", codingFiles.size());
            codingMemory.put("total_chars", codingTotalChars);
            codingMemory.put("dir", Files.isDirectory(java.nio.file.Paths.get(codingDir)) ? codingDir : "");
            result.put("coding_memory", codingMemory);

            if (projectDir != null && !projectDir.isEmpty()) {
                result.put("auto_memory", new LinkedHashMap<>(codingMemory));
            } else {
                Map<String, Object> autoMem = new LinkedHashMap<>();
                autoMem.put("files_count", 0);
                autoMem.put("total_chars", 0);
                autoMem.put("dir", "");
                result.put("auto_memory", autoMem);
            }

            String engine = ExternalMemoryConfig.getMemoryEngine(config);
            if ("external".equals(engine) || "both".equals(engine)) {
                Map<String, Object> extMem = new LinkedHashMap<>();
                Map<String, Object> extCfg = ExternalMemoryConfig.getExternalMemoryConfig(config);
                Object providerVal = extCfg.get("provider");
                extMem.put("provider", providerVal != null ? providerVal : "unknown");
                extMem.put("enabled", ExternalMemoryConfig.isExternalMemoryAllowed(config));
                result.put("external_memory", extMem);
            }
        }

        return result;
    }

    /**
     * Handle memory.toggle RPC.
     */
    public static Map<String, Object> handleMemoryToggle(String workspace, String mode, Map<String, Object> params) {
        String key = getString(params, "key", "");
        Map<String, Object> config = Config.getConfig();

        if ("memory_forbidden_enabled".equals(key)) {
            boolean old = isForbiddenEnabled(config);
            boolean newVal = !old;
            Config.updateMemoryForbiddenEnabledInConfig(newVal);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", newVal);
            r.put("mode_affected", "global");
            r.put("needs_restart", true);
            return r;
        }

        if (("memory_enabled".equals(key) || "memory_proactive".equals(key)) && !(isCodeMode(mode) || isAgentMode(mode))) {
            boolean old = "memory_enabled".equals(key)
                    ? MemoryConfig.isMemoryEnabled(mode, config)
                    : MemoryConfig.isProactiveMemory(mode, config);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", old);
            r.put("mode_affected", mode);
            r.put("needs_restart", false);
            r.put("unsupported", true);
            return r;
        }

        if ("memory_proactive".equals(key) && isAgentMode(mode)) {
            boolean old = MemoryConfig.isProactiveMemory(mode, config);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", old);
            r.put("mode_affected", mode);
            r.put("needs_restart", false);
            r.put("unsupported", true);
            return r;
        }

        if ("memory_enabled".equals(key)) {
            boolean old = MemoryConfig.isMemoryEnabled(mode, config);
            boolean newVal = !old;
            updateModeMemoryConfig(mode, "enabled", newVal);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", newVal);
            r.put("mode_affected", mode);
            r.put("needs_restart", true);
            return r;
        }

        if ("memory_proactive".equals(key)) {
            boolean old = MemoryConfig.isProactiveMemory(mode, config);
            boolean newVal = !old;
            updateModeMemoryConfig(mode, "is_proactive", newVal);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", newVal);
            r.put("mode_affected", mode);
            r.put("needs_restart", true);
            return r;
        }

        if ("auto_coding_memory".equals(key)) {
            if (!isCodeMode(mode)) {
                Map<String, Object> r = new LinkedHashMap<>();
                r.put("key", key);
                r.put("old_value", false);
                r.put("new_value", false);
                r.put("mode_affected", "");
                r.put("needs_restart", false);
                r.put("error", "auto_coding_memory is only valid in code mode (current: " + mode + ")");
                return r;
            }
            boolean old = MemoryConfig.isAutoMemoryEnabled(mode, config);
            boolean newVal = !old;
            updateModeMemoryConfig(mode, "auto_coding_memory", newVal);
            LOG.info("[memory_rpc] Toggle auto_coding_memory: old={} -> new={} (mode={})", old, newVal, mode);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", newVal);
            r.put("mode_affected", mode);
            r.put("needs_restart", true);
            return r;
        }

        if ("auto_memory_enabled".equals(key)) {
            boolean old = toBool(config.get("auto_memory_enabled"), false);
            boolean newVal = !old;
            Config.setAutoMemoryEnabled(newVal);
            LOG.info("[memory_rpc] Toggle auto_memory_enabled: old={} -> new={}", old, newVal);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("key", key);
            r.put("old_value", old);
            r.put("new_value", newVal);
            r.put("mode_affected", "global");
            r.put("needs_restart", false);
            return r;
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("key", key);
        r.put("old_value", false);
        r.put("new_value", false);
        r.put("mode_affected", "");
        r.put("needs_restart", false);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static void updateModeMemoryConfig(String mode, String field, boolean value) {
        String target;
        if (isCodeMode(mode)) {
            target = "code";
        } else if (isAgentMode(mode)) {
            target = "agent";
        } else {
            LOG.warn("[memory_rpc] _update_mode_memory_config: mode={} has no independent memory config node, ignoring field={}", mode, field);
            return;
        }
        // TODO: wire YAML round-trip for modes.<target>.memory.<field>
        LOG.info("[memory_rpc] updateModeMemoryConfig: target={} field={} value={} (YAML write stubbed)", target, field, value);
    }

    /**
     * Handle memory.open RPC.
     */
    public static Map<String, Object> handleMemoryOpen(String workspace, Map<String, Object> params) {
        String projectDir = getString(params, "project_dir");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("memory_dir", workspace + "/memory");
        result.put("project_memory_dir", workspace);
        if (projectDir != null && !projectDir.isEmpty()) {
            result.put("project_dir", projectDir);
            String codingDir = getCodingMemoryDir(workspace, projectDir);
            result.put("auto_memory_dir", codingDir);
            result.put("coding_memory_dir", codingDir);
            LOG.info("[memory_rpc] memory.open: project_dir={} unified_memory_dir={}", projectDir, codingDir);
        } else {
            LOG.info("[memory_rpc] memory.open: no project_dir provided");
        }
        return result;
    }

    private static String norm(String path) {
        return java.nio.file.Paths.get(path).normalize().toString().replace("\\", "/");
    }

    private static String expandUser(String path) {
        if (path.startsWith("~")) {
            return System.getProperty("user.home") + path.substring(1);
        }
        return path;
    }

    private static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean) return (Boolean) v;
        return Boolean.parseBoolean(v.toString());
    }

    private static boolean toBool(Object v, boolean def) {
        if (v == null) return def;
        if (v instanceof Boolean) return (Boolean) v;
        return Boolean.parseBoolean(v.toString());
    }

    private static String getString(Map<String, Object> params, String key) {
        Object v = params.get(key);
        return v == null ? null : v.toString();
    }

    private static String getString(Map<String, Object> params, String key, String def) {
        Object v = params.get(key);
        if (v == null) return def;
        String s = v.toString();
        return s.isEmpty() ? def : s;
    }
}
