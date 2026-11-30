/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails.permissions;

import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Permissions persistence (host side).
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.rails.permissions.permissions_persist}.
 *
 * <p>The openjiuwen {@code PermissionInterruptRail} hands the merged
 * {@code permissions} snapshot to the host's
 * {@code ToolPermissionHost.persist_allow_rule} for disk write-back when the
 * user selects "always allow". JiuWenSwarm also has CLI/WebSocket entry points
 * that need "remember directory" capabilities.
 *
 * <p><b>Path trust policy:</b>
 * <ul>
 *   <li>{@code /add-dir} → {@code file_guard.paths} (read/write allow, exec ask)</li>
 *   <li>HITL "always allow" external path → the path itself + the action axis
 *       (read does not open write)</li>
 * </ul>
 * Shell-command approval_overrides are still written; path-specific
 * approval_overrides and the legacy {@code external_directory} named key are
 * no longer used.
 *
 * <p><b>Deferred dependencies:</b> The following openjiuwen helpers are not
 * yet available in agent-core-java and are stubbed:
 * <ul>
 *   <li>{@code openjiuwen.harness.security.patterns.merge_permission_allow_rule_into_permissions}</li>
 *   <li>{@code openjiuwen.harness.security.patterns.merge_file_guard_path_rule}</li>
 *   <li>{@code openjiuwen.harness.security.patterns.merge_file_guard_access_allows}</li>
 * </ul>
 * The local fallback implementations in this class replicate the essential
 * behavior so the rail still functions while the real Java helpers are pending.
 */
public final class PermissionsPersist {

    private static final Logger LOG = LoggerFactory.getLogger(PermissionsPersist.class);

    private PermissionsPersist() {
    }

    // ---------------------------------------------------------------------
    // Config YAML round-trip
    // ---------------------------------------------------------------------

    /**
     * Build a command-allow wildcard pattern for the given command.
     *
     * @param cmd the command prefix
     * @return the wildcard pattern
     */
    public static String buildCommandAllowPattern(String cmd) {
        return cmd == null ? "" : cmd.trim() + " *";
    }

    /**
     * Normalize raw tool arguments to a {@link Map} (parsing JSON strings when needed).
     *
     * @param toolArgs the raw arguments
     * @return a parsed map (never {@code null})
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalizeToolArgs(Object toolArgs) {
        if (toolArgs instanceof Map) {
            return (Map<String, Object>) toolArgs;
        }
        if (toolArgs instanceof String) {
            String s = ((String) toolArgs).trim();
            if (s.isEmpty()) {
                return Collections.emptyMap();
            }
            try {
                Object parsed = Json.parseMap(s);
                return parsed instanceof Map ? (Map<String, Object>) parsed : Collections.emptyMap();
            } catch (Exception e) {
                return Collections.emptyMap();
            }
        }
        return Collections.emptyMap();
    }

    /**
     * Persist an "always allow" rule for a tool into {@code config.yaml}'s permissions section.
     *
     * <p><b>Deferred:</b> delegates to the local fallback
     * {@link #mergePermissionAllowRuleIntoPermissions(Map, String, Map)}
     * because the openjiuwen helper is not yet available in Java.
     *
     * @param toolName the tool name
     * @param toolArgs the tool arguments (dict or JSON string)
     * @return {@code true} if the rule was persisted
     */
    public static boolean persistPermissionAllowRule(String toolName, Object toolArgs) {
        Map<String, Object> args = normalizeToolArgs(toolArgs);
        // TODO: replace local fallback with openjiuwen helper once available.
        Map<String, Object> current = Config.getConfigRaw();
        if (current == null || current.isEmpty()) {
            LOG.warn("[PermissionPersist] persistPermissionAllowRule.abort reason=no_permissions_section tool={}", toolName);
            return false;
        }
        Map<String, Object> merged = mergePermissionAllowRuleIntoPermissions(current, toolName, args);
        if (merged.isEmpty()) {
            return false;
        }
        Config.updateConfig(cfg -> {
            cfg.put("permissions", merged.get("permissions"));
            return cfg;
        });
        return true;
    }

