/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.intent.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.intent.model.A2ADelegateArguments;
import com.openjiuwen.agents.intent.model.InitializedIntents;
import com.openjiuwen.agents.intent.model.IntentCatalogInput;
import com.openjiuwen.agents.intent.model.IntentDecision;
import com.openjiuwen.agents.intent.model.IntentDecisionStatus;
import com.openjiuwen.agents.intent.model.IntentDefinition;
import com.openjiuwen.agents.intent.model.IntentSuiteConfig;
import com.openjiuwen.agents.intent.model.ReturnAction;
import com.openjiuwen.agents.intent.result.A2ADelegateIntentResultFunction;
import com.openjiuwen.agents.intent.spi.IntentMatcher;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Tests matcher candidate validation and zero, single and multiple match results.
 *
 * @since 0.1.0
 */
@Tag("smoke")
class IntentCandidateContractTest {
    private final IntentDefinition debit = remote("debit", "debit-agent");
    private final IntentDefinition credit = remote("credit", "credit-agent");

    @Test
    void preservesCandidateIdentityAndOrderWithoutGeneratingAnyAction() {
        IntentSuite suite = suite(context -> List.of(credit, debit));
        IntentDecision decision = suite.resolve(Map.of("semantic", "replace card"), Map.of());
        assertThat(decision.status()).isEqualTo(IntentDecisionStatus.AMBIGUOUS);
        assertThat(decision.candidates()).containsExactly(credit, debit);
        assertThat(decision.action()).isNull();
        assertThatThrownBy(() -> decision.candidates().clear()).isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void rejectsInvalidCandidateListsWithoutFallback() {
        List<List<IntentDefinition>> invalid = Arrays.asList(null, Arrays.asList(debit, null), List.of(debit, debit),
                List.of(remote("outside", "remote")), List.of(remote("debit", "hijacked")),
                List.of(debit, credit, debit, credit, debit, credit));
        for (List<IntentDefinition> candidates : invalid) {
            IntentDecision decision = suite(context -> candidates).resolve(Map.of("semantic", "replace"), Map.of());
            assertThat(decision.status()).isEqualTo(IntentDecisionStatus.FAILED);
            assertThat(decision.action()).isNull();
        }
    }

    @Test
    void rejectsCustomFunctionBatchButAllowsSingleCandidate() {
        IntentDefinition custom = new IntentDefinition("credit", "credit", context -> new ReturnAction("custom"),
                new A2ADelegateArguments("credit-agent"));
        IntentSuite suite = withCatalog(List.of(debit, custom),
                context -> context.catalogSnapshot().initializedIntents().matchableIntents());
        assertThat(suite.resolve(Map.of("semantic", "replace"), Map.of()).status())
                .isEqualTo(IntentDecisionStatus.FAILED);
        IntentSuite single = withCatalog(List.of(custom), context -> List.of(custom));
        assertThat(single.resolve(Map.of("semantic", "replace"), Map.of()).action())
                .isEqualTo(new ReturnAction("custom"));
    }

    @Test
    void validatesCandidateLimitAndChoiceOwner() {
        assertThat(IntentSuiteConfig.defaults().maxCandidates()).isEqualTo(5);
        assertThat(IntentSuiteConfig.defaults().disambiguationStrategy())
                .isEqualTo(IntentSuiteConfig.DisambiguationStrategy.MODEL);
        assertThat(IntentSuiteConfig.defaults().ambiguityMargin()).isEqualTo(0.05D);
        for (double margin : new double[]{-0.1D, 1.1D, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThatThrownBy(() -> IntentSuiteConfig.builder().ambiguityMargin(margin).build())
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> IntentSuiteConfig.builder().maxCandidates(1).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> IntentSuiteConfig.builder().disambiguationStrategy(null).build())
                .isInstanceOf(NullPointerException.class);
    }

    private IntentSuite suite(IntentMatcher matcher) {
        return withCatalog(List.of(debit, credit), matcher);
    }

    private static IntentSuite withCatalog(List<IntentDefinition> definitions, IntentMatcher matcher) {
        AtomicReference<List<IntentDefinition>> catalog = new AtomicReference<>(List.of());
        IntentSuite suite = IntentSuite.builder(IntentSuiteConfig.defaults())
                .initializer((config, input) -> new InitializedIntents(catalog.get(), null)).matcher(matcher).build();
        catalog.set(definitions);
        suite.replaceCatalog(IntentCatalogInput.empty());
        return suite;
    }

    private static IntentDefinition remote(String id, String target) {
        return new IntentDefinition(id, id, new A2ADelegateIntentResultFunction(), new A2ADelegateArguments(target));
    }
}
