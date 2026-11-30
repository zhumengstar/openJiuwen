/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * M25 (issue #406) — auth-hook failure tolerance parity with the Python oracle.
 *
 * <p>Oracle {@code extension/wrapper/restful_api_new.py::_validate_auth_hook_function} (and
 * {@code plugin/models/mcpapi.py}) only {@code logger.error}s when the hook cannot be loaded or
 * raises, then {@code return}s — the outbound request is still sent, just without the auth header.
 * Java used to let {@link AuthHookException} escape the node unconditionally.
 *
 * <p>Target semantics: under IR {@code exceptionEnable} (errIgnore) the failure degrades to the
 * unauthenticated request with a WARN; with tolerance off the {@link AuthHookException} still
 * surfaces, carrying a cause-specific message (credentials not configured vs. token fetch failed)
 * plus the {@code STUDIO_DSL_IAM_*} configuration hint.
 *
 * @since 0.1.1
 */
class AuthHookErrIgnoreParityTest {
    private static final String PLUGIN_PATH = "/plugin/weather";

    @AfterEach
    void tearDown() {
        AuthCredentialsSource.clearOverrides();
        AuthHookApplicator.resetDefaults();
    }

    @Test
    void hookFailureWithErrIgnoreTrue_continuesWithoutAuthHeader() throws Exception {
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = startEchoServer(captured);
        List<LogRecord> warnings = new ArrayList<>();
        Logger applicatorLog = Logger.getLogger(AuthHookApplicator.class.getName());
        Handler capture = collectWarnings(warnings);
        applicatorLog.addHandler(capture);
        try {
            Map<String, Object> configs = pluginConfigs(url(server));
            configs.put("exceptionEnable", true);
            AuthCredentialsSource.setIamOverride(emptyIamCredentials());

            FlowPluginNode plugin = FlowPluginNode.fromConfigs(
                    "node_plugin", configs, NodeBuildContext.defaults("wf").toolRegistry());
            Object out = plugin.invoke(Map.of("userFields", Map.of("city", "Shenzhen")),
                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            assertThat(out).as("hook failure must not abort the node under errIgnore").isNotNull();
            Map<String, List<String>> sent = captured.get();
            assertThat(sent).as("oracle still issues the request, just unauthenticated").isNotNull();
            assertThat(firstHeader(sent, "X-Auth-Token")).isEmpty();
            assertThat(firstHeader(sent, "Authorization")).isEmpty();
            assertThat(warnings)
                    .as("degrade path must be observable")
                    .anySatisfy(record -> assertThat(record.getMessage())
                            .contains("AUTH_HOOK_CONFIG_MISSING")
                            .contains("STUDIO_DSL_IAM_URL"));
        } finally {
            applicatorLog.removeHandler(capture);
            server.stop(0);
        }
    }

    @Test
    void hookFailureWithErrIgnoreFalse_throwsWithConfigMissingGuidance() throws Exception {
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = startEchoServer(captured);
        try {
            Map<String, Object> configs = pluginConfigs(url(server));
            AuthCredentialsSource.setIamOverride(emptyIamCredentials());

            FlowPluginNode plugin = FlowPluginNode.fromConfigs(
                    "node_plugin", configs, NodeBuildContext.defaults("wf").toolRegistry());

            assertThatThrownBy(() -> plugin.invoke(Map.of("userFields", Map.of("city", "Shenzhen")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOfSatisfying(AuthHookException.class, hook -> {
                        assertThat(hook.code()).isEqualTo("AUTH_HOOK_CONFIG_MISSING");
                        assertThat(hook.getMessage())
                                .as("cause 1 = credentials not configured")
                                .contains("not configured")
                                .contains("STUDIO_DSL_IAM_URL")
                                .contains("STUDIO_DSL_IAM_USER")
                                .doesNotContain("token fetch failed");
                    });
            assertThat(captured.get()).as("no request when tolerance is off").isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tokenFetchFailureWithErrIgnoreFalse_throwsWithFetchGuidance() throws Exception {
        AtomicReference<Map<String, List<String>>> captured = new AtomicReference<>();
        HttpServer server = startEchoServer(captured);
        try {
            TokenHttpClient failing =
                    (url, method, headers, body) -> new TokenHttpClient.TokenHttpResponse(401, Map.of(), "nope");
            AuthHookApplicator.setIamForTests(new IamPluginAuth(failing));
            AuthCredentialsSource.setIamOverride(usableIamCredentials());

            Map<String, Object> configs = pluginConfigs(url(server));
            FlowPluginNode plugin = FlowPluginNode.fromConfigs(
                    "node_plugin", configs, NodeBuildContext.defaults("wf").toolRegistry());

            assertThatThrownBy(() -> plugin.invoke(Map.of("userFields", Map.of("city", "Shenzhen")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOfSatisfying(AuthHookException.class, hook -> {
                        assertThat(hook.code()).isEqualTo("AUTH_HOOK_FAILED");
                        assertThat(hook.getMessage())
                                .as("cause 2 = token fetch failed, still actionable")
                                .contains("IAM HTTP status 401")
                                .contains("STUDIO_DSL_IAM_")
                                .doesNotContain("not configured");
                    });
            assertThat(captured.get()).isNull();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void applicatorDegrade_toleratesBothCausesAndLogsWarn() {
        List<LogRecord> warnings = new ArrayList<>();
        Logger applicatorLog = Logger.getLogger(AuthHookApplicator.class.getName());
        Handler capture = collectWarnings(warnings);
        applicatorLog.addHandler(capture);
        try {
            // cause 1 — nothing configured
            AuthCredentialsSource.setIamOverride(emptyIamCredentials());
            Map<String, String> missingHeaders = new LinkedHashMap<>();
            AuthHookApplicator.applyPluginAuthIfNeeded(
                    hookConfigs(HookFunctionPaths.ROLE_PLUGIN_AUTH),
                    missingHeaders,
                    new LinkedHashMap<>(),
                    "node_plugin",
                    true);
            assertThat(missingHeaders).doesNotContainKey("X-Auth-Token");

            // cause 2 — credentials present, token acquisition fails
            AuthHookApplicator.setIamForTests(new IamPluginAuth(
                    (url, method, headers, body) -> new TokenHttpClient.TokenHttpResponse(500, Map.of(), "boom")));
            AuthCredentialsSource.setIamOverride(usableIamCredentials());
            Map<String, String> failedHeaders = new LinkedHashMap<>();
            AuthHookApplicator.applyPluginAuthIfNeeded(
                    hookConfigs(HookFunctionPaths.ROLE_PLUGIN_AUTH),
                    failedHeaders,
                    new LinkedHashMap<>(),
                    "node_plugin",
                    true);
            assertThat(failedHeaders).doesNotContainKey("X-Auth-Token");

            assertThat(warnings).anySatisfy(record -> assertThat(record.getMessage())
                    .contains("continuing without auth header")
                    .contains("AUTH_HOOK_CONFIG_MISSING")
                    .contains("STUDIO_DSL_IAM_URL"));
            assertThat(warnings).anySatisfy(record -> assertThat(record.getMessage())
                    .contains("continuing without auth header")
                    .contains("AUTH_HOOK_FAILED")
                    .contains("STUDIO_DSL_IAM_URL"));
        } finally {
            applicatorLog.removeHandler(capture);
        }
    }

    @Test
    void mcpApplicatorDegrade_toleratesFailureWithoutAuthorization() {
        AuthCredentialsSource.setOauthOverride(new OauthCredentials(null, null, null, null));
        Map<String, Object> configs = hookConfigs(HookFunctionPaths.ROLE_MCP_AUTH);

        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyMcpAuthIfNeeded(configs, headers, new LinkedHashMap<>(), "mcp1", true);
        assertThat(headers).doesNotContainKey("Authorization");

        assertThatThrownBy(() -> AuthHookApplicator.applyMcpAuthIfNeeded(
                        configs, new LinkedHashMap<>(), new LinkedHashMap<>(), "mcp1", false))
                .isInstanceOfSatisfying(
                        AuthHookException.class, hook -> assertThat(hook.code()).isEqualTo("AUTH_HOOK_CONFIG_MISSING"));
    }

    private static Map<String, Object> pluginConfigs(String url) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("url", url);
        configs.put("method", "POST");
        configs.put("arguments", List.of(Map.of("name", "city", "type", "string")));
        configs.put("response", List.of(Map.of("name", "temp", "type", "number")));
        configs.put("auth", Map.of("scope", "HIS_IAM"));
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put(HookFunctionPaths.ROLE_PLUGIN_AUTH, "/usr/local/lib/.../iam_auth.py:auth");
        Map<String, Object> dependency = new LinkedHashMap<>();
        dependency.put("hook_function", hook);
        configs.put("plugin_dependency", dependency);
        return configs;
    }

    private static Map<String, Object> hookConfigs(String role) {
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put(role, "/usr/local/lib/.../auth.py:auth");
        Map<String, Object> dependency = new LinkedHashMap<>();
        dependency.put("hook_function", hook);
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("plugin_dependency", dependency);
        configs.put("auth", Map.of("scope", "HIS_IAM"));
        return configs;
    }

    private static IamAuthCredentials emptyIamCredentials() {
        return new IamAuthCredentials(null, null, null, null, null, null, null);
    }

    private static IamAuthCredentials usableIamCredentials() {
        return new IamAuthCredentials(
                "https://iam.example/v3/auth/tokens", "default", "proj", "demo", "secret", null, null);
    }

    private static String url(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort() + PLUGIN_PATH;
    }

    private static HttpServer startEchoServer(AtomicReference<Map<String, List<String>>> captured) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(PLUGIN_PATH, exchange -> {
            captured.set(Map.copyOf(exchange.getRequestHeaders()));
            byte[] body = "{\"temp\":26}".getBytes(StandardCharsets.UTF_8);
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

    private static Handler collectWarnings(List<LogRecord> sink) {
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                    sink.add(record);
                }
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(Level.ALL);
        return handler;
    }

    private static Optional<String> firstHeader(Map<String, List<String>> headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey() == null || !entry.getKey().equalsIgnoreCase(name)) {
                continue;
            }
            List<String> values = entry.getValue();
            if (values != null && !values.isEmpty()) {
                return Optional.of(values.get(0));
            }
        }
        return Optional.empty();
    }
}
