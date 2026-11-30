/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.common.e2a.E2AEnvelope;
import com.openjiuwen.swarm.common.e2a.WireCodec;
import com.openjiuwen.swarm.common.schema.agent.AgentResponse;
import com.openjiuwen.swarm.common.schema.agent.AgentResponseChunk;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Spliterators;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * HTTP/SSE AgentServer client for the openYuanRong Frontend.
 *
 * <p>Preserves the Python 0.2.5 session-affinity headers and FaaS response-envelope
 * compatibility.
 */
public class YuanrongFrontendAgentClient implements AgentServerClient, AutoCloseable {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final MediaType OCTETS = MediaType.get("application/octet-stream");

    private final OkHttpClient http;
    private final Executor executor;
    private volatile String frontendEndpoint;
    private final String functionVersionUrn;
    private final int concurrency;
    private final int sessionTtlSeconds;
    private final String agentNamespace;
    private volatile boolean connected;
    private volatile Function<Map<String, Object>, CompletableFuture<Void>> serverPushHandler;

    public YuanrongFrontendAgentClient(String frontendEndpoint, String functionVersionUrn, int concurrency,
            double invokeTimeoutSeconds, double agentTimeoutSeconds, String agentNamespace, int sessionTtlSeconds) {
        this(new OkHttpClient.Builder()
                        .connectTimeout(Duration.ofSeconds(Math.max(1L, (long) invokeTimeoutSeconds)))
                        .readTimeout(Duration.ofMillis(Math.max(1L, (long) (invokeTimeoutSeconds * 1000))))
                        .callTimeout(Duration.ofMillis(Math.max(1L, (long) (agentTimeoutSeconds * 1000))))
                        .build(),
                Threads.newCachedDaemonExecutor("yuanrong-client-"), frontendEndpoint, functionVersionUrn, concurrency,
                agentNamespace, sessionTtlSeconds);
    }

    YuanrongFrontendAgentClient(OkHttpClient http, Executor executor, String frontendEndpoint,
            String functionVersionUrn, int concurrency, String agentNamespace, int sessionTtlSeconds) {
        this.http = Objects.requireNonNull(http, "http");
        this.executor = Objects.requireNonNull(executor, "executor");
        this.frontendEndpoint = stripTrailingSlash(frontendEndpoint);
        this.functionVersionUrn = trim(functionVersionUrn);
        this.concurrency = Math.max(concurrency, 1);
        this.agentNamespace = trim(agentNamespace).isEmpty() ? "default" : trim(agentNamespace);
        this.sessionTtlSeconds = Math.max(sessionTtlSeconds, 0);
    }

    public String getFunctionVersionUrn() { return functionVersionUrn; }
    public String getAgentNamespace() { return agentNamespace; }
    public String getFrontendEndpoint() { return frontendEndpoint; }
    public boolean isServerReady() { return connected; }

    @Override
    public CompletableFuture<Void> connect(String uri) {
        return CompletableFuture.runAsync(() -> {
            String candidate = trim(uri);
            if (candidate.startsWith("http://") || candidate.startsWith("https://")) {
                frontendEndpoint = stripTrailingSlash(candidate);
            }
            validateEndpoint(frontendEndpoint);
            if (functionVersionUrn.isBlank()) {
                throw new IllegalArgumentException("function_version_urn cannot be empty");
            }
            connected = true;
        }, executor);
    }

