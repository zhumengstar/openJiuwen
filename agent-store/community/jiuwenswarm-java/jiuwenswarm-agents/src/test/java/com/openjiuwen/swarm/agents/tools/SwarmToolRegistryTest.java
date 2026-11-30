/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.sysop.cwd.CwdContext;
import com.openjiuwen.harness.tools.CronToolBackend;
import com.openjiuwen.harness.tools.CronToolContext;
import com.openjiuwen.harness.tools.browser.BrowserAgentRuntime;
import com.openjiuwen.swarm.common.ExecutableCatalog;
import com.openjiuwen.swarm.common.ExternalRuntimeProbe;
import com.openjiuwen.swarm.common.ExternalScriptRunner;
import com.openjiuwen.swarm.common.SensitiveDataFilter;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MessageDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamDraft;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

class SwarmToolRegistryTest {
    @TempDir
    Path workspace;

    @Test
    void editToolSchemaMatchesExecutionAndFailuresLeaveTheFileUnchanged() throws Exception {
        Tool edit = new WorkspaceToolProvider().createTools(new SwarmToolContext(workspace,
                SwarmToolRuntimeBindings.none())).stream()
                .filter(tool -> tool.getCard().getName().equals("edit_file")).findFirst().orElseThrow();
        assertThat(edit.getCard().getInputParams().get("required"))
                .isEqualTo(List.of("path", "old_string", "new_string"));
        Path target = workspace.resolve("game.js");
        Files.writeString(target, "ready ready");
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "ready", "new_string", "done"), Map.of())))
                .containsEntry("success", false);
        assertThat(Files.readString(target)).isEqualTo("ready ready");
        assertThat(result(edit.invoke(Map.of("file_path", target.toString(), "old_string", "ready", "new_string", "done"), Map.of())))
                .containsEntry("success", false);
        assertThat(result(edit.invoke(Map.of("path", "../outside", "old_string", "ready", "new_string", "done"), Map.of())))
                .containsEntry("success", false);
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "ready", "new_string", "done", "replace_all", true), Map.of())))
                .containsEntry("success", true);
        assertThat(Files.readString(target)).isEqualTo("done done");
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "done done", "new_string", ""), Map.of())))
                .containsEntry("success", true);
        assertThat(Files.readString(target)).isEmpty();
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "missing", "new_string", "x"), Map.of())))
                .containsEntry("success", false);
        assertThat(result(edit.invoke(Map.of("path", "missing.js", "old_string", "x", "new_string", "y"), Map.of())))
                .containsEntry("success", false);
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "x"), Map.of())))
                .containsEntry("success", false);
        Files.writeString(target, "x".repeat((int) WorkspaceFiles.MAX_TEXT_BYTES + 1));
        assertThat(result(edit.invoke(Map.of("path", "game.js", "old_string", "x", "new_string", "y"), Map.of())))
                .containsEntry("success", false);
    }

    @Test
    void missingAndAbsoluteFilePathsExplainTheWorkspaceRelativeContract() throws Exception {
        WorkspaceFiles files = new WorkspaceFiles(workspace);
        Files.writeString(workspace.resolve("game.js"), "export const ready = true;");
        assertThat(files.list(".")).containsEntry("success", true);
        assertThat(files.read("game.js")).containsEntry("success", true);
        assertThat(files.read(workspace.resolve("game.js").toString()).toString())
                .contains("success=false", "workspace-relative", "game.js").doesNotContain(workspace.toString());
        assertThat(files.read("project/game.js").toString())
                .contains("success=false", "list_files", "without the project prefix");
        assertThat(files.read("../game.js").toString()).contains("success=false", "escapes the workspace");
    }

    @Test
    void gitFailureProvidesRecoveryGuidanceWithoutInitializingTheProject() throws Exception {
        assumeManagedCommandRuntimeAvailable();
        try (ManagedCommandRuntime commands = new ManagedCommandRuntime(workspace, Map.of("PATH", "/usr/bin:/bin"))) {
            Tool bash = new CommandToolProvider().createTools(new SwarmToolContext(workspace,
                    SwarmToolRuntimeBindings.none().withCommandRuntime(commands))).stream()
                    .filter(tool -> "bash".equals(tool.getCard().getName())).findFirst().orElseThrow();
            Map<String, Object> output = result(bash.invoke(Map.of("command", "git status --short"), Map.of()));
            assertThat(output).containsEntry("success", false);
            assertThat(result(output.get("data"))).containsEntry("exit_code", 128);
            assertThat(result(output.get("error"))).containsEntry("code", "GIT_NOT_INITIALIZED");
            assertThat(workspace.resolve(".git")).doesNotExist();
        }
    }

    @Test
    void buildsDeterministicWorkspaceToolsWithJsonSchemas() {
        SwarmToolContext enabledSearch = new SwarmToolContext(workspace, workspace,
                new ExternalScriptRunner(), Map.of("FREE_SEARCH_DDG_ENABLED", "true"),
                SwarmToolRuntimeBindings.none());
        List<Tool> tools = SwarmToolRegistry.defaults().build(enabledSearch);

        assertThat(tools).extracting(tool -> tool.getCard().getName())
                .containsExactly("echo", "list_files", "read_file", "write_file", "edit_file",
                        "web_fetch_webpage", "web_free_search",
                        "todo_create", "todo_list", "todo_get", "todo_modify",
                        "memory_search", "memory_get", "write_memory", "edit_memory", "read_memory",
                        "run_external_script", "send_file_to_user");
        assertThat(tools).allSatisfy(tool -> {
            assertThat(tool.getCard().getInputParams()).containsEntry("type", "object");
            assertThat(tool.getCard().toolInfo().getParameters()).isNotEmpty();
        });

        SwarmToolContext disabledSearch = new SwarmToolContext(workspace, workspace,
                new ExternalScriptRunner(), Map.of("FREE_SEARCH_DDG_ENABLED", "false",
                        "FREE_SEARCH_BING_ENABLED", "false"), SwarmToolRuntimeBindings.none());
        assertThat(SwarmToolRegistry.defaults().build(disabledSearch))
                .extracting(tool -> tool.getCard().getName()).doesNotContain("web_free_search");
    }

    @Test
    void exposesCoreCommandAdapterOnlyWithAnOwnedProjectRuntime() throws Exception {
        assumeManagedCommandRuntimeAvailable();
        try (ManagedCommandRuntime commands = new ManagedCommandRuntime(workspace, Map.of("PATH", "/usr/bin:/bin"))) {
            SwarmToolRuntimeBindings bindings = SwarmToolRuntimeBindings.none().withCommandRuntime(commands);
            List<Tool> tools = SwarmToolRegistry.defaults().build(new SwarmToolContext(workspace, bindings));

            assertThat(tools).extracting(tool -> tool.getCard().getName())
                    .contains("bash", "process_status", "process_stop");
            Tool bash = tools.stream().filter(tool -> "bash".equals(tool.getCard().getName())).findFirst()
                    .orElseThrow();
            assertThat(bash.getCard().getInputParams()).containsEntry("type", "object");
            assertThat(result(bash.invoke(Map.of("command", "pwd"), Map.of())))
                    .containsEntry("success", true)
                    .satisfies(output -> assertThat(result(output.get("data")).get("stdout"))
                            .isEqualTo(SensitiveDataFilter.sanitize(workspace.toRealPath() + "\n")));
        }
    }

    @Test
    void runsOnlyCataloguedExternalScriptWithoutShellComposition() throws Exception {
        Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/bash")),
                "/bin/bash is not executable in this environment; the fixture spawns it as the Python interpreter");
        String entry = "agent/runtime/jiuwenbox_server.py";
        Path script = workspace.resolve(entry);
        Files.createDirectories(script.getParent());
        Files.writeString(script, "printf 'arg:%s\\n' \"$1\"\n");
        ExternalScriptRunner runner = new ExternalScriptRunner(syntheticPythonCatalog(),
                new ExternalRuntimeProbe(Map.of("JIUWENSWARM_PYTHON", "/bin/bash")));
        SwarmToolContext context = new SwarmToolContext(workspace.resolve("agent/workspace"), workspace, runner);
        Tool tool = new ExternalScriptToolProvider().createTools(context).get(0);

        assertThat(result(tool.invoke(Map.of(
                "executable_id", "jiuwenbox-service", "entry_path", entry,
                "arguments", List.of("hello; echo must-not-run"), "timeout_seconds", 2), Map.of())))
                .satisfies(output -> {
                    assertThat(output).containsEntry("success", true);
                    assertThat(result(output.get("data")).get("stdout")).isEqualTo("arg:hello; echo must-not-run\n");
                });
        assertThat(result(tool.invoke(Map.of(
                "executable_id", "jiuwenbox-service", "entry_path", "not-allowed.py"), Map.of())))
                .containsEntry("success", false);
    }

    @Test
    void rejectsDuplicateProviderAndToolNames() {
        SwarmToolRegistry registry = new SwarmToolRegistry().register(new WorkspaceToolProvider());
        assertThatThrownBy(() -> registry.register(new WorkspaceToolProvider()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate tool provider");
        SwarmToolProvider duplicateTool = new SwarmToolProvider() {
            @Override public String id() { return "duplicate"; }
            @Override public List<Tool> createTools(SwarmToolContext context) {
                return new WorkspaceToolProvider().createTools(context).subList(0, 1);
            }
        };
        assertThatThrownBy(() -> new SwarmToolRegistry().register(new WorkspaceToolProvider())
                .register(duplicateTool).build(new SwarmToolContext(workspace)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("duplicate tool name: echo");
    }

    @Test
    void executesEchoAndConfinedFileOperations() throws Exception {
        Map<String, Tool> tools = SwarmToolRegistry.defaults().build(new SwarmToolContext(workspace)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));

        assertThat(result(tools.get("echo").invoke(Map.of("text", "stable"), Map.of())))
                .containsEntry("success", true).containsEntry("data", "stable");
        assertThat(result(tools.get("write_file").invoke(
                Map.of("path", "notes/a.txt", "content", "hello"), Map.of())))
                .containsEntry("success", true);
        assertThat(Files.readString(workspace.resolve("notes/a.txt"))).isEqualTo("hello");
        assertThat(result(tools.get("read_file").invoke(Map.of("path", "notes/a.txt"), Map.of())))
                .extracting("success").isEqualTo(true);
        assertThat(result(tools.get("list_files").invoke(Map.of("path", "notes"), Map.of())))
                .containsEntry("success", true);
    }

    @Test
    void workspaceFileToolsFollowTheRequestScopedProjectRoot() throws Exception {
        Path selectedProject = Files.createDirectory(workspace.resolve("selected-project"));
        Map<String, Tool> tools = SwarmToolRegistry.defaults().build(new SwarmToolContext(workspace)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));
        CwdContext.initCwd(selectedProject.toString(), selectedProject.toString(), selectedProject.toString(), null);
        CwdContext.setTenantRoot(selectedProject.toString());
        try {
            assertThat(result(tools.get("write_file").invoke(
                    Map.of("path", "scoped.txt", "content", "selected"), Map.of())))
                    .containsEntry("success", true);
        } finally {
            CwdContext.reset();
        }

        assertThat(Files.readString(selectedProject.resolve("scoped.txt"))).isEqualTo("selected");
        assertThat(Files.exists(workspace.resolve("scoped.txt"))).isFalse();
    }

    @Test
    void codeWorktreeToolsCreateConfinedWorktreeAndRestoreProjectContext() throws Exception {
        Path repository = Files.createDirectory(workspace.resolve("repository"));
        git(repository, "init", "--initial-branch=main", ".");
        git(repository, "config", "user.name", "JiuwenSwarm Test");
        git(repository, "config", "user.email", "test@example.invalid");
        Files.writeString(repository.resolve("README.md"), "initial\n");
        git(repository, "add", "README.md");
        git(repository, "commit", "-m", "initial");
        WorktreeToolProvider provider = new WorktreeToolProvider(repository);
        Map<String, Tool> tools = provider.createTools(new SwarmToolContext(repository)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));
        CwdContext.initCwd(repository.toString(), repository.toString(), repository.toString(), null);
        CwdContext.setTenantRoot(repository.toString());

        try {
            Map<String, Object> entered = result(tools.get("enter_worktree").invoke(
                    Map.of("name", "code-change"), Map.of()));
            assertThat(entered).containsEntry("success", true);
            Map<String, Object> data = result(entered.get("data"));
            Path worktree = Path.of(String.valueOf(data.get("worktree_path")));
            assertThat(worktree).startsWith(repository.resolve(".worktrees"));
            assertThat(data).containsEntry("worktree_name", "code-change")
                    .containsEntry("worktree_branch", "worktree-code-change");
            assertThat(CwdContext.getCwd()).isEqualTo(worktree.toRealPath().toString());

            assertThat(result(tools.get("enter_worktree").invoke(
                    Map.of("name", "second"), Map.of())))
                    .containsEntry("success", false);
            assertThat(result(tools.get("exit_worktree").invoke(
                    Map.of("action", "remove", "discard_changes", true), Map.of())))
                    .containsEntry("success", true);
            assertThat(CwdContext.getCwd()).isEqualTo(repository.toRealPath().toString());
            assertThat(worktree).doesNotExist();
        } finally {
            provider.close();
            CwdContext.reset();
        }
    }

    @Test
    void rejectsTraversalAbsolutePathsAndSymlinkEscape() throws Exception {
        Path outside = Files.createTempDirectory(workspace.getParent(), "outside-");
        Files.writeString(outside.resolve("secret.txt"), "secret");
        try {
            Files.createSymbolicLink(workspace.resolve("escape"), outside);
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException e) {
            Assumptions.abort("Symbolic link creation is unavailable in this environment: " + e);
        }
        Map<String, Tool> tools = SwarmToolRegistry.defaults().build(new SwarmToolContext(workspace)).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));

        assertFailure(tools.get("read_file"), Map.of("path", "../secret.txt"));
        assertFailure(tools.get("read_file"), Map.of("path", outside.resolve("secret.txt").toString()));
        assertFailure(tools.get("read_file"), Map.of("path", "escape/secret.txt"));
        assertFailure(tools.get("write_file"), Map.of("path", "escape/new.txt", "content", "bad"));
        assertThat(Files.exists(outside.resolve("new.txt"))).isFalse();
    }

    @Test
    void persistsTodosByValidatedRuntimeSession() throws Exception {
        Map<String, Tool> tools = toolMap(new SwarmToolContext(workspace));
        AgentSessionApi session = session("session-42");

        assertThat(result(tools.get("todo_create").invoke(
                Map.of("tasks", List.of(Map.of("content", "verify tool round trip",
                        "activeForm", "Verifying tool round trip", "description", "All checks pass"))),
                Map.of("session", session)))).containsEntry("success", true);
        assertThat(result(tools.get("todo_get").invoke(Map.of(), Map.of("session", session))))
                .containsEntry("success", true);
        assertThat(Files.exists(workspace.resolve(".todos/session-42/todo.json"))).isTrue();

        assertThat(result(tools.get("todo_list").invoke(Map.of(), Map.of("session", session("../escape")))))
                .containsEntry("success", false);
    }

    @Test
    void confinesMemoryAndRejectsAmbiguousEdits() throws Exception {
        Map<String, Tool> tools = toolMap(new SwarmToolContext(workspace));
        assertThat(result(tools.get("write_memory").invoke(
                Map.of("path", "facts.md", "content", "same\nsame"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("memory_search").invoke(
                Map.of("query", "same", "max_results", 5), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("edit_memory").invoke(
                Map.of("path", "facts.md", "old_text", "same", "new_text", "changed"), Map.of())))
                .containsEntry("success", false);
        assertFailure(tools.get("write_memory"), Map.of("path", "../../outside.md", "content", "bad"));
    }

    @Test
    void blocksWebRequestsToPrivateNetworksBeforeConnecting() throws Exception {
        Tool fetch = toolMap(new SwarmToolContext(workspace)).get("web_fetch_webpage");
        Map<String, Object> output = result(fetch.invoke(Map.of("url", "http://127.0.0.1:9/secret"), Map.of()));
        assertThat(output).containsEntry("success", false);
        assertThat(String.valueOf(result(output.get("error")).get("message")))
                .contains("private or local network");
    }

    @Test
    void exposesCronOnlyWhenGatewayRuntimeIsBoundAndCarriesSessionContext() throws Exception {
        java.util.concurrent.atomic.AtomicReference<CronToolContext> captured = new java.util.concurrent.atomic.AtomicReference<>();
        CronToolBackend backend = new StubCronBackend() {
            @Override
            public Map<String, Object> createJob(Map<String, Object> params, CronToolContext context) {
                captured.set(context);
                return Map.of("id", "job-1");
            }
        };
        SwarmToolContext context = new SwarmToolContext(workspace, workspace, new ExternalScriptRunner(), Map.of(),
                new SwarmToolRuntimeBindings(backend, null, null, "leader", null));
        Map<String, Tool> tools = toolMap(context);
        assertThat(tools).containsKeys("cron_create_job", "cron_list_jobs", "cron_run_now");

        assertThat(result(tools.get("cron_create_job").invoke(Map.of(
                "name", "daily", "cron_expr", "0 0 9 * * ?", "description", "daily check"),
                Map.of("session", session("cron-session"))))).containsEntry("success", true);
        assertThat(captured.get().getSessionId()).isEqualTo("cron-session");
        assertThat(captured.get().getChannelId()).isEqualTo("web");
    }

    @Test
    void exposesPythonCompatibilityCronOperationsForExtendedBackend() throws Exception {
        SwarmCronToolBackend backend = new StubSwarmCronBackend();
        SwarmToolContext context = new SwarmToolContext(workspace, workspace, new ExternalScriptRunner(), Map.of(),
                new SwarmToolRuntimeBindings(backend, null, null, "leader", null));
        Map<String, Tool> tools = toolMap(context);

        assertThat(tools).containsKeys("cron_get_job", "cron_toggle_job", "cron_preview_job");
        assertThat(result(tools.get("cron_get_job").invoke(Map.of("job_id", "job-1"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("cron_toggle_job").invoke(
                Map.of("job_id", "job-1", "enabled", false), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("cron_preview_job").invoke(
                Map.of("job_id", "job-1", "count", 3), Map.of())))
                .containsEntry("success", true);
    }

    @Test
    void exposesMultimodalOnlyWhenARealBackendIsBound() throws Exception {
        Files.writeString(workspace.resolve("image.png"), "fake-image");
        Files.writeString(workspace.resolve("audio.wav"), "fake-audio");
        SwarmMultimodalBackend backend = new SwarmMultimodalBackend() {
            @Override public Object imageOcr(String path, String prompt) { return "ocr:" + path; }
            @Override public Object answerImage(String path, String question) { return "image-answer"; }
            @Override public Object transcribeAudio(String path) { return "transcript"; }
            @Override public Object answerAudio(String path, String question) { return "audio-answer"; }
            @Override public Object audioMetadata(String path) { return Map.of("duration", 1); }
        };
        SwarmToolContext context = new SwarmToolContext(workspace, workspace, new ExternalScriptRunner(), Map.of(),
                new SwarmToolRuntimeBindings(null, null, null, "leader", backend));
        Map<String, Tool> tools = toolMap(context);

        assertThat(tools).containsKeys("image_ocr", "visual_question_answering", "audio_transcription",
                "audio_question_answering", "audio_metadata");
        assertThat(result(tools.get("image_ocr").invoke(Map.of("image_path_or_url", "image.png"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("visual_question_answering").invoke(
                Map.of("image_path_or_url", "image.png", "question", "what is shown?"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("audio_transcription").invoke(
                Map.of("audio_path_or_url", "audio.wav"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("audio_question_answering").invoke(
                Map.of("audio_path_or_url", "audio.wav", "question", "what is said?"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("audio_metadata").invoke(
                Map.of("audio_path_or_url", "audio.wav"), Map.of())))
                .containsEntry("success", true);
        assertThat(result(tools.get("image_ocr").invoke(
                Map.of("image_path_or_url", "../../outside.png"), Map.of())))
                .containsEntry("success", false);
    }

    @Test
    void exposesBrowserToolsOnlyWhenAnOwnedRuntimeIsBound() throws Exception {
        BrowserAgentRuntime runtime = new StubBrowserRuntime();
        SwarmToolContext context = new SwarmToolContext(workspace, workspace, new ExternalScriptRunner(), Map.of(),
                new SwarmToolRuntimeBindings(null, runtime, null, "leader", null));
        Map<String, Tool> tools = toolMap(context);

        assertThat(tools).containsKeys("browser_task", "browser_runtime_health", "browser_cancel");
        assertThat(result(tools.get("browser_task").invoke(
                Map.of("task", "open example", "timeout_seconds", 12),
                Map.of("session", session("browser-session")))))
                .containsEntry("success", true);
    }

    @Test
    void exposesSessionScopedTeamToolsAndPassesTypedInputsToRuntime() throws Exception {
        AtomicReference<String> executionSession = new AtomicReference<>();
        AtomicReference<List<TeamToolRuntime.TaskDraft>> capturedTasks = new AtomicReference<>();
        AtomicReference<MemberDraft> capturedMember = new AtomicReference<>();
        AtomicReference<MessageDraft> capturedMessage = new AtomicReference<>();
        TeamToolRuntime runtime = new TeamToolRuntime() {
            @Override
            public Map<String, Object> buildTeam(String sessionId, TeamDraft team) {
                return Map.of("bound", true);
            }

            @Override
            public Map<String, Object> spawnTeammate(String sessionId, MemberDraft member) {
                executionSession.set(sessionId);
                capturedMember.set(member);
                return Map.of("member_name", member.memberName());
            }

            @Override
            public Map<String, Object> createTasks(String sessionId, List<TaskDraft> tasks) {
                executionSession.set(sessionId);
                capturedTasks.set(tasks);
                return Map.of("count", tasks.size());
            }

            @Override
            public Map<String, Object> viewTasks(String sessionId, TaskQuery query) {
                return Map.of("tasks", List.of(), "count", 0);
            }

            @Override
            public Map<String, Object> updateTask(String sessionId, TaskUpdate update) {
                return Map.of("task_id", update.taskId());
            }

            @Override
            public Map<String, Object> listMembers(String sessionId) {
                return Map.of("members", List.of(), "count", 0);
            }

            @Override
            public Map<String, Object> sendMessage(String sessionId, MessageDraft message) {
                executionSession.set(sessionId);
                capturedMessage.set(message);
                return Map.of("queued", true);
            }
        };
        SwarmToolContext context = new SwarmToolContext(workspace, workspace, new ExternalScriptRunner(), Map.of(),
                new SwarmToolRuntimeBindings(null, null, null, "leader", null, runtime));
        Map<String, Tool> tools = toolMap(context);

        assertThat(tools).containsKeys("build_team", "spawn_teammate", "create_task", "update_task",
                "list_members", "view_task", "send_message");
        assertThat(tools.get("spawn_teammate").getCard().getInputParams()).containsEntry("type", "object");
        assertThat(result(tools.get("spawn_teammate").invoke(Map.of(
                "member_name", "researcher", "display_name", "Researcher", "desc", "Find evidence"),
                Map.of("session", session("session-1-team-leader")))))
                .containsEntry("success", true);
        assertThat(capturedMember).hasValue(new MemberDraft(
                "researcher", "Researcher", "Find evidence", "", ""));
        assertThat(tools.get("create_task").getCard().getInputParams()).containsEntry("type", "object");
        assertThat(result(tools.get("create_task").invoke(Map.of("tasks", List.of(Map.of(
                "task_id", "task-2", "title", "Research", "content", "Find evidence",
                "assignee", "researcher", "dependencies", List.of("task-1")))),
                Map.of("session", session("session-1-team-leader")))))
                .containsEntry("success", true);
        assertThat(executionSession).hasValue("session-1-team-leader");
        assertThat(capturedTasks.get()).containsExactly(new TeamToolRuntime.TaskDraft(
                "task-2", "Research", "Find evidence", "researcher", List.of("task-1")));
        assertThat(result(tools.get("send_message").invoke(Map.of(
                "to", List.of("researcher", "reviewer"), "content", "Share findings",
                "summary", "Research handoff"),
                Map.of("session", session("session-1-team-leader")))))
                .containsEntry("success", true);
        assertThat(capturedMessage).hasValue(new MessageDraft(
                List.of("researcher", "reviewer"), "Share findings", "Research handoff", false));
    }

    private static void assertFailure(Tool tool, Map<String, Object> input) throws Exception {
        assertThat(result(tool.invoke(input, Map.of()))).containsEntry("success", false);
    }

    private static Map<String, Tool> toolMap(SwarmToolContext context) {
        return SwarmToolRegistry.defaults().build(context).stream()
                .collect(java.util.stream.Collectors.toMap(tool -> tool.getCard().getName(), tool -> tool));
    }

    private static AgentSessionApi session(String id) {
        return new AgentSessionApi() {
            @Override public String getSessionId() { return id; }
            @Override public Object getState(String key) { return null; }
            @Override public void updateState(Map<String, Object> state) { }
            @Override public void writeStream(Object data) { }
            @Override public java.util.Iterator<Object> streamIterator() { return java.util.List.of().iterator(); }
        };
    }

    private static void git(Path root, String... arguments) throws Exception {
        List<String> command = new java.util.ArrayList<>(List.of("git", "-C", root.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("git command output: %s", output).isZero();
    }

    private static class StubCronBackend implements CronToolBackend {
        @Override public List<Map<String, Object>> listJobs(boolean includeDisabled) { return List.of(); }
        @Override public Map<String, Object> createJob(Map<String, Object> params, CronToolContext context) {
            return Map.of();
        }
        @Override public Map<String, Object> updateJob(String jobId, Map<String, Object> patch,
                CronToolContext context) { return Map.of(); }
        @Override public boolean deleteJob(String jobId) { return true; }
        @Override public String runNow(String jobId) { return "run-1"; }
        @Override public Map<String, Object> status() { return Map.of("running", true); }
        @Override public List<Map<String, Object>> getRuns(String jobId, int limit) { return List.of(); }
        @Override public Map<String, Object> wake(String text, CronToolContext context, String mode) {
            return Map.of("accepted", true);
        }
    }

    private static final class StubSwarmCronBackend extends StubCronBackend implements SwarmCronToolBackend {
        @Override public Map<String, Object> getJob(String jobId) { return Map.of("id", jobId); }
        @Override public Map<String, Object> toggleJob(String jobId, boolean enabled) {
            return Map.of("id", jobId, "enabled", enabled);
        }
        @Override public List<Map<String, Object>> previewJob(String jobId, int count) {
            return List.of(Map.of("job_id", jobId, "count", count));
        }
    }

    private static final class StubBrowserRuntime extends BrowserAgentRuntime {
        private StubBrowserRuntime() {
            super("test", "", "", "test", null, null);
        }

        @Override
        public Map<String, Object> runBrowserTask(String task, String sessionId, String runId,
                Integer timeoutSeconds) {
            return Map.of("status", "completed", "task", task, "session_id", sessionId,
                    "timeout_seconds", timeoutSeconds);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> result(Object value) {
        return (Map<String, Object>) value;
    }

    /** The command-runtime fixtures resolve tools through a POSIX PATH; skip where none exists. */
    private static void assumeManagedCommandRuntimeAvailable() {
        Assumptions.assumeTrue(
                Files.isExecutable(Path.of("/usr/bin/git")) || Files.isExecutable(Path.of("/bin/sh")),
                "ManagedCommandRuntime fixtures need a POSIX environment (/usr/bin:/bin)");
    }

    /**
     * Build a catalog declaring one Python executable so the external-script tool contract
     * stays covered now that the packaged distribution no longer ships runtime scripts.
     */
    private static ExecutableCatalog syntheticPythonCatalog() {
        String yaml = "version: 1\n"
                + "executables:\n"
                + "  - id: jiuwenbox-service\n"
                + "    runtime: python\n"
                + "    dependency_group: test\n"
                + "    timeout: short\n"
                + "    java_priority: high\n"
                + "    entries: [agent/runtime/jiuwenbox_server.py]\n";
        ClassLoader loader = new ClassLoader(null) {
            @Override
            public InputStream getResourceAsStream(String name) {
                if (ExecutableCatalog.CATALOG_RESOURCE.equals(name)) {
                    return new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8));
                }
                return null;
            }
        };
        return new ExecutableCatalog(loader);
    }
}
