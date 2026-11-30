/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.graph.Executable;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.studio.dsl.auth.AuthCredentialsSource;
import com.openjiuwen.studio.dsl.auth.AuthHookApplicator;
import com.openjiuwen.studio.dsl.auth.IamAuthCredentials;
import com.openjiuwen.studio.dsl.auth.IamPluginAuth;
import com.openjiuwen.studio.dsl.auth.OauthCredentials;
import com.openjiuwen.studio.dsl.auth.OauthMcpAuth;
import com.openjiuwen.studio.dsl.auth.TokenHttpClient;
import com.openjiuwen.studio.dsl.nodes.FlowMcpNode;
import com.openjiuwen.studio.dsl.nodes.FlowPluginNode;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FEAT-031 §4.2 / L2 §4.4.2 / §7.1 — StudioIrSdk path: plugin/MCP call configs land on nodes;
 * ordinary auth does not trigger IAM/OAUTH hooks.
 *
 * @since 0.1.1
 */
class IrPluginMcpCallConfigAssembleTest {
    @AfterEach
    void tearDown() {
        AuthCredentialsSource.clearOverrides();
        AuthHookApplicator.resetDefaults();
    }

    @Test
    void assemblesPluginCallCfg_ordinaryAuthNoIam() throws Exception {
        Map<String, Object> pluginCfg = new LinkedHashMap<>();
        pluginCfg.put("url", "https://api.example.com/v1/weather");
        pluginCfg.put("method", "POST");
        pluginCfg.put("headers", Map.of("X-Api-Key", "k-inline", "Content-Type", "application/json"));
        pluginCfg.put(
                "arguments",
                List.of(Map.of("name", "city", "type", "string", "required", true, "method", "Body")));
        pluginCfg.put("response", List.of(Map.of("name", "temp", "description", "celsius")));
        pluginCfg.put("auth", Map.of("scope", "API_KEY", "headers", Map.of("X-Api-Key", "k-inline")));
        pluginCfg.put("body", Map.of("city", "${userFields.city}"));

        Workflow workflow = StudioIrSdk.loadWorkflow(linearIr("node_plugin", "jiuwen.plugin", pluginCfg));
        FlowPluginNode plugin = requireNode(workflow, "node_plugin", FlowPluginNode.class);

        Map<String, Object> assembled = plugin.configs();
        assertThat(assembled)
                .containsEntry("url", "https://api.example.com/v1/weather")
                .containsEntry("method", "POST")
                .containsEntry("headers", Map.of("X-Api-Key", "k-inline", "Content-Type", "application/json"))
                .containsKey("arguments")
                .containsKey("response")
                .containsEntry("auth", Map.of("scope", "API_KEY", "headers", Map.of("X-Api-Key", "k-inline")));
        assertThat(assembled).doesNotContainKey("plugin_dependency");

        AtomicBoolean iamCalled = new AtomicBoolean(false);
        AuthHookApplicator.setIamForTests(new IamPluginAuth((url, method, headers, body) -> {
            iamCalled.set(true);
            return new TokenHttpClient.TokenHttpResponse(201, Map.of("X-Subject-Token", "x"), "{}");
        }));
        AuthCredentialsSource.setIamOverride(
                new IamAuthCredentials("https://iam.example/t", "d", "p", "u", "pw", null, null));

        AuthHookApplicator.applyPluginAuthIfNeeded(
                assembled, new LinkedHashMap<>(), new LinkedHashMap<>(), "node_plugin");
        assertThat(iamCalled).as("ordinary inline auth must not trigger plugin_auth hook").isFalse();
    }

    @Test
    void assemblesPluginAliasFlowApi_keepsIamHook() throws Exception {
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put("plugin_auth", "/opt/studio/iam_auth.py:auth");
        Map<String, Object> pluginCfg = new LinkedHashMap<>();
        pluginCfg.put("url", "https://api.example.com/secured");
        pluginCfg.put("method", "GET");
        pluginCfg.put(
                "plugin_dependency",
                Map.of("hook_function", hook));
        pluginCfg.put(
                "auth",
                Map.of(
                        "scope",
                        "HIS_IAM",
                        "target",
                        Map.of("domain", "headers", "auth_keys", List.of("X-Auth-Token"))));

        Workflow workflow = StudioIrSdk.loadWorkflow(linearIr("node_api", "jiuwen.flowApi", pluginCfg));
        FlowPluginNode plugin = requireNode(workflow, "node_api", FlowPluginNode.class);

        Map<String, Object> assembled = plugin.configs();
        assertThat(assembled).containsEntry("url", "https://api.example.com/secured");
        Object depObj = assembled.get("plugin_dependency");
        assertThat(depObj).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> dep = (Map<String, Object>) depObj;
        Object hfObj = dep.get("hook_function");
        assertThat(hfObj).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> hf = (Map<String, Object>) hfObj;
        assertThat(hf).containsEntry("plugin_auth", "/opt/studio/iam_auth.py:auth");

        AtomicBoolean iamCalled = new AtomicBoolean(false);
        AuthHookApplicator.setIamForTests(new IamPluginAuth((url, method, headers, body) -> {
            iamCalled.set(true);
            assertThat(url).doesNotContain(".py");
            return new TokenHttpClient.TokenHttpResponse(201, Map.of("X-Subject-Token", "tok"), "{}");
        }));
        AuthCredentialsSource.setIamOverride(
                new IamAuthCredentials("https://iam.example/t", "d", "p", "u", "pw", null, null));

        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyPluginAuthIfNeeded(assembled, headers, new LinkedHashMap<>(), "node_api");
        assertThat(iamCalled).isTrue();
        assertThat(headers).containsEntry("X-Auth-Token", "tok");
    }

