/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tests of the static catalog source replica (FEAT-062 L2 {@literal §}4.8):
 * frozen validation messages with index-based errors, the well-known fetch
 * URL rule, permanent caching of successes, the 30s retry of failures, and
 * the graceful shutdown.
 *
 * @since 0.1.4
 */
class StaticCatalogSourceTest {
    @Test
    void discoversConfiguredRemotesAndHoldsThemPermanently() throws IOException {
        List<String> requestPaths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        serveCard(server, base, requestPaths);
        server.start();
        StaticCatalogSource source = new StaticCatalogSource(properties(remote("remote", base + "/global")));
        try {
            List<RemoteCatalogEntry> entries = source.entries();

            assertThat(entries).hasSize(1);
            assertThat(entries.get(0).agentId()).isEqualTo("remote");
            assertThat(entries.get(0).timeoutSeconds()).isEqualTo(77);
            assertThat(entries.get(0).isStreaming()).isTrue();
            assertThat(entries.get(0).card().name()).isEqualTo("remote");
            assertThat(entries.get(0).instances()).hasSize(1);
            assertThat(entries.get(0).instances().get(0).url()).isEqualTo(base + "/global");
            server.stop(0);
            assertThat(source.entries()).hasSize(1);
            assertThat(requestPaths).containsOnly("/global/.well-known/agent-card.json");
        } finally {
            source.close();
        }
    }

    @Test
    void configuredStaticTargetWinsOverCardDeclaration() throws IOException {
        List<String> requestPaths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        // the card face declares a decoy address that must never be dialed
        server.createContext("/", exchange -> {
            try (exchange) {
                requestPaths.add(exchange.getRequestURI().getPath());
                byte[] body = new ObjectMapper().writeValueAsBytes(card("remote", "http://127.0.0.1:9/decoy"));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            }
        });
        server.start();
        StaticCatalogSource source = new StaticCatalogSource(properties(
                remote("path-agent", base + "/global"), remote("root-agent", base),
                remote("slash-agent", base + "/")));
        try {
            // Feature FEAT-062 §6: the candidate URL only comes from the static
            // configuration; a bare root gains the JSON-RPC mount path
            assertThat(entryOf(source, "path-agent").instances().get(0).url()).isEqualTo(base + "/global");
            assertThat(entryOf(source, "root-agent").instances().get(0).url()).isEqualTo(base + "/a2a");
            assertThat(entryOf(source, "slash-agent").instances().get(0).url()).isEqualTo(base + "/a2a");
            // the card face keeps its declaration untouched
            assertThat(entryOf(source, "path-agent").card().supportedInterfaces().get(0).url())
                    .isEqualTo("http://127.0.0.1:9/decoy");
        } finally {
            source.close();
            server.stop(0);
        }
    }

