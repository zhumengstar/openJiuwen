/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import com.openjiuwen.swarm.agents.tools.CommandRiskClassifier;

import java.util.Map;
import java.util.function.Function;

/**
 * Apply jiuwenswarm shell safety rules to openjiuwen BashTool / PowerShellTool.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.bash_tool_safety}.
 *
 * <p>The agent's primary shell tool is {@code bash} (openjiuwen {@code BashTool}),
 * not {@code mcp_exec_command}. Safety checks in {@code command_tools} only
 * affect the latter unless we hook the harness tools here.
 *
 * <p><b>Java adaptation:</b> Python monkeypatches the tool class's
 * {@code invoke}/{@code stream} methods at runtime. Java does not support
 * method replacement on loaded classes, so the equivalent is a
 * {@link SafetyChecker} functional interface that the tool implementation
 * consults before delegating to its original logic. The
 * {@link #installShellToolSafetyHooks()} method installs the shared Swarm
 * command classifier for legacy shell-tool callers. The production model-visible
 * command tool enforces the same classifier directly.
 */
public final class BashToolSafety {

    private static volatile boolean installed = false;

    /**
     * Functional interface for the pre-execute safety check.
     *
     * <p>Given a command string, return an error message when the command
     * must not run, or {@code null} when it is safe to proceed.
     */
    @FunctionalInterface
    public interface SafetyChecker {
        String check(String command);
    }

    private static volatile SafetyChecker activeChecker;

    private BashToolSafety() {
    }

    /**
     * Set the active safety checker consulted by hooked shell tools.
     *
     * @param checker the checker to install (may be {@code null} to clear)
     */
    public static void setActiveChecker(SafetyChecker checker) {
        activeChecker = checker;
    }

    /**
     * Pre-execute safety check for a shell command.
     *
     * @param command the command to check
     * @return an error string when the command must not run, or {@code null}
     */
    public static String preExecuteShellCommand(String command) {
        SafetyChecker checker = activeChecker;
        if (checker == null || command == null || command.isEmpty()) {
            return null;
        }
        return checker.check(command);
    }

    /**
     * Idempotently wire safety checks into harness shell tools.
     *
     * <p><b>Java adaptation:</b> rather than monkeypatching {@code BashTool}
     * and {@code PowerShellTool} classes, this method installs a
     * {@link SafetyChecker} backed by the same classifier as the production
     * command runtime. The harness shell tools must call
     * {@link #preExecuteShellCommand(String)} before executing a command.
     */
    public static void installShellToolSafetyHooks() {
        if (installed) {
            return;
        }
        setActiveChecker(command -> {
            String reason = CommandRiskClassifier.prohibitedReason(command);
            return reason.isEmpty() ? null : reason;
        });
        installed = true;
    }

    /**
     * Reset the installed flag so hooks can be re-applied (for testing).
     */
    public static void resetInstalledFlag() {
        installed = false;
        activeChecker = null;
    }
}
