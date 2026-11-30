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

/**
 * Issue matrix storage for tracking analyzed GitCode issues.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.auto_harness.issue_fix.issue_matrix_store}.
 *
 * <p>Storage layout: {@code <data_dir>/issue/<owner>_<repo>_issue_matrix.json}
 */
public final class IssueMatrixStore {

    private static final Logger LOG = LoggerFactory.getLogger(IssueMatrixStore.class);

    private final Path matrixDir;

    public IssueMatrixStore(Path dataDir) {
        this.matrixDir = dataDir.resolve("issue");
        try {
            Files.createDirectories(matrixDir);
        } catch (IOException e) {
            LOG.warn("[IssueMatrixStore] Failed to create matrix dir: {}", e.getMessage());
        }
    }

    private Path matrixPath(String owner, String repo) {
        String safeOwner = owner.replace("/", "_").replace("\\", "_");
        String safeRepo = repo.replace("/", "_").replace("\\", "_");
        return matrixDir.resolve(safeOwner + "_" + safeRepo + "_issue_matrix.json");
    }

    /**
     * Load matrix for a repository, returns empty structure if not exists.
     */
    public Map<String, Object> load(String owner, String repo) {
        Path path = matrixPath(owner, repo);
        if (!Files.isRegularFile(path)) {
            return emptyMatrix(owner, repo);
        }
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            Map<String, Object> data = Json.parseMap(text);
            if (data == null) {
                return emptyMatrix(owner, repo);
            }
            return data;
        } catch (Exception e) {
            LOG.warn("[IssueMatrixStore] Failed to load matrix: {}", e.getMessage());
            return emptyMatrix(owner, repo);
        }
    }

    private static Map<String, Object> emptyMatrix(String owner, String repo) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("owner", owner);
        result.put("repo", repo);
        result.put("last_scan", null);
        result.put("total_open", 0);
        result.put("matrix", new ArrayList<>());
        return result;
    }

    /**
     * Save matrix for a repository.
     */
    @SuppressWarnings("unchecked")
    public void save(String owner, String repo, Map<String, Object> data) {
        Path path = matrixPath(owner, repo);
        data.put("owner", owner);
        data.put("repo", repo);
        data.put("last_scan", Instant.now().atOffset(ZoneOffset.UTC)
                .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME));
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, Json.stringifyPretty(data), StandardCharsets.UTF_8);
            List<Map<String, Object>> matrix = (List<Map<String, Object>>) (List<?>) data.getOrDefault("matrix", new ArrayList<>());
            LOG.info("[IssueMatrixStore] Saved matrix for {}/{}: {} issues",
                    owner, repo, matrix.size());
        } catch (IOException e) {
            LOG.warn("[IssueMatrixStore] Failed to save matrix: {}", e.getMessage());
        }
    }

    /**
     * Get a specific issue entry from the matrix.
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> getEntry(String owner, String repo, int number) {
        Map<String, Object> data = load(owner, repo);
        Object matrixObj = data.get("matrix");
        if (matrixObj instanceof List<?> l) {
            for (Object e : l) {
                if (e instanceof Map<?, ?> m) {
                    Object numObj = m.get("number");
                    if (numObj instanceof Number n && n.intValue() == number) {
                        return (Map<String, Object>) (Map<?, ?>) m;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Remove an issue entry from the matrix.
     */
    @SuppressWarnings("unchecked")
    public boolean removeEntry(String owner, String repo, int number) {
        Map<String, Object> data = load(owner, repo);
        List<Map<String, Object>> matrix;
        Object matrixObj = data.get("matrix");
        if (matrixObj instanceof List<?> l) {
            matrix = (List<Map<String, Object>>) (List<?>) l;
        } else {
            return false;
        }
        List<Map<String, Object>> newMatrix = new ArrayList<>();
        for (Map<String, Object> e : matrix) {
            Object numObj = e.get("number");
            int num = numObj instanceof Number n ? n.intValue() : -1;
            if (num != number) {
                newMatrix.add(e);
            }
        }
        if (newMatrix.size() == matrix.size()) {
            return false;
        }
        data.put("matrix", newMatrix);
        data.put("total_open", newMatrix.size());
        save(owner, repo, data);
        return true;
    }
}
