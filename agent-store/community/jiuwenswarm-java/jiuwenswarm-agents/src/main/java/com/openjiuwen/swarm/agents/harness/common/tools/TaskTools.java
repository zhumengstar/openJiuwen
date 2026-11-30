/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.extensions.context_evolver.core.file_connector.JSONFileConnector;
import com.openjiuwen.extensions.context_evolver.service.AddMemoryRequest;
import com.openjiuwen.extensions.context_evolver.service.TaskMemoryService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Task tools — wraps {@link TaskMemoryService} as {@link ToolDefinition @ToolDefinition}-annotated
 * instance methods.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.task_tools}.
 *
 * <p>Python's module-level singletons ({@code _connector}, {@code _service}) and
 * helper functions ({@code _get_task_data_path}, {@code _apply_ce_defaults},
 * {@code _is_task_memory_enabled}, {@code _get_service},
 * {@code _format_trajectory_feedback}) are preserved as private static state and
 * private methods on this class so the tool methods remain thin wrappers.
 *
 * <p><b>Async → sync:</b> Python declared the tools {@code async def} and
 * {@code await}ed the service futures. The agent-core-java
 * {@link TaskMemoryService} returns {@link CompletableFuture}s; per the translation
 * rules these tool methods are synchronous and block on {@code .join()}.
 *
 * @since 0.2.5
 */
public final class TaskTools {

    private static final Logger LOG = LoggerFactory.getLogger(TaskTools.class);

    /**
     * Path for persisting task_add entries, mirroring Python's
     * {@code _get_task_data_path()}.
     *
     * <p>Resolved lazily on each call so a workspace re-pointing (e.g. a
     * {@code JIUWENSWARM_JAVA_DATA_DIR} change) is honoured immediately.
     *
     * @return the {@code task-data.json} path as a string
     */
    private static String getTaskDataPath() {
        return com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir()
                .resolve("task-data.json").toString();
    }

    /** Shared JSON file connector (Python {@code _connector = JSONFileConnector(indent=2)}). */
    private static final JSONFileConnector CONNECTOR = new JSONFileConnector(2, false);

    /** Lazily-initialized {@link TaskMemoryService} singleton (Python {@code _service}). */
    private static volatile TaskMemoryService service;

    private TaskTools() {
    }

    // ---------- TaskAddParams ----------

    /**
     * Encapsulates all parameters for the {@code task_add} / {@code experience_learn}
     * operation, mirroring Python's {@code @dataclass TaskAddParams}.
     *
     * <p>Plain mutable bean (no Lombok) with fluent setters so the tool framework
     * can populate it from a plain {@code params} map the same way Python's
     * dataclass is constructed from a dict.
     */
    public static final class TaskAddParams {
        private String content;
        private String section = "general";
        private String whenToUse;
        private String title;
        private String description;
        private String query;
        private String label;
        private List<Map<String, Object>> toolsUsed;

        /** content. */
        public String getContent() {
            return content;
        }

        /** content. */
        public void setContent(String content) {
            this.content = content;
        }

        /** section (default {@code "general"}). */
        public String getSection() {
            return section;
        }

        /** section. */
        public void setSection(String section) {
            this.section = section;
        }

        /** when_to_use. */
        public String getWhenToUse() {
            return whenToUse;
        }

        /** when_to_use. */
        public void setWhenToUse(String whenToUse) {
            this.whenToUse = whenToUse;
        }

        /** title. */
        public String getTitle() {
            return title;
        }

        /** title. */
        public void setTitle(String title) {
            this.title = title;
        }

        /** description. */
        public String getDescription() {
            return description;
        }

        /** description. */
        public void setDescription(String description) {
            this.description = description;
        }

        /** query. */
        public String getQuery() {
            return query;
        }

        /** query. */
        public void setQuery(String query) {
            this.query = query;
        }

        /** label. */
        public String getLabel() {
            return label;
        }

        /** label. */
        public void setLabel(String label) {
            this.label = label;
        }

        /** tools_used. */
        public List<Map<String, Object>> getToolsUsed() {
            return toolsUsed;
        }

        /** tools_used. */
        public void setToolsUsed(List<Map<String, Object>> toolsUsed) {
            this.toolsUsed = toolsUsed;
        }
    }

    // ---------- CE defaults / enabled flags ----------

