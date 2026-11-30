/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import com.openjiuwen.harness.tools.worktree.WorktreeConfig;
import com.openjiuwen.harness.tools.worktree.WorktreeManager;
import com.openjiuwen.harness.tools.worktree.WorktreeSession;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.sysop.cwd.CwdContext;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Code-mode tools backed by agent-core-java's public worktree lifecycle. */
public final class WorktreeToolProvider implements SwarmToolProvider, AutoCloseable {
    private static final Pattern SAFE_NAME = Pattern.compile("^[A-Za-z0-9._-]{1,64}$");
    private final Path projectRoot;
    private final WorktreeManager manager;

    /** Create worktree tools confined to one canonical project root. */
    public WorktreeToolProvider(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        // agent-core-java 0.1.15+ WorktreeConfig is a POJO: enabled + base_dir.
        WorktreeConfig config = new WorktreeConfig(true,
                this.projectRoot.resolve(".worktrees").toString(),
                List.of(), List.of(), List.of(), 30, true,
                com.openjiuwen.harness.tools.worktree.WorktreeLifecyclePolicy.AUTO);
        this.manager = new WorktreeManager(config);
    }

    @Override
    public String id() {
        return "swarm.code.worktree";
    }

    @Override
    public int order() {
        return 15;
    }

    @Override
    public List<Tool> createTools(SwarmToolContext context) {
        return List.of(function("enter_worktree",
                        "Enter an isolated Git worktree below .worktrees for the current coding task.",
                        schema(Map.of("name", stringProperty("Optional safe worktree name")), List.of()),
                        this::enter),
                function("exit_worktree",
                        "Leave the active worktree. Keep it by default; remove only when it has no pending changes.",
                        schema(Map.of("action", Map.of("type", "string", "enum", List.of("keep", "remove")),
                                "discard_changes", Map.of("type", "boolean")), List.of()), this::exit));
    }

    private Object enter(Map<String, Object> input) {
        if (com.openjiuwen.harness.tools.worktree.WorktreeSessionContext.getCurrentSession() != null) {
            return failure("WORKTREE_ALREADY_ACTIVE", "exit the active worktree before entering another one");
        }
        try {
            String slug = text(input.get("name"));
            if (slug.isBlank()) {
                slug = "agent-" + UUID.randomUUID().toString().replace("-", "").substring(0, 7);
            }
            if (!SAFE_NAME.matcher(slug).matches() || ".".equals(slug) || "..".equals(slug)) {
                return failure("BAD_REQUEST", "worktree name must use 1-64 letters, digits, dots, underscores or dashes");
            }
            WorktreeSession session = manager.enter(slug, null, null).toCompletableFuture().join();
            Path worktree = Path.of(session.getWorktreePath()).toRealPath();
            if (!worktree.startsWith(projectRoot.resolve(".worktrees").toAbsolutePath().normalize())) {
                throw new SecurityException("worktree resolved outside the managed project directory");
            }
            CwdContext.initCwd(worktree.toString(), projectRoot.toString(), worktree.toString(), null);
            CwdContext.setTenantRoot(worktree.toString());
            return Map.of("success", true, "data", Map.of("worktree_path", worktree.toString(),
                    "worktree_name", slug, "worktree_branch", value(session.getWorktreeBranch()),
                    "base_branch", value(session.getOriginalBranch())));
        } catch (IOException | IllegalArgumentException | IllegalStateException | SecurityException error) {
            return failure("WORKTREE_CREATE_FAILED", error.getMessage());
        }
    }

    private Object exit(Map<String, Object> input) {
        WorktreeSession session =
                com.openjiuwen.harness.tools.worktree.WorktreeSessionContext.getCurrentSession();
        if (session == null) {
            return failure("WORKTREE_NOT_ACTIVE", "no worktree is active");
        }
        String action = text(input.get("action"));
        action = action.isBlank() ? "keep" : action;
        if (!List.of("keep", "remove").contains(action)) {
            return failure("BAD_REQUEST", "action must be keep or remove");
        }
        try {
            manager.exit(action, Boolean.TRUE.equals(input.get("discard_changes")))
                    .toCompletableFuture().join();
            CwdContext.initCwd(projectRoot.toString(), projectRoot.toString(), projectRoot.toString(), null);
            CwdContext.setTenantRoot(projectRoot.toString());
            return Map.of("success", true, "data", Map.of("action", action,
                    "project_dir", projectRoot.toString()));
        } catch (RuntimeException error) {
            return failure("WORKTREE_EXIT_FAILED", error.getMessage());
        }
    }

    /** Detach a retained worktree without deleting user changes. */
    @Override
    public void close() {
        if (com.openjiuwen.harness.tools.worktree.WorktreeSessionContext.getCurrentSession() == null) {
            return;
        }
        try {
            manager.exit("keep", false).toCompletableFuture().join();
        } catch (RuntimeException ignored) {
            // The runtime is closing; retained worktree state remains recoverable on disk.
        }
    }

    private static LocalFunction function(String name, String description, Map<String, Object> schema,
            java.util.function.Function<Map<String, Object>, Object> action) {
        ToolCard card = ToolCard.builder().id("swarm.code." + name).name(name)
                .description(description).inputParams(schema).build();
        return new LocalFunction(card, action);
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        schema.put("required", required);
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> stringProperty(String description) {
        return Map.of("type", "string", "description", description);
    }

    private static Map<String, Object> failure(String code, String message) {
        String safe = message == null || message.isBlank() ? "worktree operation failed" : message;
        return Map.of("success", false, "error", Map.of("code", code, "message", safe));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).strip();
    }

    private static String value(String value) {
        return value == null ? "" : value;
    }
}
