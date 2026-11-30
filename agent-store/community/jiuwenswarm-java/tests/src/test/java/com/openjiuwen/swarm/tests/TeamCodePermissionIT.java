/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.tests;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.harness.deep_agent.DeepAgent;
import com.openjiuwen.service.adapters.agentcore.external.ExternalSvcAdapterRegistrar;
import com.openjiuwen.service.app.config.llm.ResolvedLlmConfig;
import com.openjiuwen.service.app.lifecycle.ActiveStreamRegistry;
import com.openjiuwen.service.app.orchestrator.DefaultServeOrchestrator;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamMemberTransport;
import com.openjiuwen.swarm.agents.harness.team.runtime.TeamPermissionScope;
import com.openjiuwen.swarm.agents.tools.ManagedCommandRuntime;
import com.openjiuwen.swarm.agents.tools.SwarmToolRuntimeBindings;
import com.openjiuwen.swarm.common.Config;
import com.openjiuwen.swarm.common.Paths;
import com.openjiuwen.swarm.server.agent.CodeAgentComponents;
import com.openjiuwen.swarm.server.agent.SwarmAgentFactory;
import com.openjiuwen.swarm.server.runtime.agent.HandlerAgentRuntime;
import com.openjiuwen.swarm.server.runtime.agent.HistoryAwareCoreAgentHandler;
import com.openjiuwen.swarm.server.runtime.agent.PooledAgentHandler;
import com.openjiuwen.swarm.server.runtime.agent.PooledCoreRunnerLifecycle;
import com.openjiuwen.swarm.server.team.AgentRuntimeLocalMemberTransport;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** Runs the real Code tool loop through Runtime and the Team transport, without a cloud model. */
@Tag("integration")
class TeamCodePermissionIT {
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path root;

