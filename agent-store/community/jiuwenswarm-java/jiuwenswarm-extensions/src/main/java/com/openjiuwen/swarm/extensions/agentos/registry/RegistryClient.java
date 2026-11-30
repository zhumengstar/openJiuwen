/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.registry;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.openjiuwen.swarm.common.Json;
import com.openjiuwen.swarm.common.concurrent.Threads;
import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;
import com.openjiuwen.swarm.extensions.agentos.model.ImageInfo;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentRuntime;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/** Keep-alive HTTP client for the AgentOS registry, with an offline local stub. */
public final class RegistryClient implements AutoCloseable {
    public static final String KIND_THIRD_PARTY = "三方";
    public static final String KIND_JIUWEN = "九问";
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    private final RegistryConfig config;
    private final String baseUrl;
    private final OkHttpClient http;
    private final Executor executor;
    private final Map<String, AgentInfo> registeredAgents = new ConcurrentHashMap<>();
    private final Map<String, String> agentServiceIds = new ConcurrentHashMap<>();

    public RegistryClient(RegistryConfig config) {
        this(config, new OkHttpClient.Builder()
                .callTimeout(Duration.ofMillis(Math.max(1L, (long) (config.requestTimeoutSeconds() * 1000))))
                .build(), Threads.newCachedDaemonExecutor("agentos-registry-"));
    }

    RegistryClient(RegistryConfig config, OkHttpClient http, Executor executor) {
        this.config = config;
        this.baseUrl = stripSlash(config.endpoint());
        this.http = http;
        this.executor = executor;
    }

    public boolean isEnabled() { return !baseUrl.isEmpty(); }
    public String getEndpoint() { return baseUrl; }
    public String getNode() { return config.node(); }

    public CompletableFuture<LaunchSpec> getLaunchSpec(String framework, String version) {
        String name = required(framework, "framework");
        if (!isEnabled()) {
            return CompletableFuture.completedFuture(LaunchSpec.fromMap(Map.of(
                    "framework", name, "framework_version",
                    version == null || version.isBlank() ? "default" : version.strip(), "source", "local_stub")));
        }
        HttpUrl.Builder url = api("api", "images", name, "launch-spec");
        if (version != null && !version.isBlank()) url.addQueryParameter("version", version.strip());
        return request("GET", url.build(), null).thenApply(LaunchSpec::fromMap);
    }

    public CompletableFuture<List<ImageEntry>> listImages(String framework, String uploadedBy) {
        if (!isEnabled()) {
            String name = framework == null || framework.isBlank() ? AgentRuntime.BUILTIN_AGENT_TYPE : framework.strip();
            return CompletableFuture.completedFuture(List.of(ImageEntry.fromMap(Map.of(
                    "framework", name, "framework_version", "default", "is_default", true,
                    "imageurl", "local/stub/" + name + ":latest", "source", "local_stub"))));
        }
        HttpUrl.Builder url = api("api", "images");
        if (framework != null && !framework.isBlank()) url.addQueryParameter("framework", framework.strip());
        if (uploadedBy != null && !uploadedBy.isBlank()) url.addQueryParameter("uploaded_by", uploadedBy.strip());
        return requestAny("GET", url.build(), null).thenApply(value -> {
            if (!(value instanceof List<?> items)) throw new RegistryException("expected JSON list for GET api/images");
            List<ImageEntry> result = new ArrayList<>();
            for (Object item : items) if (item instanceof Map<?, ?> map) result.add(ImageEntry.fromMap(stringMap(map)));
            return List.copyOf(result);
        });
    }

