/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.tool.Tool;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamRunCoordinator;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContext;
import com.openjiuwen.swarm.agents.harness.team.TeamModelPromptContextRegistry;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.agents.tools.ManagedCommandRuntime;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.MemberDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskDraft;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskQuery;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TaskUpdate;
import com.openjiuwen.swarm.agents.tools.TeamToolRuntime.TeamDraft;
import com.openjiuwen.swarm.server.team.FileTeamRunRepository;
import com.openjiuwen.swarm.server.team.ScopedTeamToolRuntime;
import com.openjiuwen.swarm.server.team.TeamEntityStore;
import com.openjiuwen.swarm.server.runtime.agent.HistoryAwareCoreAgentHandler;
import com.openjiuwen.swarm.server.runtime.agent.HandlerAgentRuntime;
import com.openjiuwen.swarm.server.runtime.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

class SwarmToolCallRoundTripTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @TempDir
    Path temporaryDirectory;

    @Test
    @Timeout(value = 30, unit = TimeUnit.SECONDS)
    void realCoreLoopCanRecoverFromInvalidEditArgumentsAndReceivesBothToolResults() throws Exception {
        List<Map<String, Object>> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            requests.add(MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() { }));
            int turn = requests.size();
            Map<String, Object> message;
            if (turn < 3) {
                Map<String, Object> arguments = turn == 1
                        ? Map.of("file_path", "game.js", "old_string", "before", "new_string", "after")
                        : Map.of("path", "game.js", "old_string", "before", "new_string", "after");
                message = Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
                        "id", "edit-" + turn, "type", "function", "function", Map.of(
                                "name", "edit_file", "arguments", MAPPER.writeValueAsString(arguments)))));
            } else {
                message = Map.of("role", "assistant", "content", "edit recovered");
            }
            writeJson(exchange, Map.of("choices", List.of(Map.of("index", 0, "message", message,
                    "finish_reason", turn < 3 ? "tool_calls" : "stop"))));
        });
        model.start();
        java.nio.file.Files.writeString(temporaryDirectory.resolve("game.js"), "before");
        ResolvedLlmConfig config = ResolvedLlmConfig.builder().provider("openai").apiKey("local-test")
                .apiBase("http://127.0.0.1:" + model.getAddress().getPort() + "/v1").modelName("fake")
                .sslVerify(false).timeout(Duration.ofSeconds(5)).maxIterations(4).contextWindowLimit(4096).build();
        DeepAgent agent = SwarmAgentFactory.build("edit-recovery", "test", "test", config, List.of(),
                List.of(), true, SwarmToolRuntimeBindings.none(), temporaryDirectory);
        try {
            assertThat(agent.invoke(Map.of("query", "edit game.js", "conversation_id", "edit-recovery")).toString())
                    .contains("edit recovered");
            assertThat(requests).hasSize(3);
            assertDeclaredTool(requests.get(0), "edit_file");
            assertCompleteToolHistory(requests.get(1), "edit-1", "edit_file", "INVALID_EDIT_INPUT");
            assertCompleteToolHistory(requests.get(2), "edit-2", "edit_file", "true");
            assertThat(java.nio.file.Files.readString(temporaryDirectory.resolve("game.js"))).isEqualTo("after");
        } finally {
            agent.close();
            model.stop(0);
        }
    }

    @Test
    @Timeout(value = 40, unit = TimeUnit.SECONDS)
    void isolatesRealCoreFileToolsAcrossConcurrentRuntimeGenerations() throws Exception {
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger executedReplies = new AtomicInteger();
        model.createContext("/v1/chat/completions", exchange -> {
            Map<String, Object> request = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            List<?> messages = (List<?>) request.get("messages");
            Map<?, ?> last = (Map<?, ?>) messages.getLast();
            if ("tool".equals(last.get("role"))) {
                assertThat(last.get("tool_call_id")).isNotNull();
                assertThat(String.valueOf(last.get("content"))).contains("true");
                executedReplies.incrementAndGet();
                writeJson(exchange, Map.of("choices", List.of(Map.of("index", 0,
                        "message", Map.of("role", "assistant", "content", "written"), "finish_reason", "stop"))));
            } else {
                assertDeclaredTool(request, "write_file");
                String marker = String.valueOf(last.get("content"));
                writeJson(exchange, Map.of("choices", List.of(Map.of("index", 0,
                        "message", Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
                                "id", "call-" + executedReplies.get(), "type", "function", "function", Map.of(
                                        "name", "write_file", "arguments", MAPPER.writeValueAsString(Map.of(
                                                "path", "owned.txt", "content", marker, "overwrite", true)))))),
                        "finish_reason", "tool_calls"))));
            }
        });
        model.start();
        ResolvedLlmConfig config = ResolvedLlmConfig.builder().provider("openai").apiKey("local-test")
                .apiBase("http://127.0.0.1:" + model.getAddress().getPort() + "/v1").modelName("fake")
                .sslVerify(false).timeout(Duration.ofSeconds(5)).maxIterations(3).contextWindowLimit(4096).build();
        List<DeepAgent> agents = new ArrayList<>();
        List<HandlerAgentRuntime> runtimes = new ArrayList<>();
        try (PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar.noop())) {
            for (String name : List.of("default", "project-a", "project-b")) {
                Path root = java.nio.file.Files.createDirectories(temporaryDirectory.resolve(name));
                agents.add(SwarmAgentFactory.build("same-public-id", name, "test", config, List.of(), List.of(),
                        true, SwarmToolRuntimeBindings.none(), root));
                HandlerAgentRuntime runtime = new HandlerAgentRuntime(
                        new HistoryAwareCoreAgentHandler(agents.getLast(), lifecycle));
                runtimes.add(runtime);
                runtime.start().toCompletableFuture().join();
            }
            assertThat(agents.get(0).invoke(Map.of("query", "default", "conversation_id", "default")).toString())
                    .contains("written");
            var first = java.util.concurrent.CompletableFuture.runAsync(() -> agents.get(1).invoke(
                    Map.of("query", "project-a", "conversation_id", "project-a")));
            var second = java.util.concurrent.CompletableFuture.runAsync(() -> agents.get(2).invoke(
                    Map.of("query", "project-b", "conversation_id", "project-b")));
            java.util.concurrent.CompletableFuture.allOf(first, second).get(20, TimeUnit.SECONDS);
            runtimes.get(0).close().toCompletableFuture().join();
            ServeRequest survivingRequest = new ServeRequest();
            survivingRequest.setConversationId("project-b-after-eviction");
            survivingRequest.setMessages(List.of(Map.of("role", "user", "content", "project-b")));
            assertThat(runtimes.get(2).handler().query(survivingRequest).getResult().toString()).contains("written");
            DeepAgent rebuilt = SwarmAgentFactory.build("same-public-id", "rebuilt", "test", config,
                    List.of(), List.of(), true, SwarmToolRuntimeBindings.none(), temporaryDirectory.resolve("project-a"));
            agents.add(rebuilt);
            rebuilt.invoke(Map.of("query", "rebuilt-a", "conversation_id", "rebuilt-a"));
            for (String name : List.of("default", "project-a", "project-b")) {
                assertThat(java.nio.file.Files.readString(temporaryDirectory.resolve(name).resolve("owned.txt")))
                        .contains(name.equals("project-a") ? "rebuilt-a" : name);
            }
            assertThat(executedReplies).hasValue(5);
            runtimes.forEach(runtime -> runtime.close().toCompletableFuture().join());
        } finally {
            runtimes.forEach(runtime -> runtime.close().toCompletableFuture().join());
            agents.forEach(DeepAgent::close);
            model.stop(0);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void sendsOwnedCommandToolSchemaToTheModel() throws Exception {
        List<Map<String, Object>> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (java.net.SocketException exception) {
            Assumptions.assumeTrue(false, "Loopback sockets are unavailable: " + exception.getMessage());
            return;
        }
        server.createContext("/v1/chat/completions", exchange -> {
            requests.add(MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() { }));
            writeJson(exchange, Map.of("choices", List.of(Map.of(
                    "index", 0, "message", Map.of("role", "assistant", "content", "command tools ready"),
                    "finish_reason", "stop"))));
        });
        server.start();
        ResolvedLlmConfig config = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("test-key")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .timeout(Duration.ofSeconds(5)).contextWindowLimit(4096).maxIterations(3).build();
        try (ManagedCommandRuntime commands = new ManagedCommandRuntime(temporaryDirectory,
                Map.of("PATH", "/usr/bin:/bin"))) {
            SwarmToolRuntimeBindings bindings = SwarmToolRuntimeBindings.none().withCommandRuntime(commands);
            DeepAgent agent = SwarmAgentFactory.build("command-schema", "command-schema", "test", config,
                    List.of(), List.of(), true, bindings, temporaryDirectory);
            try {
                assertThat(agent.invoke(Map.of("query", "show command tools",
                        "conversation_id", "command-schema-session")).toString()).contains("command tools ready");
                assertDeclaredTool(requests.get(0), "bash");
                assertDeclaredTool(requests.get(0), "process_status");
                assertDeclaredTool(requests.get(0), "process_stop");
            } finally {
                agent.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void sendsToolSchemaExecutesOnceAndReturnsCompleteToolMessage() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        List<Map<String, Object>> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (java.net.SocketException exception) {
            Assumptions.assumeTrue(false, "Loopback sockets are unavailable: " + exception.getMessage());
            return;
        }
        server.createContext("/v1/chat/completions", exchange -> {
            Map<String, Object> request = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            requests.add(request);
            int call = modelCalls.incrementAndGet();
            if (call == 1) {
                writeJson(exchange, Map.of("choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
                                "id", "call-once", "type", "function", "function",
                                Map.of("name", "count_once", "arguments", "{\"value\":\"payload\"}")))),
                        "finish_reason", "tool_calls"))));
            } else {
                writeJson(exchange, Map.of("choices", List.of(Map.of(
                        "index", 0, "message", Map.of("role", "assistant", "content", "tool complete"),
                        "finish_reason", "stop"))));
            }
        });
        server.start();

        Tool tool = new LocalFunction(ToolCard.builder().id("test.count_once").name("count_once")
                .description("Increment a counter once and return the supplied value")
                .inputParams(Map.of("type", "object", "properties",
                        Map.of("value", Map.of("type", "string")), "required", List.of("value")))
                .build(), inputs -> {
                    toolExecutions.incrementAndGet();
                    return Map.of("value", inputs.get("value"), "executed", true);
                });
        ResolvedLlmConfig config = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("test-key")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .timeout(Duration.ofSeconds(5)).contextWindowLimit(4096).maxIterations(3).build();
        DeepAgent agent = SwarmAgentFactory.build("tool-round-trip", "tool-round-trip", "test", config,
                List.of(), List.of(), List.of(tool), true);
        try {
            Map<String, Object> result = agent.invoke(Map.of(
                    "query", "call the count_once tool", "conversation_id", "tool-round-trip-session"));

            assertThat(result.toString()).contains("tool complete");
            assertThat(modelCalls).hasValue(2);
            assertThat(toolExecutions).hasValue(1);
            assertToolSchema(requests.get(0));
            assertCompleteToolHistory(requests.get(1));
            assertThat(systemPrompt(requests.get(0))).doesNotContain("Current Team Monitor Snapshot");
        } finally {
            agent.close();
            server.stop(0);
        }
    }

    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void sendsTeamSchemaExecutesScopedTaskMutationOnceAndReturnsToolMessage() throws Exception {
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicInteger toolExecutions = new AtomicInteger();
        AtomicInteger memberSpawns = new AtomicInteger();
        AtomicReference<String> executionSession = new AtomicReference<>();
        List<Map<String, Object>> requests = java.util.Collections.synchronizedList(new ArrayList<>());
        HttpServer server;
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (java.net.SocketException exception) {
            Assumptions.assumeTrue(false, "Loopback sockets are unavailable: " + exception.getMessage());
            return;
        }
        server.createContext("/v1/chat/completions", exchange -> {
            Map<String, Object> request = MAPPER.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            requests.add(request);
            if (modelCalls.incrementAndGet() == 1) {
                writeJson(exchange, Map.of("choices", List.of(Map.of(
                        "index", 0, "message", Map.of("role", "assistant", "content", "", "tool_calls",
                                List.of(Map.of("id", "team-call-once", "type", "function", "function", Map.of(
                                        "name", "create_task", "arguments", "{\"tasks\":[{\"task_id\":"
                                                + "\"task-model\",\"title\":\"Research\",\"content\":"
                                                + "\"Find evidence\"}]}")),
                                        Map.of("id", "spawn-call-once", "type", "function", "function", Map.of(
                                                "name", "spawn_teammate", "arguments",
                                                "{\"member_name\":\"researcher\",\"display_name\":"
                                                        + "\"Researcher\",\"desc\":\"Find evidence\"}")))),
                        "finish_reason", "tool_calls"))));
            } else {
                writeJson(exchange, Map.of("choices", List.of(Map.of(
                        "index", 0, "message", Map.of("role", "assistant", "content", "team tools complete"),
                        "finish_reason", "stop"))));
            }
        });
        server.start();
        Path teamsRoot = temporaryDirectory.resolve("teams");
        TeamEntityStore entities = new TeamEntityStore(teamsRoot);
        entities.write("alpha", "default", Map.of("leader", Map.of("member_name", "leader")),
                Map.of("leader", Map.of("role", "leader", "display_name", "Leader")), Map.of());
        TeamRunCoordinator coordinator = new TeamRunCoordinator(new FileTeamRunRepository(teamsRoot));
        coordinator.openRun("logical-team-session", "tenant-1", "alpha", "owner-request",
                TeamPermissionScope.denyAll(), ignored -> { });
        ScopedTeamToolRuntime scopedRuntime = new ScopedTeamToolRuntime(coordinator, entities);
        TeamToolRuntime teamRuntime = new TeamToolRuntime() {
            @Override
            public Map<String, Object> buildTeam(String sessionId, TeamDraft team) {
                return scopedRuntime.buildTeam(sessionId, team);
            }

            @Override
            public Map<String, Object> spawnTeammate(String sessionId, MemberDraft member) {
                memberSpawns.incrementAndGet();
                return scopedRuntime.spawnTeammate(sessionId, member);
            }

            @Override
            public Map<String, Object> createTasks(String sessionId, List<TaskDraft> tasks) {
                toolExecutions.incrementAndGet();
                executionSession.set(sessionId);
                return scopedRuntime.createTasks(sessionId, tasks);
            }

            @Override
            public Map<String, Object> viewTasks(String sessionId, TaskQuery query) {
                return scopedRuntime.viewTasks(sessionId, query);
            }

            @Override
            public Map<String, Object> updateTask(String sessionId, TaskUpdate update) {
                return scopedRuntime.updateTask(sessionId, update);
            }

            @Override
            public Map<String, Object> listMembers(String sessionId) {
                return scopedRuntime.listMembers(sessionId);
            }
        };
        ResolvedLlmConfig config = ResolvedLlmConfig.builder()
                .provider("openai").apiKey("test-key")
                .apiBase("http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                .modelName("test-model").sslVerify(false).systemPrompt("system")
                .timeout(Duration.ofSeconds(5)).contextWindowLimit(4096).maxIterations(3).build();
        SwarmToolRuntimeBindings bindings = new SwarmToolRuntimeBindings(
                null, null, null, "leader", null, teamRuntime);
        DeepAgent agent = SwarmAgentFactory.build("team-round-trip", "team-round-trip", "test", config,
                List.of(), List.of(), true, bindings);
        Map<String, Object> promptMetadata = Map.ofEntries(
                Map.entry("language", "en"),
                Map.entry("team_mode", "default"),
                Map.entry("lifecycle", "temporary"),
                Map.entry("task_id", "task-initial"),
                Map.entry("task_title", "Initial research"),
                Map.entry("skill_revision", "skills-r7"),
                Map.entry("team_workspace", teamsRoot.resolve("alpha/team-workspace").toString()),
                Map.entry("project_dir", temporaryDirectory.resolve("project").toString()),
                Map.entry("global_skills_dir", temporaryDirectory.resolve("skills").toString()),
                Map.entry("team_members", List.of(
                        Map.of("member_id", "leader", "display_name", "Leader", "role", "leader"),
                        Map.of("member_id", "researcher", "display_name", "Researcher", "role", "teammate"))),
                Map.entry("team_tasks", List.of(Map.of("task_id", "task-initial", "title", "Initial research",
                        "status", "in_progress", "assignee", "leader"))));
        TeamPermissionScope promptPermissions = new TeamPermissionScope(
                Set.of("create_task", "view_task", "spawn_teammate", "send_message"),
                Set.of(temporaryDirectory.toString()), Set.of(temporaryDirectory.resolve("project").toString()),
                Set.of(), Set.of("research"), Set.of("test-model"), Set.of("MODEL_KEY"));
        try (coordinator; scopedRuntime; var scope = scopedRuntime.openScope(
                "logical-team-session-team-leader", "logical-team-session", "alpha", "leader", "leader");
                var promptScope = TeamModelPromptContextRegistry.open(new TeamModelPromptContext(
                        "logical-team-session-team-leader", "logical-team-session", "alpha", "leader", "leader",
                        promptPermissions, promptMetadata))) {
            Map<String, Object> result = agent.invoke(Map.of("query", "create a team task",
                    "conversation_id", "logical-team-session-team-leader"));

            assertThat(result.toString()).contains("team tools complete");
            assertThat(modelCalls).hasValue(2);
            assertThat(toolExecutions).hasValue(1);
            assertThat(memberSpawns).hasValue(1);
            assertThat(executionSession).hasValue("logical-team-session-team-leader");
            assertThat(coordinator.snapshot("logical-team-session", "alpha").orElseThrow().tasks())
                    .containsOnlyKeys("task-model");
            assertThat(entities.get("alpha").members()).containsKey("researcher");
            assertDeclaredTool(requests.get(0), "create_task");
            assertDeclaredTool(requests.get(0), "spawn_teammate");
            assertDeclaredTool(requests.get(0), "send_message");
            assertCompleteToolHistory(requests.get(1), "team-call-once", "create_task", "task-model");
            assertCompleteToolHistory(requests.get(1), "spawn-call-once", "spawn_teammate", "researcher");
            assertThat(systemPrompt(requests.get(0)))
                    .contains("Use `spawn_teammate`")
                    .doesNotContain("spawn_member", "Workflow (Predefined Team Mode)")
                    .contains("Current Team Monitor Snapshot", "task-initial", "skills-r7")
                    .contains("Delegated Team Permissions", "create_task", "MODEL_KEY")
                    .contains("Project and Team Workspace File Policy", "Team Skill Storage Policy");
        } finally {
            agent.close();
            server.stop(0);
        }
    }

    @SuppressWarnings("unchecked")
    private static void assertToolSchema(Map<String, Object> request) {
        List<Map<String, Object>> tools = (List<Map<String, Object>>) request.get("tools");
        Map<String, Object> declared = tools.stream()
                .map(tool -> (Map<String, Object>) tool.get("function"))
                .filter(function -> "count_once".equals(function.get("name"))).findFirst().orElseThrow();
        assertThat(declared).containsEntry("description", "Increment a counter once and return the supplied value");
        assertThat((Map<String, Object>) declared.get("parameters"))
                .containsEntry("type", "object").containsKeys("properties", "required");
    }

    @SuppressWarnings("unchecked")
    private static void assertDeclaredTool(Map<String, Object> request, String name) {
        List<Map<String, Object>> tools = (List<Map<String, Object>>) request.get("tools");
        Map<String, Object> declared = tools.stream().map(tool -> (Map<String, Object>) tool.get("function"))
                .filter(function -> name.equals(function.get("name"))).findFirst().orElseThrow();
        assertThat((Map<String, Object>) declared.get("parameters"))
                .containsEntry("type", "object").containsKeys("properties", "required");
    }

    @SuppressWarnings("unchecked")
    private static void assertCompleteToolHistory(Map<String, Object> request) {
        assertCompleteToolHistory(request, "call-once", "count_once", "payload");
    }

    @SuppressWarnings("unchecked")
    private static void assertCompleteToolHistory(Map<String, Object> request, String expectedCallId,
            String expectedToolName, String expectedContent) {
        List<Map<String, Object>> messages = (List<Map<String, Object>>) request.get("messages");
        List<Map<String, Object>> toolCalls = messages.stream()
                .filter(message -> "assistant".equals(message.get("role")) && message.containsKey("tool_calls"))
                .flatMap(message -> ((List<Map<String, Object>>) message.get("tool_calls")).stream()).toList();
        assertThat(toolCalls.stream().filter(call -> expectedCallId.equals(call.get("id"))).toList())
                .singleElement().satisfies(call -> {
            assertThat(call).containsEntry("id", expectedCallId).containsEntry("type", "function");
            assertThat((Map<String, Object>) call.get("function"))
                    .containsEntry("name", expectedToolName).containsKey("arguments");
        });
        Map<String, Object> toolMessage = messages.stream()
                .filter(message -> "tool".equals(message.get("role")))
                .filter(message -> expectedCallId.equals(message.get("tool_call_id")))
                .findFirst().orElseThrow();
        assertThat(toolMessage).containsEntry("tool_call_id", expectedCallId);
        assertThat(String.valueOf(toolMessage.get("content"))).contains(expectedContent);
    }

    private static void writeJson(HttpExchange exchange, Map<String, Object> response) throws IOException {
        byte[] body = MAPPER.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    @SuppressWarnings("unchecked")
    private static String systemPrompt(Map<String, Object> request) {
        return ((List<Map<String, Object>>) request.get("messages")).stream()
                .filter(message -> "system".equals(message.get("role")))
                .map(message -> String.valueOf(message.get("content")))
                .reduce((left, right) -> left + "\n" + right).orElse("");
    }
}
