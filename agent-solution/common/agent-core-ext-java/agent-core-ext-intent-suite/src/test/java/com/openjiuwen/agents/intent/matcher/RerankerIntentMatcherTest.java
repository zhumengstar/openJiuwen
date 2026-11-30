/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.matcher;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.intent.api.IntentExecutionContext;
import com.openjiuwen.agents.intent.exception.IntentMatchException;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogSnapshot;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.NoIntentResultArguments;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.core.foundation.store.base_reranker.Document;
import com.openjiuwen.core.foundation.store.base_reranker.Reranker;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;

/** Tests reranker-backed intent selection. */
class RerankerIntentMatcherTest {
    @Test
    void appliesThresholdAndBreaksScoreTiesByIntentId() {
        IntentDefinition beta = intent("beta");
        IntentDefinition alpha = intent("alpha");
        IntentExecutionContext context = context(List.of(beta, alpha), 0.65D);
        Reranker reranker = stub(
                (query, candidates) -> Map.ofEntries(scored(candidates.get(0), 0.8D), scored(candidates.get(1), 0.8D)));

        assertThat(new RerankerIntentMatcher(reranker).match(context)).containsExactly(alpha, beta);

        Reranker belowThreshold = stub((query, candidates) -> Map.ofEntries(scored(candidates.get(0), 0.64D)));
        assertThat(new RerankerIntentMatcher(belowThreshold).match(context)).isEmpty();
    }

    @Test
    void rejectsEmptyUnknownAndNonFiniteRerankerResults() {
        IntentExecutionContext context = context(List.of(intent("known")), 0.65D);
        assertThatThrownBy(() -> new RerankerIntentMatcher(stub((query, candidates) -> Map.of())).match(context))
                .isInstanceOf(IntentMatchException.class);
        assertThatThrownBy(
                () -> new RerankerIntentMatcher(stub((query, candidates) -> Map.of("unknown", 0.9D))).match(context))
                .isInstanceOf(IntentMatchException.class);
        assertThatThrownBy(() -> new RerankerIntentMatcher(stub((query, candidates) -> Map.of("known", Double.NaN)))
                .match(context)).isInstanceOf(IntentMatchException.class);
    }

    @Test
    void doesNotCallRerankerForEmptyCatalog() {
        Reranker reranker = stub((query, candidates) -> {
            throw new AssertionError("reranker must not be called");
        });
        assertThat(new RerankerIntentMatcher(reranker).match(context(List.of(), 0.65D))).isEmpty();
    }

    @Test
    void separatesScoreBoundariesBeforeLimitingCandidates() {
        List<IntentDefinition> intents = List.of(intent("first"), intent("second"), intent("third"));
        IntentExecutionContext context = createContext(
                IntentSuiteConfig.builder().matchThreshold(0.5D).ambiguityMargin(0.125D).maxCandidates(2).build(),
                new IntentCatalogSnapshot(1, new InitializedIntents(intents, null)));
        double[][] scores = {{0.75D, 0.7D, 0.6D}, {0.75D, 0.5D, 0.4D}, {0.75D, 0.75D, 0.75D}, {0.49D, 0.4D, 0.3D},
                {0.5D, 0.49D, 0.4D}, {0.75D, 0.625D, 0.5D}};
        int[] expected = {2, 1, 2, 0, 1, 1};
        for (int index = 0; index < scores.length; index++) {
            double[] values = scores[index];
            Reranker reranker = stub((query, candidates) -> {
                assertThat(candidates).hasSize(3);
                return Map.ofEntries(scored(candidates.get(2), values[2]), scored(candidates.get(1), values[1]),
                        scored(candidates.get(0), values[0]));
            });
            assertThat(new RerankerIntentMatcher(reranker).match(context))
                    .containsExactlyElementsOf(intents.subList(0, expected[index]));
        }
        IntentExecutionContext zeroMargin = createContext(IntentSuiteConfig.builder().ambiguityMargin(0).build(),
                new IntentCatalogSnapshot(1, new InitializedIntents(intents, null)));
        assertThat(new RerankerIntentMatcher(stub(
                (query, candidates) -> Map.ofEntries(scored(candidates.get(0), 0.8D), scored(candidates.get(1), 0.8D))))
                .match(zeroMargin)).containsExactly(intents.get(0));
    }

    @Test
    void rejectsDuplicateCatalogIdsBeforeReranking() {
        Reranker reranker = stub((query, candidates) -> {
            throw new AssertionError("must not rerank duplicate IDs");
        });
        assertThatThrownBy(() -> new RerankerIntentMatcher(reranker)
                .match(context(List.of(intent("known"), intent("known")), 0.65D)))
                .isInstanceOf(IntentMatchException.class).hasMessageContaining("duplicate");
    }

    private static IntentExecutionContext context(List<IntentDefinition> intents, double threshold) {
        IntentSuiteConfig config = IntentSuiteConfig.builder().matchThreshold(threshold).build();
        return createContext(config, new IntentCatalogSnapshot(1L, new InitializedIntents(intents, null)));
    }

    private static IntentExecutionContext createContext(IntentSuiteConfig config, IntentCatalogSnapshot snapshot) {
        try {
            var method = IntentExecutionContext.class.getDeclaredMethod("create", IntentSuiteConfig.class,
                    IntentCatalogSnapshot.class, Map.class, Map.class);
            method.setAccessible(true);
            Object result = method.invoke(null, config, snapshot, Map.of("semantic", "query"), Map.of());
            if (result instanceof IntentExecutionContext context) {
                return context;
            }
            throw new AssertionError("create returned an unexpected type");
        } catch (ReflectiveOperationException exception) {
            throw new AssertionError(exception);
        }
    }

    private static IntentDefinition intent(String id) {
        return new IntentDefinition(id, id + " description", context -> new ReturnAction(id),
                NoIntentResultArguments.INSTANCE);
    }

    private static Map.Entry<String, Double> scored(Object candidate, double score) {
        return Map.entry((Document.class.cast(candidate)).getId(), score);
    }

    private static Reranker stub(BiFunction<String, List<Object>, Map<String, Double>> scores) {
        return new Reranker() {
            @Override
            public Map<String, Double> rerankSync(String query, List<Object> documents, Object instruct,
                    Map<String, Object> kwargs) {
                assertThat(kwargs).containsEntry("top_n", documents.size());
                return scores.apply(query, documents);
            }
            @Override
            public CompletableFuture<Map<String, Double>> rerank(String query, List<Object> documents, Object instruct,
                    Map<String, Object> kwargs) {
                return CompletableFuture.completedFuture(rerankSync(query, documents, instruct, kwargs));
            }
        };
    }

    @Test
    void prependsConfiguredInstructionToTheRerankerQueryOnly() {
        List<String> seenQueries = new ArrayList<>();
        Reranker recording = stub((query, candidates) -> {
            seenQueries.add(query);
            return Map.ofEntries(scored(candidates.get(0), 0.9D));
        });
        IntentExecutionContext context = context(List.of(intent("known")), 0.65D);

        assertThat(new RerankerIntentMatcher(recording, "instruction:").match(context)).hasSize(1);
        assertThat(new RerankerIntentMatcher(recording).match(context)).hasSize(1);
        assertThat(new RerankerIntentMatcher(recording, "  ").match(context)).hasSize(1);
        assertThat(seenQueries).containsExactly("instruction:query", "query", "query");
        assertThat(context.routingSemantic()).isEqualTo("query");
    }
}