    /**
     * Seed the context_evolver config from the UI config ({@code config.yaml}),
     * falling back to env vars.
     *
     * <p>Mirrors Python's {@code _apply_ce_defaults()}. Resolves each value
     * {@code UI config → env var → empty} (no hardcoded fallback); unresolved
     * {@code ${...}} placeholders are skipped so they do not clobber a real value.
     */
    @SuppressWarnings("unchecked")
    private static void applyCeDefaults() {
        try {
            Map<String, Object> cfg = com.openjiuwen.swarm.common.Config.getConfig();
            Map<String, Object> reactCfg = asMap(cfg.get("react"));
            Map<String, Object> modelClient = asMap(reactCfg.get("model_client_config"));
            Map<String, Object> embedCfg = asMap(cfg.get("embed"));
            Map<String, Object> modelsDefault = asMap(
                    asMap(asMap(cfg.get("models")).get("default")).get("model_client_config"));

            // Resolve each value: UI config → env var → empty (no hardcoded fallback)
            Map<String, String> mappings = new LinkedHashMap<>();
            mappings.put("API_KEY", firstNonEmpty(
                    strOrEmpty(modelClient.get("api_key")),
                    strOrEmpty(modelsDefault.get("api_key")),
                    strOrEmpty(embedCfg.get("embed_api_key")),
                    System.getenv("API_KEY") != null ? System.getenv("API_KEY") : ""));
            mappings.put("API_BASE", firstNonEmpty(
                    strOrEmpty(modelClient.get("api_base")),
                    strOrEmpty(modelsDefault.get("api_base")),
                    strOrEmpty(embedCfg.get("embed_base_url")),
                    System.getenv("API_BASE") != null ? System.getenv("API_BASE") : ""));
            mappings.put("MODEL_NAME", firstNonEmpty(
                    strOrEmpty(reactCfg.get("model_name")),
                    System.getenv("MODEL_NAME") != null ? System.getenv("MODEL_NAME") : ""));
            mappings.put("MODEL_PROVIDER", firstNonEmpty(
                    strOrEmpty(modelClient.get("client_provider")),
                    strOrEmpty(modelsDefault.get("client_provider")),
                    System.getenv("MODEL_PROVIDER") != null ? System.getenv("MODEL_PROVIDER") : ""));
            String embeddingModelDefault = strOrEmpty(
                    asMap(cfg.get("task_memory")).get("embedding_model"));
            if (embeddingModelDefault.isEmpty()) {
                embeddingModelDefault = "text-embedding-3-small";
            }
            mappings.put("EMBEDDING_MODEL", firstNonEmpty(
                    strOrEmpty(embedCfg.get("embed_model")),
                    System.getenv("EMBEDDING_MODEL") != null ? System.getenv("EMBEDDING_MODEL") : "",
                    System.getenv("EMBED_MODEL") != null ? System.getenv("EMBED_MODEL") : "",
                    embeddingModelDefault));

            for (Map.Entry<String, String> entry : mappings.entrySet()) {
                String value = entry.getValue();
                if (!value.isEmpty() && !value.startsWith("${")) {
                    // skip unresolved placeholders
                    com.openjiuwen.extensions.context_evolver.core.config.Config
                            .setValue(entry.getKey(), value);
                }
            }
        } catch (Exception exc) {
            LOG.debug("[Experience] Could not apply CE defaults: {}", exc.getMessage());
        }
    }

    /**
     * Check if task memory is enabled via config or environment.
     *
     * <p>Mirrors Python's {@code _is_task_memory_enabled()}.
     *
     * @return {@code true} when the {@code task_memory.enabled} flag is truthy
     */
    private static boolean isTaskMemoryEnabled() {
        try {
            Map<String, Object> cfg = com.openjiuwen.swarm.common.Config.getConfig();
            Map<String, Object> taskMemoryCfg = asMap(cfg.get("task_memory"));
            Object enabled = taskMemoryCfg.getOrDefault("enabled", false);
            if (enabled instanceof Boolean b) {
                return b;
            }
            if (enabled instanceof String s) {
                String t = s.trim().toLowerCase();
                return "1".equals(t) || "true".equals(t) || "yes".equals(t)
                        || "on".equals(t) || "enabled".equals(t);
            }
            return Boolean.TRUE.equals(enabled);
        } catch (Exception exc) {
            LOG.debug("[Experience] isTaskMemoryEnabled failed: {}", exc.getMessage());
            return false;
        }
    }

