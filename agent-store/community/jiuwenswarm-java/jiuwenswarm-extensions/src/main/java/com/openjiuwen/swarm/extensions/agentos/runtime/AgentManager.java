/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.agentos.runtime;

import com.openjiuwen.swarm.extensions.agentos.model.AgentInfo;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** In-memory AgentOS store with configurable key fields and single-flight creation. */
public final class AgentManager {
    public static final List<String> DEFAULT_KEY_FIELDS = List.of("user_id", "agent_type");
    private static final Set<String> SUPPORTED_FIELDS = Set.of("user_id", "agent_type", "session_id");

    private final Object lock = new Object();
    private final Map<List<String>, AgentRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<String, Integer> userConnectionCounts = new ConcurrentHashMap<>();
    private final List<String> keyFields;
    private final double creatingTimeoutSeconds;
    private final Clock clock;

    public AgentManager(double creatingTimeoutSeconds, Object keyFields) {
        this(creatingTimeoutSeconds, keyFields, Clock.systemUTC());
    }

    AgentManager(double creatingTimeoutSeconds, Object keyFields, Clock clock) {
        this.creatingTimeoutSeconds = Math.max(0.1, creatingTimeoutSeconds);
        this.keyFields = normalizeKeyFields(keyFields);
        this.clock = clock;
    }

    public List<String> getKeyFields() { return keyFields; }

    public static boolean isThirdPartyAgentType(String type) {
        String normalized = type == null ? "" : type.strip().toLowerCase();
        return !normalized.isEmpty() && !AgentRuntime.BUILTIN_AGENT_TYPE.equals(normalized);
    }

    public static List<String> normalizeKeyFields(Object raw) {
        List<String> fields = new ArrayList<>();
        if (raw == null) {
            fields.addAll(DEFAULT_KEY_FIELDS);
        } else if (raw instanceof String text) {
            for (String part : text.toLowerCase().replace('+', ',').replace('|', ',').split(",")) {
                if (!part.isBlank()) fields.add(part.strip());
            }
        } else if (raw instanceof Collection<?> values) {
            for (Object value : values) if (value != null && !String.valueOf(value).isBlank()) {
                fields.add(String.valueOf(value).strip().toLowerCase());
            }
        } else {
            throw new IllegalArgumentException("agent_key_fields must be a string or list");
        }
        if (fields.isEmpty()) fields.addAll(DEFAULT_KEY_FIELDS);
        LinkedHashSet<String> unique = new LinkedHashSet<>(fields);
        for (String field : unique) if (!SUPPORTED_FIELDS.contains(field)) {
            throw new IllegalArgumentException("unsupported agent_key_field: " + field);
        }
        if (!unique.contains("user_id") || !unique.contains("agent_type")) {
            throw new IllegalArgumentException("agent_key_fields must include user_id and agent_type");
        }
        return List.copyOf(unique);
    }

    public void incrementUserConnections(String userId) {
        userConnectionCounts.merge(normalizeUser(userId), 1, Integer::sum);
    }

    public int decrementUserConnections(String userId) {
        String key = normalizeUser(userId);
        return userConnectionCounts.compute(key, (ignored, count) ->
                count == null || count <= 1 ? null : count - 1) == null ? 0 : userConnectionCounts.get(key);
    }

    public int getUserConnectionCount(String userId) {
        return userConnectionCounts.getOrDefault(normalizeUser(userId), 0);
    }

    public CompletableFuture<AgentRuntime> getOrCreateAgent(String userId, String agentType,
            Map<String, Object> keyValues, Function<AgentInfo, CompletableFuture<AgentInfo>> creator,
            Double timeoutSeconds, Map<String, Object> metadata, boolean acquire) {
        List<String> key = AgentRuntime.buildKey(keyFields, userId, agentType, keyValues);
        String description = AgentRuntime.formatKey(key, keyFields);
        AgentRuntime runtime;
        boolean owner = false;
        synchronized (lock) {
            runtime = runtimes.get(key);
            if (runtime != null && runtime.isReady()) {
                if (acquire) runtime.acquire(); else runtime.touch();
                return CompletableFuture.completedFuture(runtime.snapshot());
            }
            if (runtime == null) {
                Map<String, String> identity = identity(key);
                AgentInfo info = new AgentInfo(identity.get("user_id"), identity.get("agent_type"));
                info.setMetadata(metadata);
                runtime = new AgentRuntime(info, key, clock);
                runtimes.put(key, runtime);
                owner = true;
            } else if (runtime.isFailed()) {
                return CompletableFuture.failedFuture(new AgentCreateFailedException(failedMessage(runtime, description)));
            }
        }
        if (owner) return runCreator(key, runtime, creator, acquire);
        double timeout = timeoutSeconds == null ? creatingTimeoutSeconds : Math.max(0.1, timeoutSeconds);
        AgentRuntime waiting = runtime;
        return waiting.settled().orTimeout((long) Math.ceil(timeout * 1000), TimeUnit.MILLISECONDS)
                .handle((ignored, error) -> {
                    if (error != null) throw new AgentCreatingTimeoutException(
                            "AGENT_CREATING_TIMEOUT: " + description, error);
                    if (waiting.isDeleted()) throw new AgentDeletedException("AGENT_DELETED: " + description);
                    if (waiting.isFailed()) throw new AgentCreateFailedException(failedMessage(waiting, description));
                    synchronized (lock) {
                        if (acquire) waiting.acquire(); else waiting.touch();
                        return waiting.snapshot();
                    }
                });
    }

