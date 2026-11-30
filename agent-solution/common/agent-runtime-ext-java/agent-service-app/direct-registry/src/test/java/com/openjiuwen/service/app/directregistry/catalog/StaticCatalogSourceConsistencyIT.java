/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.app.directregistry.catalog;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.service.app.a2a.catalog.A2ARemoteAgentCardRegistry;
import com.openjiuwen.service.app.a2a.catalog.RemoteAgentEntry;
import com.openjiuwen.service.app.a2a.catalog.RemoteCatalogEntry;
import com.openjiuwen.service.app.config.A2AProperties;
import com.openjiuwen.service.app.config.A2AProperties.RemoteAgentProperties;
import com.openjiuwen.service.app.controller.a2a.client.A2AAgentCardDiscovery;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.a2aproject.sdk.spec.AgentCapabilities;
import org.a2aproject.sdk.spec.AgentCard;
import org.a2aproject.sdk.spec.AgentInterface;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;

/**
 * Consistency test locking the extension static catalog source to the runtime
 * built-in static discovery (FEAT-062 L2 {@literal §}4.8): against the same
 * stub card, both produce the same validation surface, the same card, the
 * same timeout/streaming facts, and the same configured call address (Feature
 * FEAT-062 §6: the candidate URL comes from the static configuration, whether
 * or not the card declares the same address).
 *
 * @since 0.1.4
 */
class StaticCatalogSourceConsistencyIT {
    @Test
    void extStaticSourceMatchesTheRuntimeBaselineDiscovery() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/", exchange -> replyCard(exchange, base));
        server.start();
        A2AProperties properties = new A2AProperties();
        properties.setRemoteAgents(List.of(remote("remote", base + "/global")));

        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        A2AAgentCardDiscovery discovery = new A2AAgentCardDiscovery(properties, registry);
        StaticCatalogSource source = new StaticCatalogSource(properties);
        try {
            discovery.discoverAll();

            RemoteAgentEntry baseline = registry.get("remote").orElseThrow();
            RemoteCatalogEntry replica = source.entries().get(0);
            assertThat(source.entries()).hasSize(1);
            assertThat(replica.agentId()).isEqualTo(baseline.name());
            assertThat(replica.card()).isEqualTo(baseline.card());
            assertThat(replica.timeoutSeconds()).isEqualTo(baseline.timeoutSeconds());
            assertThat(replica.isStreaming()).isEqualTo(baseline.isStreaming());
            assertThat(replica.instances()).hasSize(1);
            assertThat(replica.instances().get(0).instanceId()).isEmpty();
            assertThat(replica.instances().get(0).weight()).isZero();
            assertThat(replica.instances().get(0).url()).isEqualTo(baseline.candidates().get(0).url());
            assertThat(replica.instances().get(0).url()).isEqualTo(registry.resolveUrl("remote"));
        } finally {
            discovery.shutdown();
            source.close();
            server.stop(0);
        }
    }

    @Test
    void extStaticSourceMatchesTheRuntimeBaselineOnADivergentCardAddress() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        // the card face declares a decoy address: both replicas must still
        // route through the configured address (Feature FEAT-062 §6)
        server.createContext("/", exchange -> replyCardWith(exchange, "http://127.0.0.1:9/decoy"));
        server.start();
        A2AProperties properties = new A2AProperties();
        properties.setRemoteAgents(List.of(remote("remote", base + "/global")));

        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        A2AAgentCardDiscovery discovery = new A2AAgentCardDiscovery(properties, registry);
        StaticCatalogSource source = new StaticCatalogSource(properties);
        try {
            discovery.discoverAll();

            RemoteAgentEntry baseline = registry.get("remote").orElseThrow();
            RemoteCatalogEntry replica = source.entries().get(0);
            assertThat(replica.instances().get(0).url()).isEqualTo(base + "/global");
            assertThat(baseline.candidates().get(0).url()).isEqualTo(base + "/global");
            assertThat(replica.instances().get(0).url()).isEqualTo(baseline.candidates().get(0).url());
            // the card face keeps its decoy declaration on both sides
            assertThat(replica.card().supportedInterfaces().get(0).url()).isEqualTo("http://127.0.0.1:9/decoy");
            assertThat(baseline.card().supportedInterfaces().get(0).url()).isEqualTo("http://127.0.0.1:9/decoy");
        } finally {
            discovery.shutdown();
            source.close();
            server.stop(0);
        }
    }

    @Test
    void extStaticSourceMatchesTheRuntimeBaselineOnACardMount() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        // the card declares the configured origin: both replicas must complete
        // the JSON-RPC mount path from the card face (path-prefixed base and
        // non-default json-rpc-path stay routable)
        server.createContext("/api/.well-known/agent-card.json",
                exchange -> replyCardWith(exchange, base + "/api/a2a"));
        server.createContext("/.well-known/agent-card.json",
                exchange -> replyCardWith(exchange, base + "/rpc"));
        server.start();
        A2AProperties properties = new A2AProperties();
        properties.setRemoteAgents(List.of(
                remote("remote", base + "/api"), remote("rpc-remote", base)));

        A2ARemoteAgentCardRegistry registry = new A2ARemoteAgentCardRegistry();
        A2AAgentCardDiscovery discovery = new A2AAgentCardDiscovery(properties, registry);
        StaticCatalogSource source = new StaticCatalogSource(properties);
        try {
            discovery.discoverAll();

            RemoteAgentEntry baseline = registry.get("remote").orElseThrow();
            RemoteCatalogEntry replica = source.entries().stream()
                    .filter(entry -> "remote".equals(entry.agentId())).findFirst().orElseThrow();
            assertThat(replica.instances().get(0).url()).isEqualTo(base + "/api/a2a");
            assertThat(baseline.candidates().get(0).url()).isEqualTo(base + "/api/a2a");
            assertThat(source.entries().stream()
                    .filter(entry -> "rpc-remote".equals(entry.agentId())).findFirst().orElseThrow()
                    .instances().get(0).url()).isEqualTo(base + "/rpc");
            assertThat(registry.get("rpc-remote").orElseThrow().candidates().get(0).url())
                    .isEqualTo(base + "/rpc");
        } finally {
            discovery.shutdown();
            source.close();
            server.stop(0);
        }
    }

    private static void replyCard(HttpExchange exchange, String base) throws IOException {
        String endpoint = base + exchange.getRequestURI().getPath()
                .replace("/.well-known/agent-card.json", "");
        replyCardWith(exchange, endpoint);
    }

    private static void replyCardWith(HttpExchange exchange, String endpoint) throws IOException {
        byte[] body = new ObjectMapper().writeValueAsBytes(card("remote", endpoint));
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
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
