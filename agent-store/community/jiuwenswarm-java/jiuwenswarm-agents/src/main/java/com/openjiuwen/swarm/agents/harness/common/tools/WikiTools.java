/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.core.foundation.tool.annotation.ToolDefinition;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * LLM Wiki tools — ingest, query, and lint a structured markdown knowledge base.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.wiki_tools}.
 *
 * <p>The Python module uses {@code openjiuwen.harness.factory.create_deep_agent} to
 * spawn a sub-agent that reads and writes files. In Java, the DeepAgent factory
 * and Model/ModelClientConfig/ModelRequestConfig APIs are available in
 * agent-core-java, but the full wiring is complex. Per risk decision 9, methods
 * that require the sub-agent are stubbed with TODO markers until the agent
 * factory is fully wired.
 */
public final class WikiTools {

    private static final Logger LOG = LoggerFactory.getLogger(WikiTools.class);

    /** Default wiki directory name. */
    static final String DEFAULT_WIKI_DIR = ".llm_wiki";

    // ---- System prompts (verbatim from Python) ----

    static final String DEFAULT_WIKI_AGENT_SYSTEM_PROMPT_EN =
            "You are an LLM Wiki Maintainer. You manage a workspace consisting of three primary directories:\n"
                    + "1. `sources/`: where immutable raw text and PDF files are placed.\n"
                    + "2. `wiki/`: the destination for compiled, structured markdown entity pages.\n"
                    + "3. `schema/`: contains an `AGENT.md` document defining the architecture and rules.\n\n"
                    + "CRITICAL RULES:\n"
                    + "- Always read `schema/AGENT.md` first to understand operational rules.\n"
                    + "- Always read `wiki/index.md` before making modifications to ensure you append new items properly.\n"
                    + "- You MUST update `wiki/log.md` with an entry describing every major action or ingestion you perform!\n"
                    + "- To ingest PDFs, use the `read_pdf` tool. For large documents, start by reading the FIRST page to"
                    + " understand the structure and total page count. Then, read subsequent pages in chunks as needed to"
                    + " ensure complete synthesis without exceeding your context limit.\n"
                    + "- Prioritize ingesting new, unprocessed files from `sources/` before performing secondary cross-linking.\n"
                    + "- When calling tools (especially `edit_file`), you MUST use the exact parameter names defined in the"
                    + " tool schema (e.g., `old_string`, `new_string`). Do not append symbols like `=` to keys, and do not provide lists"
                    + " or indices as string values."
                    + " Only use `replace_all: true` if you are providing the COMPLETE new content for a section.\n"
                    + "- DO NOT create subdirectories within `wiki/`. Always save pages directly in the `wiki/` root folder.";

    static final String DEFAULT_WIKI_AGENT_SYSTEM_PROMPT_CN =
            "你是 LLM Wiki 维护者。你负责管理一个包含三个主要目录的工作区：\n"
                    + "1. `sources/`：存放不可变的原始文档和 PDF。\n"
                    + "2. `wiki/`：存放编译后结构化的 markdown 主题页面。\n"
                    + "3. `schema/`：包含一个 `AGENT.md` 文档，定义了架构和操作规则。\n\n"
                    + "关键规则：\n"
                    + "- 务必首先读取 `schema/AGENT.md`，以了解操作规范。\n"
                    + "- 在进行任何修改之前，务必先读取 `wiki/index.md` 和 `wiki/log.md`，以确保正确追加新项并维护一致的交叉引用。\n"
                    + "- 对于 PDF 摄取，请使用 `read_pdf` 工具。对于大型文档，请先阅读第一页以了解结构和总页数，然后根据需要分块阅读后续页面，以确保在不超出上下文限制的情况下完成综合。\n"
                    + "- 在对现有 `wiki/` 页面进行二次交叉引用或 lint 之前，优先从 `sources/` 摄取新的、未经处理的文件。\n"
                    + "- 调用工具（特别是 `edit_file`）时，必须使用工具架构中确化的准确参数名称（例如 `old_string`、`new_string`）。不要在键名后添加 `=` 等符号，也不要提供列表或索引作为字符串值。"
                    + "仅当你为某个部分提供完整的全新内容时，才使用 `replace_all: true`。\n"
                    + "- 不要在 `wiki/` 中创建子目录。始终将页面直接保存在 `wiki/` 根文件夹中。";

    static final String DEFAULT_WIKI_AGENT_DESCRIPTION_EN =
            "You are a Wiki Maintainer agent."
                    + " You ingest raw documents and continuously compile them into a structured markdown wiki knowledge base.";

    static final String DEFAULT_WIKI_AGENT_DESCRIPTION_CN =
            "你是 Wiki 维护代理。负责摄取原始文档，并不断将它们编译成结构化的 markdown Wiki 知识库。";

    private WikiTools() {
    }

    // ---- SourceManifest ----

    /**
     * Tracks ingested sources by SHA-256 content hash.
     */
    static final class SourceManifest {
        private static final String MANIFEST_NAME = "manifest.json";