    @Override
    public CompletableFuture<Void> disconnect() {
        connected = false;
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void setOrUpdateServerConfig(Map<String, Object> config, Map<String, String> env) {
        // YuanRong receives the complete E2A request and does not mirror server config locally.
    }

    @Override
    public CompletableFuture<AgentResponse> sendRequest(E2AEnvelope envelope) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            Map<String, Object> payload = new LinkedHashMap<>(envelope.toDict());
            payload.put("is_stream", false);
            Request request = invokeRequest(payload, value(envelope.getSessionId()), envelope.getUserId(), false);
            try {
                HttpResult result = execute(request);
                return parseInvokeResponse(result.body(), result.status(), envelope);
            } catch (YuanrongAgentApiException error) {
                AgentResponse response = new AgentResponse(envelope.getRequestId(), envelope.getChannel());
                response.setOk(false);
                response.setPayload(Map.of("error", error.getMessage()));
                return response;
            }
        }, executor);
    }

    @Override
    public Stream<AgentResponseChunk> sendRequestStream(E2AEnvelope envelope) {
        ensureConnected();
        Map<String, Object> payload = new LinkedHashMap<>(envelope.toDict());
        payload.put("is_stream", true);
        Request request = invokeRequest(payload, value(envelope.getSessionId()), envelope.getUserId(), true);
        try {
            Response response = http.newCall(request).execute();
            if (!response.isSuccessful()) {
                String body = response.body() == null ? "" : response.body().string();
                response.close();
                AgentResponseChunk error = chunk(envelope, Map.of(
                        "error", body, "http_status", response.code()), false);
                return Stream.of(error, chunk(envelope, null, true));
            }
            ResponseBody body = response.body();
            if (body == null) {
                response.close();
                return Stream.of(chunk(envelope, null, true));
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(body.byteStream(), StandardCharsets.UTF_8));
            Iterator<AgentResponseChunk> iterator = new SseIterator(reader, envelope);
            return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator, 0), false)
                    .onClose(response::close);
        } catch (IOException error) {
            throw new YuanrongAgentApiException("invoke stream failed: " + error.getMessage(), error);
        }
    }

    @Override
    public void setServerPushHandler(Function<Map<String, Object>, CompletableFuture<Void>> handler) {
        serverPushHandler = handler;
    }

    public CompletableFuture<SandboxInfo> createSandbox(String namespace, String name, String workspace,
            Map<String, Object> runtimeSpec, Map<String, String> envVars, List<Map<String, Object>> mounts) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            String resolvedNamespace = required(namespace, "namespace");
            String resolvedName = required(name, "name");
            String resolvedWorkspace = required(workspace, "workspace");
            if (!resolvedWorkspace.startsWith("/")) {
                throw new IllegalArgumentException("workspace must be an absolute path");
            }
            Map<String, Object> normalizedRuntime = normalizeRuntimeSpec(runtimeSpec);
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("namespace", resolvedNamespace);
            payload.put("name", resolvedName);
            payload.put("workspace", resolvedWorkspace);
            payload.put("runtime_spec", normalizedRuntime);
            if (envVars != null && !envVars.isEmpty()) payload.put("env_vars", Map.copyOf(envVars));
            if (mounts != null && !mounts.isEmpty()) payload.put("mounts", List.copyOf(mounts));
            HttpResult result = execute(jsonRequest(agentUrl(), "POST", payload, Map.of()));
            Map<String, Object> parsed = parseAgentApiResponse(result);
            String instanceId = value(parsed.get("instance_id")).strip();
            if (instanceId.isEmpty()) {
                throw new YuanrongAgentApiException("create agent missing instance_id");
            }
            Map<String, Object> metadata = new LinkedHashMap<>(payload);
            metadata.put("instance_id", instanceId);
            metadata.put("provisioning", "yuanrong_agent_api_inline");
            return new SandboxInfo(instanceId, "ready", metadata);
        }, executor);
    }

    public CompletableFuture<Void> deleteSandbox(String sandboxId) {
        return CompletableFuture.runAsync(() -> {
            ensureConnected();
            String id = required(sandboxId, "sandbox_id");
            parseAgentApiResponse(execute(simpleRequest(agentUrl(id), "DELETE", Map.of())));
        }, executor);
    }

    public CompletableFuture<Map<String, Object>> getAgentInfo(String instanceId) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            Map<String, Object> parsed = parseAgentApiResponse(
                    execute(simpleRequest(agentUrl(required(instanceId, "instance_id")), "GET", Map.of())));
            return parsed.get("instance") instanceof Map<?, ?> map ? stringMap(map) : Map.of();
        }, executor);
    }

    public CompletableFuture<Map<String, Object>> uploadAgentFile(String instanceId, String path, byte[] data,
            Map<String, String> authHeaders) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            String id = required(instanceId, "instance_id");
            String targetPath = required(path, "path");
            byte[] bytes = data == null ? new byte[0] : data;
            MultipartBody body = new MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("path", targetPath)
                    .addFormDataPart("file", fileName(targetPath), RequestBody.create(bytes, OCTETS))
                    .build();
            Request.Builder builder = new Request.Builder().url(agentUrl(id) + "/files/upload").post(body);
            addHeaders(builder, authHeaders);
            HttpResult result = execute(builder.build());
            Map<String, Object> parsed = parseJsonObject(result.body());
            if (result.status() < 200 || result.status() >= 300 || Boolean.FALSE.equals(parsed.get("success"))) {
                throw fileError(result.status(), result.body());
            }
            Map<String, Object> output = new LinkedHashMap<>();
            output.put("success", true);
            output.put("path", valueOr(parsed.get("path"), targetPath));
            output.put("size", longOr(parsed.get("size"), bytes.length));
            return output;
        }, executor);
    }

    public CompletableFuture<AgentFileDownloadChunk> downloadAgentFile(String instanceId, String path, long offset,
            int limit, Map<String, String> authHeaders) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            String id = required(instanceId, "instance_id");
            String targetPath = required(path, "path");
            long resolvedOffset = Math.max(offset, 0);
            int resolvedLimit = Math.max(limit, 1);
            HttpUrl url = Objects.requireNonNull(HttpUrl.parse(agentUrl(id) + "/files/download")).newBuilder()
                    .addQueryParameter("path", targetPath).build();
            Request.Builder builder = new Request.Builder().url(url)
                    .header("Accept", "*/*")
                    .header("Range", "bytes=" + resolvedOffset + "-" + (resolvedOffset + resolvedLimit - 1));
            addHeaders(builder, authHeaders);
            try (Response response = http.newCall(builder.build()).execute()) {
                byte[] bytes = response.body() == null ? new byte[0] : response.body().bytes();
                if (!response.isSuccessful()) {
                    throw fileError(response.code(), new String(bytes, StandardCharsets.UTF_8));
                }
                long total = contentRangeTotal(response.header("Content-Range"), resolvedOffset + bytes.length);
                return new AgentFileDownloadChunk(bytes, targetPath, resolvedOffset, bytes.length, total,
                        valueOr(response.header("Content-Type"), "application/octet-stream"),
                        resolvedOffset + bytes.length >= total);
            } catch (IOException error) {
                throw new YuanrongAgentApiException("file download failed: " + error.getMessage(), error);
            }
        }, executor);
    }

    public CompletableFuture<List<Map<String, Object>>> listAgentFiles(String instanceId, String path,
            boolean recursive, int maxDepth, Map<String, String> authHeaders) {
        return CompletableFuture.supplyAsync(() -> {
            ensureConnected();
            if (maxDepth < 0) throw new IllegalArgumentException("max_depth must be >= 0");
            String id = required(instanceId, "instance_id");
            HttpUrl url = Objects.requireNonNull(HttpUrl.parse(agentUrl(id) + "/files/list")).newBuilder()
                    .addQueryParameter("path", required(path, "path"))
                    .addQueryParameter("recursive", Boolean.toString(recursive))
                    .addQueryParameter("max_depth", Integer.toString(maxDepth)).build();
            Request.Builder builder = new Request.Builder().url(url);
            addHeaders(builder, authHeaders);
            HttpResult result = execute(builder.build());
            if (result.status() < 200 || result.status() >= 300) throw fileError(result.status(), result.body());
            Object parsed = parseJson(result.body());
            NormalizedFaas normalized = normalizeFaasBody(parsed);
            parsed = normalized.body();
            Object items = parsed;
            if (parsed instanceof Map<?, ?> map) {
                if (Boolean.FALSE.equals(map.get("success"))) throw fileError(result.status(), result.body());
                items = map.containsKey("items") ? map.get("items")
                        : map.containsKey("files") ? map.get("files")
                        : map.containsKey("data") ? map.get("data") : List.of();
            }
            if (!(items instanceof List<?> list)) {
                throw new YuanrongAgentApiException("invalid list response shape", result.status(), "INTERNAL_ERROR");
            }
            List<Map<String, Object>> output = new ArrayList<>();
            for (Object item : list) if (item instanceof Map<?, ?> map) output.add(stringMap(map));
            return List.copyOf(output);
        }, executor);
    }

    static Map<String, Object> normalizeRuntimeSpec(Map<String, Object> runtimeSpec) {
        if (runtimeSpec == null) throw new IllegalArgumentException("runtime_spec is required to create sandbox");
        String runtime = required(value(runtimeSpec.get("runtime")), "runtime_spec.runtime");
        if (!(runtimeSpec.get("rootfs") instanceof Map<?, ?> rawRootfs)) {
            throw new IllegalArgumentException("runtime_spec.rootfs is required to create sandbox");
        }
        Map<String, Object> sourceRootfs = stringMap(rawRootfs);
        String image = valueOr(sourceRootfs.get("imageurl"), value(sourceRootfs.get("image_url"))).strip();
        if (image.isEmpty()) throw new IllegalArgumentException("runtime_spec.rootfs.imageurl is required to create sandbox");
        Map<String, Object> rootfs = new LinkedHashMap<>();
        rootfs.put("imageurl", image);
        if (!value(sourceRootfs.get("user")).isBlank()) rootfs.put("user", value(sourceRootfs.get("user")).strip());
        if (sourceRootfs.get("ports") instanceof List<?> ports && !ports.isEmpty()) {
            rootfs.put("ports", ports.stream().map(String::valueOf).toList());
        }
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("runtime", runtime);
        normalized.put("rootfs", rootfs);
        copyIfPresent(runtimeSpec, normalized, "sandbox_type");
        copyNumberIfPresent(runtimeSpec, normalized, "cpu");
        copyNumberIfPresent(runtimeSpec, normalized, "memory");
        if (runtimeSpec.get("cmds") instanceof List<?> commands && !commands.isEmpty()) {
            normalized.put("cmds", commands);
        }
        return normalized;
    }

    Map<String, String> invokeHeaders(String sessionId, String userId, boolean stream) {
        Map<String, Object> session = new LinkedHashMap<>();
        session.put("sessionID", value(sessionId));
        session.put("sessionTTL", sessionTtlSeconds);
        session.put("concurrency", concurrency);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("X-Instance-Session", json(session));
        if (stream) headers.put("Accept", "text/event-stream");
        if (userId != null && !userId.isBlank()) {
            headers.put("X-Session-Context", json(Map.of("sessionCtx", userId.strip())));
        }
        return headers;
    }

    private Request invokeRequest(Map<String, Object> payload, String sessionId, String userId, boolean stream) {
        HttpUrl url = Objects.requireNonNull(HttpUrl.parse(frontendEndpoint)).newBuilder()
                .addPathSegments("serverless/v1/functions")
                .addPathSegment(functionVersionUrn)
                .addPathSegment("invocations")
                .build();
        return jsonRequest(url.toString(), "POST", payload, invokeHeaders(sessionId, userId, stream));
    }

    private AgentResponse parseInvokeResponse(String body, int status, E2AEnvelope request) {
        Object parsed = parseJson(body);
        NormalizedFaas normalized = normalizeFaasBody(parsed);
        Map<String, Object> map = normalized.body() instanceof Map<?, ?> raw ? stringMap(raw)
                : Map.of("content", normalized.body());
        try {
            AgentResponse response = WireCodec.parseAgentServerWireUnary(map);
            response.setOk(status >= 200 && status < 300 && response.isOk());
            Map<String, Object> metadata = response.getMetadata() == null
                    ? new LinkedHashMap<>() : new LinkedHashMap<>(response.getMetadata());
            metadata.put("http_status", status);
            if (normalized.errorCode() != null) metadata.put("_faas_error_code", normalized.errorCode());
            response.setMetadata(metadata);
            return response;
        } catch (RuntimeException ignored) {
            AgentResponse response = new AgentResponse(valueOr(map.get("request_id"), request.getRequestId()),
                    valueOr(map.get("channel_id"), request.getChannel()));
            response.setOk(status >= 200 && status < 300 && boolOr(map.get("ok"), true));
            response.setPayload(map.get("payload") instanceof Map<?, ?> payload ? stringMap(payload)
                    : Map.of("content", map));
            Map<String, Object> metadata = map.get("metadata") instanceof Map<?, ?> rawMetadata
                    ? stringMap(rawMetadata) : new LinkedHashMap<>();
            metadata.put("http_status", status);
            if (normalized.errorCode() != null) metadata.put("_faas_error_code", normalized.errorCode());
            response.setMetadata(metadata);
            return response;
        }
    }

    private AgentResponseChunk parseStreamChunk(String text, E2AEnvelope request) {
        Object parsed = normalizeFaasBody(parseJson(text)).body();
        Map<String, Object> map = parsed instanceof Map<?, ?> raw ? stringMap(raw) : Map.of("content", parsed);
        try {
            return WireCodec.parseAgentServerWireChunk(map);
        } catch (RuntimeException ignored) {
            AgentResponseChunk chunk = new AgentResponseChunk(
                    valueOr(map.get("request_id"), request.getRequestId()),
                    valueOr(map.get("channel_id"), request.getChannel()));
            Object payload = map.containsKey("payload") ? map.get("payload") : map.get("content");
            chunk.setPayload(payload instanceof Map<?, ?> payloadMap ? stringMap(payloadMap)
                    : payload == null ? null : Map.of("content", payload));
            chunk.setComplete(boolOr(map.get("is_complete"), false));
            return chunk;
        }
    }

    private Map<String, Object> parseAgentApiResponse(HttpResult result) {
        if (result.status() < 200 || result.status() >= 300) {
            throw new YuanrongAgentApiException(errorMessage(result.body()), result.status(), "INTERNAL_ERROR");
        }
        Object parsed = parseJson(result.body());
        NormalizedFaas normalized = normalizeFaasBody(parsed);
        if (normalized.errorCode() != null) {
            throw new YuanrongAgentApiException("FaaS request failed: innerCode=" + normalized.errorCode(),
                    result.status(), normalized.errorCode());
        }
        if (!(normalized.body() instanceof Map<?, ?> map)) {
            throw new YuanrongAgentApiException("invalid agent API response");
        }
        Map<String, Object> resultMap = stringMap(map);
        if (Boolean.FALSE.equals(resultMap.get("success"))) {
            throw new YuanrongAgentApiException(errorMessage(result.body()), result.status(), "INTERNAL_ERROR");
        }
        return resultMap;
    }

    static NormalizedFaas normalizeFaasBody(Object parsed) {
        if (parsed instanceof Map<?, ?> raw && raw.containsKey("body") && raw.containsKey("innerCode")
                && !raw.containsKey("payload") && !raw.containsKey("ok")) {
            String code = valueOr(raw.get("innerCode"), "0");
            Object inner = raw.get("body");
            if (inner instanceof String text && !text.isBlank()) inner = parseJson(text);
            if (inner == null) inner = Map.of();
            return new NormalizedFaas(inner, "0".equals(code) ? null : code);
        }
        if (parsed instanceof String text && !text.isBlank()) return new NormalizedFaas(parseJson(text), null);
        return new NormalizedFaas(parsed, null);
    }

    private Request jsonRequest(String url, String method, Map<String, Object> payload, Map<String, String> headers) {
        RequestBody body = RequestBody.create(json(payload), JSON);
        Request.Builder builder = new Request.Builder().url(url).method(method, body);
        headers.forEach(builder::header);
        return builder.build();
    }

    private Request simpleRequest(String url, String method, Map<String, String> headers) {
        Request.Builder builder = new Request.Builder().url(url);
        headers.forEach(builder::header);
        if ("DELETE".equals(method)) builder.delete();
        else builder.get();
        return builder.build();
    }

    private HttpResult execute(Request request) {
        try (Response response = http.newCall(request).execute()) {
            String body = response.body() == null ? "" : response.body().string();
            return new HttpResult(response.code(), body, response.headers());
        } catch (IOException error) {
            throw new YuanrongAgentApiException("request failed: " + error.getMessage(), error);
        }
    }

    private String agentUrl() { return frontendEndpoint + "/api/agent"; }
    private String agentUrl(String instanceId) {
        return Objects.requireNonNull(HttpUrl.parse(agentUrl())).newBuilder().addPathSegment(instanceId).build().toString();
    }
    private void ensureConnected() {
        if (!connected) throw new IllegalStateException("client not connected");
    }

    @Override
    public void close() {
        connected = false;
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
        if (http.cache() != null) {
            try { http.cache().close(); } catch (IOException ignored) { }
        }
    }

    private final class SseIterator implements Iterator<AgentResponseChunk> {
        private final BufferedReader reader;
        private final E2AEnvelope request;
        private AgentResponseChunk next;
        private boolean finalEmitted;

        private SseIterator(BufferedReader reader, E2AEnvelope request) {
            this.reader = reader;
            this.request = request;
        }

        @Override public boolean hasNext() {
            if (next == null && !finalEmitted) advance();
            return next != null;
        }
        @Override public AgentResponseChunk next() {
            if (!hasNext()) throw new NoSuchElementException();
            AgentResponseChunk current = next;
            next = null;
            return current;
        }

        private void advance() {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    String stripped = line.strip();
                    if (!stripped.startsWith("data:")) continue;
                    String data = stripped.substring(5).strip();
                    if ("[DONE]".equals(data)) break;
                    if (!data.isEmpty()) {
                        next = parseStreamChunk(data, request);
                        if (next.isComplete()) finalEmitted = true;
                        return;
                    }
                }
                if (!finalEmitted) {
                    finalEmitted = true;
                    next = chunk(request, null, true);
                } else {
                    next = null;
                }
            } catch (IOException error) {
                throw new YuanrongAgentApiException("invoke stream failed: " + error.getMessage(), error);
            }
        }
    }

    private static AgentResponseChunk chunk(E2AEnvelope request, Map<String, Object> payload, boolean complete) {
        AgentResponseChunk chunk = new AgentResponseChunk(request.getRequestId(), request.getChannel());
        chunk.setPayload(payload);
        chunk.setComplete(complete);
        return chunk;
    }

    private static void validateEndpoint(String endpoint) {
        URI uri;
        try { uri = URI.create(endpoint); } catch (RuntimeException error) {
            throw new IllegalArgumentException("invalid frontend_endpoint", error);
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null) {
            throw new IllegalArgumentException("frontend_endpoint must be an http(s) URL");
        }
    }

    private static String stripTrailingSlash(String value) {
        String result = trim(value);
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }
    private static String trim(String value) { return value == null ? "" : value.strip(); }
    private static String value(Object value) { return value == null ? "" : String.valueOf(value); }
    private static String valueOr(Object value, String fallback) {
        String text = value(value);
        return text.isEmpty() ? value(fallback) : text;
    }
    private static String required(String value, String name) {
        String result = trim(value);
        if (result.isEmpty()) throw new IllegalArgumentException(name + " is required");
        return result;
    }
    private static boolean boolOr(Object value, boolean fallback) {
        return value instanceof Boolean bool ? bool : value == null ? fallback : Boolean.parseBoolean(String.valueOf(value));
    }
    private static long longOr(Object value, long fallback) {
        if (value instanceof Number number) return number.longValue();
        try { return Long.parseLong(value(value)); } catch (NumberFormatException ignored) { return fallback; }
    }
    private static String fileName(String path) {
        int slash = path.lastIndexOf('/');
        String result = slash >= 0 ? path.substring(slash + 1) : path;
        return result.isBlank() ? "file" : result;
    }
    private static void addHeaders(Request.Builder builder, Map<String, String> headers) {
        if (headers != null) headers.forEach((key, value) -> {
            if (value != null && !value.isBlank()) builder.header(key, value);
        });
    }
    private static void copyIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        String value = value(source.get(key)).strip();
        if (!value.isEmpty()) target.put(key, value);
    }
    private static void copyNumberIfPresent(Map<String, Object> source, Map<String, Object> target, String key) {
        Object value = source.get(key);
        if (value instanceof Number number) target.put(key, number.intValue());
        else if (value != null) target.put(key, Integer.parseInt(String.valueOf(value)));
    }
    private static long contentRangeTotal(String header, long fallback) {
        if (header == null) return fallback;
        int slash = header.lastIndexOf('/');
        if (slash < 0 || "*".equals(header.substring(slash + 1))) return fallback;
        try { return Long.parseLong(header.substring(slash + 1)); } catch (NumberFormatException ignored) { return fallback; }
    }
    private static YuanrongAgentApiException fileError(int status, String body) {
        String message = errorMessage(body);
        String lowered = message.toLowerCase();
        String code = status == 404 ? (lowered.contains("file not found") ? "file_not_found" : "instance_not_found")
                : status == 413 ? "file_too_large" : status == 400 ? "BAD_REQUEST" : "INTERNAL_ERROR";
        return new YuanrongAgentApiException(message, status, code);
    }
    private static String errorMessage(String body) {
        Object parsed = parseJson(body);
        if (parsed instanceof Map<?, ?> map) return valueOr(map.get("error"), valueOr(map.get("message"), body));
        return body == null || body.isBlank() ? "agent request failed" : body;
    }
    private static Object parseJson(String body) {
        if (body == null || body.isBlank()) return Map.of();
        try { return Json.MAPPER.readValue(body, Object.class); }
        catch (JsonProcessingException ignored) { return body; }
    }
    private static Map<String, Object> parseJsonObject(String body) {
        Object parsed = parseJson(body);
        return parsed instanceof Map<?, ?> map ? stringMap(map) : Map.of();
    }
    private static String json(Object value) {
        try { return Json.MAPPER.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("value is not JSON serializable", error); }
    }
    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    record NormalizedFaas(Object body, String errorCode) { }
    private record HttpResult(int status, String body, Headers headers) { }
}
