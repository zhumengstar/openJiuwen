/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.config.StudioDslRedisAccess;
import com.openjiuwen.studio.dsl.config.StudioFakeRedisClient;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * M24: {@code OpenjiuwenInside} registration, OBS {@code model_config}/{@code reranker_config}
 * JSON decoding and OpenJiuwen retrieval semantics
 * (Python {@code kb_adapter/factory.py}, {@code common/kb_config_providers.py:291-319},
 * {@code kb_adapter/openjiuwen_adapter.py:36-85}).
 *
 * <p>Host contract pinned here: the adapter normalizes the retrieval request before handing it to
 * the host {@link OpenJiuwenKBAdapter.SearchDelegate} — {@code topK} (default 5),
 * {@code scoreThreshold} (default 0.0) and {@code indexType} (searchMode mapping) are always
 * present, and the returned hits are threshold-filtered, score-sorted and truncated to topK.
 *
 * @since 2026-09-29
 */
class OpenJiuwenKBAdapterParityTest {
    private static final String MODEL_CONFIG_JSON = "{\"model_service_id\":\"ms-1\",\"workspace_id\":\"w-1\"}";

    private static final String RERANKER_CONFIG_JSON = "{\"model_service_id\":\"rr-1\"}";

    private static final String CONNECTION_JSON =
            "{\"connectionId\":\"conn-oj\",\"connectorId\":\"OpenjiuwenInside\","
                    + "\"knowledgeSource\":\"OpenJiuwen\",\"params\":["
                    + "{\"code\":\"model_config\",\"value\":\"{\\\"model_service_id\\\":\\\"ms-1\\\"}\"},"
                    + "{\"code\":\"reranker_config\",\"value\":\"{\\\"model_service_id\\\":\\\"rr-1\\\"}\"}]}";

    @BeforeEach
    void setUp() {
        StudioDslRedisAccess.install(new StudioFakeRedisClient());
        KnowledgeRetrievalCacheStore.clearMemory();
        KnowledgeBaseConfigProviders.resetToDefaults();
        OpenJiuwenKBAdapter.setSearchDelegate(null);
    }

    @AfterEach
    void tearDown() {
        OpenJiuwenKBAdapter.setSearchDelegate(null);
        KnowledgeRetrievalCacheStore.clearMemory();
        StudioDslRedisAccess.uninstall();
        KnowledgeBaseConfigProviders.resetToDefaults();
    }

    @Test
    void factory_createsOpenJiuwenInsideAdapter() {
        assertThat(KBAdapterFactory.supportedTypes()).contains("OpenjiuwenInside");
        assertThat(KBAdapterFactory.create("OpenjiuwenInside")).isInstanceOf(OpenJiuwenKBAdapter.class);
        assertThat(KBAdapterFactory.create("openjiuweninside")).isInstanceOf(OpenJiuwenKBAdapter.class);
    }

    @Test
    void parseConnection_decodesModelAndRerankerConfigJsonStrings() {
        Map<String, Object> connection = ObsKnowledgeBaseConfigProvider.parseConnection(Map.of(
                "connectionId", "conn-oj",
                "connectorId", "OpenjiuwenInside",
                "params", List.of(
                        Map.of("code", "endpoint", "value", "http://x"),
                        Map.of("code", "model_config", "value", MODEL_CONFIG_JSON),
                        Map.of("code", "reranker_config", "value", RERANKER_CONFIG_JSON))));

        assertThat(connection.get("model_config")).isInstanceOf(Map.class);
        assertThat(KbHttp.mapOf(connection.get("model_config")))
                .containsEntry("model_service_id", "ms-1")
                .containsEntry("workspace_id", "w-1");
        assertThat(KbHttp.mapOf(connection.get("reranker_config"))).containsEntry("model_service_id", "rr-1");
        // extra_params keeps the raw params dict, JSON strings included (Python params_dict untouched)
        assertThat(KbHttp.mapOf(connection.get("extra_params"))).containsEntry("model_config", MODEL_CONFIG_JSON);
    }