    /**
     * Persist external-directory "always allow" rules into {@code file_guard.paths}.
     *
     * @param paths   the directories to trust
     * @param actions per-path action axes ({@code "read"}, {@code "write"}, {@code "exec"})
     */
    public static void persistExternalDirectoryAllow(List<String> paths, List<String> actions) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        Map<String, Object> permissions = ensurePermissionsDict(Config.getConfigRaw());
        boolean wrote = false;
        for (int i = 0; i < paths.size(); i++) {
            String pathStr = paths.get(i);
            String pathNorm = pathStr == null ? "" : pathStr.replace("\\", "/").replaceAll("/+$", "");
            if (pathNorm.isEmpty()) {
                continue;
            }
            String action = "read";
            if (actions != null && i < actions.size() && actions.get(i) != null && !actions.get(i).isEmpty()) {
                action = actions.get(i).trim().toLowerCase();
            }
            String read;
            String write;
            String execv;
            switch (action) {
                case "write":
                    read = "allow";
                    write = "allow";
                    execv = "ask";
                    break;
                case "exec":
                    read = "allow";
                    write = "ask";
                    execv = "allow";
                    break;
                default:
                    read = "allow";
                    write = "ask";
                    execv = "ask";
                    break;
            }
            if (mergeFileGuardPathIntoPermissions(permissions, pathNorm, read, write, execv)) {
                wrote = true;
            }
        }
        if (wrote) {
            final Map<String, Object> permsToWrite = permissions;
            Config.updateConfig(cfg -> {
                cfg.put("permissions", permsToWrite);
                return cfg;
            });
        }
    }

    /**
     * CLI {@code command.add_dir}: globally trust a directory subtree.
     *
     * <p>Writes {@code permissions.file_guard.paths} with read/write allow, exec ask.
     *
     * @param rawPath the directory path
     * @return a result map with {@code ok}, {@code normalized}, {@code file_guard}
     */
    public static Map<String, Object> persistCliTrustedDirectory(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "path is empty");
            return r;
        }
        Path resolved;
        try {
            resolved = Paths.get(rawPath.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "invalid path: " + e.getMessage());
            return r;
        }
        String dirNorm = resolved.toString().replace("\\", "/").replaceAll("/+$", "");
        if (dirNorm.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "path resolves to empty");
            return r;
        }
        Map<String, Object> permissions = ensurePermissionsDict(Config.getConfigRaw());
        mergeFileGuardPathIntoPermissions(permissions, dirNorm, "allow", "allow", "ask");
        Config.updateConfig(cfg -> {
            cfg.put("permissions", permissions);
            return cfg;
        });
        LOG.info("[PermissionPersist] cli_add_dir.file_guard path={} read=allow write=allow exec=ask", dirNorm);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("normalized", dirNorm);
        result.put("file_guard", true);
        return result;
    }

    /**
     * CLI {@code command.add_dir}: trust a directory + shell-command approval_overrides.
     *
     * <p>Writes:
     * <ul>
     *   <li>{@code permissions.file_guard.paths}: directory read/write allow, exec ask</li>
     *   <li>{@code permissions.approval_overrides}: shell {@code match_type: command} only</li>
     * </ul>
     *
     * @param rawPath the directory path
     * @return a result map
     */
    public static Map<String, Object> persistCliTrustedDirectoryWithOverrides(String rawPath) {
        if (rawPath == null || rawPath.trim().isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "path is empty");
            return r;
        }
        Path resolved;
        try {
            resolved = Paths.get(rawPath.trim()).toAbsolutePath().normalize();
        } catch (Exception e) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "invalid path: " + e.getMessage());
            return r;
        }
        String dirNorm = resolved.toString().replace("\\", "/").replaceAll("/+$", "");
        if (dirNorm.isEmpty()) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("ok", false);
            r.put("error", "path resolves to empty");
            return r;
        }
        Map<String, Object> permissions = ensurePermissionsDict(Config.getConfigRaw());
        mergeFileGuardPathIntoPermissions(permissions, dirNorm, "allow", "allow", "ask");

        String escaped = Pattern.quote(dirNorm);
        String shellPattern = "re:.*" + escaped + ".*";
        String schemaKey = stringOr(permissions.getOrDefault("schema", permissions.getOrDefault("version", "")))
                .toLowerCase();
        boolean tiered = schemaKey.isEmpty()
                || schemaKey.equals("tiered_policy")
                || schemaKey.equals("v_cc")
                || schemaKey.equals("v4.2");

        String suffix = sha256Hex(dirNorm).substring(0, 16);
        String shellOverrideId = "cli_trusted_shell_" + suffix;

        if (tiered) {
            List<Map<String, Object>> overrides = ensureApprovalOverridesList(permissions);
            permissions.put("approval_overrides", overrides);
            Set<String> shellTools = new HashSet<>();
            for (String t : List.of("bash", "mcp_exec_command", "create_terminal")) {
                shellTools.add(t);
            }
            List<String> sortedTools = new ArrayList<>(shellTools);
            Collections.sort(sortedTools);
            appendOverrideIfMissing(overrides, shellOverrideId, sortedTools, "command", shellPattern, "allow", "cli_add_dir");
        }

        Config.updateConfig(cfg -> {
            cfg.put("permissions", permissions);
            return cfg;
        });
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("normalized", dirNorm);
        result.put("shell_pattern", shellPattern);
        result.put("file_guard", true);
        result.put("tiered_overrides", tiered);
        return result;
    }

    // ---------------------------------------------------------------------
    // Local fallback helpers (replace with openjiuwen helpers when available)
    // ---------------------------------------------------------------------

    /**
     * Merge an "always allow" rule for a tool into the permissions map.
     *
     * <p><b>Local fallback:</b> the openjiuwen
     * {@code merge_permission_allow_rule_into_permissions} helper is not yet
     * available in Java. This implementation writes a simple
     * {@code tools[toolName] = "allow"} entry, which is sufficient for the
     * common case. The real helper additionally handles file-path arguments
     * and command patterns.
     *
     * @param permissions the permissions map (mutated)
     * @param toolName    the tool name
     * @param toolArgs    the tool arguments
     * @return a merged map (always non-empty on success)
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> mergePermissionAllowRuleIntoPermissions(
            Map<String, Object> permissions, String toolName, Map<String, Object> toolArgs) {
        // TODO(agent-core-java): replace with openjiuwen.harness.security.patterns.merge_permission_allow_rule_into_permissions
        if (permissions == null || permissions.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<String, Object> merged = new LinkedHashMap<>(permissions);
        Map<String, Object> tools = (Map<String, Object>) merged.getOrDefault("tools", new LinkedHashMap<>());
        tools = new LinkedHashMap<>(tools);
        tools.put(toolName, "allow");
        merged.put("tools", tools);
        return merged;
    }

    /**
     * Write or update a {@code file_guard.paths} entry.
     *
     * @param permissions the permissions map (mutated)
     * @param pathNorm    the normalized path
     * @param read        the read action
     * @param write       the write action
     * @param execv       the exec action
     * @return {@code true} if the map changed
     */
    @SuppressWarnings("unchecked")
    static boolean mergeFileGuardPathIntoPermissions(
            Map<String, Object> permissions, String pathNorm,
            String read, String write, String execv) {
        // TODO(agent-core-java): replace with openjiuwen.harness.security.patterns.merge_file_guard_path_rule
        if (permissions == null) {
            return false;
        }
        Map<String, Object> fg = (Map<String, Object>) permissions.getOrDefault("file_guard", new LinkedHashMap<>());
        fg = new LinkedHashMap<>(fg);
        fg.put("enabled", true);
        List<Map<String, Object>> paths = (List<Map<String, Object>>) fg.getOrDefault("paths", new ArrayList<>());
        paths = new ArrayList<>(paths);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("path", pathNorm);
        entry.put("read", read);
        entry.put("write", write);
        entry.put("exec", execv);
        entry.put("match", "prefix");

        for (int i = 0; i < paths.size(); i++) {
            Map<String, Object> existing = paths.get(i);
            if (existing == null) {
                continue;
            }
            String existingPath = stringOr(existing.getOrDefault("path", "")).replace("\\", "/").replaceAll("/+$", "");
            if (!existingPath.equals(pathNorm)) {
                continue;
            }
            if (read.equals(existing.get("read"))
                    && write.equals(existing.get("write"))
                    && execv.equals(existing.get("exec"))) {
                return false;
            }
            Map<String, Object> mergedEntry = new LinkedHashMap<>(existing);
            mergedEntry.putAll(entry);
            paths.set(i, mergedEntry);
            fg.put("paths", paths);
            permissions.put("file_guard", fg);
            return true;
        }
        paths.add(entry);
        fg.put("paths", paths);
        permissions.put("file_guard", fg);
        return true;
    }

    // ---------------------------------------------------------------------
    // Internal helpers
    // ---------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> ensurePermissionsDict(Map<String, Object> data) {
        if (data == null) {
            data = new LinkedHashMap<>();
        }
        Object permissions = data.get("permissions");
        if (!(permissions instanceof Map)) {
            permissions = new LinkedHashMap<>();
            data.put("permissions", permissions);
        }
        return (Map<String, Object>) permissions;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> ensureApprovalOverridesList(Map<String, Object> permissions) {
        Object overrides = permissions.get("approval_overrides");
        if (!(overrides instanceof List)) {
            overrides = new ArrayList<>();
            permissions.put("approval_overrides", overrides);
        }
        List<Map<String, Object>> list = new ArrayList<>();
        for (Object item : (List<Object>) overrides) {
            if (item instanceof Map) {
                list.add((Map<String, Object>) item);
            }
        }
        return list;
    }

    private static boolean hasOverrideId(List<Map<String, Object>> overrides, String oid) {
        for (Map<String, Object> entry : overrides) {
            if (oid.equals(stringOr(entry.get("id")))) {
                return true;
            }
        }
        return false;
    }

    private static void appendOverrideIfMissing(
            List<Map<String, Object>> overrides, String oid, List<String> tools,
            String matchType, String pattern, String action, String source) {
        if (hasOverrideId(overrides, oid)) {
            return;
        }
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("id", oid);
        entry.put("tools", tools);
        entry.put("match_type", matchType);
        entry.put("pattern", pattern);
        entry.put("action", action);
        entry.put("source", source);
        overrides.add(entry);
    }

    private static String stringOr(Object value) {
        return value == null ? "" : value.toString();
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
