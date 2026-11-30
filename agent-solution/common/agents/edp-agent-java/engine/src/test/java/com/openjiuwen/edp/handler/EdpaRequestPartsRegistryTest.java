/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.edp.handler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for {@link EdpaRequestPartsRegistry}: request-level bypass registry
 * that holds non-text request parts keyed by conversationId, allowing
 * VersatileDelegateRail / SubagentDelegateRail to resolve attachmentRef
 * when run_context is unavailable in callback extra (DeepAgent task-loop path).
 */
class EdpaRequestPartsRegistryTest {
    @AfterEach
    void tearDown() {
        EdpaRequestPartsRegistry.clear();
    }

    // --- core contract ---

    @Test
    void registerAndResolve() {
        List<Map<String, Object>> parts = List.of(
                Map.of("kind", "raw", "bytesBase64", "AQID", "filename", "a.txt", "mediaType", "text/plain"));
        EdpaRequestPartsRegistry.register("conv-1", parts);

        List<Map<String, Object>> resolved = EdpaRequestPartsRegistry.resolve("conv-1");
        assertEquals(1, resolved.size());
        assertEquals("raw", resolved.get(0).get("kind"));
        assertEquals("a.txt", resolved.get(0).get("filename"));
    }

    @Test
    void resolveUnknownConversationReturnsEmpty() {
        assertTrue(EdpaRequestPartsRegistry.resolve("nonexistent").isEmpty());
    }

    @Test
    void unregisterRemovesEntry() {
        EdpaRequestPartsRegistry.register("conv-1", List.of(Map.of("kind", "raw")));
        assertFalse(EdpaRequestPartsRegistry.resolve("conv-1").isEmpty());

        EdpaRequestPartsRegistry.unregister("conv-1");
        assertTrue(EdpaRequestPartsRegistry.resolve("conv-1").isEmpty());
    }

    // --- stale data prevention: unconditional register ---

    @Test
    void registerEmptyListOverwritesPreviousParts() {
        // first request with attachment
        EdpaRequestPartsRegistry.register("conv-1",
                List.of(Map.of("kind", "raw", "bytesBase64", "AQID")));
        assertEquals(1, EdpaRequestPartsRegistry.resolve("conv-1").size());

        // second request on same conversation without attachment → must not see stale data
        EdpaRequestPartsRegistry.register("conv-1", List.of());
        assertTrue(EdpaRequestPartsRegistry.resolve("conv-1").isEmpty());
    }

    // --- thread safety ---