        private final Path path;
        private Map<String, Map<String, String>> data;

        SourceManifest(Path sourcesDir) {
            this.path = sourcesDir.resolve(MANIFEST_NAME);
            this.data = new LinkedHashMap<>();
        }

        void ensureInitialized() {
            data = load();
        }

        static String sha256Of(Path filePath) {
            if (!Files.isRegularFile(filePath)) {
                throw new IllegalArgumentException("Path is not a valid file: " + filePath);
            }
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (var is = Files.newInputStream(filePath)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        md.update(buf, 0, n);
                    }
                }
                return bytesToHex(md.digest());
            } catch (Exception e) {
                throw new RuntimeException("SHA-256 failed: " + e.getMessage(), e);
            }
        }

        private static String bytesToHex(byte[] bytes) {
            StringBuilder sb = new StringBuilder(bytes.length * 2);
            for (byte b : bytes) {
                sb.append(String.format("%02x", b & 0xFF));
            }
            return sb.toString();
        }

        boolean isKnown(String sha256) {
            return data.containsKey(sha256);
        }

        Map<String, String> get(String sha256) {
            return data.get(sha256);
        }

        void record(String sha256, String name, Path destination) {
            if (data.containsKey(sha256)) {
                return;
            }
            Map<String, String> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("destination", destination.toString());
            entry.put("ingested_at", Instant.now().toString());
            data.put(sha256, entry);
            save();
        }

        Map<String, Map<String, String>> allEntries() {
            return new LinkedHashMap<>(data);
        }

        @SuppressWarnings("unchecked")
        private Map<String, Map<String, String>> load() {
            if (!Files.exists(path)) {
                return new LinkedHashMap<>();
            }
            try {
                String content = Files.readString(path);
                Map<String, Object> parsed = Json.parseMap(content);
                Map<String, Map<String, String>> result = new LinkedHashMap<>();
                for (Map.Entry<String, Object> e : parsed.entrySet()) {
                    if (e.getValue() instanceof Map<?, ?> m) {
                        Map<String, String> entry = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> me : m.entrySet()) {
                            entry.put(String.valueOf(me.getKey()),
                                    me.getValue() != null ? String.valueOf(me.getValue()) : "");
                        }
                        result.put(e.getKey(), entry);
                    }
                }
                return result;
            } catch (Exception e) {
                LOG.warn("Failed to load wiki manifest: {}", e.getMessage());
                return new LinkedHashMap<>();
            }
        }

        private void save() {
            try {
                Files.createDirectories(path.getParent());
                Files.writeString(path, Json.stringify(new LinkedHashMap<>(data)));
            } catch (IOException e) {
                LOG.error("Failed to save wiki manifest: {}", e.getMessage());
            }
        }
    }

    // ---- Path resolution ----

    static Path resolveWorkspace(String workspace) {
        String cleaned = workspace != null ? workspace.trim() : "";
        Path baseDir = getAgentWorkspaceDir();

        if (cleaned.isEmpty() || cleaned.equals(DEFAULT_WIKI_DIR)) {
            return baseDir.resolve(DEFAULT_WIKI_DIR).toAbsolutePath().normalize();
        }

        Path workspacePath = Paths.get(cleaned);
        if (!workspacePath.isAbsolute()) {
            workspacePath = baseDir.resolve(workspacePath);
        }

        if (!workspacePath.getFileName().toString().equals(DEFAULT_WIKI_DIR)) {
            workspacePath = workspacePath.resolve(DEFAULT_WIKI_DIR);
        }

        return workspacePath.toAbsolutePath().normalize();
    }

    private static Path getAgentWorkspaceDir() {
        try {
            return com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir();
        } catch (Throwable t) {
            return Paths.get(System.getProperty("user.home"));
        }
    }

    // ---- Tool: wiki_ingest ----

    /**
     * Ingest a source file (PDF, TXT, MD) or a directory into the LLM Wiki.
     *
     * <p>Mirrors Python's {@code @tool wiki_ingest}.
     */
    @ToolDefinition(
            name = "wiki_ingest",
            description = "Ingest a source file (PDF, TXT, MD) or a directory into the LLM Wiki."
                    + " By default, identical files (by SHA-256) are skipped perfectly (deduplication)."
                    + " Set `force=True` if the user explicitly asks to re-ingest, rebuild, or force the ingestion."
                    + " The `workspace` parameter is the root folder where the `.llm_wiki` will be created."
                    + " If the user specifies a target directory like 'wiki_lib' or 'bibliography', pass that exact path as `workspace`."
    )
    public static String wikiIngest(String source, String workspace, boolean force) {
        try {
            Path finalWorkspace = resolveWorkspace(workspace);
            Path sourcesDir = finalWorkspace.resolve("sources");
            Files.createDirectories(sourcesDir);
            Files.createDirectories(finalWorkspace.resolve("wiki"));
            Files.createDirectories(finalWorkspace.resolve("schema"));

            SourceManifest manifest = new SourceManifest(sourcesDir);
            manifest.ensureInitialized();

            Path srcPath = Paths.get(source);
            if (!srcPath.isAbsolute()) {
                srcPath = getAgentWorkspaceDir().resolve(srcPath);
            }

            if (!Files.exists(srcPath)) {
                return "Error: Source " + source + " not found.";
            }

            String protectedRoot = finalWorkspace.toString().toLowerCase();
            List<Path> targets = new ArrayList<>();

            if (Files.isDirectory(srcPath)) {
                for (String ext : new String[]{".pdf", ".md", ".txt"}) {
                    try (Stream<Path> stream = Files.walk(srcPath)) {
                        stream.filter(Files::isRegularFile)
                                .filter(p -> p.toString().toLowerCase().endsWith(ext))
                                .filter(p -> !p.toString().toLowerCase().startsWith(protectedRoot))
                                .forEach(targets::add);
                    }
                }
            } else {
                targets.add(srcPath);
            }

            Map<String, String> allResults = new LinkedHashMap<>();
            for (Path filePath : targets) {
                String sha256 = SourceManifest.sha256Of(filePath);
                if (!force && manifest.isKnown(sha256)) {
                    allResults.put(filePath.toString(), "[Skipped]: Deduplicated");
                    continue;
                }

                Path destination = sourcesDir.resolve(sha256.substring(0, 8) + "_" + filePath.getFileName());
                if (!filePath.toAbsolutePath().equals(destination.toAbsolutePath())) {
                    Files.copy(filePath, destination, StandardCopyOption.REPLACE_EXISTING);
                }

                // TODO: Wire the DeepAgent sub-agent to process the ingested file.
                // For now, record the hash and return a stub message.
                manifest.record(sha256, filePath.getFileName().toString(), destination);
                allResults.put(filePath.toString(), "[Success]");
            }

            return "Wiki Ingestion Results:\n" + Json.stringify(allResults);
        } catch (Exception e) {
            return "Wiki Ingest Error: " + e.getMessage();
        }
    }

    /**
     * Overload with default workspace and force=false.
     */
    public static String wikiIngest(String source) {
        return wikiIngest(source, "", false);
    }

    // ---- Tool: wiki_query ----

    /**
     * Query the LLM Wiki's compiled knowledge base directly via Natural Language.
     *
     * <p>Mirrors Python's {@code @tool wiki_query}.
     */
    @ToolDefinition(
            name = "wiki_query",
            description = "Query the LLM Wiki's compiled knowledge base directly via Natural Language."
                    + " The `workspace` parameter is the folder containing the `.llm_wiki`."
                    + " If the user specifies a target directory like 'wiki_lib' or 'bibliography', pass that exact path as `workspace`."
    )
    public static String wikiQuery(String query, String workspace) {
        if (query == null || query.trim().isEmpty()) {
            return "Error: Query cannot be empty.";
        }
        try {
            Path finalWorkspace = resolveWorkspace(workspace);
            if (!Files.exists(finalWorkspace)) {
                return "Error: The workspace '" + workspace + "' does not have an initialized LLM Wiki."
                        + " You must use 'wiki_ingest' first to create the knowledge base.";
            }

            // TODO: Wire the DeepAgent sub-agent to answer the query.
            LOG.warn("[wiki_query] DeepAgent sub-agent not yet wired; returning stub.");
            return "[ERROR]: wiki_query requires the DeepAgent sub-agent (not yet wired).";
        } catch (Exception e) {
            return "Wiki Query Error: " + e.getMessage();
        }
    }

    /**
     * Overload with default workspace.
     */
    public static String wikiQuery(String query) {
        return wikiQuery(query, "");
    }

    // ---- Tool: wiki_lint ----

    /**
     * Health-check and trigger automatic repairs of broken links, orphans, or
     * anomalies in the LLM Wiki.
     *
     * <p>Mirrors Python's {@code @tool wiki_lint}.
     */
    @ToolDefinition(
            name = "wiki_lint",
            description = "Health-check and trigger automatic repairs of broken links, orphans, or anomalies in the LLM Wiki."
                    + " The `workspace` parameter is the root folder containing the `.llm_wiki`."
                    + " If the user specifies a target directory like 'wiki_lib' or 'bibliography', pass that exact path as `workspace`."
    )
    public static String wikiLint(String workspace) {
        try {
            Path finalWorkspace = resolveWorkspace(workspace);
            if (!Files.exists(finalWorkspace)) {
                return "Error: The workspace '" + workspace + "' does not have an initialized LLM Wiki."
                        + " You must use 'wiki_ingest' first to create the knowledge base.";
            }

            // TODO: Wire the DeepAgent sub-agent to lint the wiki.
            LOG.warn("[wiki_lint] DeepAgent sub-agent not yet wired; returning stub.");
            return "[ERROR]: wiki_lint requires the DeepAgent sub-agent (not yet wired).";
        } catch (Exception e) {
            return "Wiki Lint Error: " + e.getMessage();
        }
    }

    /**
     * Overload with default workspace.
     */
    public static String wikiLint() {
        return wikiLint("");
    }
}