    public CompletableFuture<InstanceRecord> registerInstance(String serviceId, String kind, String framework,
            String frameworkVersion, String node, String address, String user) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("service_id", trim(serviceId)); body.put("kind", trim(kind));
        body.put("framework", trim(framework)); body.put("framework_version", trim(frameworkVersion));
        body.put("node", trim(node)); body.put("address", trim(address)); body.put("user", trim(user));
        if (trim(serviceId).isEmpty() || trim(framework).isEmpty() || trim(user).isEmpty()) {
            return CompletableFuture.failedFuture(
                    new RegistryValidationException("service_id, framework and user are required", body));
        }
        if (!isEnabled()) {
            body.put("status", "运行"); body.put("dataset", "default");
            return CompletableFuture.completedFuture(InstanceRecord.fromMap(body));
        }
        return request("POST", api("api", "instances").build(), body).thenApply(InstanceRecord::fromMap);
    }

    public CompletableFuture<InstanceRecord> updateInstance(String serviceId, String node, String address) {
        String id = trim(serviceId);
        if (id.isEmpty()) return CompletableFuture.failedFuture(
                new RegistryValidationException("service_id is required", null));
        Map<String, Object> body = new LinkedHashMap<>();
        if (node != null) body.put("node", node.strip());
        if (address != null) body.put("address", address.strip());
        if (body.isEmpty()) return CompletableFuture.failedFuture(
                new RegistryValidationException("at least one of node/address is required", null));
        if (!isEnabled()) {
            body.put("service_id", id); body.put("status", "运行");
            return CompletableFuture.completedFuture(InstanceRecord.fromMap(body));
        }
        return request("PATCH", api("api", "instances", id).build(), body).thenApply(InstanceRecord::fromMap);
    }

    public CompletableFuture<Map<String, Object>> unregisterInstance(String serviceId) {
        String id = trim(serviceId);
        if (id.isEmpty()) return CompletableFuture.failedFuture(
                new RegistryValidationException("service_id is required", null));
        if (!isEnabled()) return CompletableFuture.completedFuture(
                Map.of("service_id", id, "dataset", "default", "deleted", true));
        return request("DELETE", api("api", "instances", id).build(), null);
    }

    public CompletableFuture<HeartbeatResult> reportNodeHeartbeat(String node, Object status) {
        String resolvedNode = trim(node == null ? config.node() : node);
        if (resolvedNode.isEmpty()) return CompletableFuture.failedFuture(
                new RegistryValidationException("node is required for heartbeat", null));
        if (!isEnabled()) return CompletableFuture.completedFuture(HeartbeatResult.fromMap(
                Map.of("node", resolvedNode, "state", "healthy", "ttl_seconds", 90, "source", "local_stub")));
        Map<String, Object> body = status == null ? null : Map.of("status", status);
        return request("POST", api("api", "nodes", resolvedNode, "heartbeat").build(), body)
                .thenApply(HeartbeatResult::fromMap);
    }

    public CompletableFuture<ImageInfo> getImageInfo(String imageName) {
        String framework = trim(imageName);
        if (!isEnabled()) {
            String imageUrl = "local/stub/" + framework + ":latest";
            Map<String, Object> rootfs = Map.of("imageurl", imageUrl, "user", "agentos",
                    "ports", List.of("tcp:22"));
            Map<String, Object> runtime = Map.of("runtime", "python3.11", "sandbox_type", "docker",
                    "rootfs", rootfs, "cpu", 1000, "memory", 2048);
            return CompletableFuture.completedFuture(new ImageInfo(framework, imageUrl,
                    Map.of("source", "local_stub", "agent_type", framework,
                            "runtime_spec", runtime, "env_vars", Map.of())));
        }
        return getLaunchSpec(framework, null).thenApply(spec -> {
            Map<String, Object> runtime = new LinkedHashMap<>(spec.runtimeSpec());
            Map<String, Object> rootfs = runtime.get("rootfs") instanceof Map<?, ?> map ? stringMap(map) : Map.of();
            String imageUri = trim(rootfs.get("imageurl") == null ? rootfs.get("image_url")
                    : rootfs.get("imageurl"));
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("agent_type", framework);
            metadata.put("framework", spec.framework().isEmpty() ? framework : spec.framework());
            metadata.put("framework_version", spec.frameworkVersion());
            metadata.put("launch_spec", spec.raw());
            metadata.put("runtime_spec", runtime);
            metadata.put("env_vars", spec.envVars());
            metadata.put("source", "registry");
            return new ImageInfo(framework, imageUri.isEmpty() ? null : imageUri, metadata);
        });
    }

    public CompletableFuture<List<ImageInfo>> listUserImages(String userId) {
        String uid = trim(userId);
        return listImages(null, null).thenApply(entries -> {
            Map<String, ImageEntry> byFramework = new LinkedHashMap<>();
            for (ImageEntry entry : entries) {
                if (entry.framework().isBlank()) continue;
                ImageEntry prior = byFramework.get(entry.framework());
                if (prior == null || (entry.defaultImage() && !prior.defaultImage())) {
                    byFramework.put(entry.framework(), entry);
                }
            }
            return byFramework.values().stream().map(entry -> {
                Map<String, Object> metadata = new LinkedHashMap<>();
                metadata.put("agent_type", entry.framework()); metadata.put("user_id", uid);
                metadata.put("framework", entry.framework()); metadata.put("framework_version", entry.frameworkVersion());
                metadata.put("is_default", entry.defaultImage()); metadata.put("imageurl", entry.imageUrl());
                metadata.put("uploaded_by", entry.uploadedBy());
                metadata.put("source", isEnabled() ? "registry" : "local_stub");
                return new ImageInfo(entry.framework(), entry.imageUrl().isBlank() ? null : entry.imageUrl(), metadata);
            }).sorted(Comparator.comparing(ImageInfo::imageName)).toList();
        });
    }

    public CompletableFuture<Void> registerAgent(AgentInfo original) {
        AgentInfo info = original.copy();
        String user = trim(info.getUserId());
        String framework = trim(info.getAgentType());
        String serviceId = instanceServiceId(user, framework);
        Map<String, Object> image = nested(info.getMetadata().get("image_info"));
        Map<String, Object> sandbox = nested(info.getMetadata().get("sandbox"));
        String version = first(image.get("framework_version"), info.getMetadata().get("framework_version"), "default");
        String node = first(info.getMetadata().get("node"), sandbox.get("node"), config.node(), "");
        String address = first(info.getMetadata().get("address"), sandbox.get("address"), info.getSandboxId(), "");
        String kind = first(info.getMetadata().get("kind"), resolveInstanceKind(framework));
        CompletableFuture<InstanceRecord> registration = registerInstance(serviceId, kind, framework, version,
                node, address, user);
        return registration.thenAccept(record -> {
            info.getMetadata().put("service_id", record.serviceId());
            info.getMetadata().put("registry_status", record.status());
            registeredAgents.put(info.getAgentId(), info);
            agentServiceIds.put(info.getAgentId(), serviceId);
        });
    }

    public CompletableFuture<Void> unregisterAgent(String agentId, String userId, String agentType) {
        String key = trim(agentId);
        AgentInfo cached = key.isEmpty() ? null : registeredAgents.remove(key);
        String mapped = key.isEmpty() ? null : agentServiceIds.remove(key);
        String uid = userId != null ? trim(userId) : cached == null ? "" : trim(cached.getUserId());
        String framework = agentType != null ? trim(agentType) : cached == null ? "" : trim(cached.getAgentType());
        String serviceId = !trim(mapped).isEmpty() ? mapped : !uid.isEmpty() && !framework.isEmpty()
                ? instanceServiceId(uid, framework) : key;
        if (serviceId.isEmpty() || !isEnabled()) return CompletableFuture.completedFuture(null);
        return unregisterInstance(serviceId).thenApply(ignored -> null);
    }

    public CompletableFuture<Void> reportHeartbeat(String ignoredAgentId) {
        if (config.node().isEmpty()) return CompletableFuture.completedFuture(null);
        return reportNodeHeartbeat(config.node(), null).thenApply(ignored -> null);
    }

    public static String instanceServiceId(String user, String framework) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((trim(user) + "\0" + trim(framework)).getBytes(StandardCharsets.UTF_8));
            return "generic_" + HexFormat.of().formatHex(digest, 0, 4);
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    public static String resolveInstanceKind(String framework) {
        String value = trim(framework).toLowerCase();
        return value.equals("jiuwenswarm") || value.equals("jiuwen-report") || value.startsWith("jiuwen")
                ? KIND_JIUWEN : KIND_THIRD_PARTY;
    }

    private CompletableFuture<Map<String, Object>> request(String method, HttpUrl url, Map<String, Object> body) {
        return requestAny(method, url, body).thenApply(value ->
                value instanceof Map<?, ?> map ? stringMap(map) : Map.of("detail", value));
    }

    private CompletableFuture<Object> requestAny(String method, HttpUrl url, Map<String, Object> body) {
        return CompletableFuture.supplyAsync(() -> {
            Request.Builder builder = new Request.Builder().url(url).header("Accept", "application/json");
            RequestBody requestBody = body == null ? null : RequestBody.create(json(body), JSON);
            builder.method(method, permitsBody(method) ? (requestBody == null ? RequestBody.create(new byte[0], JSON) : requestBody) : null);
            try (Response response = http.newCall(builder.build()).execute()) {
                String content = response.body() == null ? "" : response.body().string();
                Object parsed = content.isBlank() ? Map.of() : Json.MAPPER.readValue(content, Object.class);
                if (response.code() >= 400) {
                    throw new RegistryException("registry HTTP " + response.code() + " for " + method + " " + url,
                            response.code(), parsed instanceof Map<?, ?> map ? stringMap(map) : null);
                }
                return parsed;
            } catch (IOException error) {
                throw new RegistryException(error.getClass().getSimpleName() + ": " + error.getMessage(), error);
            }
        }, executor);
    }

    private HttpUrl.Builder api(String... segments) {
        HttpUrl.Builder builder = Objects.requireNonNull(HttpUrl.parse(baseUrl)).newBuilder();
        for (String segment : segments) builder.addPathSegment(segment);
        return builder;
    }
    private static boolean permitsBody(String method) {
        return "POST".equals(method) || "PATCH".equals(method) || "PUT".equals(method);
    }
    private static String json(Object value) {
        try { return Json.MAPPER.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new IllegalArgumentException("invalid JSON body", error); }
    }
    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
    private static Map<String, Object> nested(Object value) {
        return value instanceof Map<?, ?> map ? stringMap(map) : Map.of();
    }
    private static String first(Object... values) {
        for (Object value : values) if (value != null && !String.valueOf(value).isBlank()) return String.valueOf(value).strip();
        return "";
    }
    private static String required(String value, String name) {
        String result = trim(value);
        if (result.isEmpty()) throw new RegistryValidationException(name + " is required", null);
        return result;
    }
    private static String trim(Object value) { return value == null ? "" : String.valueOf(value).strip(); }
    private static String stripSlash(String value) {
        String result = trim(value);
        while (result.endsWith("/")) result = result.substring(0, result.length() - 1);
        return result;
    }

    @Override
    public void close() {
        registeredAgents.clear();
        agentServiceIds.clear();
        http.dispatcher().executorService().shutdown();
        http.connectionPool().evictAll();
    }
}
