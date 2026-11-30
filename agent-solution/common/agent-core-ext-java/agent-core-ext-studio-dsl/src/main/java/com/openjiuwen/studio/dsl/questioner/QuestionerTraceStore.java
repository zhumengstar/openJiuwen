/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.questioner;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.service.spec.spi.RuntimeRedisClient;
import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Questioner node Redis / in-memory trace store
 * (Python {@code agent_runtime...questioner.QuestionerTraceStore}).
 *
 * <p>Base key: {@code agentBuilder:questioner:trace:{sessionId}:{componentId}}.
 * SPI has no {@code rpush}/{@code lrange}; each append writes an atomic per-entry STRING
 * {@code base:e:{ts}:{uuid}} via {@code setex}. Reads use {@code scanIter} + {@code mget}.
 * Same-JVM ops use fixed striped monitors (no per-key monitor map growth).
 *
 * @since 2026-08-26
 */
public final class QuestionerTraceStore {
    /**
     * KEY_PREFIX.
     *
     * @since 0.1.0
     */
    public static final String KEY_PREFIX = "agentBuilder:questioner:trace";
    private static final Logger LOG = Logger.getLogger(QuestionerTraceStore.class.getName());
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<Map<String, Object>>> LIST_TYPE = new TypeReference<>() {};
    private static final int DEFAULT_TTL_SECONDS = 86400;
    private static final int MEMORY_MAX_ENTRIES_PER_KEY = 512;
    private static final int MEMORY_MAX_KEYS = 1024;
    private static final String ENTRY_INFIX = ":e:";
    private static final int STRIPE_COUNT = 64;
    private static final List<Object> STRIPES;
    private static final ConcurrentHashMap<String, List<Map<String, Object>>> MEMORY = new ConcurrentHashMap<>();

    static {
        List<Object> stripes = new ArrayList<>(STRIPE_COUNT);
        for (int i = 0; i < STRIPE_COUNT; i++) {
            stripes.add(new Object());
        }
        STRIPES = Collections.unmodifiableList(stripes);
    }

    private QuestionerTraceStore() {
        throw new AssertionError("no QuestionerTraceStore instances");
    }

    /**
     * Clear in-memory traces (tests).
     *
     * @since 0.1.0
     */
    public static void clearMemory() {
        MEMORY.clear();
    }

    /**
     * buildKey.
     *
     * @param sessionId sessionId
     * @param componentId componentId
     * @return result
     * @since 0.1.0
     */
    public static String buildKey(String sessionId, String componentId) {
        return KEY_PREFIX + ":" + nullToEmpty(sessionId) + ":" + nullToEmpty(componentId);
    }

    /**
     * append.
     *
     * @param sessionId sessionId
     * @param componentId componentId
     * @param traceData traceData
     * @since 0.1.0
     */
    public static void append(String sessionId, String componentId, Map<String, Object> traceData) {
        if (traceData == null || traceData.isEmpty()) {
            return;
        }
        String baseKey = buildKey(sessionId, componentId);
        Map<String, Object> entry = new LinkedHashMap<>(traceData);
        synchronized (monitorFor(baseKey)) {
            RuntimeRedisClient redis = StudioDslRedisAccess.requireRedisClient();
            try {
                String json = MAPPER.writeValueAsString(entry);
                redis.setex(nextEntryKey(baseKey), DEFAULT_TTL_SECONDS, json);
                return;
            } catch (JsonProcessingException
                    | IllegalStateException
                    | IllegalArgumentException
                    | NullPointerException
                    | ClassCastException
                    | UnsupportedOperationException e) {
                LOG.log(Level.WARNING, "Failed to append questioner trace to Redis: " + e.getMessage(), e);
            }
            appendMemory(baseKey, entry);
        }
    }

    /**
     * getAll.
     *
     * @param sessionId sessionId
     * @param componentId componentId
     * @return result
     * @since 0.1.0
     */
    public static List<Map<String, Object>> getAll(String sessionId, String componentId) {
        String baseKey = buildKey(sessionId, componentId);
        synchronized (monitorFor(baseKey)) {
            RuntimeRedisClient redis = StudioDslRedisAccess.requireRedisClient();
            try {
                List<Map<String, Object>> fromRedis = loadAllEntries(redis, baseKey);
                List<Map<String, Object>> fromMem = copyMemory(baseKey);
                if (fromMem.isEmpty()) {
                    return fromRedis;
                }
                List<Map<String, Object>> merged = new ArrayList<>(fromRedis.size() + fromMem.size());
                merged.addAll(fromRedis);
                merged.addAll(fromMem);
                return merged;
            } catch (IllegalStateException
                    | IllegalArgumentException
                    | NullPointerException
                    | ClassCastException
                    | UnsupportedOperationException e) {
                LOG.log(Level.WARNING, "Failed to get questioner trace from Redis: " + e.getMessage(), e);
            }
            return copyMemory(baseKey);
        }
    }

