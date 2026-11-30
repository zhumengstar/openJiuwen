/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.auto_harness.issue_fix;

import com.openjiuwen.swarm.common.Json;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Persistent state for GitCode issue auto-harness runs.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.issue_state_store}.
 *
 * <p>Stores issue processing state to avoid duplicate auto-harness runs.
 * Storage: {@code <data_dir>/issue/gitcode-issues-status.json}
 */
public final class IssueStateStore {

    private static final Logger LOG = LoggerFactory.getLogger(IssueStateStore.class);

    private final Path path;
    private Map<String, Object> cache;
    private final ReentrantLock saveLock = new ReentrantLock();

    public IssueStateStore(Path dataDir) {
        this.path = dataDir.resolve("issue").resolve("gitcode-issues-status.json");
        this.cache = null;
    }

    // ── Load / save ──────────────────────────────────────────────

    @SuppressWarnings("unchecked")
    private Map<String, Object> load() {
        if (cache != null) {
            return cache;
        }
        if (!Files.isRegularFile(path)) {
            cache = new LinkedHashMap<>();
            cache.put("issues", new LinkedHashMap<>());
            cache.put("last_updated", null);
            return cache;
        }
        Map<String, Object> loaded;
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            loaded = Json.parseMap(text);
            if (loaded == null) {
                loaded = new LinkedHashMap<>();
                loaded.put("issues", new LinkedHashMap<>());
                loaded.put("last_updated", null);
            }
        } catch (Exception e) {
            loaded = new LinkedHashMap<>();
            loaded.put("issues", new LinkedHashMap<>());
            loaded.put("last_updated", null);
        }
        if (!(loaded.get("issues") instanceof Map<?, ?>)) {
            loaded.put("issues", new LinkedHashMap<>());
        }
        cache = loaded;
        return loaded;
    }

    private void save(Map<String, Object> data) {
        data.put("last_updated", Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        cache = data;
        String payload = Json.stringifyPretty(data);
        saveLock.lock();
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, payload, StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.warn("[IssueStateStore] Failed to save: {}", e.getMessage());
        } finally {
            saveLock.unlock();
        }
    }

    // ── Public API ──────────────────────────────────────────────

    public static String issueKey(String owner, String repo, int number) {
        return owner + "/" + repo + "#" + number;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> get(String owner, String repo, int number) {
        Object issuesObj = load().get("issues");
        if (issuesObj instanceof Map<?, ?> issues) {
            return (Map<String, Object>) (Map<?, ?>) issues.get(issueKey(owner, repo, number));
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> list() {
        Object issuesObj = load().get("issues");
        if (issuesObj instanceof Map<?, ?> issues) {
            return new ArrayList<>((List<Map<String, Object>>) (List<?>) List.copyOf(issues.values()));
        }
        return new ArrayList<>();
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> update(String owner, String repo, int number, Map<String, Object> updates) {
        Map<String, Object> data = load();
        Object issuesObj = data.computeIfAbsent("issues", k -> new LinkedHashMap<>());
        Map<String, Object> issues = (Map<String, Object>) (Map<?, ?>) issuesObj;
        String key = issueKey(owner, repo, number);
        Object existing = issues.get(key);
        Map<String, Object> record = existing instanceof Map<?, ?> e
                ? new LinkedHashMap<>((Map<String, Object>) (Map<?, ?>) e)
                : new LinkedHashMap<>();
        record.putAll(updates);
        record.put("key", key);
        record.put("owner", owner);
        record.put("repo", repo);
        record.put("number", number);
        record.put("updated_at", Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        issues.put(key, record);
        save(data);
        return record;
    }

    @SuppressWarnings("unchecked")
    public boolean delete(String owner, String repo, int number) {
        Map<String, Object> data = load();
        Object issuesObj = data.computeIfAbsent("issues", k -> new LinkedHashMap<>());
        Map<String, Object> issues = (Map<String, Object>) (Map<?, ?>) issuesObj;
        String key = issueKey(owner, repo, number);
        if (!issues.containsKey(key)) {
            return false;
        }
        issues.remove(key);
        save(data);
        return true;
    }
}
