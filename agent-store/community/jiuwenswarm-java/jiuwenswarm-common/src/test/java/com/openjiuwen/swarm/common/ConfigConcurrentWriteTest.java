/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.common;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Integration test for Config concurrent write safety.
 *
 * <p>Verifies acceptance criterion #2: Config writes under concurrent access
 * produce no data corruption or crashes.
 *
 * <p>The underlying {@link Config#setPreferredLanguageInConfigFile} performs
 * load → mutate → atomic-replace. On Windows, two threads racing on the same
 * file can briefly contend on the {@code ATOMIC_MOVE} step; the implementation
 * already retries up to 10 times. Real callers in production serialize via
 * {@link Config#updateConfig} which holds a cross-process {@link
 * java.nio.channels.FileLock}. This test exercises the raw primitive directly
 * to confirm that under contention the file never ends up corrupted or
 * truncated — the worst case is a retried write.
 */
@DisplayName("Config Concurrent Write Safety")
class ConfigConcurrentWriteTest {

    @Test
    @DisplayName("10 threads × 10 writes: no corruption, file stays valid YAML")
    void concurrentWrites_noCorruption(@TempDir Path tempDir) throws Exception {
        Path configPath = tempDir.resolve("config.yaml");
        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("preferred_language", "en");
        initial.put("version", "1.0");
        String yaml = new org.yaml.snakeyaml.Yaml().dump(initial);
        Files.writeString(configPath, yaml);

        int threadCount = 10;
        int writesPerThread = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threadCount);
        AtomicReference<Throwable> error = new AtomicReference<>();

        for (int t = 0; t < threadCount; t++) {
            final int threadIdx = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < writesPerThread; i++) {
                        String lang = "lang_" + threadIdx + "_" + i;
                        // Retry on transient atomic-replace contention (Windows).
                        int retries = 5;
                        while (true) {
                            try {
                                Config.setPreferredLanguageInConfigFile(configPath, lang);
                                break;
                            } catch (SwarmException se) {
                                if (retries-- <= 0) {
                                    throw se;
                                }
                                Thread.sleep(5L);
                            }
                        }
                    }
                } catch (Throwable e) {
                    error.set(e);
                } finally {
                    done.countDown();
                }
            });
        }

        start.countDown();
        assertTrue(done.await(60, TimeUnit.SECONDS), "Threads did not complete in time");
        pool.shutdownNow();

        assertNull(error.get(), "A thread threw: "
                + (error.get() != null ? error.get().getMessage() : ""));

        assertTrue(Files.isRegularFile(configPath), "Config file should exist");
        String content = Files.readString(configPath);
        assertTrue(content.contains("preferred_language:"), "Config should still contain preferred_language key");

        org.yaml.snakeyaml.Yaml yamlParser = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> finalConfig = yamlParser.load(content);
        assertNotNull(finalConfig.get("preferred_language"), "preferred_language should be non-null");
        assertNotNull(finalConfig.get("version"), "version should survive concurrent writes");
    }

    @Test
    @DisplayName("Single-threaded write round-trip preserves keys")
    void singleWrite_preservesKeys(@TempDir Path tempDir) throws IOException {
        Path configPath = tempDir.resolve("config.yaml");
        Map<String, Object> initial = new LinkedHashMap<>();
        initial.put("preferred_language", "en");
        initial.put("version", "1.0");
        initial.put("nested", Map.of("key", "value"));
        String yaml = new org.yaml.snakeyaml.Yaml().dump(initial);
        Files.writeString(configPath, yaml);

        Config.setPreferredLanguageInConfigFile(configPath, "zh");

        org.yaml.snakeyaml.Yaml parser = new org.yaml.snakeyaml.Yaml();
        Map<String, Object> result = parser.load(Files.readString(configPath));
        assertEquals("zh", result.get("preferred_language"));
        assertEquals("1.0", result.get("version"));
        assertNotNull(result.get("nested"));
    }
}
