/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * FEAT-031 §4.5.3 / L2 §4.4.1 — IAM/OAUTH fixed equivalents (no Python load).
 *
 * @since 0.1.1
 */
class AuthHookTest {
    @AfterEach
    void tearDown() {
        AuthCredentialsSource.clearOverrides();
        AuthHookApplicator.resetDefaults();
    }

    @Test
    void pluginAuth_injectsXAuthToken_withoutLoadingPythonPath() {
        AtomicBoolean httpCalled = new AtomicBoolean(false);
        TokenHttpClient fake = (url, method, headers, body) -> {
            httpCalled.set(true);
            assertThat(url).contains("iam.example");
            assertThat(body).contains("\"password\"");
            // prove we never try to open the .py path as a file/URL
            assertThat(url).doesNotContain(".py");
            return new TokenHttpClient.TokenHttpResponse(
                    201, Map.of("X-Subject-Token", "tok-iam-1"), "{}");
        };
        AuthHookApplicator.setIamForTests(new IamPluginAuth(fake));
        AuthCredentialsSource.setIamOverride(
                new IamAuthCredentials(
                        "https://iam.example/v3/auth/tokens",
                        "default",
                        "proj",
                        "demo",
                        "secret",
                        null,
                        null));

        Map<String, Object> configs = configsWithHook("plugin_auth", "/usr/local/lib/.../iam_auth.py:auth");
        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyPluginAuthIfNeeded(configs, headers, new LinkedHashMap<>(), "node_plugin");

        assertThat(httpCalled).isTrue();
        assertThat(headers).containsEntry("X-Auth-Token", "tok-iam-1");
    }

    @Test
    void pluginAuth_missingCredentials_AUTH_HOOK_CONFIG_MISSING() {
        AuthCredentialsSource.setIamOverride(
                new IamAuthCredentials(null, null, null, null, null, null, null));
        Map<String, Object> configs = configsWithHook("plugin_auth", "iam_auth.py:auth");
        assertThatThrownBy(() -> AuthHookApplicator.applyPluginAuthIfNeeded(
                        configs, new LinkedHashMap<>(), new LinkedHashMap<>(), "n1"))
                .isInstanceOfSatisfying(AuthHookException.class, a -> {
                    assertThat(a.code()).isEqualTo("AUTH_HOOK_CONFIG_MISSING");
                    assertThat(a.role()).isEqualTo("plugin_auth");
                    assertThat(a.componentId()).isEqualTo("n1");
                });
    }

    @Test
    void mcpAuth_injectsBearer_withoutLoadingPythonPath() {
        TokenHttpClient fake = (url, method, headers, body) -> {
            assertThat(url).isEqualTo("https://oauth.example/token");
            assertThat(url).doesNotContain(".py");
            return new TokenHttpClient.TokenHttpResponse(
                    200, Map.of(), "{\"access_token\":\"atk-1\",\"token_type\":\"Bearer\"}");
        };
        AuthHookApplicator.setOauthForTests(new OauthMcpAuth(fake));
        AuthCredentialsSource.setOauthOverride(
                new OauthCredentials("https://oauth.example/token", "cid", "csecret", "openid"));

        Map<String, Object> configs = configsWithHook("mcp_auth", ".../mcp_auth.py:auth");
        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyMcpAuthIfNeeded(configs, headers, new LinkedHashMap<>(), "mcp1");

        assertThat(headers).containsEntry("Authorization", "Bearer atk-1");
    }

    @Test
    void mcpAuth_missingCredentials_AUTH_HOOK_CONFIG_MISSING() {
        AuthCredentialsSource.setOauthOverride(new OauthCredentials(null, null, null, null));
        Map<String, Object> configs = configsWithHook("mcp_auth", "mcp_auth.py:auth");
        assertThatThrownBy(() -> AuthHookApplicator.applyMcpAuthIfNeeded(
                        configs, new LinkedHashMap<>(), new LinkedHashMap<>(), "mcp1"))
                .isInstanceOfSatisfying(
                        AuthHookException.class, a -> assertThat(a.code()).isEqualTo("AUTH_HOOK_CONFIG_MISSING"));
    }

    @Test
    void noHookFunction_isNoOp() {
        Map<String, String> headers = new LinkedHashMap<>();
        AuthHookApplicator.applyPluginAuthIfNeeded(Map.of(), headers, new LinkedHashMap<>(), "n");
        AuthHookApplicator.applyMcpAuthIfNeeded(Map.of("auth", Map.of("scope", "API_KEY")), headers, null, "n");
        assertThat(headers).isEmpty();
    }

    @Test
    void iamHttpFailure_AUTH_HOOK_FAILED() {
        TokenHttpClient fake =
                (url, method, headers, body) -> new TokenHttpClient.TokenHttpResponse(401, Map.of(), "nope");
        AuthHookApplicator.setIamForTests(new IamPluginAuth(fake));
        AuthCredentialsSource.setIamOverride(
                new IamAuthCredentials("https://iam.example/t", "d", "p", "u", "pw", null, null));
        Map<String, Object> configs = configsWithHook("plugin_auth", "iam_auth.py:auth");
        assertThatThrownBy(() -> AuthHookApplicator.applyPluginAuthIfNeeded(
                        configs, new LinkedHashMap<>(), new LinkedHashMap<>(), "n1"))
                .isInstanceOfSatisfying(
                        AuthHookException.class, a -> assertThat(a.code()).isEqualTo("AUTH_HOOK_FAILED"));
    }

    @Test
    void credentialsToStringMasksSecrets() {
        IamAuthCredentials iam =
                new IamAuthCredentials(
                        "https://iam.example/t", "d", "p", "u", "super-secret-pw", "AK", "SK-secret");
        assertThat(iam.toString())
                .doesNotContain("super-secret-pw")
                .doesNotContain("SK-secret")
                .contains("password=***")
                .contains("secretKey=***")
                .contains("accessKey=***");

        OauthCredentials oauth =
                new OauthCredentials("https://oauth.example/token", "cid", "client-secret-value", "openid");
        assertThat(oauth.toString())
                .doesNotContain("client-secret-value")
                .contains("clientSecret=***")
                .contains("cid");
    }

    private static Map<String, Object> configsWithHook(String role, String path) {
        Map<String, Object> hook = new LinkedHashMap<>();
        hook.put(role, path);
        Map<String, Object> dep = new LinkedHashMap<>();
        dep.put("hook_function", hook);
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("plugin_dependency", dep);
        configs.put(
                "auth",
                Map.of(
                        "scope",
                        "HIS_IAM",
                        "target",
                        Map.of("domain", "headers", "auth_keys", java.util.List.of("X-Auth-Token"))));
        return configs;
    }
}
