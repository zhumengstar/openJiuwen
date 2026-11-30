/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import com.openjiuwen.agents.multimodal.desktop.DesktopConnector;
import com.openjiuwen.agents.multimodal.desktop.LocalRobotConnector;
import com.openjiuwen.agents.multimodal.tools.DesktopScreenshotTool;
import com.openjiuwen.agents.multimodal.tools.ImageCropTool;
import com.openjiuwen.agents.multimodal.tools.ImageObserveTool;
import com.openjiuwen.agents.multimodal.tools.ImageResizeTool;
import com.openjiuwen.agents.multimodal.tools.ImageRotateTool;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.singleagent.AbilityManager;
import com.openjiuwen.core.singleagent.BaseAgent;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Assembly facade mounting the multimodal observation tools onto a host agent.
 *
 * <p>Follows the solution registerOnto convention: the host may be any
 * {@link BaseAgent} form. Tools register into the process-global
 * {@code Runner.resourceMgr()} under fixed ids equal to the tool names; an
 * existing registration under the same id is replaced, matching the replace
 * semantics of the core system rails. Registering the same fixed id twice for
 * concurrent hosts in one JVM therefore shares the last mounted instance —
 * multi-agent hosts needing isolated caches must mount per-agent card ids via
 * the tool constructors instead of this facade.</p>
 *
 * @since 0.1.3
 */
public final class ObservationToolSuite {
    /**
     * Static assembly facade; instantiation is not meaningful.
     */
    private ObservationToolSuite() {
    }

    /**
     * Mount the full tool set with default services and the local desktop backend.
     *
     * @param agent host agent
     * @return registration handle for uninstall
     */
    public static Registration registerOnto(BaseAgent agent) {
        return registerOnto(agent, ObservationToolServices.createDefault(), new LocalRobotConnector());
    }

    /**
     * Mount the full tool set on shared services and an injected desktop backend.
     *
     * @param agent     host agent
     * @param services  shared service bundle; all tools share one asset cache
     * @param connector desktop backend for the screenshot tool
     * @return registration handle for uninstall
     */
    public static Registration registerOnto(BaseAgent agent, ObservationToolServices services,
            DesktopConnector connector) {
        Objects.requireNonNull(agent, "agent must not be null");
        Objects.requireNonNull(services, "services must not be null");
        Objects.requireNonNull(connector, "connector must not be null");
        List<Tool> tools = List.of(new ImageObserveTool(services), new ImageCropTool(services),
                new ImageRotateTool(services), new ImageResizeTool(services),
                new DesktopScreenshotTool(services, connector));
        List<String> toolIds = new ArrayList<>(tools.size());
        for (Tool tool : tools) {
            mount(agent, tool);
            toolIds.add(tool.getCard().getId());
        }
        return new Registration(agent, toolIds);
    }

    /**
     * Mount the phase one document tool set onto a host agent.
     *
     * @param agent         host agent
     * @param workspaceRoot workspace root for document path confinement
     * @return registration handle for uninstall
     */
    public static Registration registerDocumentsOnto(BaseAgent agent, String workspaceRoot) {
        Objects.requireNonNull(agent, "agent must not be null");
        List<Tool> tools = MultimodalObservationTools.createDocumentTools(workspaceRoot);
        List<String> toolIds = new ArrayList<>(tools.size());
        for (Tool tool : tools) {
            mount(agent, tool);
            toolIds.add(tool.getCard().getId());
        }
        return new Registration(agent, toolIds);
    }

    /**
     * Replace-register one tool on the host and the process registry.
     *
     * @param agent host agent
     * @param tool  tool to mount
     */
    private static void mount(BaseAgent agent, Tool tool) {
        String id = tool.getCard().getId();
        if (Runner.resourceMgr().getTool(id, null, TagMatchStrategy.ALL) != null) {
            Runner.resourceMgr().removeTool(id, null, TagMatchStrategy.ALL, true);
        }
        AbilityManager abilities = agent.getAbilityManager();
        if (abilities != null) {
            abilities.remove(id);
            abilities.add(tool.getCard());
        }
        Runner.resourceMgr().addTool(tool, null);
    }

    /**
     * Handle removing every tool this facade mounted.
     */
    public static final class Registration {
        private final BaseAgent agent;
        private final List<String> toolIds;

        private Registration(BaseAgent agent, List<String> toolIds) {
            this.agent = agent;
            this.toolIds = new ArrayList<>(toolIds);
        }

        /**
         * Return the mounted tool ids.
         *
         * @return immutable copy of the registered ids
         */
        public List<String> toolIds() {
            return List.copyOf(toolIds);
        }

        /**
         * Remove all mounted tools from the host and the process registry.
         */
        public void uninstall() {
            AbilityManager abilities = agent.getAbilityManager();
            for (String id : toolIds) {
                if (abilities != null) {
                    abilities.remove(id);
                }
                Runner.resourceMgr().removeTool(id, null, TagMatchStrategy.ALL, true);
            }
            toolIds.clear();
        }
    }
}
