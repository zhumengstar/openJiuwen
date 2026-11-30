/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.agents.harness.common.memory.MemoryConfig;
import com.openjiuwen.swarm.agents.harness.common.memory.MemoryConfig.MemorySettings;
import com.openjiuwen.swarm.agents.harness.common.memory.MemoryForbidden;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Memory tools for JiuWenSwarm — using {@code @ToolDefinition} for openjiuwen.
 *
 * <p>Corresponds to Python {@code agents/harness/common/tools/memory_tools.py}.
 * All module-level functions are exposed as {@code public static} methods on this
 * class. The tool methods ({@link #memorySearch}, {@link #memoryGet},
 * {@link #writeMemory}, {@link #editMemory}, {@link #readMemory}) carry the
 * {@link ToolDefinition} annotation so the agent runtime can register them.
 *
 * <p><b>Deferred dependency:</b> the SQLite/vector/FTS5 backed
 * {@link MemoryIndexManager} (Python {@code memory/manager.py}) is intentionally
 * not ported in this phase (Risk 2 decision — see
 * {@link com.openjiuwen.swarm.agents.harness.common.memory.Memory}). A
 * forward-contract nested interface is declared here so the search/read tool
 * bodies compile faithfully; until a JDBC-backed implementation is provided,
 * {@link MemoryIndexManager#get} returns {@code null} and the search/read tools
 * report the manager as unavailable (mirroring how {@code BrowserTools} stubs
 * its own deferred runtime).
 *
 * @since 0.2.5
 */
public final class MemoryTools {

    private MemoryTools() {
    }

    private static final Logger LOG = LoggerFactory.getLogger(MemoryTools.class);

    /** Group-chat flag: write_memory / edit_memory are forbidden while enabled. */
    private static final ThreadLocal<Boolean> GROUP_CHAT_MODE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private static volatile MemoryIndexManager globalManager;
    private static volatile String globalWorkspaceDir = ".";
    private static volatile MemorySettings globalSettings;
    private static volatile String globalAgentId = "default";

    /** Only {@code memory/YYYY-MM-DD.md} date files are accepted by the path validator. */
    private static final Pattern DATE_FILE_PATTERN = Pattern.compile("^\\d{4}-\\d{2}-\\d{2}\\.md$");

    // ------------------------------------------------------------------
    // Group-chat mode (Python contextvars.ContextVar -> ThreadLocal)
    // ------------------------------------------------------------------

    /**
     * Enable or disable group-chat mode for the current thread.
     *
     * <p>Translates Python {@code set_group_chat_mode}, which returns an opaque
     * {@code contextvars.Token} that callers can use to restore the previous
     * value. The returned {@link GroupChatModeToken} captures that previous
     * value; call {@link GroupChatModeToken#reset()} to restore it.
     *
     * @param enabled whether group-chat mode is active
     * @return a token capturing the previous state
     */
    public static GroupChatModeToken setGroupChatMode(boolean enabled) {
        boolean previous = GROUP_CHAT_MODE.get();
        GROUP_CHAT_MODE.set(enabled);
        return new GroupChatModeToken(previous);
    }

    /** Whether group-chat mode is active for the current thread. */
    public static boolean isGroupChatMode() {
        return GROUP_CHAT_MODE.get();
    }

    /**
     * Opaque token capturing a prior group-chat-mode state.
     *
     * <p>Translates the {@code contextvars.Token} returned by
     * {@code set_group_chat_mode}. Calling {@link #reset()} restores the
     * captured state.
     */
    public static final class GroupChatModeToken {
        private final boolean previous;

        private GroupChatModeToken(boolean previous) {
            this.previous = previous;
        }

        /** The state captured at the time of the matching {@link #setGroupChatMode} call. */
        public boolean getPrevious() {
            return previous;
        }

        /** Restore the captured state (discards the token produced by this reset). */
        public void reset() {
            setGroupChatMode(previous);
        }
    }

    // ------------------------------------------------------------------
    // Path validation helpers
    // ------------------------------------------------------------------

    /**
     * Check if path contains directory traversal patterns.
     *
     * @param normalized normalized path with forward slashes
     * @return {@code true} if path traversal is detected
     */
    private static boolean isPathTraversalAttempt(String normalized) {
        if (normalized.contains("..")) {
            return true;
        }
        if (normalized.startsWith("/")) {
            return true;
        }
        if (normalized.length() >= 2 && normalized.charAt(1) == ':') {
            return true;
        }
        return false;
    }

    /** Result of validating a memory path: valid flag plus resolved path or error message. */
    private record PathValidation(boolean valid, String value) {
    }

    /**
     * Validate that path is within memory directory.
     *
     * <p>Only allows:
     * <ul>
     *   <li>{@code memory/YYYY-MM-DD.md} (date format files)</li>
     *   <li>{@code memory/USER.md}</li>
     *   <li>{@code memory/MEMORY.md}</li>
     * </ul>
     *
     * @param path relative path to validate
     * @return {@code (is_valid, resolved_path_or_error)}
     */
    private static PathValidation validateMemoryPath(String path) {
        String normalized = path.replace("\\", "/");
        if (isPathTraversalAttempt(normalized)) {
            return new PathValidation(false, "Invalid path: directory traversal not allowed");
        }

        if (path.equals("memory/USER.md") || path.equals("memory/MEMORY.md")) {
            return new PathValidation(true, path);
        }

        if (path.startsWith("memory/")) {
            String filename = path.substring("memory/".length());
            if (DATE_FILE_PATTERN.matcher(filename).matches()) {
                return new PathValidation(true, path);
            }
        }

        return new PathValidation(false,
                "Path must be memory/YYYY-MM-DD.md, memory/USER.md, or memory/MEMORY.md. Got: " + path);
    }

    // ------------------------------------------------------------------
    // Global manager lifecycle
    // ------------------------------------------------------------------

    /**
     * Set global memory manager for tool functions.
     *
     * @param manager     memory index manager (may be {@code null})
     * @param workspaceDir workspace directory
     * @param settings    memory settings (may be {@code null})
     * @param agentId     agent id
     */
    public static void setGlobalMemoryManager(MemoryIndexManager manager, String workspaceDir,
                                               MemorySettings settings, String agentId) {
        globalManager = manager;
        globalWorkspaceDir = workspaceDir;
        globalSettings = settings;
        globalAgentId = agentId;
    }

    /**
     * 初始化记忆管理器（带文件监控）.
     *
     * @param workspaceDir 工作区目录
     * @param agentId     Agent ID
     * @return MemoryIndexManager 实例，如果 memory 未启用则返回 {@code null}
     */
    public static MemoryIndexManager initMemoryManagerAsync(String workspaceDir, String agentId) {
        // Python calls is_memory_enabled() with no mode; the tools live in the
        // agent harness, so the agent-mode context is the faithful default.
        if (!MemoryConfig.isMemoryEnabled("agent")) {
            LOG.info("Memory system is disabled");
            return null;
        }

        if (globalManager != null && workspaceDir.equals(globalWorkspaceDir)) {
            return globalManager;
        }

        MemorySettings settings = MemoryConfig.createMemorySettings(workspaceDir, null);

        globalWorkspaceDir = workspaceDir;
        globalSettings = settings;
        globalAgentId = agentId;

        try {
            globalManager = MemoryIndexManager.get(agentId, workspaceDir, settings);

            if (globalManager != null) {
                LOG.info("Memory manager initialized for: {}", workspaceDir);
            } else {
                LOG.warn("Memory manager not available for: {} (implementation deferred)", workspaceDir);
            }

            return globalManager;

        } catch (Exception e) {
            LOG.error("Failed to initialize memory manager: {}", e.getMessage());
            return null;
        }
    }

    /** Ensure global memory manager is initialized. */
    private static boolean ensureGlobalManager() {
        if (globalManager != null) {
            return true;
        }

        try {
            String workspaceDir = (globalWorkspaceDir != null && !globalWorkspaceDir.isEmpty())
                    ? globalWorkspaceDir : MemoryConfig.DEFAULT_WORKSPACE_DIR;
            if (globalSettings == null) {
                globalSettings = MemoryConfig.createMemorySettings(workspaceDir, null);
            }
            globalManager = MemoryIndexManager.get(globalAgentId, globalWorkspaceDir, globalSettings);
            return globalManager != null;
        } catch (Exception e) {
            LOG.error("Failed to initialize global memory manager: {}", e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Tool: memory_search
    // ------------------------------------------------------------------

    @ToolDefinition(
            name = "memory_search",
            description = "在长期记忆系统中搜索用户的记忆信息。在回答关于之前的工作内容、决策、日期、人物、偏好或待办事项的问题之前，必须先调用此工具。"
    )
    public static Map<String, Object> memorySearch(
            String query,
            Integer maxResults,
            Double minScore,
            String sessionKey) {
        if (!ensureGlobalManager()) {
            return Map.of(
                    "results", List.of(),
                    "disabled", true,
                    "error", "Memory manager not available");
        }

        if (globalManager == null) {
            return Map.of(
                    "results", List.of(),
                    "disabled", true,
                    "error", "Memory manager not initialized");
        }

        try {
            Map<String, Object> opts = null;
            if (maxResults != null || minScore != null || sessionKey != null) {
                opts = new LinkedHashMap<>();
                if (maxResults != null) {
                    opts.put("maxResults", maxResults);
                }
                if (minScore != null) {
                    opts.put("minScore", minScore);
                }
                if (sessionKey != null) {
                    opts.put("sessionKey", sessionKey);
                }
            }

            List<Map<String, Object>> results = globalManager.search(query, opts);

            if (results != null) {
                for (Map<String, Object> r : results) {
                    if (r == null) {
                        continue;
                    }
                    int startLine = asInt(r.get("startLine"));
                    int endLine = asInt(r.get("endLine"));
                    String p = asStr(r.get("path"));
                    if (startLine == endLine) {
                        r.put("citation", p + "#L" + startLine);
                    } else {
                        r.put("citation", p + "#L" + startLine + "-L" + endLine);
                    }
                }
            }

            Map<String, Object> status = globalManager.status();

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("results", results != null ? results : List.of());
            out.put("provider", status != null ? status.get("provider") : null);
            out.put("model", status != null ? status.get("model") : null);
            out.put("disabled", false);
            return out;

        } catch (Exception e) {
            LOG.error("Memory search failed: {}", e.getMessage());
            return Map.of(
                    "results", List.of(),
                    "disabled", true,
                    "error", String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Tool: memory_get
    // ------------------------------------------------------------------

    @ToolDefinition(
            name = "memory_get",
            description = "安全地读取 memory/*.md 文件的指定行。在 memory_search 之后使用，只读取需要的行，保持上下文简洁。"
    )
    public static Map<String, Object> memoryGet(
            String path,
            Integer fromLine,
            Integer lines) {
        if (!ensureGlobalManager()) {
            return Map.of(
                    "path", path,
                    "text", "",
                    "disabled", true,
                    "error", "Memory manager not available");
        }

        if (globalManager == null) {
            return Map.of(
                    "path", path,
                    "text", "",
                    "disabled", true,
                    "error", "Memory manager not initialized");
        }

        try {
            Map<String, Object> result = globalManager.readFile(path, fromLine, lines);
            if (result == null) {
                result = new LinkedHashMap<>();
            }
            Map<String, Object> out = new LinkedHashMap<>(result);
            out.put("disabled", false);
            return out;

        } catch (Exception e) {
            LOG.error("Memory get failed: {}", e.getMessage());
            return Map.of(
                    "path", path,
                    "text", "",
                    "disabled", true,
                    "error", String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Tool: write_memory
    // ------------------------------------------------------------------

    @ToolDefinition(
            name = "write_memory",
            description = "在 memory 目录下创建或更新记忆文件。仅用于写入记忆相关内容，如 memory/USER.md、memory/MEMORY.md 或 memory/*.md 文件。\n"
                    + "禁止用于创建代码文件、配置文件或其他非记忆类文件。"
    )
    public static Map<String, Object> writeMemory(
            String path,
            String content,
            Boolean append) {
        if (isGroupChatMode()) {
            return Map.of("success", false, "error", "群聊模式下禁止写入记忆文件");
        }

        if (MemoryForbidden.containsForbiddenMemoryContent(content)) {
            return Map.of(
                    "success", false,
                    "path", path,
                    "error", "检测到敏感信息，已阻止写入记忆；请删除或脱敏后再保存");
        }

        boolean doAppend = append != null && append;

        try {
            PathValidation validation = validateMemoryPath(path);
            if (!validation.valid()) {
                return Map.of(
                        "success", false,
                        "path", path,
                        "error", validation.value());
            }

            String resolvedPath = validation.value();
            Path fullPath = Path.of(globalWorkspaceDir, resolvedPath);

            Path parent = fullPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }

            boolean fileExisted = Files.exists(fullPath);

            StandardOpenOption[] options = doAppend
                    ? new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.APPEND}
                    : new StandardOpenOption[]{StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                        StandardOpenOption.TRUNCATE_EXISTING};
            Files.writeString(fullPath, content + "\n", StandardCharsets.UTF_8, options);

            LOG.info("{} file: {}", doAppend ? "Appended to" : "Wrote", resolvedPath);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("path", resolvedPath);
            out.put("fullPath", fullPath.toString());
            out.put("appended", doAppend);
            out.put("fileExisted", fileExisted);
            return out;

        } catch (Exception e) {
            LOG.error("Write failed: {}", e.getMessage());
            return Map.of(
                    "success", false,
                    "path", path,
                    "error", String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Tool: edit_memory
    // ------------------------------------------------------------------

    @ToolDefinition(
            name = "edit_memory",
            description = "精确编辑 memory 目录下的文件内容。仅用于更新记忆文件（如 memory/USER.md、memory/MEMORY.md）。\n"
                    + "oldText 必须完全匹配文件中的内容。如果 oldText 出现多次，需要更具体地指定。"
    )
    public static Map<String, Object> editMemory(
            String path,
            String oldText,
            String newText) {
        if (isGroupChatMode()) {
            return Map.of("success", false, "error", "群聊模式下禁止编辑记忆文件");
        }

        if (MemoryForbidden.containsForbiddenMemoryContent(newText)) {
            return Map.of(
                    "success", false,
                    "path", path,
                    "error", "检测到敏感信息，已阻止写入记忆；请删除或脱敏后再保存");
        }

        try {
            PathValidation validation = validateMemoryPath(path);
            if (!validation.valid()) {
                return Map.of(
                        "success", false,
                        "path", path,
                        "error", validation.value());
            }

            String resolvedPath = validation.value();
            Path fullPath = Path.of(globalWorkspaceDir, resolvedPath);

            if (!Files.exists(fullPath)) {
                return Map.of(
                        "success", false,
                        "path", path,
                        "error", "File not found: " + path);
            }

            String content = new String(Files.readAllBytes(fullPath), StandardCharsets.UTF_8);

            if (!content.contains(oldText)) {
                return Map.of(
                        "success", false,
                        "path", path,
                        "error", "oldText not found in file. Use read_memory tool to check exact content.");
            }

            int occurrences = countOccurrences(content, oldText);
            if (occurrences > 1) {
                return Map.of(
                        "success", false,
                        "path", path,
                        "error", "oldText appears " + occurrences + " times in file. Be more specific.");
            }

            int idx = content.indexOf(oldText);
            String newContent = content.substring(0, idx) + newText + content.substring(idx + oldText.length());

            Files.writeString(fullPath, newContent + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);

            LOG.info("Edited file: {}", resolvedPath);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("path", resolvedPath);
            out.put("replaced", oldText);
            out.put("with", newText);
            return out;

        } catch (Exception e) {
            LOG.error("Edit failed: {}", e.getMessage());
            return Map.of(
                    "success", false,
                    "path", path,
                    "error", String.valueOf(e.getMessage()));
        }
    }

    // ------------------------------------------------------------------
    // Tool: read_memory
    // ------------------------------------------------------------------

    @ToolDefinition(
            name = "read_memory",
            description = "读取 memory 目录下的文件内容。仅用于读取记忆文件（如 memory/USER.md、memory/MEMORY.md 或 memory/*.md）。"
    )
    public static Map<String, Object> readMemory(
            String path,
            Integer offset,
            Integer limit) {
        try {
            PathValidation validation = validateMemoryPath(path);
            if (!validation.valid()) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("path", path);
                out.put("content", "");
                out.put("error", validation.value());
                return out;
            }

            String resolvedPath = validation.value();
            Path fullPath = Path.of(globalWorkspaceDir, resolvedPath);

            if (!Files.exists(fullPath)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("path", path);
                out.put("content", "");
                out.put("error", "File not found: " + path);
                return out;
            }

            if (!Files.isRegularFile(fullPath)) {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("success", false);
                out.put("path", path);
                out.put("content", "");
                out.put("error", "Not a file: " + path);
                return out;
            }

            // Python open(..., errors="replace"): replace malformed bytes with U+FFFD.
            // new String(bytes, UTF_8) reproduces that replacement behaviour.
            String raw = new String(Files.readAllBytes(fullPath), StandardCharsets.UTF_8);
            List<String> lines = readLinesKeepEndings(raw);

            int totalLines = lines.size();

            int start;
            if (offset != null) {
                start = Math.max(0, offset - 1);
            } else {
                start = 0;
            }

            int end;
            if (limit != null) {
                end = Math.min(start + limit, totalLines);
            } else {
                end = totalLines;
            }

            // Python slicing clamps gracefully; emulate that here.
            int s = Math.min(start, totalLines);
            int e = Math.min(Math.max(end, s), totalLines);
            if (e < s) {
                e = s;
            }

            List<String> selected = new ArrayList<>(lines.subList(s, e));
            String content = String.join("", selected);

            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", true);
            out.put("path", resolvedPath);
            out.put("content", content);
            out.put("totalLines", totalLines);
            out.put("startLine", s + 1);
            out.put("endLine", e);
            out.put("truncated", limit != null && e < totalLines);
            return out;

        } catch (Exception e) {
            LOG.error("Read failed: {}", e.getMessage());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("success", false);
            out.put("path", path);
            out.put("content", "");
            out.put("error", String.valueOf(e.getMessage()));
            return out;
        }
    }

    // ------------------------------------------------------------------
    // Tool registry
    // ------------------------------------------------------------------

    /**
     * 获取使用 @ToolDefinition 装饰器的工具列表.
     *
     * <p>Translates Python {@code get_decorated_tools}, which returns the list of
     * {@code @tool}-decorated callables. In Java the decorated units are the
     * annotated {@link java.lang.reflect.Method}s, so this returns those methods
     * (in the same order as the Python list) for reflective registration.
     *
     * @return the five tool methods annotated with {@link ToolDefinition}
     */
    public static List<java.lang.reflect.Method> getDecoratedTools() {
        try {
            return List.of(
                    toolMethod("memorySearch", String.class, Integer.class, Double.class, String.class),
                    toolMethod("memoryGet", String.class, Integer.class, Integer.class),
                    toolMethod("writeMemory", String.class, String.class, Boolean.class),
                    toolMethod("editMemory", String.class, String.class, String.class),
                    toolMethod("readMemory", String.class, Integer.class, Integer.class));
        } catch (NoSuchMethodException e) {
            LOG.error("Failed to enumerate memory tools", e);
            return List.of();
        }
    }

    private static java.lang.reflect.Method toolMethod(String name, Class<?>... paramTypes)
            throws NoSuchMethodException {
        return MemoryTools.class.getMethod(name, paramTypes);
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    /** Split text into lines, keeping each line's trailing newline (matches Python {@code readlines()}). */
    private static List<String> readLinesKeepEndings(String text) {
        List<String> lines = new ArrayList<>();
        if (text == null || text.isEmpty()) {
            return lines;
        }
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                lines.add(text.substring(start, i + 1));
                start = i + 1;
            }
        }
        if (start < text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    /** Count non-overlapping occurrences of {@code sub} in {@code text}. */
    private static int countOccurrences(String text, String sub) {
        if (text == null || sub == null || sub.isEmpty()) {
            return 0;
        }
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) != -1) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    /** Best-effort int coercion for the loosely-typed maps returned by the manager. */
    private static int asInt(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o == null) {
            return 0;
        }
        try {
            return Integer.parseInt(o.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Best-effort string coercion for the loosely-typed maps returned by the manager. */
    private static String asStr(Object o) {
        return o == null ? "" : o.toString();
    }

    // ------------------------------------------------------------------
    // Forward contract for the deferred memory index manager
    // ------------------------------------------------------------------

    /**
     * Contract for the built-in memory index manager (SQLite + vector + FTS5).
     *
     * <p>Corresponds to Python {@code memory/manager.py::MemoryIndexManager}. The
     * concrete implementation is intentionally <b>deferred</b> (Phase 1 Risk 2
     * decision — see
     * {@link com.openjiuwen.swarm.agents.harness.common.memory.Memory}). Until a
     * JDBC-backed implementation is provided, {@link #get} returns {@code null}
     * and the search/read tools report the manager as unavailable.
     */
    public interface MemoryIndexManager {

        /**
         * Search memory for relevant content.
         *
         * @param query search query
         * @param opts  optional search options (may be {@code null}); honours
         *              {@code maxResults}, {@code minScore}, {@code sessionKey}
         * @return list of result maps
         */
        List<Map<String, Object>> search(String query, Map<String, Object> opts);

        /**
         * Read file content.
         *
         * @param relPath  relative path
         * @param fromLine starting line (1-based), or {@code null}
         * @param lines    number of lines, or {@code null}
         * @return file content map
         */
        Map<String, Object> readFile(String relPath, Integer fromLine, Integer lines);

        /** Get memory system status. */
        Map<String, Object> status();

        /**
         * Get or create a memory index manager.
         *
         * <p>Deferred: returns {@code null} until a JDBC-backed implementation is
         * ported.
         *
         * @param agentId     agent id
         * @param workspaceDir workspace directory
         * @param settings    memory settings (may be {@code null})
         * @return a manager instance, or {@code null} if unavailable
         */
        static MemoryIndexManager get(String agentId, String workspaceDir, MemorySettings settings) {
            LoggerFactory.getLogger("MemoryIndexManager")
                    .warn("MemoryIndexManager is not yet ported (Risk 2 deferral); returning null");
            return null;
        }
    }
}