    @Test
    void assemblesMcpCallCfg_ordinaryAuthNoOauth() throws Exception {
        Map<String, Object> mcpCfg = new LinkedHashMap<>();
        mcpCfg.put("type", "sse");
        mcpCfg.put("url", "http://localhost:3000/mcp");
        mcpCfg.put("name", "weather_mcp_server");
        mcpCfg.put("tool_name", "mock_tool");
        mcpCfg.put("headers", Map.of("Authorization", "Bearer test-token"));
        mcpCfg.put(
                "auth",
                Map.of("headers", Map.of(), "query", Map.of("key", "xxx"), "scope", "SERVICE"));
        mcpCfg.put(
                "arguments",
                List.of(Map.of("name", "query", "type", "string", "required", true, "method", "Body")));

        Workflow workflow = StudioIrSdk.loadWorkflow(linearIr("node_mcp", "jiuwen.mcp", mcpCfg));
        FlowMcpNode mcp = requireNode(workflow, "node_mcp", FlowMcpNode.class);

        Map<String, Object> assembled = mcp.configs();
        assertThat(assembled)
                .containsEntry("url", "http://localhost:3000/mcp")
                .containsEntry("tool_name", "mock_tool")
                .containsEntry("headers", Map.of("Authorization", "Bearer test-token"))
                .containsKey("arguments")
                .containsKey("auth");

        AtomicBoolean oauthCalled = new AtomicBoolean(false);
        AuthHookApplicator.setOauthForTests(new OauthMcpAuth((url, method, headers, body) -> {
            oauthCalled.set(true);
            return new TokenHttpClient.TokenHttpResponse(
                    200, Map.of(), "{\"access_token\":\"atk\",\"token_type\":\"Bearer\"}");
        }));
        AuthCredentialsSource.setOauthOverride(
                new OauthCredentials("https://oauth.example/token", "cid", "sec", "openid"));

        AuthHookApplicator.applyMcpAuthIfNeeded(
                assembled, new LinkedHashMap<>(), new LinkedHashMap<>(), "node_mcp");
        assertThat(oauthCalled).as("ordinary MCP auth must not trigger mcp_auth hook").isFalse();
    }

    @Test
    void assemblesMcpAliasFlowMcp_keepsOauthHook() throws Exception {
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put("mcp_auth", ".../mcp_auth.py:auth");
        Map<String, Object> mcpCfg = new LinkedHashMap<>();
        mcpCfg.put("type", "sse");
        mcpCfg.put("url", "http://localhost:3000/mcp");
        mcpCfg.put("tool_name", "t1");
        mcpCfg.put("plugin_dependency", Map.of("hook_function", hook));
        mcpCfg.put("auth", Map.of("scope", "OAUTH"));

        Workflow workflow = StudioIrSdk.loadWorkflow(linearIr("node_mcp", "jiuwen.flowMcp", mcpCfg));
        FlowMcpNode mcp = requireNode(workflow, "node_mcp", FlowMcpNode.class);

        Map<String, Object> assembled = mcp.configs();
        Object depObj = assembled.get("plugin_dependency");
        assertThat(depObj).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> dep = (Map<String, Object>) depObj;
        Object hfObj = dep.get("hook_function");
        assertThat(hfObj).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> hf = (Map<String, Object>) hfObj;
        assertThat(hf).containsEntry("mcp_auth", ".../mcp_auth.py:auth");

        AtomicBoolean oauthCalled = new AtomicBoolean(false);
        AuthHookApplicator.setOauthForTests(new OauthMcpAuth((url, method, headers, body) -> {
            oauthCalled.set(true);
            assertThat(url).doesNotContain(".py");
            return new TokenHttpClient.TokenHttpResponse(
                    200, Map.of(), "{\"access_token\":\"atk-1\",\"token_type\":\"Bearer\"}");
        }));
        AuthCredentialsSource.setOauthOverride(
                new OauthCredentials("https://oauth.example/token", "cid", "sec", "openid"));

        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyMcpAuthIfNeeded(assembled, headers, new LinkedHashMap<>(), "node_mcp");
        assertThat(oauthCalled).isTrue();
        assertThat(headers).containsEntry("Authorization", "Bearer atk-1");
    }

    private static Map<String, Object> linearIr(String midId, String midType, Map<String, Object> midConfigs) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-plugin-mcp-cfg");
        ir.put(
                "components",
                List.of(
                        Map.of(
                                "id",
                                "node_start",
                                "type",
                                "jiuwen.start",
                                "configs",
                                Map.of("userFields", Map.of("query", ""))),
                        Map.of("id", midId, "type", midType, "configs", midConfigs),
                        Map.of(
                                "id",
                                "node_end",
                                "type",
                                "jiuwen.end",
                                "configs",
                                Map.of(
                                        "responseMode",
                                        "directResponse",
                                        "responseTemplate",
                                        "{{r}}",
                                        "userFields",
                                        Map.of(
                                                "inputs",
                                                List.of(Map.of("id", "r", "type", "string")),
                                                "outputs",
                                                List.of())))));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", midId)),
                        Map.of(
                                "source", Map.of("componentId", midId),
                                "target", Map.of("componentId", "node_end"))));
        return ir;
    }

    @SuppressWarnings("unchecked")
    private static <T> T requireNode(Workflow workflow, String id, Class<T> type) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        Executable<?, ?> exec = internal.getGraph().getNodes().get(id);
        assertThat(exec).as("assembled component %s", id).isInstanceOf(type);
        return (T) exec;
    }
}