    private CompletableFuture<AgentRuntime> runCreator(List<String> key, AgentRuntime runtime,
            Function<AgentInfo, CompletableFuture<AgentInfo>> creator, boolean acquire) {
        AgentInfo base = runtime.getInfo();
        CompletableFuture<AgentInfo> creation;
        try {
            creation = creator == null ? CompletableFuture.completedFuture(base) : creator.apply(base.copy());
        } catch (RuntimeException error) {
            creation = CompletableFuture.failedFuture(error);
        }
        return creation.handle((created, error) -> {
            synchronized (lock) {
                if (runtimes.get(key) != runtime) {
                    throw new AgentDeletedException("AGENT_DELETED: " + AgentRuntime.formatKey(key, keyFields));
                }
                if (error != null) {
                    runtime.markFailed(unwrap(error));
                    throw new AgentCreateFailedException(failedMessage(runtime,
                            AgentRuntime.formatKey(key, keyFields)));
                }
                runtime.markReady(created, base);
                if (acquire) runtime.acquire();
                return runtime.snapshot();
            }
        });
    }

    public Optional<AgentRuntime> getAgent(String userId, String agentType, Map<String, Object> keyValues,
            boolean acquire) {
        List<String> key = AgentRuntime.buildKey(keyFields, userId, agentType, keyValues);
        synchronized (lock) {
            AgentRuntime runtime = runtimes.get(key);
            if (runtime == null) return Optional.empty();
            if (acquire && runtime.isReady()) runtime.acquire();
            return Optional.of(runtime.snapshot());
        }
    }

    public void deleteAgent(String userId, String agentType, Map<String, Object> keyValues) {
        List<String> key = AgentRuntime.buildKey(keyFields, userId, agentType, keyValues);
        AgentRuntime removed;
        synchronized (lock) { removed = runtimes.remove(key); }
        if (removed != null) removed.markDeleted();
    }

    public void release(List<String> key) {
        synchronized (lock) {
            AgentRuntime runtime = runtimes.get(key);
            if (runtime != null) runtime.release();
        }
    }

    public Optional<AgentRuntime> popIfIdle(List<String> key, double idleTimeoutSeconds) {
        if (idleTimeoutSeconds <= 0) return Optional.empty();
        synchronized (lock) {
            AgentRuntime runtime = runtimes.get(key);
            if (runtime == null || !runtime.isReady() || runtime.getTaskCount() > 0
                    || clock.millis() / 1000.0 - runtime.getLastActiveAt() < idleTimeoutSeconds) {
                return Optional.empty();
            }
            runtimes.remove(key);
            runtime.markDeleted();
            return Optional.of(runtime.snapshot());
        }
    }

    public List<List<String>> listKeys() {
        synchronized (lock) { return List.copyOf(runtimes.keySet()); }
    }

    public List<AgentRuntime> listUserAgents(String userId) {
        String normalized = normalizeUser(userId);
        synchronized (lock) {
            return runtimes.values().stream()
                    .filter(runtime -> normalized.equals(runtime.getInfo().getUserId()))
                    .map(AgentRuntime::snapshot).toList();
        }
    }

    /** Remove idle runtimes for a disconnected user without racing active tasks. */
    public List<AgentRuntime> popUserAgentsIfUnused(String userId) {
        String normalized = normalizeUser(userId);
        List<AgentRuntime> removed = new ArrayList<>();
        synchronized (lock) {
            if (getUserConnectionCount(normalized) > 0) return List.of();
            for (var entry : new ArrayList<>(runtimes.entrySet())) {
                AgentRuntime runtime = entry.getValue();
                if (normalized.equals(runtime.getInfo().getUserId()) && runtime.getTaskCount() == 0
                        && runtimes.remove(entry.getKey(), runtime)) {
                    runtime.markDeleted();
                    removed.add(runtime.snapshot());
                }
            }
        }
        return List.copyOf(removed);
    }

    private Map<String, String> identity(List<String> key) {
        int userIndex = keyFields.indexOf("user_id");
        int typeIndex = keyFields.indexOf("agent_type");
        return Map.of("user_id", key.get(userIndex), "agent_type", key.get(typeIndex));
    }
    private static String normalizeUser(String userId) { return userId == null ? "" : userId.strip(); }
    private static String failedMessage(AgentRuntime runtime, String key) {
        String detail = runtime.getInfo().getError();
        return "AGENT_CREATE_FAILED: " + key + ": " + (detail == null || detail.isBlank() ? "unknown error" : detail);
    }
    private static Throwable unwrap(Throwable error) { return error.getCause() == null ? error : error.getCause(); }
}
