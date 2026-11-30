/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Fixed Java equivalent of Studio {@code plugin_auth} / {@code iam_auth.py:auth}.
 *
 * <p>Does <strong>not</strong> load IR {@code hook_function} Python paths — path is log-only.
 *
 * @since 0.1.1
 */
public final class IamPluginAuth {
    /**
     * ROLE field.
     */
    public static final String ROLE = HookFunctionPaths.ROLE_PLUGIN_AUTH;
    private static final Logger LOG = Logger.getLogger(IamPluginAuth.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CODE_MISSING = "AUTH_HOOK_CONFIG_MISSING";
    private static final String CODE_FAILED = "AUTH_HOOK_FAILED";

    /**
     * Cause 1 (nothing to authenticate with) — name the env/system-property knobs so the operator
     * does not have to grep the code. Deliberately a message hint only: no assembly-time fail-fast.
     */
    private static final String MISSING_HINT =
            "; configure STUDIO_DSL_IAM_URL plus STUDIO_DSL_IAM_USER/STUDIO_DSL_IAM_PASSWORD"
                    + " (or STUDIO_DSL_IAM_AK/STUDIO_DSL_IAM_SK), or system properties studio.dsl.auth.iam.*";

    /**
     * Cause 2 (credentials present, token acquisition failed) — point at the same knobs plus the
     * endpoint, since a 401/timeout usually means a wrong URL, secret, or unreachable IAM.
     */
    private static final String FAILED_HINT =
            "; check STUDIO_DSL_IAM_URL / STUDIO_DSL_IAM_USER / STUDIO_DSL_IAM_PASSWORD"
                    + " (or STUDIO_DSL_IAM_AK / STUDIO_DSL_IAM_SK) and endpoint reachability";

    private final TokenHttpClient http;

    /**
     * Creates a new IamPluginAuth instance.
     */
    public IamPluginAuth() {
        this(JdkTokenHttpClient.INSTANCE);
    }

    /**
     * Creates a new IamPluginAuth instance.
     *
     * @param http TokenHttpClient value
     */
    public IamPluginAuth(TokenHttpClient http) {
        this.http = http == null ? JdkTokenHttpClient.INSTANCE : http;
    }

    /**
     * Mutable request maps + identity for IAM apply.
     *
     * @param headers response headers target
     * @param query query target
     * @param componentId node id
     * @param credentials IAM credentials
     * @param diagnosticHookPath IR hook path (log-only)
     */
    record ApplyContext(
            Map<String, String> headers,
            Map<String, String> query,
            String componentId,
            IamAuthCredentials credentials,
            String diagnosticHookPath) {}

    /**
     * apply.
     *
     * @param auth Map&lt;String, Object&gt; value
     * @param ctx ApplyContext value
     */
    public void apply(Map<String, Object> auth, ApplyContext ctx) {
        String componentId = ctx.componentId();
        if (ctx.diagnosticHookPath() != null && !ctx.diagnosticHookPath().isBlank()) {
            LOG.info(() -> "IAM plugin_auth triggered; IR hook path (not loaded): " + ctx.diagnosticHookPath()
                    + "; componentId=" + componentId);
        }
        IamAuthCredentials credentials = ctx.credentials();
        if (credentials == null || !credentials.isUsable()) {
            throw new AuthHookException(
                    CODE_MISSING,
                    ROLE,
                    componentId,
                    "local IAM credentials not configured (need url+user+password or url+ak+sk)"
                            + MISSING_HINT);
        }
        try {
            String token = fetchToken(credentials);
            if (token == null || token.isBlank()) {
                throw new AuthHookException(CODE_FAILED, ROLE, componentId, "IAM token empty" + FAILED_HINT);
            }
            injectToken(auth, ctx.headers(), ctx.query(), token);
        } catch (AuthHookException e) {
            throw e;
        } catch (JsonProcessingException
                | IllegalArgumentException
                | IllegalStateException
                | NullPointerException e) {
            throw new AuthHookException(
                    CODE_FAILED, ROLE, componentId, "IAM token fetch failed: " + e.getMessage() + FAILED_HINT, e);
        }
    }

    /**
     * fetch token.
     *
     * @param credentials IamAuthCredentials value
     * @return String result
     * @throws JsonProcessingException if operation fails
     */
    private String fetchToken(IamAuthCredentials credentials) throws JsonProcessingException {
        if (credentials.hasPasswordAuth()) {
            return fetchPasswordToken(credentials);
        }
        if (credentials.hasAkSk()) {
            return fetchAkSkToken(credentials);
        }
        throw new AuthHookException(CODE_MISSING, ROLE, "", "IAM credentials not usable" + MISSING_HINT);
    }

    /**
     * fetch password token.
     *
     * @param c IamAuthCredentials value
     * @return String result
     * @throws JsonProcessingException if operation fails
     */
    private String fetchPasswordToken(IamAuthCredentials c) throws JsonProcessingException {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode auth = root.putObject("auth");
        ObjectNode identity = auth.putObject("identity");
        identity.putArray("methods").add("password");
        ObjectNode user = identity.putObject("password").putObject("user");
        user.put("name", c.user());
        user.put("password", c.password());
        if (c.domain() != null && !c.domain().isBlank()) {
            user.putObject("domain").put("name", c.domain());
        }
        if (c.project() != null && !c.project().isBlank()) {
            ObjectNode project = auth.putObject("scope").putObject("project");
            project.put("name", c.project());
            if (c.domain() != null && !c.domain().isBlank()) {
                project.putObject("domain").put("name", c.domain());
            }
        }
        String body = MAPPER.writeValueAsString(root);
        Map<String, String> reqHeaders = Map.of("Content-Type", "application/json;charset=UTF-8");
        TokenHttpClient.TokenHttpResponse resp = http.exchange(c.url(), "POST", reqHeaders, body);
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new AuthHookException(
                    CODE_FAILED, ROLE, "", "IAM HTTP status " + resp.status() + FAILED_HINT);
        }
        Optional<String> subject = headerIgnoreCase(resp.headers(), "X-Subject-Token");
        if (subject.isPresent() && !subject.get().isBlank()) {
            return subject.get().trim();
        }
        throw new AuthHookException(CODE_FAILED, ROLE, "", "IAM response missing X-Subject-Token" + FAILED_HINT);
    }