    /**
     * delete.
     *
     * @param sessionId sessionId
     * @param componentId componentId
     * @since 0.1.0
     */
    public static void delete(String sessionId, String componentId) {
        String baseKey = buildKey(sessionId, componentId);
        synchronized (monitorFor(baseKey)) {
            RuntimeRedisClient redis = StudioDslRedisAccess.requireRedisClient();
            try {
                deleteRedisKeys(redis, baseKey);
            } catch (IllegalStateException
                    | IllegalArgumentException
                    | NullPointerException
                    | ClassCastException
                    | UnsupportedOperationException e) {
                LOG.log(Level.WARNING, "Failed to delete questioner trace from Redis: " + e.getMessage(), e);
            }
            MEMORY.remove(baseKey);
        }
    }

    /**
     * Recover stored traces onto session tracer (Python {@code recover_to_session}).
     *
     * @param sessionId sessionId
     * @param componentId componentId
     * @param session session
     * @since 0.1.0
     */
    public static void recoverToSession(String sessionId, String componentId, NodeSessionApi session) {
        if (session == null) {
            return;
        }
        for (Map<String, Object> item : getAll(sessionId, componentId)) {
            try {
                session.trace(item);
            } catch (IllegalStateException | ClassCastException | NullPointerException
                    | IllegalArgumentException | IndexOutOfBoundsException e) {
                LOG.log(Level.FINEST, "skipTrace: " + e.getMessage());
            }
        }
    }

    /**
     * Fixed striped monitor (no unbounded per-key map).
     *
     * @param key redis / memory base key
     * @return stripe monitor
     */
    private static Object monitorFor(String key) {
        int idx = Math.floorMod(key.hashCode(), STRIPE_COUNT);
        return STRIPES.get(idx);
    }

    /**
     * Next per-entry redis key under base (sortable by timestamp prefix).
     *
     * @param baseKey session/component base key
     * @return entry key
     */
    private static String nextEntryKey(String baseKey) {
        String ts = String.format(Locale.ROOT, "%019d", System.currentTimeMillis());
        return baseKey + ENTRY_INFIX + ts + ":" + UUID.randomUUID();
    }

    /**
     * Load per-entry keys plus optional legacy single-blob / LIST base key.
     *
     * @param redis redis client
     * @param baseKey base key
     * @return ordered entries
     */
    private static List<Map<String, Object>> loadAllEntries(RuntimeRedisClient redis, String baseKey) {
        List<Map<String, Object>> out = new ArrayList<>();
        out.addAll(loadLegacyBlob(redis, baseKey));
        out.addAll(loadEntryKeys(redis, baseKey));
        return out;
    }

    /**
     * Load atomic per-entry STRING keys via scanIter + mget.
     *
     * @param redis redis client
     * @param baseKey base key
     * @return ordered entries
     */
    private static List<Map<String, Object>> loadEntryKeys(RuntimeRedisClient redis, String baseKey) {
        List<String> keys = redis.scanIter(baseKey + ENTRY_INFIX + "*");
        if (keys == null || keys.isEmpty()) {
            return List.of();
        }
        List<String> sorted = new ArrayList<>(keys);
        Collections.sort(sorted);
        List<Object> values = redis.mget(sorted.toArray(new String[0]));
        List<Map<String, Object>> out = new ArrayList<>(sorted.size());
        if (values == null) {
            return out;
        }
        for (Object rawObj : values) {
            parseEntryValue(rawObj).ifPresent(out::add);
        }
        return out;
    }

