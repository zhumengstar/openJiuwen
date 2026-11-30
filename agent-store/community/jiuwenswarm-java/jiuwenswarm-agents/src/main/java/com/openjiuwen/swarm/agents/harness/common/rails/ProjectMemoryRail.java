/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.rails;

import com.openjiuwen.core.singleagent.prompts.PromptSection;
import com.openjiuwen.core.singleagent.prompts.SystemPromptBuilder;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;

import com.openjiuwen.swarm.agents.harness.common.rails.project_memory.ProjectMemoryFiles;
import com.openjiuwen.swarm.agents.harness.common.rails.project_memory.ProjectMemorySection;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;

/**
 * Auto-load project memory files and inject them into the system prompt.
 *
 * <p>Translates {@code rails/project_memory_rail.py::ProjectMemoryRail}.
 *
 * <p>Loaded sources (all read-only; only {@code JIUWENSWARM.md} and
 * {@code JIUWENSWARM.local.md} are written by {@code /init}):
 * <ul>
 *   <li><b>Project root</b>: {@code JIUWENSWARM.md}, {@code JIUWENSWARM.local.md},
 *       {@code .jiuwen/JIUWENSWARM.md}, {@code .jiuwen/rules/*.md}
 *   <li><b>User level</b>: {@code ~/.jiuwen/JIUWENSWARM.md}, {@code ~/.jiuwen/rules/*.md}
 *   <li><b>Managed</b>: {@code /etc/jiuwen/JIUWENSWARM.md}, {@code /etc/jiuwen/rules/*.md}
 *   <li><b>Additional dirs</b>: explicit project-memory directories passed to the rail
 * </ul>
 *
 * <p>Priority (low → high): {@code managed < user < project (root → cwd) < local}.
 *
 * @since 0.2.5
 */
public class ProjectMemoryRail extends DeepAgentRail {

    private static final Logger LOG = LoggerFactory.getLogger(ProjectMemoryRail.class);

    private static final Set<String> WRITE_LIKE_TOOLS = Set.of(
            "write_file", "edit_file", "write_text_file", "write",
            "delete_file", "delete", "move_file", "rename_file");

    private static final int SECTION_PRIORITY = 120;

    private final String workspacePath;
    private String language;
    private final int maxChars;
    private List<String> additionalDirectories;
    private SystemPromptBuilder systemPromptBuilder;

    public ProjectMemoryRail(String workspace) {
        this(workspace, "cn", 60_000, null);
    }

    public ProjectMemoryRail(String workspace, String language, int maxChars, List<String> additionalDirectories) {
        this.workspacePath = workspace;
        this.language = language != null ? language : "cn";
        this.maxChars = maxChars;
        this.additionalDirectories = additionalDirectories != null
                ? new java.util.ArrayList<>(additionalDirectories)
                : new java.util.ArrayList<>();
    }

    // ── Lifecycle ─────────────────────────────────────────────────────

    @Override
    public void init(Object agent) {
        systemPromptBuilder = getSystemPromptBuilder(agent);
        if (systemPromptBuilder == null) {
            LOG.warn("[ProjectMemoryRail] agent has no system_prompt_builder; disabled");
            return;
        }
        LOG.info("[ProjectMemoryRail] initialized for workspace={} language={}",
                resolveWorkspacePath(), language);
    }

    @Override
    public void uninit(Object agent) {
        ProjectMemoryFiles.clearProjectMemoryCache(resolveWorkspacePath());
        if (systemPromptBuilder != null) {
            systemPromptBuilder.removeSection(ProjectMemorySection.SECTION_NAME);
        }
    }

    // ── Public knobs ──────────────────────────────────────────────────

    public void setLanguage(String language) {
        if (language != null && !language.isEmpty() && !language.equals(this.language)) {
            this.language = language;
        }
    }

    public String getLanguage() {
        return language;
    }

    public void setAdditionalDirectories(List<String> dirs) {
        java.util.List<String> extra = dirs != null ? dirs : List.of();
        java.util.Set<String> baseResolved = new java.util.HashSet<>();
        for (String d : additionalDirectories) {
            baseResolved.add(realPath(d));
        }
        java.util.List<String> merged = new java.util.ArrayList<>(additionalDirectories);
        for (String d : extra) {
            String rp = realPath(d);
            if (!baseResolved.contains(rp)) {
                merged.add(d);
                baseResolved.add(rp);
            }
        }
        this.additionalDirectories = merged;
    }

    // ── Hooks ─────────────────────────────────────────────────────────

    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        if (systemPromptBuilder == null) {
            return;
        }
        String wsPath = resolveWorkspacePath();
        List<ProjectMemoryFiles.LoadedMemoryFile> files;
        try {
            files = ProjectMemoryFiles.discoverAndLoadMemoryFiles(
                    wsPath, wsPath, additionalDirectories);
        } catch (Exception e) {
            LOG.warn("[ProjectMemoryRail] discovery failed for workspace={}: {}",
                    wsPath, e.getMessage());
            files = List.of();
        }

        String merged = ProjectMemoryFiles.mergeMemoryContent(files, maxChars);
        systemPromptBuilder.removeSection(ProjectMemorySection.SECTION_NAME);

        if (merged == null || merged.isBlank()) {
            return;
        }
        PromptSection section = ProjectMemorySection.buildProjectMemorySection(merged, SECTION_PRIORITY);
        if (section != null) {
            systemPromptBuilder.addSection(section);
        }
    }

    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        String toolName = inputs.getToolName() != null ? inputs.getToolName().strip() : "";
        if (!WRITE_LIKE_TOOLS.contains(toolName)) {
            return;
        }
        ProjectMemoryFiles.clearProjectMemoryCache(resolveWorkspacePath());
    }

    // ── Internal ──────────────────────────────────────────────────────

    public String resolveWorkspacePath() {
        Object wsObj = getAttribute(this, "workspace");
        if (wsObj != null) {
            String root = (String) getAttribute(wsObj, "rootPath");
            if (root == null) {
                root = (String) getAttribute(wsObj, "root_path");
            }
            if (root != null && !root.isEmpty()) {
                return root;
            }
        }
        return workspacePath;
    }

    private static String realPath(String path) {
        try {
            return java.nio.file.Paths.get(path).toRealPath().toString();
        } catch (Exception e) {
            return path;
        }
    }

    private static Object getAttribute(Object obj, String name) {
        if (obj == null) {
            return null;
        }
        try {
            var field = obj.getClass().getDeclaredField(name);
            field.setAccessible(true);
            return field.get(obj);
        } catch (Exception e) {
            return null;
        }
    }

    private static SystemPromptBuilder getSystemPromptBuilder(Object agent) {
        if (agent == null) {
            return null;
        }
        try {
            var field = agent.getClass().getDeclaredField("systemPromptBuilder");
            field.setAccessible(true);
            Object builder = field.get(agent);
            return builder instanceof SystemPromptBuilder spb ? spb : null;
        } catch (Exception e) {
            return null;
        }
    }
}