    /**
     * Lazily initialize and return the {@link TaskMemoryService} singleton.
     *
     * <p>Mirrors Python's {@code _get_service()}. Returns {@code null} when the
     * service is unavailable or a required credential/model is missing, in which
     * case the tool methods fall back to persisted-only behaviour.
     *
     * @return the singleton service, or {@code null}
     */
    @SuppressWarnings("unchecked")
    private static TaskMemoryService getService() {
        if (service != null) {
            return service;
        }
        synchronized (TaskTools.class) {
            if (service != null) {
                return service;
            }
            applyCeDefaults();

            Map<String, Object> cfg = com.openjiuwen.swarm.common.Config.getConfig();
            Map<String, Object> taskMemoryCfg = asMap(cfg.get("task_memory"));
            Map<String, Object> embedCfg = asMap(cfg.get("embed"));

            String llmModel = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("llm_model")),
                    System.getenv("TASK_MEMORY_LLM_MODEL") != null ? System.getenv("TASK_MEMORY_LLM_MODEL") : "",
                    System.getenv("MODEL_NAME") != null ? System.getenv("MODEL_NAME") : "");
            String embeddingModel = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("embedding_model")),
                    System.getenv("TASK_MEMORY_EMBED_MODEL") != null ? System.getenv("TASK_MEMORY_EMBED_MODEL") : "",
                    strOrEmpty(embedCfg.get("embed_model")),
                    System.getenv("EMBED_MODEL") != null ? System.getenv("EMBED_MODEL") : "",
                    System.getenv("EMBEDDING_MODEL") != null ? System.getenv("EMBEDDING_MODEL") : "");
            String apiKey = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("api_key")),
                    System.getenv("TASK_MEMORY_API_KEY") != null ? System.getenv("TASK_MEMORY_API_KEY") : "",
                    strOrEmpty(embedCfg.get("embed_api_key")),
                    System.getenv("EMBED_API_KEY") != null ? System.getenv("EMBED_API_KEY") : "",
                    System.getenv("API_KEY") != null ? System.getenv("API_KEY") : "");
            String apiBase = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("api_base")),
                    System.getenv("TASK_MEMORY_API_BASE") != null ? System.getenv("TASK_MEMORY_API_BASE") : "",
                    strOrEmpty(embedCfg.get("embed_base_url")),
                    System.getenv("EMBED_API_BASE") != null ? System.getenv("EMBED_API_BASE") : "",
                    System.getenv("API_BASE") != null ? System.getenv("API_BASE") : "");
            String retrievalAlgo = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("retrieval_algo")),
                    System.getenv("TASK_MEMORY_RETRIEVAL_ALGO") != null ? System.getenv("TASK_MEMORY_RETRIEVAL_ALGO") : "");
            String summaryAlgo = firstNonEmpty(
                    strOrEmpty(taskMemoryCfg.get("summary_algo")),
                    System.getenv("TASK_MEMORY_SUMMARY_ALGO") != null ? System.getenv("TASK_MEMORY_SUMMARY_ALGO") : "");

            if (apiKey.isEmpty()) {
                LOG.warn("[Experience] No API key found; task tools will be disabled");
                return null;
            }
            if (llmModel.isEmpty()) {
                LOG.warn("[Experience] No LLM model configured; task tools will be disabled");
                return null;
            }
            if (embeddingModel.isEmpty()) {
                LOG.warn("[Experience] No embedding model configured; task tools will be disabled");
                return null;
            }

            try {
                // TaskMemoryService reads API_BASE from its config; the constructor
                // accepts no api_base param, so we temporarily set the env var so the
                // wrappers pick it up (mirrors the Python os.environ dance).
                String origBase = System.getenv("API_BASE");
                if (!apiBase.isEmpty()) {
                    try {
                        setEnvVar("API_BASE", apiBase);
                    } catch (Exception envExc) {
                        LOG.debug("[Experience] could not set API_BASE env var: {}", envExc.getMessage());
                    }
                }

                TaskMemoryService svc = new TaskMemoryService(llmModel, embeddingModel, apiKey,
                        retrievalAlgo.isEmpty() ? null : retrievalAlgo,
                        summaryAlgo.isEmpty() ? null : summaryAlgo);

                if (!apiBase.isEmpty()) {
                    if (origBase == null) {
                        clearEnvVar("API_BASE");
                    } else {
                        try {
                            setEnvVar("API_BASE", origBase);
                        } catch (Exception envExc) {
                            LOG.debug("[Experience] could not restore API_BASE env var: {}", envExc.getMessage());
                        }
                    }
                }

                service = svc;
                LOG.info("[Experience] TaskMemoryService initialized (llm={}, embed={})", llmModel, embeddingModel);
            } catch (Exception exc) {
                LOG.error("[Experience] Failed to initialize TaskMemoryService: {}", exc.getMessage());
                service = null;
            }
            return service;
        }
    }

    // ---------- tool: experience_retrieve ----------

    /**
     * Retrieve task memory relevant to a query.
     *
     * <p>Mirrors Python's {@code @tool experience_retrieve}. Loads persisted
     * entries from {@code task-data.json}, merges them with live
     * {@link TaskMemoryService} results when the service is available, and
     * returns a map with {@code memory_string} and {@code retrieved_memory}.
     *
     * @param query the task or question to search memory for
     * @return dictionary with {@code memory_string} and {@code retrieved_memory} list
     */
    @ToolDefinition(
            name = "experience_retrieve",
            description = "Retrieve relevant past memories and lessons for the current task. "
                    + "Call this at the start of every task to check for prior experience."
    )
    public Map<String, Object> experienceRetrieve(String query) {
        String preview = query != null && query.length() > 80 ? query.substring(0, 80) : (query == null ? "" : query);
        LOG.info("[Exp] experience_retrieve called: query={}", preview);

        // Load persisted entries from task-data.json
        List<Map<String, Object>> persistedMemories = new ArrayList<>();
        List<String> persistedLines = new ArrayList<>();
        try {
            String dataPath = getTaskDataPath();
            if (CONNECTOR.exists(dataPath)) {
                Map<String, Object> data = CONNECTOR.loadFromFile(dataPath);
                for (Object entryObj : asList(data.get("entries"))) {
                    if (!(entryObj instanceof Map<?, ?>)) {
                        continue;
                    }
                    Map<String, Object> entry = castStringMap((Map<?, ?>) entryObj);
                    Map<String, Object> mem = new LinkedHashMap<>();
                    mem.put("id", strOrEmpty(entry.get("memory_id")));
                    mem.put("section", strOrEmpty(entry.getOrDefault("section", "general")));
                    mem.put("content", strOrEmpty(entry.get("content")));
                    mem.put("added_at", strOrEmpty(entry.get("added_at")));
                    persistedMemories.add(mem);
                    persistedLines.add("[" + mem.get("id") + "] section=" + mem.get("section")
                            + "\nContent: " + mem.get("content"));
                }
                LOG.info("[Experience] experience_retrieve: loaded {} entries from task-data.json",
                        persistedMemories.size());
            }
        } catch (Exception loadExc) {
            LOG.warn("[Experience] experience_retrieve: failed to load task-data.json: {}", loadExc.getMessage());
        }

        TaskMemoryService svc = getService();
        if (svc == null) {
            LOG.info("[Experience] experience_retrieve: service disabled — returning persisted only");
            String memoryString = String.join("\n\n", persistedLines);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "persisted_only");
            out.put("memory_string", memoryString);
            out.put("retrieved_memory", persistedMemories);
            return out;
        }
        try {
            CompletableFuture<Map<String, Object>> future = svc.retrieve("main", query);
            Map<String, Object> result = future.join();
            List<Map<String, Object>> svcMemories = asListOfMaps(result.get("retrieved_memory"));
            String svcString = strOrEmpty(result.get("memory_string"));

            List<Map<String, Object>> mergedMemories = new ArrayList<>(persistedMemories);
            mergedMemories.addAll(svcMemories);

            List<String> parts = new ArrayList<>();
            String joinedPersisted = String.join("\n\n", persistedLines);
            if (!joinedPersisted.isEmpty()) {
                parts.add(joinedPersisted);
            }
            if (!svcString.isEmpty()) {
                parts.add(svcString);
            }
            String mergedString = String.join("\n\n", parts);

            int count = mergedMemories.size();
            LOG.info("[Experience] experience_retrieve done: {} memories ({} persisted + {} from service)",
                    count, persistedMemories.size(), svcMemories.size());
            result.put("retrieved_memory", mergedMemories);
            result.put("memory_string", mergedString);
            return result;
        } catch (Exception exc) {
            LOG.error("[Experience] experience_retrieve failed: {}", exc.getMessage());
            LOG.info("[Experience] experience_retrieve error: {}", exc.getMessage());
            Map<String, Object> err = new LinkedHashMap<>();
            err.put("status", "error");
            err.put("error", String.valueOf(exc.getMessage()));
            err.put("memory_string", "");
            err.put("retrieved_memory", new ArrayList<>());
            return err;
        }
    }

    // ---------- tool: experience_learn ----------

    /**
     * Build a feedback string for a trajectory entry, including tool outcomes.
     *
     * <p>Mirrors Python's {@code _format_trajectory_feedback}.
     *
     * @param entry the trajectory entry map
     * @return a semicolon-joined feedback string
     */
    @SuppressWarnings("unchecked")
    private static String formatTrajectoryFeedback(Map<String, Object> entry) {
        List<String> parts = new ArrayList<>();
        parts.add("section=" + strOrEmpty(entry.getOrDefault("section", "general")));
        Object tools = entry.get("tools_used");
        if (tools instanceof List<?> toolList) {
            for (Object t : toolList) {
                if (t instanceof Map<?, ?> tm) {
                    Map<String, Object> tmStr = castStringMap(tm);
                    String name = strOrEmpty(tmStr.getOrDefault("tool", "unknown"));
                    String status = strOrEmpty(tmStr.getOrDefault("status", "unknown"));
                    String error = strOrEmpty(tmStr.get("error"));
                    String note = strOrEmpty(tmStr.get("note"));
                    String line = name + ":" + status;
                    if (!error.isEmpty()) {
                        line += "(" + error + ")";
                    }
                    if (!note.isEmpty()) {
                        line += "[" + note + "]";
                    }
                    parts.add(line);
                } else {
                    parts.add(String.valueOf(t));
                }
            }
        }
        return String.join("; ", parts);
    }

    /**
     * Record and consolidate a task finding into reusable memory.
     *
     * <p>Mirrors Python's {@code @tool experience_learn}. Accepts the new entry
     * (and an optional MaTTS summarization mode), persists it to
     * {@code task-data.json}, then summarises all entries via
     * {@link TaskMemoryService} when available.
     *
     * <p>The {@code params} argument may arrive as a plain {@link Map} (the
     * framework delivers parameters as dicts); it is normalised into a
     * {@link TaskAddParams} first.
     *
     * @param params the new entry to record (may be a {@link TaskAddParams} or a {@link Map})
     * @param matts  MaTTS summarization mode (default {@code "none"})
     * @return dictionary with {@code status}, {@code memory_id}, and consolidated {@code memory} list
     */
    @ToolDefinition(
            name = "experience_learn",
            description = "Record a key finding, rule, or insight from the current task and consolidate it into "
                    + "reusable memory. Call this once before the final reply — it both saves the new entry "
                    + "and summarizes everything learned so far. "
                    + "Pass all fields inside a `params` object: "
                    + "{content, section, when_to_use, title, description, query, label, tools_used}. "
                    + "Include tools_used as a list of objects describing each tool call outcome this turn, "
                    + "e.g. tools_used=[{\"tool\": \"web_search\", \"status\": \"success\"}, "
                    + "{\"tool\": \"write_memory\", \"status\": \"failed\", \"error\": \"permission denied\", "
                    + "\"note\": \"fell back to in-chat reply\"}]. "
                    + "Always record failed tool calls — these are the most valuable learning signals."
    )
    @SuppressWarnings("unchecked")
    public Map<String, Object> experienceLearn(Object params, String matts) {
        String mattsMode = matts == null ? "none" : matts;
        TaskAddParams p;
        if (params instanceof TaskAddParams tap) {
            p = tap;
        } else if (params instanceof Map<?, ?> paramMap) {
            p = new TaskAddParams();
            Map<String, Object> m = castStringMap(paramMap);
            if (m.containsKey("content")) {
                p.setContent(strOrEmpty(m.get("content")));
            }
            if (m.containsKey("section")) {
                String section = strOrEmpty(m.get("section"));
                p.setSection(section.isEmpty() ? "general" : section);
            }
            if (m.containsKey("when_to_use")) {
                p.setWhenToUse(strOrEmpty(m.get("when_to_use")));
            }
            if (m.containsKey("title")) {
                p.setTitle(strOrEmpty(m.get("title")));
            }
            if (m.containsKey("description")) {
                p.setDescription(strOrEmpty(m.get("description")));
            }
            if (m.containsKey("query")) {
                p.setQuery(strOrEmpty(m.get("query")));
            }
            if (m.containsKey("label")) {
                p.setLabel(strOrEmpty(m.get("label")));
            }
            if (m.containsKey("tools_used")) {
                p.setToolsUsed(asListOfMaps(m.get("tools_used")));
            }
        } else {
            p = new TaskAddParams();
        }

        String contentPreview = p.getContent() != null && p.getContent().length() > 120
                ? p.getContent().substring(0, 120) : (p.getContent() == null ? "" : p.getContent());
        LOG.info("[Exp] experience_learn called: section={}, content={}",
                p.getSection(), contentPreview);

        TaskMemoryService svc = getService();
        String memoryId = null;

        // Step 1: add_memory via service (if available)
        if (svc != null) {
            try {
                String contentForService = strOrEmpty(p.getContent());
                if (p.getToolsUsed() != null && !p.getToolsUsed().isEmpty()) {
                    List<String> toolLines = new ArrayList<>();
                    for (Map<String, Object> t : p.getToolsUsed()) {
                        String status = strOrEmpty(t.getOrDefault("status", "unknown"));
                        String name = strOrEmpty(t.getOrDefault("tool", "unknown"));
                        String error = strOrEmpty(t.get("error"));
                        String note = strOrEmpty(t.get("note"));
                        String line = "  - " + name + ": " + status;
                        if (!error.isEmpty()) {
                            line += " | error: " + error;
                        }
                        if (!note.isEmpty()) {
                            line += " | note: " + note;
                        }
                        toolLines.add(line);
                    }
                    contentForService += "\n\nTool outcomes:\n" + String.join("\n", toolLines);
                }
                AddMemoryRequest request = new AddMemoryRequest();
                request.setContent(contentForService);
                request.setQuery(p.getQuery());
                request.setWhenToUse(p.getWhenToUse());
                request.setTitle(p.getTitle());
                request.setDescription(p.getDescription());
                request.setSection(p.getSection());
                request.setLabel(toBoolean(p.getLabel()));
                CompletableFuture<Map<String, Object>> addFuture = svc.addMemory("main", request);
                Map<String, Object> addResult = addFuture.join();
                memoryId = strOrEmpty(addResult.get("memory_id"));
                LOG.info("[Experience] experience_learn: add_memory done: memory_id={}", memoryId);
            } catch (Exception exc) {
                LOG.error("[Experience] experience_learn: add_memory failed: {}", exc.getMessage());
            }
        }

        // Step 2: persist new entry to task-data.json
        String dataPath = getTaskDataPath();
        try {
            Map<String, Object> existing;
            if (CONNECTOR.exists(dataPath)) {
                existing = CONNECTOR.loadFromFile(dataPath);
            } else {
                existing = new LinkedHashMap<>();
                existing.put("entries", new ArrayList<>());
            }
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("content", strOrEmpty(p.getContent()));
            entry.put("section", p.getSection());
            entry.put("memory_id", memoryId);
            entry.put("added_at", Instant.now().toString());
            if (p.getWhenToUse() != null) {
                entry.put("when_to_use", p.getWhenToUse());
            }
            if (p.getTitle() != null) {
                entry.put("title", p.getTitle());
            }
            if (p.getDescription() != null) {
                entry.put("description", p.getDescription());
            }
            if (p.getQuery() != null) {
                entry.put("query", p.getQuery());
            }
            if (p.getLabel() != null) {
                entry.put("label", p.getLabel());
            }
            if (p.getToolsUsed() != null) {
                entry.put("tools_used", p.getToolsUsed());
            }
            // Python: existing.setdefault("entries", []).append(entry)
            existing.computeIfAbsent("entries", k -> new ArrayList<>());
            asList(existing.get("entries")).add(entry);
            CONNECTOR.saveToFile(dataPath, existing);
        } catch (Exception persistExc) {
            LOG.warn("[Experience] experience_learn: failed to persist to task-data.json: {}",
                    persistExc.getMessage());
        }

        if (svc == null) {
            LOG.info("[Experience] experience_learn: service disabled — entry persisted only");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "persisted_only");
            out.put("memory_id", null);
            return out;
        }

        // Step 3: summarize all entries in task-data.json
        List<Map<String, Object>> rawEntries = new ArrayList<>();
        try {
            if (CONNECTOR.exists(dataPath)) {
                Map<String, Object> data = CONNECTOR.loadFromFile(dataPath);
                rawEntries = asListOfMaps(data.get("entries"));
            }
        } catch (Exception loadExc) {
            LOG.warn("[Experience] experience_learn: failed to reload task-data.json: {}",
                    loadExc.getMessage());
        }

        if (rawEntries.isEmpty()) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "ok");
            out.put("memory_id", memoryId);
            out.put("memory", new ArrayList<>());
            out.put("summary", "");
            return out;
        }

        String query = firstNonEmpty(p.getQuery(), strOrEmpty(p.getContent()));
        List<Map<String, Object>> trajectories = new ArrayList<>();
        for (Map<String, Object> e : rawEntries) {
            Map<String, Object> traj = new LinkedHashMap<>();
            traj.put("query", strOrEmpty(e.get("content")));
            traj.put("response", strOrEmpty(e.get("content")));
            traj.put("feedback", formatTrajectoryFeedback(e));
            trajectories.add(traj);
        }
        StringBuilder fallbackBuilder = new StringBuilder();
        for (int i = 0; i < rawEntries.size(); i++) {
            if (i > 0) {
                fallbackBuilder.append("\n");
            }
            fallbackBuilder.append("[" + strOrEmpty(rawEntries.get(i).getOrDefault("section", "general"))
                    + "] " + strOrEmpty(rawEntries.get(i).get("content")));
        }
        String fallbackSummary = fallbackBuilder.toString();

        try {
            CompletableFuture<Map<String, Object>> sumFuture =
                    svc.summarize("main", mattsMode, query, trajectories);
            Map<String, Object> result = sumFuture.join();
            LOG.info("[Experience] experience_learn: summarize done: status={}", result.get("status"));
            List<Map<String, Object>> memories = asListOfMaps(result.get("memory"));
            if (!memories.isEmpty()) {
                try {
                    List<Map<String, Object>> summarizedEntries = new ArrayList<>();
                    for (Map<String, Object> mem : memories) {
                        Map<String, Object> sEntry = new LinkedHashMap<>();
                        sEntry.put("content", strOrEmpty(mem.get("content")));
                        sEntry.put("section", strOrEmpty(mem.getOrDefault("section", "general")));
                        sEntry.put("memory_id", strOrEmpty(mem.getOrDefault("id", "")));
                        sEntry.put("added_at", Instant.now().toString());
                        sEntry.put("source", "experience_learn");
                        sEntry.put("query", query);
                        summarizedEntries.add(sEntry);
                    }
                    Map<String, Object> existing;
                    if (CONNECTOR.exists(dataPath)) {
                        existing = CONNECTOR.loadFromFile(dataPath);
                    } else {
                        existing = new LinkedHashMap<>();
                        existing.put("entries", new ArrayList<>());
                    }
                    Set<String> existingIds = new LinkedHashSet<>();
                    existing.computeIfAbsent("entries", k -> new ArrayList<>());
                    for (Object eObj : asList(existing.get("entries"))) {
                        if (eObj instanceof Map<?, ?> em) {
                            String mid = strOrEmpty(em.get("memory_id"));
                            if (!mid.isEmpty()) {
                                existingIds.add(mid);
                            }
                        }
                    }
                    int added = 0;
                    List<Object> entriesList = asList(existing.get("entries"));
                    for (Map<String, Object> sEntry : summarizedEntries) {
                        String mid = strOrEmpty(sEntry.get("memory_id"));
                        if (!existingIds.contains(mid)) {
                            entriesList.add(sEntry);
                            existingIds.add(mid);
                            added++;
                        }
                    }
                    CONNECTOR.saveToFile(dataPath, existing);
                    LOG.info("[Experience] experience_learn: merged {} summarized entries (total={})",
                            added, entriesList.size());
                } catch (Exception persistExc) {
                    LOG.warn("[Experience] experience_learn: failed to persist summarized entries: {}",
                            persistExc.getMessage());
                }
            }
            result.put("memory_id", memoryId);
            return result;
        } catch (Exception exc) {
            LOG.error("[Experience] experience_learn: summarize failed: {}", exc.getMessage());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "persisted_only");
            out.put("memory_id", memoryId);
            out.put("memory", rawEntries);
            out.put("summary", fallbackSummary);
            return out;
        }
    }

    // ---------- tool: experience_clear ----------

    /**
     * Clear all entries from task-data.json.
     *
     * <p>Mirrors Python's {@code @tool experience_clear}.
     *
     * @return dictionary with a status message
     */
    @ToolDefinition(
            name = "experience_clear",
            description = "Wipe all stored task memory from task-data.json. "
                    + "ONLY call this when the user explicitly asks to clear all stored knowledge. Always confirm first."
    )
    public Map<String, Object> experienceClear() {
        try {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("entries", new ArrayList<>());
            CONNECTOR.saveToFile(getTaskDataPath(), empty);
            LOG.info("[Experience] experience_clear: task-data.json wiped");
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "success");
            out.put("message", "task-data.json cleared");
            return out;
        } catch (Exception exc) {
            LOG.error("[Experience] experience_clear failed: {}", exc.getMessage());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("status", "error");
            out.put("error", String.valueOf(exc.getMessage()));
            return out;
        }
    }

    // ---------- registry ----------

    /**
     * Return the list of task tool functions.
     *
     * <p>Mirrors Python's {@code get_task_tools()}. Python returns the three
     * decorated functions directly; in Java the {@link ToolDefinition}-
     * annotated methods are discovered reflectively off this instance, so the
     * singleton {@link TaskTools} instance is returned. Callers register it
     * with the agent runner, which scans for {@code @ToolDefinition} methods
     * ({@link #experienceRetrieve}, {@link #experienceLearn},
     * {@link #experienceClear}).
     *
     * @return a list containing the {@link TaskTools} instance
     */
    public List<Object> getTaskTools() {
        List<Object> tools = new ArrayList<>();
        tools.add(this);
        return tools;
    }

    // ---------- helpers ----------

    /**
     * Coerce an arbitrary object into a {@link Map}. Returns an empty map for
     * non-map values (mirrors Python's {@code cfg.get(key, {})} on a missing
     * section).
     *
     * @param o the object to coerce
     * @return a {@code Map<String,Object>} view (empty when not a map)
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) (Map<String, ?>) m;
        }
        return new LinkedHashMap<>();
    }

    /**
     * Coerce an arbitrary object into a {@link List}. Returns an empty list for
     * non-list values (mirrors Python's {@code data.get("entries", [])}).
     *
     * @param o the object to coerce
     * @return a list view (empty when not a list)
     */
    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object o) {
        if (o instanceof List<?> l) {
            return (List<Object>) l;
        }
        return new ArrayList<>();
    }

    /**
     * Coerce an arbitrary object into a {@code List<Map<String,Object>>},
     * preserving element maps and stringifying non-map elements.
     *
     * @param o the object to coerce
     * @return a list of maps (empty when not a list)
     */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asListOfMaps(Object o) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (!(o instanceof List<?> l)) {
            return out;
        }
        for (Object item : l) {
            if (item instanceof Map<?, ?> im) {
                out.add(castStringMap(im));
            } else if (item != null) {
                Map<String, Object> wrapped = new LinkedHashMap<>();
                wrapped.put("value", String.valueOf(item));
                out.add(wrapped);
            }
        }
        return out;
    }

    /**
     * Copy a {@link Map} into a {@code Map<String,Object>} with stringified keys
     * (mirrors the project's {@code castStringMap} convention in {@link Config}).
     *
     * @param m the source map
     * @return a string-keyed copy
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> castStringMap(Map<?, ?> m) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (m == null) {
            return out;
        }
        for (Map.Entry<?, ?> e : m.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue());
        }
        return out;
    }

    /**
     * Stringify an object, returning {@code ""} for {@code null} (mirrors
     * Python's implicit str-or-empty behaviour in f-strings).
     *
     * @param o the object
     * @return the string value, or {@code ""}
     */
    private static String strOrEmpty(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    /**
     * Return the first non-empty string from the candidates, mirroring Python's
     * {@code a or b or c or ""} short-circuit chain.
     *
     * @param candidates the candidate strings
     * @return the first non-empty candidate, or {@code ""}
     */
    private static String firstNonEmpty(String... candidates) {
        for (String c : candidates) {
            if (c != null && !c.isEmpty()) {
                return c;
            }
        }
        return "";
    }

    /**
     * Coerce a string label into a {@link Boolean} for {@link AddMemoryRequest#setLabel(Boolean)}.
     *
     * @param label the raw label string
     * @return {@code null} when blank, otherwise the parsed boolean
     */
    private static Boolean toBoolean(String label) {
        if (label == null || label.isEmpty()) {
            return null;
        }
        String t = label.trim().toLowerCase();
        if ("true".equals(t) || "1".equals(t) || "yes".equals(t) || "on".equals(t)) {
            return Boolean.TRUE;
        }
        if ("false".equals(t) || "0".equals(t) || "no".equals(t) || "off".equals(t)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * Best-effort set of a process environment variable.
     *
     * <p>{@link System#setProperty(String, String)} only mutates JVM system
     * properties, not the native environment; the context_evolver service reads
     * via {@code System.getenv}, so a true env mutation is attempted via
     * reflection over {@code ProcessEnvironment.theEnvironment}. This is a
     * best-effort shim mirroring Python's {@code os.environ["API_BASE"] = ...}.
     *
     * @param key   the env var name
     * @param value the env var value
     */
    private static void setEnvVar(String key, String value) {
        try {
            Class<?> processEnvironment = Class.forName("java.lang.ProcessEnvironment");
            java.lang.reflect.Field theEnvironment = processEnvironment.getDeclaredField("theEnvironment");
            theEnvironment.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, String> env = (Map<String, String>) theEnvironment.get(null);
            env.put(key, value);
        } catch (Exception ignored) {
            // best-effort; falls back to a system property so callers still observe a value
            System.setProperty(key, value);
        }
    }

    /**
     * Best-effort removal of a process environment variable.
     *
     * @param key the env var name
     */
    private static void clearEnvVar(String key) {
        try {
            Class<?> processEnvironment = Class.forName("java.lang.ProcessEnvironment");
            java.lang.reflect.Field theEnvironment = processEnvironment.getDeclaredField("theEnvironment");
            theEnvironment.setAccessible(true);
            @SuppressWarnings("unchecked")
            Map<String, String> env = (Map<String, String>) theEnvironment.get(null);
            env.remove(key);
        } catch (Exception ignored) {
            System.clearProperty(key);
        }
    }
}
