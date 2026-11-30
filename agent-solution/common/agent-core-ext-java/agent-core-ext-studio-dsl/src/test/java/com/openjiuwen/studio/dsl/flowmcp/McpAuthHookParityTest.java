/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.studio.dsl.auth.AuthCredentialsSource;
import com.openjiuwen.studio.dsl.auth.AuthHookApplicator;
import com.openjiuwen.studio.dsl.auth.HookFunctionPaths;
import com.openjiuwen.studio.dsl.auth.OauthCredentials;
import com.openjiuwen.studio.dsl.auth.OauthMcpAuth;
import com.openjiuwen.studio.dsl.auth.TokenHttpClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * M25 (issue #406) — MCP auth-hook failure tolerance parity with Python
 * {@code plugin/models/mcpapi.py:257-279}.
 *
 * <p>The oracle {@code _validate_auth_hook_function} only {@code logger.error}s a failing
 * {@code mcp_auth} hook and {@code return}s, so the MCP call is still issued without the auth
 * header. {@code FlowMcpEngine} has no {@code exceptionEnable} / errIgnore knob (it never reads
 * those config keys), so the MCP side mirrors the oracle unconditionally instead of following the
 * plugin-side opt-in tolerance.
 *
 * <p>Lives in this package because the outbound auth surface is the runtime-auth merge performed by
 * the package-private {@link RuntimeAwareMcpClient} into {@code McpServerConfig.authHeaders}.
 *
 * @since 0.1.1
 */
class McpAuthHookParityTest {
    private static final List<Map<String, Object>> MOCK_CONTENT = List.of(Map.of("type", "text", "text", "ok"));

    @AfterEach
    void tearDown() {
        AuthCredentialsSource.clearOverrides();
        AuthHookApplicator.resetDefaults();
    }

    @Test
    void hookFailure_continuesWithoutAuthHeader() {
        List<LogRecord> warnings = new ArrayList<>();
        Logger engineLog = Logger.getLogger(FlowMcpEngine.class.getName());
        Handler capture = collectWarnings(warnings);
        engineLog.addHandler(capture);
        try {
            AuthCredentialsSource.setOauthOverride(new OauthCredentials(null, null, null, null));
            OutboundAuthProbe probe = new OutboundAuthProbe();
            FlowMcpEngine engine = new FlowMcpEngine("mcp1", probe.client());
            engine.init(mcpConf());
            probe.bind(engine);

            Map<String, Object> out =
                    engine.invoke(
                            Map.of("userFields", Map.of("query", "hello")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

            assertThat(out).as("mcp hook failure must not abort the node").containsKey("userFields");
            assertThat(probe.headersAtCall())
                    .as("oracle still calls the tool, just unauthenticated")
                    .isNotNull()
                    .doesNotContainKey("Authorization");
            assertThat(warnings).anySatisfy(record -> assertThat(record.getMessage())
                    .contains("mcp_auth")
                    .contains("continuing without auth header")
                    .contains("AUTH_HOOK_CONFIG_MISSING")
                    .contains("STUDIO_DSL_OAUTH_TOKEN_ENDPOINT"));
        } finally {
            engineLog.removeHandler(capture);
        }
    }

    @Test
    void hookSuccess_stillAppliesAuthHeader() {
        TokenHttpClient fake = (url, method, headers, body) ->
                new TokenHttpClient.TokenHttpResponse(200, Map.of(), "{\"access_token\":\"atk-1\"}");
        AuthHookApplicator.setOauthForTests(new OauthMcpAuth(fake));
        AuthCredentialsSource.setOauthOverride(
                new OauthCredentials("https://oauth.example/token", "cid", "csecret", "openid"));
        OutboundAuthProbe probe = new OutboundAuthProbe();
        FlowMcpEngine engine = new FlowMcpEngine("mcp1", probe.client());
        engine.init(mcpConf());
        probe.bind(engine);

        engine.invoke(
                Map.of("userFields", Map.of("query", "hello")),
                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                new com.openjiuwen.studio.dsl.testsupport.StubModelContext());

        assertThat(probe.headersAtCall())
                .as("positive control: a healthy hook must still authenticate the MCP call")
                .isNotNull()
                .containsEntry("Authorization", "Bearer atk-1")
                .containsEntry("X-Contract", "mcp-canary");
    }

    /**
     * Records the effective outbound auth headers of the wrapped MCP client: {@link
     * RuntimeAwareMcpClient} merges the hook output into the live {@code McpServerConfig.authHeaders}
     * map right before delegating and restores it afterwards, so the map must be snapshotted from
     * inside the delegated call.
     */
    private static final class OutboundAuthProbe {
        private final AtomicReference<Map<String, String>> atCall = new AtomicReference<>();
        private Map<String, String> liveAuthHeaders;

        /**
         * Binds the live outbound auth-header map of the engine's wrapped client.
         *
         * @param engine engine under test
         */
        void bind(FlowMcpEngine engine) {
            if (engine.client() instanceof RuntimeAwareMcpClient runtimeAware) {
                this.liveAuthHeaders = runtimeAware.config().getAuthHeaders();
            }
        }

        /**
         * Stub whose {@code callTool} snapshots the auth headers actually in effect.
         *
         * @return recording stub
         */
        RecordingMcpClient client() {
            return new RecordingMcpClient(List.of(), (name, args) -> {
                atCall.set(new LinkedHashMap<>(liveAuthHeaders));
                return MOCK_CONTENT;
            });
        }

        /**
         * Auth headers observed at call time (null when the tool was never called).
         *
         * @return snapshot or null
         */
        Map<String, String> headersAtCall() {
            return atCall.get();
        }
    }

    private static Map<String, Object> mcpConf() {
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put(HookFunctionPaths.ROLE_MCP_AUTH, "/usr/local/lib/.../mcp_auth.py:auth");
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("type", "sse");
        conf.put("url", "http://localhost:3000/mcp");
        conf.put("name", "weather_mcp_server");
        conf.put("tool_name", "mock_tool");
        conf.put("description", "A mock MCP tool for testing");
        conf.put("headers", Map.of("X-Contract", "mcp-canary"));
        conf.put("auth", Map.of("scope", "SERVICE"));
        conf.put("plugin_dependency", Map.of("hook_function", hook));
        conf.put(
                "arguments",
                List.of(Map.of(
                        "name",
                        "query",
                        "description",
                        "查询内容",
                        "type",
                        "string",
                        "required",
                        true,
                        "method",
                        "Body")));
        return conf;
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
}
