/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.swarm.common.ExternalScriptRunner;

import java.nio.file.Path;
import java.util.Map;

/** Immutable construction context shared by JiuwenSwarm tool providers. */
public record SwarmToolContext(Path workspaceRoot, Path installationRoot, ExternalScriptRunner scriptRunner,
        Map<String, String> environment, SwarmToolRuntimeBindings runtimeBindings) {
    /** Build the normal context from the DeepAgent workspace layout. */
    public SwarmToolContext(Path workspaceRoot) {
        this(workspaceRoot, inferInstallationRoot(workspaceRoot), new ExternalScriptRunner(),
                System.getenv(), SwarmToolRuntimeBindings.none());
    }

    public SwarmToolContext(Path workspaceRoot, SwarmToolRuntimeBindings runtimeBindings) {
        this(workspaceRoot, inferInstallationRoot(workspaceRoot), new ExternalScriptRunner(),
                System.getenv(), runtimeBindings);
    }

    public SwarmToolContext(Path workspaceRoot, Path installationRoot, ExternalScriptRunner scriptRunner) {
        this(workspaceRoot, installationRoot, scriptRunner, System.getenv(), SwarmToolRuntimeBindings.none());
    }

    public SwarmToolContext {
        if (workspaceRoot == null) {
            throw new IllegalArgumentException("workspaceRoot is required");
        }
        workspaceRoot = workspaceRoot.toAbsolutePath().normalize();
        if (installationRoot == null) {
            throw new IllegalArgumentException("installationRoot is required");
        }
        installationRoot = installationRoot.toAbsolutePath().normalize();
        if (scriptRunner == null) {
            throw new IllegalArgumentException("scriptRunner is required");
        }
        environment = environment == null ? Map.of() : Map.copyOf(environment);
        runtimeBindings = runtimeBindings == null ? SwarmToolRuntimeBindings.none() : runtimeBindings;
    }

    private static Path inferInstallationRoot(Path workspaceRoot) {
        Path normalized = workspaceRoot.toAbsolutePath().normalize();
        Path parent = normalized.getParent();
        if (parent != null && "workspace".equals(String.valueOf(normalized.getFileName()))
                && "agent".equals(String.valueOf(parent.getFileName())) && parent.getParent() != null) {
            return parent.getParent();
        }
        return normalized;
    }
}