    /**
     * Parse one entry STRING payload to a map.
     *
     * @param rawObj redis value
     * @return parsed map, or empty when missing/unparseable
     */
    private static Optional<Map<String, Object>> parseEntryValue(Object rawObj) {
        if (rawObj == null) {
            return Optional.empty();
        }
        String raw = String.valueOf(rawObj);
        if (raw.isBlank()) {
            return Optional.empty();
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(raw, MAP_TYPE);
            if (parsed == null) {
                return Optional.empty();
            }
            return Optional.of(new LinkedHashMap<>(parsed));
        } catch (JsonProcessingException e) {
            LOG.log(Level.FINEST, "skip bad questioner entry: " + e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Legacy single JSON-array / single-object STRING at base key; WRONGTYPE LIST → DEL.
     *
     * @param redis redis client
     * @param baseKey base key
     * @return legacy entries (may be empty)
     */
    private static List<Map<String, Object>> loadLegacyBlob(RuntimeRedisClient redis, String baseKey) {
        Object rawObj;
        try {
            rawObj = redis.get(baseKey);
        } catch (IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            if (isWrongType(e)) {
                LOG.log(Level.WARNING, "Legacy LIST questioner trace key; deleting: " + baseKey);
                safeDel(redis, baseKey);
                return List.of();
            }
            throw e;
        }
        if (rawObj == null) {
            return List.of();
        }
        String raw = String.valueOf(rawObj);
        if (raw.isBlank()) {
            return List.of();
        }
        return parseLegacyBlob(raw);
    }

    /**
     * Parse legacy base-key JSON array or single object.
     *
     * @param raw payload
     * @return entries
     */
    private static List<Map<String, Object>> parseLegacyBlob(String raw) {
        try {
            List<Map<String, Object>> parsed = MAPPER.readValue(raw, LIST_TYPE);
            if (parsed == null) {
                return List.of();
            }
            List<Map<String, Object>> copy = new ArrayList<>(parsed.size());
            for (Map<String, Object> m : parsed) {
                copy.add(new LinkedHashMap<>(m));
            }
            return copy;
        } catch (JsonProcessingException e) {
            return tryParseLegacySingleMap(raw);
        }
    }

    /**
     * Delete base key and all per-entry keys.
     *
     * @param redis redis client
     * @param baseKey base key
     */
    private static void deleteRedisKeys(RuntimeRedisClient redis, String baseKey) {
        List<String> entryKeys = redis.scanIter(baseKey + ENTRY_INFIX + "*");
        List<String> toDelete = new ArrayList<>();
        toDelete.add(baseKey);
        if (entryKeys != null) {
            toDelete.addAll(entryKeys);
        }
        redis.del(toDelete.toArray(new String[0]));
    }

    /**
     * Detect Redis WRONGTYPE from message / cause chain.
     *
     * @param error thrown from redis get
     * @return true when WRONGTYPE
     */
    private static boolean isWrongType(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.toUpperCase(Locale.ROOT).contains("WRONGTYPE")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Best-effort DEL; ignore soft client errors.
     *
     * @param redis redis client
     * @param key key to delete
     */
    private static void safeDel(RuntimeRedisClient redis, String key) {
        try {
            redis.del(key);
        } catch (IllegalStateException
                | IllegalArgumentException
                | NullPointerException
                | ClassCastException
                | UnsupportedOperationException e) {
            LOG.log(Level.FINEST, "del soft-fail: " + e.getMessage());
        }
    }

    /**
     * Legacy STRING payload that is a single JSON object.
     *
     * @param raw redis payload
     * @return single-entry list or empty
     */
    private static List<Map<String, Object>> tryParseLegacySingleMap(String raw) {
        try {
            Map<String, Object> single = MAPPER.readValue(raw, MAP_TYPE);
            if (single != null) {
                List<Map<String, Object>> one = new ArrayList<>();
                one.add(new LinkedHashMap<>(single));
                return one;
            }
        } catch (JsonProcessingException e) {
            LOG.log(Level.FINEST, "skip bad questioner trace payload: " + e.getMessage());
        }
        return List.of();
    }

    /**
     * Append to process memory fallback.
     *
     * @param key memory key
     * @param entry trace entry
     */
    private static void appendMemory(String key, Map<String, Object> entry) {
        MEMORY.compute(key, (k, list) -> {
            List<Map<String, Object>> target = list;
            if (target == null) {
                if (MEMORY.size() >= MEMORY_MAX_KEYS) {
                    MEMORY.clear();
                }
                target = new ArrayList<>();
            }
            target.add(entry);
            if (target.size() > MEMORY_MAX_ENTRIES_PER_KEY) {
                target.subList(0, target.size() - MEMORY_MAX_ENTRIES_PER_KEY).clear();
            }
            return target;
        });
    }

    /**
     * Copy memory list for key.
     *
     * @param key memory key
     * @return defensive copy
     */
    private static List<Map<String, Object>> copyMemory(String key) {
        List<Map<String, Object>> mem = MEMORY.get(key);
        if (mem == null) {
            return List.of();
        }
        List<Map<String, Object>> copy = new ArrayList<>();
        for (Map<String, Object> m : mem) {
            copy.add(new LinkedHashMap<>(m));
        }
        return copy;
    }

    /**
     * Null-safe string.
     *
     * @param s input
     * @return empty when null
     */
    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