    /**
     * fetch ak sk token.
     *
     * @param c IamAuthCredentials value
     * @return String result
     * @throws JsonProcessingException if operation fails
     */
    private String fetchAkSkToken(IamAuthCredentials c) throws JsonProcessingException {
        // CUSTOM_IAM-style: POST credentials as JSON; accept X-Subject-Token or access_token body.
        ObjectNode root = MAPPER.createObjectNode();
        root.put("access", c.accessKey());
        root.put("secret", c.secretKey());
        if (c.project() != null) {
            root.put("project", c.project());
        }
        if (c.domain() != null) {
            root.put("domain", c.domain());
        }
        String body = MAPPER.writeValueAsString(root);
        Map<String, String> reqHeaders = Map.of("Content-Type", "application/json;charset=UTF-8");
        TokenHttpClient.TokenHttpResponse resp = http.exchange(c.url(), "POST", reqHeaders, body);
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new AuthHookException(
                    CODE_FAILED, ROLE, "", "IAM AK/SK HTTP status " + resp.status() + FAILED_HINT);
        }
        Optional<String> subject = headerIgnoreCase(resp.headers(), "X-Subject-Token");
        if (subject.isPresent() && !subject.get().isBlank()) {
            return subject.get().trim();
        }
        if (resp.body() != null && !resp.body().isBlank()) {
            var tree = MAPPER.readTree(resp.body());
            if (tree.hasNonNull("access_token")) {
                return tree.get("access_token").asText();
            }
            if (tree.hasNonNull("token")) {
                return tree.get("token").asText();
            }
        }
        throw new AuthHookException(CODE_FAILED, ROLE, "", "IAM AK/SK response missing token" + FAILED_HINT);
    }

    /**
     * inject token.
     *
     * @param auth Map<String, Object> value
     * @param headers Map<String, String> value
     * @param query Map<String, String> value
     * @param token String value
     */
    private static void injectToken(
            Map<String, Object> auth, Map<String, String> headers, Map<String, String> query, String token) {
        Map<String, String> targetHeaders = headers == null ? new LinkedHashMap<>() : headers;
        Map<String, String> targetQuery = query == null ? new LinkedHashMap<>() : query;

        String domain = "headers";
        List<String> keys = List.of("X-Auth-Token");
        if (auth != null) {
            Object targetObj = auth.get("target");
            if (targetObj instanceof Map<?, ?> target) {
                Object d = target.get("domain");
                if (d != null && !String.valueOf(d).isBlank()) {
                    domain = String.valueOf(d).trim().toLowerCase(Locale.ROOT);
                }
                Object keysObj = target.get("auth_keys");
                if (keysObj instanceof List<?> list && !list.isEmpty()) {
                    keys = list.stream().map(String::valueOf).toList();
                }
            }
        }
        if ("query".equals(domain)) {
            for (String k : keys) {
                targetQuery.put(k, token);
            }
        } else {
            for (String k : keys) {
                targetHeaders.put(k, token);
            }
        }
    }

    /**
     * header ignore case.
     *
     * @param headers Map<String, String> value
     * @param name String value
     * @return Optional<String> result
     */
    private static Optional<String> headerIgnoreCase(Map<String, String> headers, String name) {
        if (headers == null) {
            return Optional.empty();
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            if (e.getKey() != null && e.getKey().equalsIgnoreCase(name)) {
                return Optional.ofNullable(e.getValue());
            }
        }
        return Optional.empty();
    }
}
