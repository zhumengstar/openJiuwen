/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import java.util.List;

/**
 * JiuWenSwarm Code Adapter — code-mode config-driven adapter.
 *
 * <p>Mirrors the prompt-constant + small-helper section of Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface_code.py}
 * (1,729 lines). The full
 * {@code JiuwenSwarmCodeAdapter} class (1,200+ lines) depends on
 * agent-core-java types ({@code LspRail},
 * {@code CodingMemoryRail}, {@code ProjectMemoryRail}, code-mode
 * subagent builders, etc.) which are not all in the 0.1.14.post2
 * SDK; the body of the class lands in follow-up commits when those
 * adapters become available.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Plan-mode prompt constants: migrated.</li>
 *   <li>{@link CodingMemoryToolWorkspace} record: migrated.</li>
 *   <li>{@link #resolveCodingMemoryDir(java.util.Map)}: migrated.</li>
 *   <li>{@code JiuwenSwarmCodeAdapter} body:
 *       {@code blocked-by-implementation}.</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class InterfaceCode {

    private InterfaceCode() {
    }

    /**
     * System-prompt note appended to every code-mode plan-mode session
     * message. Mirrors Python's {@code _PLAN_MODE_SYSTEM_NOTE}.
     */
    public static final String PLAN_MODE_SYSTEM_NOTE =
            "When in plan mode, you are NOT allowed to make file changes, run\n"
                    + "commands, or otherwise mutate the host project. Your sole\n"
                    + "responsibility is to produce a structured plan the user can\n"
                    + "review and approve before any non-readonly action runs.";

    /**
     * English instructions injected when the agent enters plan mode.
     * Mirrors Python's {@code _ENTER_PLAN_MODE_INSTRUCTIONS_EN}.
     */
    public static final String ENTER_PLAN_MODE_INSTRUCTIONS_EN =
            "You have entered plan mode. While in plan mode you must:\n"
                    + "  1. Read the relevant code / docs to understand the task.\n"
                    + "  2. Produce a structured plan (goals, steps, files, risks).\n"
                    + "  3. NOT call any tool that mutates the host project.\n"
                    + "The user reviews the plan; only after explicit approval may\n"
                    + "you execute it (the runtime will exit plan mode then).";

    /**
     * Message emitted when the agent exits plan mode (typically after
     * the user approved the plan). Mirrors Python's
     * {@code _EXIT_PLAN_MODE_NOTIFICATION}.
     */
    public static final String EXIT_PLAN_MODE_NOTIFICATION =
            "Plan approved. You are now leaving plan mode and may\n"
                    + "execute the steps the user just signed off on. Continue\n"
                    + "using the same care as during planning; the project\n"
                    + "history now records what the user accepted.";

    /**
     * Per-tool workspace used by the coding-memory rail. Mirrors
     * Python's {@code @dataclass _CodingMemoryToolWorkspace}.
     */
    public record CodingMemoryToolWorkspace(String subPath, String rootPath,
                                              List<String> fileNames) {
    }

    /**
     * Resolve the coding-memory tool workspace for a given config dict.
     * Mirrors Python's {@code _resolve_coding_memory_dir}.
     */
    public static CodingMemoryToolWorkspace resolveCodingMemoryDir(
            java.util.Map<String, Object> filesRuntime) {
        if (filesRuntime == null) {
            return new CodingMemoryToolWorkspace("", "", List.of());
        }
        Object sub = filesRuntime.get("coding_memory_subpath");
        Object root = filesRuntime.get("coding_memory_root");
        Object names = filesRuntime.get("coding_memory_files");
        String subPath = sub == null ? "" : String.valueOf(sub).trim();
        String rootPath = root == null ? "" : String.valueOf(root).trim();
        java.util.List<String> fileNames;
        if (names instanceof List<?> l) {
            fileNames = new java.util.ArrayList<>();
            for (Object o : l) {
                if (o != null) {
                    fileNames.add(String.valueOf(o));
                }
            }
        } else {
            fileNames = List.of();
        }
        return new CodingMemoryToolWorkspace(subPath, rootPath, fileNames);
    }
}