    @Test
    void parseConnection_toleratesMissingAndNonJsonConfigs() {
        Map<String, Object> connection = ObsKnowledgeBaseConfigProvider.parseConnection(Map.of(
                "connectionId", "conn-bad",
                "params", List.of(Map.of("code", "model_config", "value", "not-json"))));

        assertThat(connection.get("model_config")).isInstanceOf(Map.class);
        assertThat(KbHttp.mapOf(connection.get("model_config"))).isEmpty();
        assertThat(connection.get("reranker_config")).isInstanceOf(Map.class);
        assertThat(KbHttp.mapOf(connection.get("reranker_config"))).isEmpty();
    }

    @Test
    void obsConnection_modelAndRerankerConfigReachSearchDelegate() {
        InMemoryKnowledgeStorageProvider storage = new InMemoryKnowledgeStorageProvider();
        storage.put("kb-connection/ir/connection/conn-oj.json", CONNECTION_JSON);
        storage.put(
                "kb-connection/ir/knowledge-base/kb-1.json",
                "{\"knowledgeBaseId\":\"kb-1\",\"externalId\":\"ext-1\",\"status\":\"OPEN\",\"type\":\"INTERNAL\"}");
        KnowledgeBaseConfigProviders.setStorageProvider(storage);
        AtomicReference<Map<String, Object>> seenConnection = new AtomicReference<>();
        OpenJiuwenKBAdapter.setSearchDelegate((query, connectionConfig, knowledgeBases, retrievalParams) -> {
            seenConnection.set(connectionConfig);
            return List.of(new KBSearchResult().setText("hit").setScore(0.9).setSource("ext-1"));
        });

        Map<String, Object> out = new KnowledgeRetrievalEngine(
                        "k1",
                        Map.of(
                                "connectionId",
                                "conn-oj",
                                "knowledgeBaseIds",
                                List.of("kb-1"),
                                "retrievalConfig",
                                Map.of("topK", 3)))
                .invoke(Map.of("userFields", Map.of("query", "hello")), null);

        assertThat(KbHttp.mapOf(seenConnection.get().get("model_config"))).containsEntry("model_service_id", "ms-1");
        assertThat(KbHttp.mapOf(seenConnection.get().get("reranker_config")))
                .containsEntry("model_service_id", "rr-1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> list = (List<Map<String, Object>>) out.get("output_list");
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("text")).isEqualTo("hit");
    }

    @Test
    void topK_defaultsTo5WhenUnconfigured() {
        AtomicReference<Map<String, Object>> seenParams = new AtomicReference<>();
        OpenJiuwenKBAdapter.setSearchDelegate((query, connectionConfig, knowledgeBases, retrievalParams) -> {
            seenParams.set(retrievalParams);
            return List.of();
        });

        // Map.of() is immutable — the adapter must not mutate the caller's params map
        new OpenJiuwenKBAdapter().search("q", connectionWithModelConfig(), List.of(kb("ext-1")), Map.of());

        assertThat(seenParams.get()).containsEntry("topK", 5);
        assertThat(seenParams.get()).containsEntry("scoreThreshold", 0.0);
        assertThat(seenParams.get()).containsEntry("indexType", "vector");
    }

    @Test
    void searchMode_mapsToOracleIndexTypes() {
        assertThat(indexTypeFor(Map.of("searchMode", "doc"))).isEqualTo("vector");
        assertThat(indexTypeFor(Map.of("searchMode", "keyword"))).isEqualTo("bm25");
        assertThat(indexTypeFor(Map.of("searchMode", "mix"))).isEqualTo("hybrid");
        // unknown / faq searchMode falls back to the explicit indexType param
        assertThat(indexTypeFor(Map.of("searchMode", "faq"))).isEqualTo("vector");
        assertThat(indexTypeFor(Map.of("searchMode", "faq", "indexType", "bm25"))).isEqualTo("bm25");
        assertThat(indexTypeFor(Map.of("indexType", "hybrid"))).isEqualTo("hybrid");
        // unsupported indexType falls back to vector
        assertThat(indexTypeFor(Map.of("indexType", "bogus"))).isEqualTo("vector");
        // searchMode wins over indexType
        assertThat(indexTypeFor(Map.of("searchMode", "keyword", "indexType", "hybrid"))).isEqualTo("bm25");
    }

