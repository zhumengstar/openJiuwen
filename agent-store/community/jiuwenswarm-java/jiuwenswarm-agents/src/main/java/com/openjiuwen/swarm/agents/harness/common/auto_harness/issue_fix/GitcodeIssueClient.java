/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Small GitCode API client for auto-harness issue ingestion.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.gitcode_issue_client}.
 *
 * <p>Uses {@link java.net.http.HttpClient} (Java 11+) instead of httpx.
 */
public final class GitcodeIssueClient {

    private static final Logger LOG = LoggerFactory.getLogger(GitcodeIssueClient.class);

    private final String token;
    private final String baseUrl;
    private final Duration timeout;
    private final HttpClient httpClient;

    public GitcodeIssueClient(String token, String baseUrl, double timeoutSeconds) {
        this.token = token != null ? token.strip() : "";
        this.baseUrl = baseUrl != null ? baseUrl.stripTrailing() : "https://api.gitcode.com/api/v5";
        this.timeout = Duration.ofMillis((long) (timeoutSeconds * 1000));
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .build();
    }

    public GitcodeIssueClient(String token) {
        this(token, "https://api.gitcode.com/api/v5", 20.0);
    }

    // ── Headers ─────────────────────────────────────────────────

    private Map<String, String> headers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Accept", "application/json");
        h.put("User-Agent", "jiuwenswarm-auto-harness");
        if (!token.isEmpty()) {
            h.put("PRIVATE-TOKEN", token);
            h.put("Authorization", "Bearer " + token);
        }
        return h;
    }

    // ── Request ─────────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Object request(String method, String path,
                           Map<String, Object> params, Object jsonBody) {
        String url = baseUrl + path;
        if (params != null && !params.isEmpty()) {
            StringBuilder qs = new StringBuilder("?");
            boolean first = true;
            for (Map.Entry<String, Object> e : params.entrySet()) {
                if (!first) {
                    qs.append("&");
                }
                qs.append(URI.create(e.getKey()))
                        .append("=")
                        .append(java.net.URLEncoder.encode(String.valueOf(e.getValue()),
                                java.nio.charset.StandardCharsets.UTF_8));
                first = false;
            }
            url += qs;
        }

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(timeout);
        for (Map.Entry<String, String> h : headers().entrySet()) {
            reqBuilder.header(h.getKey(), h.getValue());
        }
        if (jsonBody != null) {
            reqBuilder.header("Content-Type", "application/json");
            reqBuilder.method(method, HttpRequest.BodyPublishers.ofString(
                    Json.stringify(jsonBody), java.nio.charset.StandardCharsets.UTF_8));
        } else {
            switch (method) {
                case "GET" -> reqBuilder.GET();
                case "POST" -> reqBuilder.POST(HttpRequest.BodyPublishers.noBody());
                default -> reqBuilder.method(method, HttpRequest.BodyPublishers.noBody());
            }
        }

        try {
            HttpResponse<String> response = httpClient.send(reqBuilder.build(),
                    HttpResponse.BodyHandlers.ofString(java.nio.charset.StandardCharsets.UTF_8));
            int status = response.statusCode();
            if (status >= 400) {
                String detail = response.body();
                if (detail != null && detail.length() > 500) {
                    detail = detail.substring(0, 500);
                }
                LOG.warn("[GitCodeIssueClient] {} {} failed: {}", method, path, detail);
                throw new RuntimeException("GitCode API " + method + " " + path
                        + " failed with " + status + ": " + detail);
            }
            if (response.body() == null || response.body().isEmpty()) {
                return null;
            }
            String body = response.body();
            // Try array first, then map
            try {
                return Json.parseList(body);
            } catch (Exception arrayErr) {
                try {
                    return Json.parseMap(body);
                } catch (Exception mapErr) {
                    return null;
                }
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("GitCode API request failed: " + e.getMessage(), e);
        }
    }

    // ── Normalize ───────────────────────────────────────────────

    /**
     * Normalized GitCode issue metadata used by the issue runner.
     */
    public static final class GitCodeIssue {

        public final int number;
        public final String title;
        public final String body;
        public final String htmlUrl;
        public final List<String> labels;
        public final Map<String, Object> raw;

        public GitCodeIssue(int number, String title, String body,
                            String htmlUrl, List<String> labels,
                            Map<String, Object> raw) {
            this.number = number;
            this.title = title;
            this.body = body;
            this.htmlUrl = htmlUrl;
            this.labels = labels;
            this.raw = raw;
        }
    }

    @SuppressWarnings("unchecked")
    static List<String> normalizeLabels(Object rawLabels) {
        List<String> labels = new ArrayList<>();
        if (rawLabels instanceof List<?> l) {
            for (Object item : l) {
                if (item instanceof String s) {
                    labels.add(s);
                } else if (item instanceof Map<?, ?> m) {
                    Object name = m.get("name");
                    if (name == null) {
                        name = m.get("title");
                    }
                    if (name != null) {
                        labels.add(String.valueOf(name));
                    }
                }
            }
        } else if (rawLabels instanceof String s) {
            for (String part : s.split(",")) {
                String p = part.strip();
                if (!p.isEmpty()) {
                    labels.add(p);
                }
            }
        }
        return labels;
    }

    @SuppressWarnings("unchecked")
    static GitCodeIssue normalizeIssue(Map<String, Object> raw) {
        Object numberRaw = raw.getOrDefault("number",
                raw.getOrDefault("iid", raw.getOrDefault("id", 0)));
        int number;
        try {
            number = numberRaw instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(numberRaw));
        } catch (NumberFormatException e) {
            number = 0;
        }
        String title = String.valueOf(raw.getOrDefault("title", ""));
        String body = String.valueOf(raw.getOrDefault("body", raw.getOrDefault("description", "")));
        String htmlUrl = String.valueOf(raw.getOrDefault("html_url", raw.getOrDefault("url", "")));
        List<String> labels = normalizeLabels(raw.get("labels"));
        return new GitCodeIssue(number, title, body, htmlUrl, labels, raw);
    }

    // ── API methods ─────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    public List<GitCodeIssue> listIssues(String owner, String repo, String state,
                                         List<String> labels, String sort, String direction,
                                         int page, int perPage) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("state", state);
        params.put("sort", sort);
        params.put("direction", direction);
        params.put("page", page);
        params.put("per_page", perPage);
        if (labels != null && !labels.isEmpty()) {
            params.put("labels", String.join(",", labels));
        }
        Object data = request("GET", "/repos/" + owner + "/" + repo + "/issues", params, null);
        if (!(data instanceof List<?> l)) {
            return new ArrayList<>();
        }
        List<GitCodeIssue> result = new ArrayList<>();
        for (Object item : l) {
            if (item instanceof Map<?, ?> m) {
                result.add(normalizeIssue((Map<String, Object>) (Map<?, ?>) m));
            }
        }
        return result;
    }

    /**
     * Fetch all issues with pagination, returns map keyed by issue number.
     */
    public Map<Integer, GitCodeIssue> listAllIssues(String owner, String repo, String state,
                                                     String sort, String direction,
                                                     int perPage, int maxPages) {
        Map<Integer, GitCodeIssue> allIssues = new LinkedHashMap<>();
        int page = 1;
        while (page <= maxPages) {
            List<GitCodeIssue> issues = listIssues(owner, repo, state, null,
                    sort, direction, page, perPage);
            if (issues.isEmpty()) {
                break;
            }
            for (GitCodeIssue issue : issues) {
                allIssues.put(issue.number, issue);
            }
            if (issues.size() < perPage) {
                break;
            }
            page++;
        }
        LOG.info("[GitCodeIssueClient] Fetched {} issues for {}/{}", allIssues.size(), owner, repo);
        return allIssues;
    }

    public GitCodeIssue getIssue(String owner, String repo, int number) {
        Object data = request("GET", "/repos/" + owner + "/" + repo + "/issues/" + number,
                null, null);
        if (!(data instanceof Map<?, ?> m)) {
            throw new RuntimeException("GitCode issue #" + number + " response is not an object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) (Map<?, ?>) m;
        return normalizeIssue(map);
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listIssuePullRequests(String owner, String repo, int number) {
        Object data = request("GET",
                "/repos/" + owner + "/" + repo + "/issues/" + number + "/pull_requests",
                null, null);
        if (data instanceof List<?> l) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : l) {
                if (item instanceof Map<?, ?> m) {
                    result.add((Map<String, Object>) (Map<?, ?>) m);
                }
            }
            return result;
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> listPullRequests(String owner, String repo, String state,
                                                        int page, int perPage) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("state", state);
        params.put("page", page);
        params.put("per_page", perPage);
        Object data = request("GET", "/repos/" + owner + "/" + repo + "/pulls", params, null);
        if (data instanceof List<?> l) {
            List<Map<String, Object>> result = new ArrayList<>();
            for (Object item : l) {
                if (item instanceof Map<?, ?> m) {
                    result.add((Map<String, Object>) (Map<?, ?>) m);
                }
            }
            return result;
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> createIssueComment(String owner, String repo, int number, String body) {
        Map<String, Object> bodyMap = new LinkedHashMap<>();
        bodyMap.put("body", body);
        Object data = request("POST",
                "/repos/" + owner + "/" + repo + "/issues/" + number + "/comments",
                null, bodyMap);
        return data instanceof Map<?, ?> m ? (Map<String, Object>) (Map<?, ?>) m : new LinkedHashMap<>();
    }
}
