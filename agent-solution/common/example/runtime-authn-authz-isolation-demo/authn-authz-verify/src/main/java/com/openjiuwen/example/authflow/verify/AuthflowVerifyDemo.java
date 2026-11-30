/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.verify;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Self-verify runner for the authflow demo: boots agent-b and agent-a in this JVM
 * (each with its own config file, so the two runtime jars' application.yml never
 * collide) and walks the scenario matrix over real HTTP, one representative user
 * per distinct outcome.
 *
 * <p>The flow under test is fully real except the LLM (a keyword-scripted model
 * client) and the IAM (a static user table + HMAC token service standing in for
 * OAuth): token issuance, ingress authentication, entry authorization, delegation
 * rail, outbound service credential, identity propagation, tenant isolation and
 * per-tool role checks all run through the runtime's extension points.</p>
 *
 * <p>Expected outcomes, one representative user per distinct result: user1 full-chain
 * success; user3 denied on delete (but allowed on query); user5 denied at agent-b
 * entry (tenant isolation); user7 denied at the delegation rail; user8 denied on
 * every tool; user10 revoked, 401; no token, 401.</p>
 *
 * @since 2026-10-21
 */
public final class AuthflowVerifyDemo {
    private static final Logger LOGGER = LoggerFactory.getLogger(AuthflowVerifyDemo.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String QUERY_PATH = "/v1/query";

    private static final String TOKEN_PATH = "/demo/token";

    private static final String DELETE_MARKER = "ORDER deleted:";

    private static final String QUERY_MARKER = "ORDER query ok:";

    private static final String DENY_MARKER = "[AUTHFLOW_DENY]";

    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private String agentABaseUrl;

    private ConfigurableApplicationContext agentBContext;

    private ConfigurableApplicationContext agentAContext;

    private final List<Check> checks = new ArrayList<>();

    private int passed;

    private int failed;

    private AuthflowVerifyDemo() {
    }

    /**
     * Entry point.
     *
     * @param args command line arguments
     * @throws Exception when boot or a request fails unexpectedly
     */
    public static void main(String[] args) throws Exception {
        AuthflowVerifyDemo demo = new AuthflowVerifyDemo();
        try {
            demo.bootAgentB();
            demo.bootAgentA();
            demo.waitForReadiness();
            demo.runScenarios();
        } finally {
            demo.shutdown();
        }
        demo.printSummary();
        if (demo.failed > 0) {
            throw new IllegalStateException("authn-authz verify failed: FAIL=" + demo.failed);
        }
    }

    private void bootAgentB() {
        agentBContext = new SpringApplicationBuilder(
                com.openjiuwen.example.authflow.b.AgentBAuthflowApplication.class)
                        .run("--spring.config.location=classpath:/authn-authz-verify-agent-b.yml");
        int port = portOf(agentBContext);
        LOGGER.info("[verify] agent-b booted on port {}", port);
    }

    private void bootAgentA() {
        int portB = portOf(agentBContext);
        agentAContext = new SpringApplicationBuilder(
                com.openjiuwen.example.authflow.a.AgentAAuthflowApplication.class)
                        .run("--spring.config.location=classpath:/authn-authz-verify-agent-a.yml",
                                "--openjiuwen.service.a2a.remote-agents[0].name=agent-b",
                                "--openjiuwen.service.a2a.remote-agents[0].url=http://127.0.0.1:" + portB);
        int portA = portOf(agentAContext);
        agentABaseUrl = "http://127.0.0.1:" + portA;
        LOGGER.info("[verify] agent-a booted on port {} targeting agent-b on {}", portA, portB);
    }

    private static int portOf(ConfigurableApplicationContext context) {
        if (!(context instanceof WebServerApplicationContext webContext)) {
            throw new IllegalStateException("Context did not start a web server: " + context);
        }
        return webContext.getWebServer().getPort();
    }

    private void waitForReadiness() throws Exception {
        long deadline = System.currentTimeMillis() + 60_000;
        while (System.currentTimeMillis() < deadline) {
            try {
                issueToken("user1");
                return;
            } catch (IOException | IllegalStateException notReady) {
                // not up yet; fall through to the sleep
            }
            Thread.sleep(500);
        }
        throw new IllegalStateException("agent-a did not become ready within 60s");
    }

    private void runScenarios() throws Exception {
        // Full-chain success: delegate + tenant allowed + both tool roles.
        String user1 = query("user1", "DELEGATE DELETE ORDER-123");
        check("user1 DELETE full chain", user1.contains(DELETE_MARKER), user1);
        // Action-scoped denial: read role present, delete role missing.
        String user3Delete = query("user3", "DELEGATE DELETE ORDER-123");
        check("user3 DELETE denied by tool role",
                user3Delete.contains(DENY_MARKER) && user3Delete.contains("order:delete"), user3Delete);
        String user3Query = query("user3", "DELEGATE QUERY ORDER-123");
        check("user3 QUERY allowed by read role", user3Query.contains(QUERY_MARKER), user3Query);
        // Tenant isolation: denied at agent-b entry, delegation itself succeeded.
        String user5 = query("user5", "DELEGATE DELETE ORDER-123");
        check("user5 denied at agent-b entry (tenant isolation)",
                !user5.contains(DELETE_MARKER) && !user5.contains(QUERY_MARKER), user5);
        // No delegate role: denied on agent-a before any remote call.
        String user7 = query("user7", "DELEGATE DELETE ORDER-123");
        check("user7 denied at delegation rail",
                user7.contains(DENY_MARKER) && user7.contains("a2a:delegate"), user7);
        // Delegate role only: entry and delegation pass, every tool denied.
        String user8 = query("user8", "DELEGATE DELETE ORDER-123");
        check("user8 denied on tool (no order roles)", user8.contains(DENY_MARKER), user8);
        // Revoked subject: token verifies fail-closed at the filter.
        String user10 = query("user10", "DELEGATE DELETE ORDER-123");
        check("user10 revoked token rejected with 401",
                user10.contains("HTTP 401") && !user10.contains(DELETE_MARKER), user10);
        // No token at all.
        String anonymous = queryAnonymous("DELEGATE DELETE ORDER-123");
        check("no token rejected with 401", anonymous.contains("HTTP 401"), anonymous);
    }

    private String issueToken(String username) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(agentABaseUrl + TOKEN_PATH))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"" + username + "\"}"))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IllegalStateException("Token endpoint returned HTTP " + response.statusCode());
        }
        return MAPPER.readTree(response.body()).path("access_token").asText();
    }

    private String query(String username, String message) throws IOException, InterruptedException {
        String token = issueToken(username);
        return postQuery(token, message, username);
    }

    private String queryAnonymous(String message) {
        return postQuery(null, message, "anonymous");
    }

    private String postQuery(String token, String message, String label) {
        String conversationId = "authflow-verify-" + label + "-" + System.nanoTime();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder()
                    .uri(URI.create(agentABaseUrl + QUERY_PATH))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"message\":\"" + message + "\","
                            + "\"conversation_id\":\"" + conversationId + "\",\"stream\":false}"));
            if (token != null) {
                builder.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                return "HTTP " + response.statusCode() + " " + response.body();
            }
            return allText(MAPPER.readTree(response.body()));
        } catch (IOException | InterruptedException failure) {
            throw new IllegalStateException("Query failed for " + label, failure);
        }
    }

    private static String allText(JsonNode node) {
        StringBuilder text = new StringBuilder();
        collect(node, text);
        return text.toString();
    }

    private static void collect(JsonNode node, StringBuilder text) {
        if (node.isTextual()) {
            text.append(node.asText()).append('\n');
            return;
        }
        if (node.isContainerNode()) {
            node.forEach(child -> collect(child, text));
        }
    }

    private void check(String name, boolean condition, String detail) {
        if (condition) {
            passed++;
            checks.add(new Check(name, true, snippet(detail)));
            LOGGER.info("[PASS] {}", name);
        } else {
            failed++;
            checks.add(new Check(name, false, snippet(detail)));
            LOGGER.info("[FAIL] {}", name);
            LOGGER.info("detail: {}", snippet(detail));
        }
    }

    private static String snippet(String detail) {
        String flattened = detail.replace('\n', ' ').trim();
        return flattened.length() > 300 ? flattened.substring(0, 300) + "..." : flattened;
    }

    private void shutdown() {
        if (agentAContext != null) {
            agentAContext.close();
        }
        if (agentBContext != null) {
            agentBContext.close();
        }
    }

    private void printSummary() {
        LOGGER.info("authn-authz verify: PASS={} FAIL={}", passed, failed);
        checks.stream().filter(check -> !check.passed())
                .forEach(check -> LOGGER.info("failed: {}", check.name()));
    }

    private record Check(String name, boolean passed, String detail) {
    }
}