    @Test
    void concurrentRegisterAndResolve() throws Exception {
        int threads = 8;
        int iterations = 200;
        ExecutorService pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger errors = new AtomicInteger();

        for (int t = 0; t < threads; t++) {
            String convId = "conv-" + t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < iterations; i++) {
                        List<Map<String, Object>> parts = List.of(
                                Map.of("kind", "raw", "iteration", i));
                        EdpaRequestPartsRegistry.register(convId, parts);
                        List<Map<String, Object>> resolved = EdpaRequestPartsRegistry.resolve(convId);
                        if (resolved.isEmpty()) {
                            // possible race with unregister from another test thread — but we don't
                            // unregister here, so this should not happen
                            errors.incrementAndGet();
                        }
                    }
                } catch (InterruptedException e) {
                    errors.incrementAndGet();
                }
            });
        }

        start.countDown();
        pool.shutdown();
        assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(0, errors.get(), "no errors under concurrent load");
    }

    // --- lifecycle: overwrite-on-next-fresh-request semantics ---

    @Test
    void registerFromInputsRegistersPartsForFreshRequest() {
        Map<String, Object> inputs = Map.of(
                "query", "please review the attachment",
                "conversation_id", "conv-1",
                "run_context", Map.of("request_parts", List.of(
                        Map.of("kind", "raw", "bytesBase64", "AQID", "filename", "a.txt"))));

        EdpaRequestPartsRegistry.registerFromInputs(inputs);

        List<Map<String, Object>> resolved = EdpaRequestPartsRegistry.resolve("conv-1");
        assertEquals(1, resolved.size());
        assertEquals("a.txt", resolved.get(0).get("filename"));
    }

    @Test
    void registerFromInputsRegistersPartsForFileOnlyRequest() {
        // file-only request: no query key at all, but run_context carries parts
        Map<String, Object> inputs = Map.of(
                "conversation_id", "conv-file-only",
                "run_context", Map.of("request_parts", List.of(
                        Map.of("kind", "raw", "bytesBase64", "AQID"))));

        EdpaRequestPartsRegistry.registerFromInputs(inputs);

        assertEquals(1, EdpaRequestPartsRegistry.resolve("conv-file-only").size());
    }

    @Test
    void registerFromInputsOverwritesStaleEntryWithoutAttachments() {
        // first request with attachment
        EdpaRequestPartsRegistry.registerFromInputs(Map.of(
                "query", "with attachment",
                "conversation_id", "conv-stale",
                "run_context", Map.of("request_parts", List.of(Map.of("kind", "raw")))));
        assertEquals(1, EdpaRequestPartsRegistry.resolve("conv-stale").size());

        // second fresh request on same conversation without attachments → overwrite with empty
        EdpaRequestPartsRegistry.registerFromInputs(Map.of(
                "query", "no attachment this time",
                "conversation_id", "conv-stale"));

        assertTrue(EdpaRequestPartsRegistry.resolve("conv-stale").isEmpty());
    }

    @Test
    void registerFromInputsSkipsInterruptResumeInput() {
        // original request registered its parts
        EdpaRequestPartsRegistry.registerFromInputs(Map.of(
                "query", "please review the attachment",
                "conversation_id", "conv-resume",
                "run_context", Map.of("request_parts", List.of(
                        Map.of("kind", "raw", "bytesBase64", "AQID")))));

        // interrupt-resume: query is InteractiveInput (not a String), no run_context —
        // must NOT clobber the original request's parts
        Map<String, Object> resumeInputs = Map.of(
                "query", Map.of("call_versatile", Map.of("result", "remote response")),
                "conversation_id", "conv-resume");
        EdpaRequestPartsRegistry.registerFromInputs(resumeInputs);

        List<Map<String, Object>> resolved = EdpaRequestPartsRegistry.resolve("conv-resume");
        assertEquals(1, resolved.size(), "resume must preserve the original request's parts");
        assertEquals("raw", resolved.get(0).get("kind"));
    }

    @Test
    void registerFromInputsNullSafe() {
        assertDoesNotThrow(() -> EdpaRequestPartsRegistry.registerFromInputs(null));
    }

    // --- defensive: null/blank conversationId ---

    @Test
    void registerWithNullConversationIdIsNoOp() {
        EdpaRequestPartsRegistry.register(null, List.of(Map.of("kind", "raw")));
        // no exception, no entry
    }

    @Test
    void registerWithBlankConversationIdIsNoOp() {
        EdpaRequestPartsRegistry.register("", List.of(Map.of("kind", "raw")));
        EdpaRequestPartsRegistry.register("  ", List.of(Map.of("kind", "raw")));
    }

    // --- Issue #414 fix: LRU bounded cache ---

    /**
     * Issue #414 fix: registering more than MAX_REGISTRY_SIZE (10000) distinct
     * conversation_ids caps the registry at MAX_REGISTRY_SIZE via LRU eviction.
     *
     * <p>Before the fix, the registry grew unboundedly. After the fix, the oldest
     * entries are evicted when the limit is exceeded.</p>
     */
    @Test
    void registryBoundedByLruEviction() {
        int overflow = 500;
        int total = 10000 + overflow;
        // 注册非空标记，使 resolve 结果可区分“条目存活”与“条目被淘汰”
        List<Map<String, Object>> marker = List.of(Map.of("kind", "raw"));

        for (int i = 0; i < total; i++) {
            EdpaRequestPartsRegistry.register("conv-lru-" + i, marker);
        }

        assertEquals(10000, EdpaRequestPartsRegistry.size(),
                "registry must be capped at MAX_REGISTRY_SIZE (10000)");

        // oldest entries (0 ~ overflow-1) should have been evicted
        List<Map<String, Object>> evictedFirst = EdpaRequestPartsRegistry.resolve("conv-lru-0");
        assertTrue(evictedFirst.isEmpty(), "first registered entry should have been evicted");
        List<Map<String, Object>> evictedTail = EdpaRequestPartsRegistry.resolve("conv-lru-" + (overflow - 1));
        assertTrue(evictedTail.isEmpty(), "entry " + (overflow - 1) + " should have been evicted");

        // newest entries should still be present
        List<Map<String, Object>> newest = EdpaRequestPartsRegistry.resolve("conv-lru-" + (total - 1));
        assertFalse(newest.isEmpty(), "last registered entry should still exist");
        List<Map<String, Object>> firstSurvivor = EdpaRequestPartsRegistry.resolve("conv-lru-" + overflow);
        assertFalse(firstSurvivor.isEmpty(), "first surviving entry should still exist");
    }

    /**
     * Issue #414 fix: resolve() updates LRU order — recently accessed entries
     * are not evicted even if they were registered early.
     */
    @Test
    void resolveUpdatesLruOrderPreventingEviction() {
        // 注册非空标记，使 resolve 结果可区分“条目存活”与“条目被淘汰”
        List<Map<String, Object>> marker = List.of(Map.of("kind", "raw"));

        // Register 100 entries
        for (int i = 0; i < 100; i++) {
            EdpaRequestPartsRegistry.register("conv-lru-order-" + i, marker);
        }
        assertEquals(100, EdpaRequestPartsRegistry.size());

        // Access entry 0 — moves it to most-recently-used position
        EdpaRequestPartsRegistry.resolve("conv-lru-order-0");

        // Now register 9900 more entries (total 10000), entry 0 was accessed recently
        for (int i = 100; i < 10000; i++) {
            EdpaRequestPartsRegistry.register("conv-lru-order-" + i, marker);
        }
        assertEquals(10000, EdpaRequestPartsRegistry.size());

        // Register one more to trigger eviction (total 10001)
        EdpaRequestPartsRegistry.register("conv-lru-order-overflow", marker);
        assertEquals(10000, EdpaRequestPartsRegistry.size());

        // entry 0 was resolved recently, so it should NOT have been evicted
        List<Map<String, Object>> recentAccessed = EdpaRequestPartsRegistry.resolve("conv-lru-order-0");
        assertFalse(recentAccessed.isEmpty(), "recently resolved entry should survive LRU eviction");

        // entry 1 was NOT accessed after registration, so it should have been evicted
        List<Map<String, Object>> neverAccessed = EdpaRequestPartsRegistry.resolve("conv-lru-order-1");
        assertTrue(neverAccessed.isEmpty(), "never-resolved entry should be evicted first");
    }

    /**
     * Issue #414 fix: unregister still works correctly with the bounded cache.
     */
    @Test
    void unregisterReducesRegistrySize() {
        for (int i = 0; i < 100; i++) {
            EdpaRequestPartsRegistry.register("conv-cleanup-" + i, List.of());
        }
        assertEquals(100, EdpaRequestPartsRegistry.size());

        for (int i = 0; i < 100; i++) {
            EdpaRequestPartsRegistry.unregister("conv-cleanup-" + i);
        }
        assertEquals(0, EdpaRequestPartsRegistry.size(),
                "after unregistering all entries, registry should be empty");
    }

    /**
     * Issue #414 fix: same conversation_id reuse does NOT grow the registry
     * (overwrite semantics), while distinct ids are bounded by LRU.
     */
    @Test
    void sameConversationIdReuseDoesNotGrowButDistinctIdsAreBounded() {
        // Same conversation_id repeated 1000 times → still 1 entry
        for (int i = 0; i < 1000; i++) {
            EdpaRequestPartsRegistry.register("conv-reuse", List.of());
        }
        assertEquals(1, EdpaRequestPartsRegistry.size());

        EdpaRequestPartsRegistry.clear();

        // 1000 distinct conversation_ids → 1000 entries (under the 10000 limit)
        for (int i = 0; i < 1000; i++) {
            EdpaRequestPartsRegistry.register("conv-distinct-" + i, List.of());
        }
        assertEquals(1000, EdpaRequestPartsRegistry.size());
    }
}
