/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Fixed Java equivalent of Studio {@code mcp_auth} / {@code mcp_auth.py:auth}.
 *
 * <p>Does <strong>not</strong> load IR {@code hook_function} Python paths — path is log-only.
 *
 * @since 0.1.1
 */
public final class OauthMcpAuth {
    /**
     * ROLE field.
     */
    public static final String ROLE = HookFunctionPaths.ROLE_MCP_AUTH;
    private static final Logger LOG = Logger.getLogger(OauthMcpAuth.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String CODE_MISSING = "AUTH_HOOK_CONFIG_MISSING";
    private static final String CODE_FAILED = "AUTH_HOOK_FAILED";

    /**
     * Cause 1 (nothing to authenticate with) — name the env/system-property knobs. Message hint
     * only: no assembly-time fail-fast.
     */
    private static final String MISSING_HINT =
            "; configure STUDIO_DSL_OAUTH_TOKEN_ENDPOINT plus STUDIO_DSL_OAUTH_CLIENT_ID/"
                    + "STUDIO_DSL_OAUTH_CLIENT_SECRET (optional STUDIO_DSL_OAUTH_SCOPE),"
                    + " or system properties studio.dsl.auth.oauth.*";

    /**
     * Cause 2 (credentials present, token acquisition failed) — point at the same knobs plus the
     * endpoint, since a 401/timeout usually means a wrong endpoint, secret, or unreachable IdP.
     */
    private static final String FAILED_HINT =
            "; check STUDIO_DSL_OAUTH_TOKEN_ENDPOINT / STUDIO_DSL_OAUTH_CLIENT_ID /"
                    + " STUDIO_DSL_OAUTH_CLIENT_SECRET and endpoint reachability";

    private final TokenHttpClient http;

    /**
     * Creates a new OauthMcpAuth instance.
     */
    public OauthMcpAuth() {
        this(JdkTokenHttpClient.INSTANCE);
    }

    /**
     * Creates a new OauthMcpAuth instance.
     *
     * @param http TokenHttpClient value
     */
    public OauthMcpAuth(TokenHttpClient http) {
        this.http = http == null ? JdkTokenHttpClient.INSTANCE : http;
    }

    /**
     * Mutable request maps + identity for OAUTH apply.
     *
     * @param headers response headers target
     * @param query query target
     * @param componentId node id
     * @param credentials OAUTH credentials
     * @param diagnosticHookPath IR hook path (log-only)
     */
    record ApplyContext(
            Map<String, String> headers,
            Map<String, String> query,
            String componentId,
            OauthCredentials credentials,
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
            LOG.info(() -> "OAUTH mcp_auth triggered; IR hook path (not loaded): " + ctx.diagnosticHookPath()
                    + "; componentId=" + componentId);
        }
        OauthCredentials credentials = ctx.credentials();
        if (credentials == null || !credentials.isUsable()) {
            throw new AuthHookException(
                    CODE_MISSING,
                    ROLE,
                    componentId,
                    "local OAUTH credentials not configured (need tokenEndpoint+clientId+clientSecret)"
                            + MISSING_HINT);
        }
        try {
            String accessToken = fetchAccessToken(credentials);
            if (accessToken == null || accessToken.isBlank()) {
                throw new AuthHookException(CODE_FAILED, ROLE, componentId, "OAUTH access_token empty" + FAILED_HINT);
            }
            Map<String, String> targetHeaders =
                    ctx.headers() == null ? new LinkedHashMap<>() : ctx.headers();
            targetHeaders.put("Authorization", "Bearer " + accessToken.trim());
            Map<String, String> query = ctx.query();
            // Preserve query map reference for callers that also mutate query
            if (query != null && auth != null) {
                Object targetObj = auth.get("target");
                if (targetObj instanceof Map<?, ?> target
                        && "query".equalsIgnoreCase(String.valueOf(target.get("domain")))) {
                    query.put("access_token", accessToken.trim());
                }
            }
        } catch (AuthHookException e) {
            throw e;
        } catch (JsonProcessingException
                | IllegalArgumentException
                | IllegalStateException
                | NullPointerException e) {
            throw new AuthHookException(
                    CODE_FAILED, ROLE, componentId, "OAUTH token fetch failed: " + e.getMessage() + FAILED_HINT, e);
        }
    }

    /**
     * fetch access token.
     *
     * @param c OauthCredentials value
     * @return String result
     * @throws JsonProcessingException if operation fails
     */
    private String fetchAccessToken(OauthCredentials c) throws JsonProcessingException {
        String form = "grant_type=client_credentials"
                + "&client_id="
                + enc(c.clientId())
                + "&client_secret="
                + enc(c.clientSecret());
        if (c.scope() != null && !c.scope().isBlank()) {
            form = form + "&scope=" + enc(c.scope());
        }
        Map<String, String> reqHeaders = new LinkedHashMap<>();
        reqHeaders.put("Content-Type", "application/x-www-form-urlencoded");
        reqHeaders.put(
                "Authorization",
                "Basic "
                        + Base64.getEncoder()
                                .encodeToString(
                                        (c.clientId() + ":" + c.clientSecret())
                                                .getBytes(StandardCharsets.UTF_8)));
        TokenHttpClient.TokenHttpResponse resp =
                http.exchange(c.tokenEndpoint(), "POST", reqHeaders, form);
        if (resp.status() < 200 || resp.status() >= 300) {
            throw new AuthHookException(
                    CODE_FAILED, ROLE, "", "OAUTH HTTP status " + resp.status() + FAILED_HINT);
        }
        if (resp.body() == null || resp.body().isBlank()) {
            throw new AuthHookException(CODE_FAILED, ROLE, "", "OAUTH response body empty" + FAILED_HINT);
        }
        JsonNode tree = MAPPER.readTree(resp.body());
        if (tree.hasNonNull("access_token")) {
            return tree.get("access_token").asText();
        }
        throw new AuthHookException(CODE_FAILED, ROLE, "", "OAUTH response missing access_token" + FAILED_HINT);
    }

    /**
     * enc.
     *
     * @param s String value
     * @return String result
     */
    private static String enc(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8);
    }
}
