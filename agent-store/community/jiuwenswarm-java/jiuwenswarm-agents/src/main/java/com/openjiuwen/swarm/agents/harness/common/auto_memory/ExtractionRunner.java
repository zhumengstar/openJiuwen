/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * Auto Memory Extraction Runner — memory extraction sub-agent functions.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_memory.extraction_runner}.
 *
 * <p>Provides the entry point for auto-memory extraction:
 * <ul>
 *   <li>{@link MemoryExtractionContext} — context dataclass for extraction resources</li>
 *   <li>{@link #createMemoryExtractionContext(Path, String, String)} — workspace/SysOperation/ToolContext creation</li>
 *   <li>{@link #executeAutoMemoryExtraction(String, String, List, Object)} — main entry point</li>
 *   <li>{@link #runMemoryExtractionWithCacheSharing(Path, String, List, List, Object)} — cache-sharing extraction</li>
 * </ul>
 *
 * <p><b>STUB:</b> The extraction logic depends heavily on SDK classes (Workspace,
 * SysOperation, Runner.resource_mgr, CodingMemoryToolContext, create_deep_agent,
 * ContextEngine, Session, Model) that are not yet confirmed in agent-core-java.
 * Per risk decision 9, all SDK-dependent method bodies are stubbed with TODO
 * markers and warning logs. The full class structure, method signatures, and
 * pure-function helpers (mutex detection, prompt building, file scanning) are
 * translated so that callers compile and the wiring is in place once the SDK lands.
 */
public final class ExtractionRunner {

    private static final Logger LOG = LoggerFactory.getLogger(ExtractionRunner.class);

    private ExtractionRunner() {
    }

    /**
     * Context object for memory extraction sub-agents.
     *
     * <p>Contains all shared resources needed for memory extraction:
     * workspace, SysOperation, CodingMemoryToolContext, memory tools.
     */
    public static final class MemoryExtractionContext {
        /** Workspace for file operations. */
        private Object workspace;
        /** SysOperation for sandbox restrictions. */
        private Object sysOperation;
        /** SysOperation ID. */
        private final String sysopId;
        /** CodingMemoryToolContext for memory tools. */
        private Object toolCtx;
        /** Memory tools for write/edit/read operations. */
        private List<Object> memoryTools;

        public MemoryExtractionContext(Object workspace, Object sysOperation,
                String sysopId, Object toolCtx, List<Object> memoryTools) {
            this.workspace = workspace;
            this.sysOperation = sysOperation;
            this.sysopId = sysopId;
            this.toolCtx = toolCtx;
            this.memoryTools = memoryTools;
        }

        public Object getWorkspace() {
            return workspace;
        }

        public Object getSysOperation() {
            return sysOperation;
        }

        public String getSysopId() {
            return sysopId;
        }

        public Object getToolCtx() {
            return toolCtx;
        }

        public List<Object> getMemoryTools() {
            return memoryTools;
        }

        /**
         * Remove SysOperation to free resources.
         */
        public void cleanup() {
            // TODO: Wire Runner.resource_mgr.remove_sys_operation(sysopId) once SDK lands
            LOG.warn("[auto_memory] cleanup() stubbed: Runner.resource_mgr not yet available");
        }
    }

    /**
     * Create shared context for memory extraction sub-agents.
     *
     * <p>Creates Workspace, SysOperation, CodingMemoryToolContext, and coding
     * memory tools (write/edit/read).
     *
     * @param memoryDir      path to the coding memory directory
     * @param agentId        agent ID for the tool context
     * @param sysopIdPrefix  prefix for SysOperation ID
     * @return extraction context, or {@code null} if SysOperation creation fails
     */
    public static MemoryExtractionContext createMemoryExtractionContext(
            Path memoryDir, String agentId, String sysopIdPrefix) {
        // TODO: Wire the full SDK chain:
        //   Workspace(rootPath=memoryDir, language="cn")
        //   SysOperation(mode=LOCAL, sandbox_root=[memoryDir])
        //   Runner.resource_mgr.add_sys_operation(sysopCard)
        //   CodingMemoryToolContext(workspace, settings, agent_id, ...)
        //   create_coding_memory_tools(toolCtx, language="cn")
        LOG.warn("[auto_memory] createMemoryExtractionContext stubbed: SDK classes not yet available");

        try {
            Files.createDirectories(memoryDir);
            Path marker = memoryDir.resolve(".workspace");
            if (!Files.exists(marker)) {
                Files.writeString(marker, "");
            }
        } catch (Exception e) {
            LOG.error("[auto_memory] Failed to create memory dir: {}", e.getMessage());
        }

        return null;
    }

    /** Overload with defaults. */
    public static MemoryExtractionContext createMemoryExtractionContext(Path memoryDir) {
        return createMemoryExtractionContext(memoryDir, "auto_memory_subagent", "extract_memories_");
    }

    /**
     * Execute auto memory extraction in background (fire-and-forget).
     *
     * @param projectDir   the project root path
     * @param sessionId    the session ID
     * @param messages     pre-retrieved messages from session history
     * @param parentAgent  the parent AgentAdapter instance (for cache sharing, optional)
     */
    public static void executeAutoMemoryExtraction(
            String projectDir, String sessionId,
            List<?> messages, Object parentAgent) {

        try {
            LOG.debug("[auto_memory] Extraction task started");

            if (projectDir == null || projectDir.isEmpty()) {
                LOG.warn("[auto_memory] Skipped: project_dir is empty");
                return;
            }

            Path projectPath = Paths.get(projectDir);
            if (!Files.exists(projectPath)) {
                LOG.warn("[auto_memory] Skipped: project_dir does not exist");
                return;
            }
            if (!Files.isDirectory(projectPath)) {
                LOG.warn("[auto_memory] Skipped: project_dir is not a directory");
                return;
            }

            List<?> history = messages;
            if (history == null) {
                LOG.warn("[auto_memory] No messages provided, cannot extract memories");
                return;
            }
            if (history.isEmpty()) {
                LOG.debug("[auto_memory] Skipped: no conversation messages found");
                return;
            }

            // Mutex detection: if main agent already used coding_memory_write, skip
            if (ExtractMemories.checkCodingMemoryWriteInHistory(history)) {
                LOG.info("[auto_memory] Skipped: main agent used coding_memory_write (mutex detection)");
                return;
            }

            int newMessagesCount = 2;

            // Resolve coding memory directory
            Path memoryDir = resolveProjectCodingMemoryDir(projectDir);
            Files.createDirectories(memoryDir);

            Path memoryMd = memoryDir.resolve("MEMORY.md");
            if (!Files.exists(memoryMd)) {
                Files.writeString(memoryMd,
                        "# Project Auto Memory Index\n\n"
                                + "# This file is automatically updated by extractMemories.\n"
                                + "# Each entry links to a memory file.\n\n");
            }

            List<Map<String, Object>> existingMemories = ExtractMemories.scanMemoryFiles(memoryDir);
            LOG.debug("[auto_memory] Existing memories: {} files", existingMemories.size());

            String prompt = AutoMemoryPrompts.buildExtractMemoriesPrompt(
                    newMessagesCount, existingMemories, "zh");

            runMemoryExtractionWithCacheSharing(
                    memoryDir, prompt, history, existingMemories, parentAgent);

            LOG.debug("[auto_memory] Extraction task completed");
        } catch (Exception e) {
            LOG.error("[auto_memory] Extraction failed: {}", e.getMessage(), e);
        }
    }

    /**
     * Run memory extraction with API cache sharing.
     *
     * <p>Similar to Claude Code's ForkedAgent pattern: inherits parent agent's
     * model, system_prompt, tools, and message prefix. Runtime tool restriction
     * via {@link AutoMemoryToolRestrictionRail}.
     *
     * @param memoryDir        path to the coding memory directory
     * @param prompt           the extraction prompt
     * @param history          the conversation history
     * @param existingMemories list of existing memory files
     * @param parentAgent      the parent agent instance to inherit from
     */
    @SuppressWarnings("unchecked")
    public static void runMemoryExtractionWithCacheSharing(
            Path memoryDir, String prompt, List<?> history,
            List<?> existingMemories, Object parentAgent) {

        // TODO: Wire the full cache-sharing extraction:
        //   1. Get parent agent's model, tools, system_prompt
        //   2. Create AutoMemoryToolRestrictionRail(memoryDir)
        //   3. Create extraction context (Workspace, SysOperation, ToolContext)
        //   4. Combine parent tools with memory tools
        //   5. Create sub-agent via create_deep_agent with inherited config
        //   6. Fork context engine with parent's message prefix
        //   7. Invoke sub-agent in stream mode
        //   8. Check created files, cleanup
        LOG.warn("[auto_memory] runMemoryExtractionWithCacheSharing stubbed: "
                + "SDK classes (create_deep_agent, ContextEngine, Session, Model) not yet available");
    }

    /**
     * Resolve the coding memory directory for a project.
     *
     * <p>Mirrors Python's {@code resolve_project_coding_memory_dir}.
     * The directory is {@code <agent_workspace>/.coding_memory/<project_name>}.
     */
    private static Path resolveProjectCodingMemoryDir(String projectDir) {
        try {
            Path agentWorkspace = com.openjiuwen.swarm.common.Paths.getAgentWorkspaceDir();
            String projectName = Paths.get(projectDir).getFileName().toString();
            return agentWorkspace.resolve(".coding_memory").resolve(projectName);
        } catch (Exception e) {
            LOG.warn("[auto_memory] Failed to resolve agent workspace, using project dir: {}",
                    e.getMessage());
            return Paths.get(projectDir).resolve(".coding_memory");
        }
    }
}
