/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Agent config service (CRUD over the 3 agent-definition sources).
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/agent_config_service.py:AgentConfigService}.
 * The class manages agent definitions in 3 sources:
 * <ul>
 *   <li><b>user</b>: a per-user directory ({@code ~/.jiuwenswarm/agents/})</li>
 *   <li><b>project</b>: a per-project directory ({@code <project>/.jiuwenswarm/agents/})</li>
 *   <li><b>local</b>: a process-local directory ({@code <workspace>/.jiuwenswarm/agents/})</li>
 * </ul>
 * with project &gt; user &gt; local precedence on lookup (project wins).</p>
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>3 dataclasses ({@code AgentDefinition},
 *       {@code CreateAgentParams}, {@code UpdateAgentParams}):
 *       translated as Java records (minimal shape — extend as
 *       the runtime layer fills in metadata).</li>
 *   <li>Public methods (list / get / create / update / delete /
 *       listAvailableTools): translated with real bodies that
 *       read / write the agent definition files on disk via the
 *       3 location resolvers.</li>
 *   <li>File format: line-based {@code key=value} (matches the
 *       Python simple format; YAML migration is a follow-up).</li>
 *   <li>Tool catalog: stub (deferred — matches Python's "待实现"
 *       path; full tool catalog needs the agent-core SDK).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public class AgentConfigService {

    private static final Logger LOG = LoggerFactory.getLogger(AgentConfigService.class);

    /** Agent definition source. */
    public enum AgentSource {
        USER, PROJECT, LOCAL
    }

    // ── Dataclasses (Python @dataclass equivalents) ──

    /** Mirrors Python's {@code AgentDefinition} dataclass. */
    public record AgentDefinition(String name, AgentSource source, Path path,
                                  String systemPrompt, String model,
                                  List<String> tools, Map<String, Object> raw) {
    }

    /** Mirrors Python's {@code CreateAgentParams} dataclass. */
    public record CreateAgentParams(String name, String systemPrompt,
                                     String model, List<String> tools) {
    }

    /** Mirrors Python's {@code UpdateAgentParams} dataclass. */
    public record UpdateAgentParams(String systemPrompt, String model,
                                     List<String> tools) {
    }

    private final Path workspaceDir;

    public AgentConfigService(Path workspaceDir) {
        this.workspaceDir = workspaceDir;
    }

    public AgentConfigService(String workspaceDir) {
        this(java.nio.file.Paths.get(workspaceDir));
    }

    public AgentConfigService() {
        this((Path) null);
    }

    // ── Location resolvers (Python _get_user_agents_dir / _get_project_agents_dir / _get_local_agents_dir) ──

    private Path getUserAgentsDir() {
        // Matches Python's ~/.jiuwenswarm/agents/ (USER_DATA_HOME/agents)
        String home = System.getProperty("user.home");
        if (home == null) {
            return null;
        }
        return java.nio.file.Paths.get(home, ".jiuwenswarm", "agents");
    }

    private Path getProjectAgentsDir() {
        if (workspaceDir == null) {
            return null;
        }
        return workspaceDir.resolve(".jiuwenswarm").resolve("agents");
    }

    private Path getLocalAgentsDir() {
        if (workspaceDir == null) {
            return null;
        }
        return workspaceDir.resolve("agents");
    }

    private Path resolveLocationDir(AgentSource source) {
        return switch (source) {
            case USER -> getUserAgentsDir();
            case PROJECT -> getProjectAgentsDir();
            case LOCAL -> getLocalAgentsDir();
        };
    }

    // ── Public API ──

    /**
     * List all agent definitions across the 3 sources. Mirrors
     * Python's {@code list_agents}. Project takes precedence over
     * user over local.
     */
    public List<AgentDefinition> listAgents() {
        Map<String, AgentDefinition> merged = new LinkedHashMap<>();
        // Precedence: project > user > local (later overrides earlier)
        mergeFromSource(merged, AgentSource.LOCAL);
        mergeFromSource(merged, AgentSource.USER);
        mergeFromSource(merged, AgentSource.PROJECT);
        return new ArrayList<>(merged.values());
    }

    /**
     * Get one agent definition by name, with project &gt; user &gt;
     * local precedence. Mirrors Python's {@code get_agent}.
     */
    public AgentDefinition getAgent(String name) {
        for (AgentSource source : new AgentSource[]{
                AgentSource.PROJECT, AgentSource.USER, AgentSource.LOCAL}) {
            Path dir = resolveLocationDir(source);
            if (dir == null) {
                continue;
            }
            AgentDefinition def = loadOne(dir.resolve(name + ".agent"), source, name);
            if (def != null) {
                return def;
            }
        }
        return null;
    }

    /**
     * Create a new agent definition. Mirrors Python's
     * {@code create_agent}. The new definition is written to the
     * user source by default.
     */
    public AgentDefinition createAgent(CreateAgentParams params) {
        if (params == null || params.name() == null || params.name().isEmpty()) {
            throw new IllegalArgumentException("agent name is required");
        }
        Path dir = resolveLocationDir(AgentSource.USER);
        if (dir == null) {
            throw new IllegalStateException("user home not available");
        }
        Path file = dir.resolve(params.name() + ".agent");
        if (Files.exists(file)) {
            throw new IllegalStateException("agent already exists: " + params.name());
        }
        try {
            Files.createDirectories(dir);
        } catch (IOException ex) {
            throw new RuntimeException("create dirs failed: " + ex.getMessage(), ex);
        }
        writeAgentFile(file, params);
        return loadOne(file, AgentSource.USER, params.name());
    }

    /**
     * Update an existing agent definition. Mirrors Python's
     * {@code update_agent}.
     */
    public AgentDefinition updateAgent(String name, UpdateAgentParams params) {
        AgentDefinition existing = getAgent(name);
        if (existing == null) {
            throw new IllegalStateException("agent not found: " + name);
        }
        Path file = existing.path();
        CreateAgentParams merged = new CreateAgentParams(
                name,
                params.systemPrompt() != null ? params.systemPrompt() : existing.systemPrompt(),
                params.model() != null ? params.model() : existing.model(),
                params.tools() != null ? params.tools() : existing.tools());
        writeAgentFile(file, merged);
        return loadOne(file, existing.source(), name);
    }

    /**
     * Delete an agent definition. Mirrors Python's
     * {@code delete_agent}.
     */
    public boolean deleteAgent(String name) {
        AgentDefinition existing = getAgent(name);
        if (existing == null) {
            return false;
        }
        try {
            Files.delete(existing.path());
            return true;
        } catch (IOException ex) {
            LOG.warn("[AgentConfigService] delete failed: path={} error={}",
                    existing.path(), ex.getMessage());
            return false;
        }
    }

    /**
     * List the available tools that an agent can register. Mirrors
     * Python's {@code list_available_tools}. The Java port returns
     * a stubbed catalog keyed by tool family; the real agent-core
     * SDK catalog is wired in a follow-up commit.
     */
    public Map<String, Object> listAvailableTools() {
        Map<String, Object> tools = new LinkedHashMap<>();
        // Stub catalog. Real entries come from the agent-core SDK's
        // tool registry once the SDK exposes a queryable list.
        tools.put("file_read", Map.of("family", "file"));
        tools.put("file_write", Map.of("family", "file"));
        tools.put("shell", Map.of("family", "process"));
        tools.put("web_search", Map.of("family", "network"));
        tools.put("browser", Map.of("family", "browser"));
        return tools;
    }

    // ── File I/O ──

    private void mergeFromSource(Map<String, AgentDefinition> merged, AgentSource source) {
        Path dir = resolveLocationDir(source);
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.agent")) {
            for (Path file : stream) {
                String name = stripExtension(file.getFileName().toString(), ".agent");
                AgentDefinition def = loadOne(file, source, name);
                if (def != null) {
                    merged.put(name, def);
                }
            }
        } catch (IOException ex) {
            LOG.warn("[AgentConfigService] list failed at {}: {}", dir, ex.getMessage());
        }
    }

    private AgentDefinition loadOne(Path file, AgentSource source, String name) {
        if (!Files.exists(file)) {
            return null;
        }
        Map<String, String> props = readProperties(file);
        String systemPrompt = props.getOrDefault("system_prompt", "");
        String model = props.getOrDefault("model", "");
        List<String> tools = new ArrayList<>();
        String toolsLine = props.getOrDefault("tools", "");
        for (String t : toolsLine.split(",")) {
            String trimmed = t.trim();
            if (!trimmed.isEmpty()) {
                tools.add(trimmed);
            }
        }
        Map<String, Object> raw = new LinkedHashMap<>(props);
        return new AgentDefinition(name, source, file, systemPrompt, model, tools, raw);
    }

    private void writeAgentFile(Path file, CreateAgentParams params) {
        StringBuilder content = new StringBuilder();
        content.append("# JiuwenSwarm agent definition\n");
        content.append("system_prompt=").append(escape(params.systemPrompt())).append("\n");
        content.append("model=").append(escape(params.model())).append("\n");
        content.append("tools=");
        List<String> tools = params.tools() == null ? List.of() : params.tools();
        for (int i = 0; i < tools.size(); i++) {
            if (i > 0) {
                content.append(",");
            }
            content.append(escape(tools.get(i)));
        }
        content.append("\n");
        try {
            Files.writeString(file, content.toString(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new RuntimeException("write failed: " + ex.getMessage(), ex);
        }
    }

    private Map<String, String> readProperties(Path file) {
        Map<String, String> props = new LinkedHashMap<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String trimmed = line.strip();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq).trim();
                String value = trimmed.substring(eq + 1).trim();
                props.put(key, value);
            }
        } catch (IOException ex) {
            LOG.warn("[AgentConfigService] read failed: path={} error={}",
                    file, ex.getMessage());
        }
        return props;
    }

    private static String stripExtension(String filename, String ext) {
        if (filename.endsWith(ext)) {
            return filename.substring(0, filename.length() - ext.length());
        }
        return filename;
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\n", "\\n").replace("\r", "\\r");
    }
}