    @Test
    @Timeout(45)
    void approvedBashExecutesOnceAndRejectedBashNeverWrites() throws Exception {
        Path previousHome = Paths.getUserHome();
        Paths.setUserHome(root.resolve("data"), false);
        Files.createDirectories(Paths.getConfigDir());
        Config.setConfig(Map.of("permissions", Map.of("enabled", true, "tools", Map.of("bash", "ask"))));
        Path project = Files.createDirectories(root.resolve("project"));
        List<Map<String, Object>> requests = new CopyOnWriteArrayList<>();
        HttpServer model = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        model.createContext("/v1/chat/completions", exchange -> {
            Map<String, Object> request = JSON.readValue(exchange.getRequestBody(), new TypeReference<>() { });
            requests.add(request);
            List<?> messages = (List<?>) request.get("messages");
            Map<?, ?> last = (Map<?, ?>) messages.getLast();
            Map<String, Object> delta;
            String finish;
            if ("tool".equals(last.get("role")) && "bash-call".equals(last.get("tool_call_id"))
                    && !String.valueOf(last.get("content")).contains("PERMISSION_DENIED")) {
                delta = Map.of("role", "assistant", "tool_calls", List.of(Map.of("index", 0,
                        "id", "bash-next", "type", "function", "function", Map.of("name", "bash",
                                "arguments", "{\"command\":\"printf y >> once.txt\"}"))));
                finish = "tool_calls";
            } else if ("tool".equals(last.get("role"))) {
                delta = Map.of("role", "assistant", "content", "tool handled");
                finish = "stop";
            } else {
                delta = Map.of("role", "assistant", "tool_calls", List.of(Map.of("index", 0,
                        "id", "bash-call", "type", "function", "function", Map.of("name", "bash",
                                "arguments", "{\"command\":\"printf x >> once.txt\"}"))));
                finish = "tool_calls";
            }
            boolean streaming = Boolean.TRUE.equals(request.get("stream"));
            String response = streaming
                    ? "data: " + JSON.writeValueAsString(Map.of("id", "fixture", "choices", List.of(
                            Map.of("index", 0, "delta", delta, "finish_reason", finish)))) + "\n\ndata: [DONE]\n\n"
                    : JSON.writeValueAsString(Map.of("id", "fixture", "choices", List.of(
                            Map.of("index", 0, "message", delta, "finish_reason", finish))));
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", streaming ? "text/event-stream" : "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        model.start();
        ResolvedLlmConfig config = ResolvedLlmConfig.builder().provider("openai").apiKey("fixture")
                .apiBase("http://127.0.0.1:" + model.getAddress().getPort() + "/v1").modelName("fixture")
                .timeout(Duration.ofSeconds(5)).maxIterations(3).contextWindowLimit(8192).build();
        try (PooledCoreRunnerLifecycle lifecycle = new PooledCoreRunnerLifecycle(ExternalSvcAdapterRegistrar.noop());
                ManagedCommandRuntime commands = new ManagedCommandRuntime(project, Map.of("PATH", "/usr/bin:/bin"));
                CodeAgentComponents code = new CodeAgentComponents(project,
                        SwarmToolRuntimeBindings.none().withCommandRuntime(commands))) {
            PooledAgentHandler handler = PooledAgentHandler.route(key -> {
                DeepAgent agent = SwarmAgentFactory.buildCode("approval-code-" + key.diagnosticId(), config,
                        code.rails(), List.of(), code.tools(), code.subagents(), project);
                return CompletableFuture.completedFuture(new HandlerAgentRuntime(
                        new HistoryAwareCoreAgentHandler(agent, lifecycle), null, commands::cancelActive));
            });
            handler.start();
            try (AgentRuntimeLocalMemberTransport transport = new AgentRuntimeLocalMemberTransport(
                    new DefaultServeOrchestrator(handler, new ActiveStreamRegistry()))) {
                for (String decision : List.of("approve", "reject")) {
                    String member = "worker-" + decision;
                    var request = new TeamMemberTransport.Request("session", "tenant", "team", "task", member,
                            "request-" + decision, "stream-" + decision, "write once", "", "", "", Set.of(),
                            TeamPermissionScope.unrestricted(), Map.of("mode", "team", "work_mode", "code",
                                    "project_dir", project.toString(), "member_role", "teammate"));
                    List<TeamMemberTransport.TransportEvent> events = new CopyOnWriteArrayList<>();
                    var outcome = transport.invoke(request, events::add);
                    assertThat(outcome).isNotDone();
                    assertThat(Files.exists(project.resolve("once.txt"))).isEqualTo("reject".equals(decision));
                    var approval = events.stream().filter(event -> event.type().equals("team.member.approval"))
                            .findFirst().orElseThrow();
                    Map<?, ?> question = (Map<?, ?>) ((List<?>) approval.payload().get("questions")).get(0);
                    assertThat(String.valueOf(question.get("question"))).contains("printf x >> once.txt");
                    List<?> answer = List.of(Map.of("card_id", question.get("card_id"),
                            "selected_options", List.of(decision)));
                    assertThat(transport.submitApproval("session", answer)).isTrue();
                    if ("approve".equals(decision)) {
                        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                                assertThat(events.stream().filter(event ->
                                        event.type().equals("team.member.approval"))).hasSize(2));
                        assertThat(outcome).isNotDone();
                        assertThat(Files.readString(project.resolve("once.txt"))).isEqualTo("x");
                        var nextApproval = events.stream().filter(event ->
                                event.type().equals("team.member.approval")).toList().get(1);
                        assertThat(nextApproval.payload().get("tool_call_ids")).isEqualTo(List.of("bash-next"));
                        Map<?, ?> next = (Map<?, ?>) ((List<?>) nextApproval.payload().get("questions")).get(0);
                        assertThat(next.get("card_id")).isNotEqualTo(question.get("card_id"));
                        assertThat(String.valueOf(next.get("question"))).contains("printf y >> once.txt");
                        assertThat(transport.submitApproval("session", answer)).isFalse();
                        assertThat(transport.submitApproval("session", List.of(Map.of("card_id", next.get("card_id"),
                                "selected_options", List.of("allow_once"))))).isTrue();
                    }
                    assertThat(outcome.get(15, TimeUnit.SECONDS)).satisfies(completed -> {
                        assertThat(completed.state()).as(completed.toString()).isEqualTo("completed");
                        assertThat(completed.result()).isEqualTo("tool handled");
                    });
                    assertThat(transport.submitApproval("session", answer)).isFalse();
                    assertThat(Files.readString(project.resolve("once.txt"))).isEqualTo("xy");
                    assertThat(events.stream().filter(event -> event.type().equals("team.member.tool_result")))
                            .hasSize("approve".equals(decision) ? 2 : 1)
                            .allSatisfy(event -> assertThat(event.payload())
                                    .containsEntry("success", "approve".equals(decision)));
                    if ("approve".equals(decision)) {
                        assertThat(events.stream().filter(event -> event.type().equals("team.member.tool_result")))
                                .extracting(event -> event.payload().get("tool_call_id"))
                                .containsExactly("bash-call", "bash-next");
                    }
                }
                assertThat(requests).hasSize(5);
                assertThat(requests.get(0).get("tools").toString()).contains("bash", "read_file", "write_file");
                assertThat(requests.get(1).get("messages").toString()).contains("bash-call", "success");
                assertThat(requests.get(2).get("messages").toString()).contains("bash-call", "bash-next", "success");
                assertThat(requests.get(4).get("messages").toString()).contains("bash-call", "PERMISSION_DENIED");
                var rejectNext = new TeamMemberTransport.Request("session", "tenant", "team", "task", "reject-next",
                        "request-reject-next", "stream-reject-next", "write once", "", "", "", Set.of(),
                        TeamPermissionScope.unrestricted(), Map.of("mode", "team", "work_mode", "code",
                                "project_dir", project.toString(), "member_role", "teammate"));
                List<TeamMemberTransport.TransportEvent> rejectedEvents = new CopyOnWriteArrayList<>();
                var rejectedOutcome = transport.invoke(rejectNext, rejectedEvents::add);
                assertThat(transport.submitApproval("session", approvalAnswer(rejectedEvents, 0, "approve"))).isTrue();
                await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertThat(rejectedEvents.stream()
                        .filter(event -> event.type().equals("team.member.approval"))).hasSize(2));
                assertThat(rejectedOutcome).isNotDone();
                assertThat(transport.submitApproval("session", approvalAnswer(rejectedEvents, 1, "reject"))).isTrue();
                assertThat(rejectedOutcome.get(15, TimeUnit.SECONDS).result()).isEqualTo("tool handled");
                assertThat(Files.readString(project.resolve("once.txt"))).isEqualTo("xyx");
                assertThat(rejectedEvents.stream().filter(event -> event.type().equals("team.member.tool_result")))
                        .extracting(event -> event.payload().get("success")).containsExactly(true, false);
                assertThat(requests).hasSize(8);
                assertThat(requests.get(7).get("messages").toString()).contains("bash-next", "PERMISSION_DENIED");
                Config.setConfig(Map.of("permissions", Map.of("enabled", false)));
                var full = new TeamMemberTransport.Request("session", "tenant", "team", "task", "full-access",
                        "request-full", "stream-full", "write once", "", "", "", Set.of(),
                        TeamPermissionScope.unrestricted(), Map.of("mode", "team", "work_mode", "code",
                                "project_dir", project.toString(), "member_role", "teammate"));
                List<TeamMemberTransport.TransportEvent> fullEvents = new CopyOnWriteArrayList<>();
                assertThat(transport.invoke(full, fullEvents::add).get(15, TimeUnit.SECONDS).state())
                        .isEqualTo("completed");
                assertThat(fullEvents).noneMatch(event -> event.type().equals("team.member.approval"));
                assertThat(Files.readString(project.resolve("once.txt"))).isEqualTo("xyxxy");
            } finally {
                handler.stop();
            }
        } finally {
            model.stop(0);
            Paths.setUserHome(previousHome, false);
        }
    }

    private static List<?> approvalAnswer(List<TeamMemberTransport.TransportEvent> events, int index, String decision) {
        var approval = events.stream().filter(event -> event.type().equals("team.member.approval"))
                .toList().get(index);
        Map<?, ?> question = (Map<?, ?>) ((List<?>) approval.payload().get("questions")).get(0);
        return List.of(Map.of("card_id", question.get("card_id"), "selected_options", List.of(decision)));
    }
}