    @Test
    void corroboratingCardCompletesTheConfiguredBaseWithItsMountPath() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        // the card declares the configured origin: it corroborates the static
        // configuration and only completes the JSON-RPC mount path — covering
        // a path-prefixed base and a non-default json-rpc-path remote
        server.createContext("/api/.well-known/agent-card.json",
                exchange -> replyCardWith(exchange, "remote", base + "/api/a2a"));
        server.createContext("/.well-known/agent-card.json",
                exchange -> replyCardWith(exchange, "rpc-remote", base + "/rpc"));
        server.start();
        StaticCatalogSource source = new StaticCatalogSource(properties(
                remote("remote", base + "/api"), remote("rpc-remote", base)));
        try {
            assertThat(entryOf(source, "remote").instances().get(0).url()).isEqualTo(base + "/api/a2a");
            assertThat(entryOf(source, "rpc-remote").instances().get(0).url()).isEqualTo(base + "/rpc");
        } finally {
            source.close();
            server.stop(0);
        }
    }

    @Test
    void configuredFullEndpointIsKeptWhenTheCardCorroboratesIt() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        // a fully spelled-out endpoint (hosted agent path) must not be
        // double-suffixed when the card declares the same address
        server.createContext("/a2a/agents/travel-trip/.well-known/agent-card.json",
                exchange -> replyCardWith(exchange, "remote", base + "/a2a/agents/travel-trip"));
        server.start();
        StaticCatalogSource source = new StaticCatalogSource(properties(
                remote("remote", base + "/a2a/agents/travel-trip")));
        try {
            assertThat(entryOf(source, "remote").instances().get(0).url())
                    .isEqualTo(base + "/a2a/agents/travel-trip");
        } finally {
            source.close();
            server.stop(0);
        }
    }

    @Test
    void failedFetchIsAbsentUntilARetrySucceeds() throws IOException {
        AtomicBoolean healthy = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> {
            try (exchange) {
                if (!healthy.get()) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                replyCard(exchange, base);
            }
        });
        server.start();
        RemoteAgentProperties remote = remote("remote", base + "/global");
        StaticCatalogSource source = new StaticCatalogSource(properties(remote));
        try {
            assertThat(source.entries()).isEmpty();
            assertThat(ReflectionTestUtils.getField(source, "retryFutures"))
                    .isInstanceOfSatisfying(Map.class, futures -> assertThat(futures).hasSize(1));

            healthy.set(true);
            source.retryTask(remote, "remote").run();

            assertThat(source.entries()).hasSize(1);
            assertThat(source.entries().get(0).agentId()).isEqualTo("remote");
            assertThat(source.entries().get(0).instances().get(0).url()).isEqualTo(base + "/global");
            assertThat(ReflectionTestUtils.getField(source, "retryFutures"))
                    .isInstanceOfSatisfying(Map.class, futures -> assertThat(futures).isEmpty());
        } finally {
            source.close();
            server.stop(0);
        }
    }

    @Test
    void validationErrorsCarryTheListIndexAndPropertyPath() {
        assertThatThrownBy(() -> new StaticCatalogSource(properties(remote("  ", "http://127.0.0.1:1"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Invalid A2A remote agent configuration: "
                        + "openjiuwen.service.a2a.remote-agents[0].name must not be null or blank");
        assertThatThrownBy(() -> new StaticCatalogSource(properties(remote("remote", "http://127.0.0.1:1"),
                remote("other", "   "))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("Invalid A2A remote agent configuration: "
                        + "openjiuwen.service.a2a.remote-agents[1].url must not be null or blank");
    }

    @Test
    void fetchCardStripsTheTrailingSlashBeforeAppendingTheWellKnownPath() throws IOException {
        List<String> requestPaths = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        serveCard(server, base, requestPaths);
        server.start();
        StaticCatalogSource source = new StaticCatalogSource(new A2AProperties());
        try {
            AgentCard card = source.fetchCard(base + "/");

            assertThat(card.name()).isEqualTo("remote");
            assertThat(requestPaths).containsExactly("/.well-known/agent-card.json");
            assertThatThrownBy(() -> source.fetchCard(null)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessage("baseUrl must not be null or blank");
        } finally {
            source.close();
            server.stop(0);
        }
    }

    @Test
    void closeShutsTheRetryExecutorDown() {
        StaticCatalogSource source = new StaticCatalogSource(properties(remote("remote", "http://127.0.0.1:1")));
        try {
            assertThat(ReflectionTestUtils.getField(source, "retryFutures"))
                    .isInstanceOfSatisfying(Map.class, futures -> assertThat(futures).hasSize(1));

            source.close();

            assertThat(ReflectionTestUtils.getField(source, "retryFutures"))
                    .isInstanceOfSatisfying(Map.class, futures -> assertThat(futures).isEmpty());
            assertThat(ReflectionTestUtils.getField(source, "retryExecutor"))
                    .isInstanceOfSatisfying(ScheduledExecutorService.class, ScheduledExecutorService::isShutdown);
        } finally {
            source.close();
        }
    }

    private static RemoteCatalogEntry entryOf(StaticCatalogSource source, String agentId) {
        return source.entries().stream()
                .filter(entry -> entry.agentId().equals(agentId))
                .findFirst()
                .orElseThrow();
    }

    private static void serveCard(HttpServer server, String base, List<String> requestPaths) {
        server.createContext("/", exchange -> {
            try (exchange) {
                requestPaths.add(exchange.getRequestURI().getPath());
                replyCard(exchange, base);
            }
        });
    }

    private static void replyCard(HttpExchange exchange, String base) throws IOException {
        String endpoint = base + exchange.getRequestURI().getPath()
                .replace("/.well-known/agent-card.json", "");
        replyCardWith(exchange, "remote", endpoint);
    }

    private static void replyCardWith(HttpExchange exchange, String name, String endpoint) throws IOException {
        byte[] body = new ObjectMapper().writeValueAsBytes(card(name, endpoint));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static A2AProperties properties(RemoteAgentProperties... remotes) {
        A2AProperties properties = new A2AProperties();
        properties.setRemoteAgents(List.of(remotes));
        return properties;
    }

    private static RemoteAgentProperties remote(String name, String url) {
        RemoteAgentProperties remote = new RemoteAgentProperties();
        remote.setName(name);
        remote.setUrl(url);
        remote.setTimeoutSeconds(77);
        remote.setStreaming(true);
        return remote;
    }

    private static AgentCard card(String name, String endpoint) {
        AgentInterface iface = new AgentInterface("JSONRPC", endpoint, null, "1.0");
        return AgentCard.builder().name(name).description(name).version("1.0")
                .capabilities(new AgentCapabilities(true, false, false, List.of()))
                .defaultInputModes(List.of("text")).defaultOutputModes(List.of("text")).skills(List.of())
                .securitySchemes(Map.of()).securityRequirements(List.of())
                .supportedInterfaces(List.of(iface)).url(endpoint)
                .preferredTransport("JSONRPC").additionalInterfaces(List.of()).build();
    }
}
