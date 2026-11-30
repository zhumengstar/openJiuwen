/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * M22: KB outbound customer header rename is off by default and config-driven
 * (Python {@code common_utils.customer_header} + {@code customer_header_inject}).
 *
 * @since 2026-09-29
 */

class CustomerHeaderInjectTest {
    private static final String ENABLED_PROP = "studio.dsl.customer-header.enabled";

    private static final String MAPPINGS_PROP = "studio.dsl.customer-header.mappings";

    @BeforeEach
    void resetConfigAndContext() {
        clearConfig();
    }

    @AfterEach
    void restoreConfigAndContext() {
        clearConfig();
    }

    private static void clearConfig() {
        System.clearProperty(ENABLED_PROP);
        System.clearProperty(MAPPINGS_PROP);
        KnowledgeRequestContext.clear();
        CustomerHeaderInject.reset();
    }

    /**
     * The injection cases below drive the config through system properties, but env vars win over
     * properties — a CI exporting {@code STUDIO_DSL_CUSTOMER_HEADER_*} would silently change the
     * effective config. Skip (do not fail) those cases then; the auth-fallback cases stay enabled
     * because they do not depend on this config.
     */
    private static void assumeNoCustomerHeaderEnv() {
        Assumptions.assumeTrue(
                System.getenv("STUDIO_DSL_CUSTOMER_HEADER_ENABLED") == null
                        && System.getenv("STUDIO_DSL_CUSTOMER_HEADER_MAPPINGS") == null,
                "STUDIO_DSL_CUSTOMER_HEADER_* env set — injection cases are property-driven, skipping");
    }

    @Test
    void default_disabled_injectsNothing() {
        assumeNoCustomerHeaderEnv();
        KnowledgeRequestContext.setHeaders(Map.of(
                "cust-userid", "u-1", "cust-token", "t-1", "x-auth-token", "user-login-token"));
        Map<String, String> headers = newHeaders();

        CustomerHeaderInject.applyToKb(headers);

        assertThat(headers).containsExactlyEntriesOf(Map.of("Content-Type", "application/json"));
    }

    @Test
    void enabledWithoutMappings_injectsNothing() {
        assumeNoCustomerHeaderEnv();
        System.setProperty(ENABLED_PROP, "true");
        CustomerHeaderInject.reset();
        KnowledgeRequestContext.setHeaders(Map.of("cust-userid", "u-1", "x-auth-token", "user-login-token"));
        Map<String, String> headers = newHeaders();

        CustomerHeaderInject.applyToKb(headers);

        assertThat(headers).containsExactlyEntriesOf(Map.of("Content-Type", "application/json"));
    }

    @Test
    void mappings_injectOnlyConfiguredKeys() {
        assumeNoCustomerHeaderEnv();
        enableWithMappings("cust-userid=userId,cust-token=token");
        KnowledgeRequestContext.setHeaders(Map.of(
                "cust-userid", "u-1",
                "cust-token", "t-1",
                "cust-tenantid", "tn-1",
                "cust-appid", "app-1",
                "x-auth-token", "user-login-token"));
        Map<String, String> headers = newHeaders();

        CustomerHeaderInject.applyToKb(headers);

        assertThat(headers).containsEntry("userId", "u-1").containsEntry("token", "t-1");
        assertThat(headers).doesNotContainKeys("tenantId", "appId", "cust-tenantid", "cust-appid");
        assertThat(authTokenHeader(headers)).isEmpty();
    }

    @Test
    void nullValuedCapturedHeader_isTreatedAsMissing() {
        assumeNoCustomerHeaderEnv();
        enableWithMappings("cust-userid=userId,cust-token=token");
        Map<String, String> captured = new LinkedHashMap<>();
        captured.put("cust-userid", "u-1");
        captured.put("cust-token", null); // host may store a null header value
        KnowledgeRequestContext.setHeaders(captured);
        Map<String, String> headers = newHeaders();

        CustomerHeaderInject.applyToKb(headers);

        assertThat(headers).containsEntry("userId", "u-1").doesNotContainKey("token");
    }

    @Test
    void mappings_acceptOracleColonSeparator() {
        assumeNoCustomerHeaderEnv();
        enableWithMappings("cust-userid:userId,cust-token:token");
        KnowledgeRequestContext.setHeaders(Map.of("cust-userid", "u-1", "cust-token", "t-1"));
        Map<String, String> headers = newHeaders();

        CustomerHeaderInject.applyToKb(headers);

        assertThat(headers).containsEntry("userId", "u-1").containsEntry("token", "t-1");
    }

