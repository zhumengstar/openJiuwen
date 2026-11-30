/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.logging.Logger;

/**
 * OpenJiuwen local RAG adapter (Python {@code OpenJiuwenKBAdapter}).
 *
 * <p>Java local vector pipeline is host-provided via {@link #setSearchDelegate}; factory registration
 * ensures IR connector type {@code OpenJiuwen} / {@code OpenjiuwenInside} resolves.
 *
 * <p><b>Host delegate contract</b> — the adapter owns the oracle's retrieval semantics
 * ({@code openjiuwen_adapter.py:36-85}) and hands the host a normalized request:
 * <ul>
 *   <li>{@code connection_config.model_config} must carry {@code model_service_id}, otherwise
 *       {@link IllegalArgumentException} is raised before the host is called;</li>
 *   <li>{@code retrieval_params} always reaches the delegate with {@code topK} (default 5),
 *       {@code scoreThreshold} (default 0.0) and {@code indexType} ({@code searchMode}
 *       doc/keyword/mix → vector/bm25/hybrid, unknown mode falls back to {@code indexType},
 *       unsupported values fall back to {@code vector});</li>
 *   <li>knowledge bases without {@code external_id}/{@code knowledge_base_id}/{@code id} are
 *       dropped;</li>
 *   <li>hits returned by the delegate are filtered ({@code score >= scoreThreshold}), sorted by
 *       score descending and truncated to {@code topK}.</li>
 * </ul>
 * The delegate therefore only supplies embedding + vector search + rerank; all request shaping and
 * result post-processing stays adapter-side, as in the oracle.
 *
 * @since 2026-08-27
 */
public final class OpenJiuwenKBAdapter implements KBServiceAdapter {
    /** Oracle {@code KBSearchOptions.top_k} default. */
    private static final int DEFAULT_TOP_K = 5;

    private static final String DEFAULT_INDEX_TYPE = "vector";

    private static final String MODEL_CONFIG_REQUIRED =
            "connection_config.model_config with model_service_id is required";

    private static final Set<String> VALID_INDEX_TYPES = Set.of("vector", "bm25", "hybrid");

    private static final Map<String, String> SEARCH_MODE_TO_INDEX_TYPE =
            Map.of("doc", "vector", "keyword", "bm25", "mix", "hybrid");

    private static final Logger LOG = Logger.getLogger(OpenJiuwenKBAdapter.class.getName());

    private static volatile SearchDelegate delegate;

    /**
     * Host wiring for local OpenJiuwen KB search.
     *
     * @param d d
     * @since 0.1.0
     */
    public static void setSearchDelegate(SearchDelegate d) {
        delegate = d;
    }

    /**
     * search.
     *
     * @param query query
     * @param connectionConfig connectionConfig
     * @param knowledgeBases knowledgeBases
     * @param retrievalParams retrievalParams
     * @return result
     * @since 0.1.0
     */

    @Override
    public List<KBSearchResult> search(
            String query,
            Map<String, Object> connectionConfig,
            List<Map<String, Object>> knowledgeBases,
            Map<String, Object> retrievalParams) {
        SearchDelegate d = delegate;
        if (d == null) {
            throw new IllegalStateException(
                    "OpenJiuwen KB connector requires host SearchDelegate "
                            + "(OpenJiuwenKBAdapter.setSearchDelegate)");
        }
        Map<String, Object> connection = connectionConfig == null ? Map.of() : connectionConfig;
        requireModelConfig(connection);
        Map<String, Object> params =
                retrievalParams == null ? new LinkedHashMap<>() : new LinkedHashMap<>(retrievalParams);
        int topK = KbHttp.intOf(params.get("topK"), DEFAULT_TOP_K);
        double scoreThreshold = KbHttp.doubleOf(params.get("scoreThreshold"), 0.0);
        params.put("topK", topK);
        params.put("scoreThreshold", scoreThreshold);
        params.put("indexType", resolveIndexType(params));
        List<KBSearchResult> hits = d.search(query, connection, searchableKnowledgeBases(knowledgeBases), params);
        return postProcess(hits, topK, scoreThreshold);
    }

    private static void requireModelConfig(Map<String, Object> connection) {
        Object raw = connection.get("model_config");
        if (!(raw instanceof Map<?, ?> modelConfig)
                || KbHttp.str(modelConfig.get("model_service_id")).isBlank()) {
            throw new IllegalArgumentException(MODEL_CONFIG_REQUIRED);
        }
    }

    private static String resolveIndexType(Map<String, Object> params) {
        String indexType = SEARCH_MODE_TO_INDEX_TYPE.get(KbHttp.str(params.get("searchMode")));
        if (indexType == null) {
            indexType = KbHttp.str(params.getOrDefault("indexType", DEFAULT_INDEX_TYPE));
        }
        if (!VALID_INDEX_TYPES.contains(indexType)) {
            LOG.warning("Unsupported indexType '" + indexType + "', falling back to 'vector'");
            return DEFAULT_INDEX_TYPE;
        }
        return indexType;
    }

    private static List<Map<String, Object>> searchableKnowledgeBases(List<Map<String, Object>> knowledgeBases) {
        List<Map<String, Object>> searchable = new ArrayList<>();
        if (knowledgeBases == null) {
            return searchable;
        }
        for (Map<String, Object> kb : knowledgeBases) {
            if (kb == null) {
                continue;
            }
            if (resolveKbId(kb).isBlank()) {
                LOG.warning("Skipping KB with no id: " + kb);
                continue;
            }
            searchable.add(kb);
        }
        return searchable;
    }

    private static String resolveKbId(Map<String, Object> kb) {
        for (String key : List.of("external_id", "knowledge_base_id", "id")) {
            String value = KbHttp.str(kb.get(key));
            if (!value.isBlank()) {
                return value;
            }
        }
        return "";
    }

    private static List<KBSearchResult> postProcess(List<KBSearchResult> hits, int topK, double scoreThreshold) {
        if (hits == null) {
            return new ArrayList<>();
        }
        List<KBSearchResult> filtered = new ArrayList<>();
        for (KBSearchResult hit : hits) {
            if (hit != null && hit.score() >= scoreThreshold) {
                filtered.add(hit);
            }
        }
        filtered.sort(Comparator.comparingDouble(KBSearchResult::score).reversed());
        int limit = Math.min(Math.max(topK, 0), filtered.size());
        return new ArrayList<>(filtered.subList(0, limit));
    }

    /**
     * SearchDelegate.
     */
    @FunctionalInterface
    public interface SearchDelegate {
        /**
         * search.
         *
         * @param query query
         * @param connectionConfig connectionConfig
         * @param knowledgeBases knowledgeBases
         * @param retrievalParams retrievalParams
         * @return result
         * @since 0.1.0
         */
        List<KBSearchResult> search(
                String query,
                Map<String, Object> connectionConfig,
                List<Map<String, Object>> knowledgeBases,
                Map<String, Object> retrievalParams);
    }
}
