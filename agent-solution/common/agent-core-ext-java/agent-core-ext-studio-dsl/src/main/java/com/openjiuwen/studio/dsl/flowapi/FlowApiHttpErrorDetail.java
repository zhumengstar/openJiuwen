/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import com.openjiuwen.studio.dsl.util.SanitizeMessage;

import java.net.URI;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Safe, field-support-oriented detail for {@code jiuwen.plugin} HTTP non-2xx failures.
 *
 * <p>Keeps HTTP status, a credential-free request path, and a length-capped / redacted response
 * body so host logs can distinguish auth, routing, and plugin validation failures without leaking
 * tokens or query secrets.
 *
 * @since 0.1.2
 */
public final class FlowApiHttpErrorDetail {
    /** Soft cap for body snippets embedded in exception messages. */
    public static final int MAX_BODY_CHARS = 512;

    /**
     * Body redaction — Authorization must consume the full credential (including {@code Bearer
     * &lt;token&gt;}) in one rule so a shorter match cannot leave the token behind.
     */
    private static final List<Pattern> BODY_REDACT = List.of(
            Pattern.compile(
                    "(?i)(authorization\\s*[:=]\\s*\"?)((?:Bearer\\s+)?[^\\s\"']+)"),
            Pattern.compile("(?i)(?<!\\w)(Bearer\\s+)([A-Za-z0-9._\\-+/=]+)"),
            Pattern.compile("(?i)(cookie\\s*[:=]\\s*\"?)([^\\s;\"']+)"),
            Pattern.compile(
                    "(?i)(\"(?:access[_-]?token|refresh[_-]?token|api[_-]?key|password|secret|cookie|"
                            + "authorization)\"\\s*:\\s*\")([^\"]*)(\")"),
            Pattern.compile(
                    "(?i)((?:access[_-]?token|refresh[_-]?token|api[_-]?key|password|secret)\\s*[:=]\\s*)"
                            + "([^\\s,\"']+)"));

    /** Path segment after a credential-like parent is redacted: {@code /keys/secret → /keys/***}. */
    private static final Pattern PATH_CREDENTIAL_SEGMENT =
            Pattern.compile(
                    "(?i)/(keys?|tokens?|secrets?|passwords?|api[_-]?keys?|auth|credentials?)/([^/]+)");

    private FlowApiHttpErrorDetail() {}

    /**
     * Format non-2xx plugin HTTP failure detail for {@link FlowApiErrors#of}.
     *
     * @param statusCode HTTP status
     * @param requestUrl original request URL (query/userInfo stripped for path)
     * @param responseBody raw response body (may be null)
     * @return detail fragment; never null
     */
    public static String format(int statusCode, String requestUrl, String responseBody) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("HTTP ").append(statusCode);
        String path = diagnosticPath(requestUrl);
        if (!path.isEmpty()) {
            sb.append("; path=").append(path);
        }
        String body = sanitizeAndTruncateBody(responseBody);
        if (!body.isEmpty()) {
            sb.append("; body=").append(body);
        }
        return sb.toString();
    }

    /**
     * Path only — no query, fragment, or userInfo; credential-like segments redacted.
     *
     * @param requestUrl raw URL
     * @return path starting with {@code /}, or empty when URL cannot be parsed
     */
    public static String diagnosticPath(String requestUrl) {
        if (requestUrl == null || requestUrl.isBlank()) {
            return "";
        }
        String path;
        try {
            URI uri = URI.create(requestUrl.trim());
            path = uri.getPath();
            if (path == null || path.isEmpty()) {
                return "/";
            }
        } catch (IllegalArgumentException ex) {
            path = fallbackPath(requestUrl);
            if (path.isEmpty()) {
                return "";
            }
        }
        return redactCredentialPathSegments(path);
    }

    /**
     * Redact common secrets and truncate for exception messages.
     *
     * @param responseBody raw body
     * @return safe snippet; never null
     */
    public static String sanitizeAndTruncateBody(String responseBody) {
        if (responseBody == null || responseBody.isEmpty()) {
            return "";
        }
        String out = SanitizeMessage.sanitize(responseBody);
        for (Pattern pattern : BODY_REDACT) {
            out = pattern.matcher(out).replaceAll(match -> {
                if (match.groupCount() >= 3 && match.group(3) != null) {
                    return match.group(1) + "***" + match.group(3);
                }
                return match.group(1) + "***";
            });
        }
        out = out.replace('\r', ' ').replace('\n', ' ').trim();
        if (out.length() <= MAX_BODY_CHARS) {
            return out;
        }
        return out.substring(0, MAX_BODY_CHARS) + "...";
    }

    static String redactCredentialPathSegments(String path) {
        if (path == null || path.isEmpty()) {
            return path == null ? "" : path;
        }
        return PATH_CREDENTIAL_SEGMENT.matcher(path).replaceAll("/$1/***");
    }

    private static String fallbackPath(String requestUrl) {
        int q = requestUrl.indexOf('?');
        int h = requestUrl.indexOf('#');
        int end = requestUrl.length();
        if (q >= 0) {
            end = Math.min(end, q);
        }
        if (h >= 0) {
            end = Math.min(end, h);
        }
        int scheme = requestUrl.indexOf("://");
        int pathStart = scheme >= 0 ? requestUrl.indexOf('/', scheme + 3) : requestUrl.indexOf('/');
        if (pathStart < 0 || pathStart >= end) {
            return "/";
        }
        return requestUrl.substring(pathStart, end);
    }
}