    @Test
    void lakesearch_outboundRequest_hasMappedHeadersButNoAuthToken() throws Exception {
        assumeNoCustomerHeaderEnv();
        enableWithMappings("cust-userid=userId,cust-token=token");
        KnowledgeRequestContext.setHeaders(Map.of(
                "cust-userid", "u-1", "cust-token", "t-1", "x-auth-token", "user-login-token"));
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = startServer("/v1/p1/applications/a1/uni-search/experience/searchtext", captured);
        try {
            Map<String, Object> connection = new LinkedHashMap<>();
            connection.put("endpoint", endpoint(server));
            connection.put("auth_mode", "TOKEN");
            connection.put("authorization", "conn-secret");
            connection.put("extra_params", Map.of("project_id", "p1", "app_id", "a1"));

            new LakeSearchAdapter()
                    .search(
                            "q",
                            connection,
                            List.of(Map.of("external_id", "repo-1")),
                            Map.of("topK", 3));

            Map<String, List<String>> sent = captured.get();
            assertThat(firstHeader(sent, "userId")).contains("u-1");
            assertThat(firstHeader(sent, "token")).contains("t-1");
            assertThat(authTokenHeader(sent)).isEmpty();
            assertThat(firstHeader(sent, "Authorization")).contains("Bearer conn-secret");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void thirdPartyOutboundRequest_hasMappedHeadersButNoAuthToken() throws Exception {
        assumeNoCustomerHeaderEnv();
        enableWithMappings("cust-userid=userId,cust-token=token");
        KnowledgeRequestContext.setHeaders(Map.of(
                "cust-userid", "u-1", "cust-token", "t-1", "x-auth-token", "user-login-token"));
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = startServer("/knowledge-bases/retrieve", captured);
        try {
            Map<String, Object> connection = new LinkedHashMap<>();
            connection.put("endpoint", endpoint(server));
            connection.put("extra_params", Map.of("apiKey", "conn-secret"));

            new GeneralKBAdapter()
                    .search("q", connection, List.of(Map.of("external_id", "ds-1")), Map.of("topK", 3));

            Map<String, List<String>> sent = captured.get();
            assertThat(firstHeader(sent, "userId")).contains("u-1");
            assertThat(firstHeader(sent, "token")).contains("t-1");
            assertThat(authTokenHeader(sent)).isEmpty();
            assertThat(firstHeader(sent, "Authorization")).contains("Bearer conn-secret");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void lakesearchAuthFallback_fillsUserTokenWhenAuthorizationEmpty() {
        KnowledgeRequestContext.setHeaders(Map.of("x-auth-token", "user-login-token"));
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("connector_type", "LakeSearch");
        connection.put("authorization", "");

        ObsKnowledgeBaseConfigProvider.mergeAuthHeaders(connection);

        assertThat(connection.get("authorization")).isEqualTo("user-login-token");
        assertThat(connection.get("auth_mode")).isEqualTo("TOKEN");
    }

    @Test
    void lakesearchAuthFallback_keepsConnectionAuthorization() {
        KnowledgeRequestContext.setHeaders(Map.of("x-auth-token", "user-login-token"));
        Map<String, Object> connection = new LinkedHashMap<>();
        connection.put("connector_type", "LakeSearch");
        connection.put("authorization", "conn-secret");

        ObsKnowledgeBaseConfigProvider.mergeAuthHeaders(connection);

        assertThat(connection.get("authorization")).isEqualTo("conn-secret");
    }

    @Test
    void lakesearchAuthFallback_skippedForThirdPartyConnectors() {
        KnowledgeRequestContext.setHeaders(Map.of("x-auth-token", "user-login-token"));
        for (String connector : List.of("Ragflow", "KooSearch", "General")) {
            Map<String, Object> connection = new LinkedHashMap<>();
            connection.put("connector_type", connector);

            ObsKnowledgeBaseConfigProvider.mergeAuthHeaders(connection);

            assertThat(connection).as("connector=%s", connector).doesNotContainKey("authorization");
        }
    }

    private static void enableWithMappings(String mappings) {
        System.setProperty(ENABLED_PROP, "true");
        System.setProperty(MAPPINGS_PROP, mappings);
        CustomerHeaderInject.reset();
    }

    private static Map<String, String> newHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        return headers;
    }

    private static String endpoint(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static HttpServer startServer(String path, AtomicReference<Map<String, List<String>>> captured)
            throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            captured.set(Map.copyOf(exchange.getRequestHeaders()));
            byte[] body = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        server.setExecutor(new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()));
        server.start();
        return server;
    }

    private static Optional<String> firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> e : headers.entrySet()) {
            if (e.getKey() == null || !e.getKey().equalsIgnoreCase(name)) {
                continue;
            }
            List<String> values = e.getValue();
            if (values != null && !values.isEmpty()) {
                return Optional.of(values.get(0));
            }
        }
        return Optional.empty();
    }

    private static Optional<String> authTokenHeader(Map<String, ?> headers) {
        if (headers == null) {
            return Optional.empty();
        }
        return headers.keySet().stream()
                .filter(k -> k != null && k.equalsIgnoreCase("x-auth-token"))
                .findFirst()
                .map(k -> String.valueOf(headers.get(k)));
    }
}