    @Test
    void scoreThreshold_filtersAndSortsAndTruncates() {
        OpenJiuwenKBAdapter.setSearchDelegate((query, connectionConfig, knowledgeBases, retrievalParams) -> List.of(
                new KBSearchResult().setText("low").setScore(0.2),
                new KBSearchResult().setText("high").setScore(0.9),
                new KBSearchResult().setText("mid").setScore(0.6),
                new KBSearchResult().setText("boundary").setScore(0.5)));

        // score >= threshold is kept (oracle: `if score < score_threshold: continue`)
        List<KBSearchResult> kept = new OpenJiuwenKBAdapter()
                .search(
                        "q",
                        connectionWithModelConfig(),
                        List.of(kb("ext-1")),
                        Map.of("scoreThreshold", 0.5, "topK", 10));
        assertThat(kept).extracting(KBSearchResult::text).containsExactly("high", "mid", "boundary");

        // truncated to topK after sorting by score desc
        List<KBSearchResult> top2 = new OpenJiuwenKBAdapter()
                .search(
                        "q",
                        connectionWithModelConfig(),
                        List.of(kb("ext-1")),
                        Map.of("scoreThreshold", 0.5, "topK", 2));
        assertThat(top2).extracting(KBSearchResult::text).containsExactly("high", "mid");
    }

    @Test
    void modelConfigWithoutModelServiceIdIsRejected() {
        OpenJiuwenKBAdapter.setSearchDelegate(
                (query, connectionConfig, knowledgeBases, retrievalParams) -> List.of(new KBSearchResult()));

        assertThatThrownBy(() -> new OpenJiuwenKBAdapter()
                .search("q", Map.of(), List.of(kb("ext-1")), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model_config with model_service_id is required");
        assertThatThrownBy(() -> new OpenJiuwenKBAdapter()
                .search("q", Map.of("model_config", Map.of("workspace_id", "w-1")), List.of(kb("ext-1")), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("model_config with model_service_id is required");
    }

    @Test
    void knowledgeBasesWithoutIdAreSkipped() {
        AtomicReference<List<Map<String, Object>>> seenKbs = new AtomicReference<>();
        OpenJiuwenKBAdapter.setSearchDelegate((query, connectionConfig, knowledgeBases, retrievalParams) -> {
            seenKbs.set(knowledgeBases);
            return List.of();
        });

        new OpenJiuwenKBAdapter()
                .search(
                        "q",
                        connectionWithModelConfig(),
                        List.of(kb("ext-1"), Map.of("knowledge_base_name", "no-id")),
                        Map.of());

        assertThat(seenKbs.get()).hasSize(1);
        assertThat(seenKbs.get().get(0)).containsEntry("external_id", "ext-1");
    }

    private static String indexTypeFor(Map<String, Object> retrievalParams) {
        AtomicReference<Map<String, Object>> seenParams = new AtomicReference<>();
        OpenJiuwenKBAdapter.setSearchDelegate((query, connectionConfig, knowledgeBases, params) -> {
            seenParams.set(params);
            return List.of();
        });
        new OpenJiuwenKBAdapter()
                .search("q", connectionWithModelConfig(), List.of(kb("ext-1")), retrievalParams);
        return KbHttp.str(seenParams.get().get("indexType"));
    }

    private static Map<String, Object> connectionWithModelConfig() {
        return Map.of(
                "model_config", Map.of("model_service_id", "ms-1"),
                "reranker_config", Map.of("model_service_id", "rr-1"));
    }

    private static Map<String, Object> kb(String externalId) {
        return Map.of("external_id", externalId, "knowledge_base_id", "kb-1");
    }
}
