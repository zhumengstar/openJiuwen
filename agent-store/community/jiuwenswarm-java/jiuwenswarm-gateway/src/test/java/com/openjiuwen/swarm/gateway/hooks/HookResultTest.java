/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.gateway.hooks;

import com.openjiuwen.swarm.common.hooks.HookResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Compatibility tests for {@link HookResult}, mirroring Python's
 * {@code HookResult} dataclass in
 * {@code jiuwenswarm/server/hooks/executor.py}.
 */
class HookResultTest {

    @Nested
    @DisplayName("defaults")
    class Defaults {

        @Test
        void outcomeDefaultsToSuccess() {
            assertThat(new HookResult().getOutcome()).isEqualTo(HookResult.SUCCESS);
        }

        @Test
        void errorDefaultsToEmptyString() {
            assertThat(new HookResult().getError()).isEmpty();
        }

        @Test
        void additionalContextDefaultsToEmpty() {
            assertThat(new HookResult().getAdditionalContext()).isEmpty();
        }

        @Test
        void modifiedInputDefaultsToNull() {
            assertThat(new HookResult().getModifiedInput()).isNull();
        }

        @Test
        void decisionAndReasonDefaultToEmpty() {
            HookResult r = new HookResult();
            assertThat(r.getDecision()).isEmpty();
            assertThat(r.getReason()).isEmpty();
        }
    }

    @Nested
    @DisplayName("factories")
    class Factories {

        @Test
        void successFactoryReturnsEmptyContext() {
            HookResult r = HookResult.success();
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getAdditionalContext()).isEmpty();
        }

        @Test
        void successWithContextCarriesIt() {
            HookResult r = HookResult.success("hello");
            assertThat(r.getAdditionalContext()).isEqualTo("hello");
        }

        @Test
        void successWithNullContextTreatedAsEmpty() {
            assertThat(HookResult.success(null).getAdditionalContext()).isEmpty();
        }

        @Test
        void blockingFactorySetsOutcomeErrorAndShowToModel() {
            HookResult r = HookResult.blocking("denied");
            assertThat(r.isBlocking()).isTrue();
            assertThat(r.getOutcome()).isEqualTo(HookResult.BLOCKING);
            assertThat(r.getError()).isEqualTo("denied");
            assertThat(r.getReason()).isEqualTo("denied");
            assertThat(r.isShowToModel()).isTrue();
        }

        @Test
        void blockingFactoryCoercesNullToEmpty() {
            HookResult r = HookResult.blocking(null);
            assertThat(r.getError()).isEmpty();
            assertThat(r.getReason()).isEmpty();
        }

        @Test
        void nonBlockingErrorFactoryKeepsError() {
            HookResult r = HookResult.nonBlockingError("boom");
            assertThat(r.getOutcome()).isEqualTo(HookResult.NON_BLOCKING_ERROR);
            assertThat(r.getError()).isEqualTo("boom");
        }

        @Test
        void fromDecisionBlockMapsToBlockingOutcome() {
            HookResult r = HookResult.fromDecision(HookResult.DECISION_BLOCK, null, null);
            assertThat(r.isBlocking()).isTrue();
            assertThat(r.getDecision()).isEqualTo(HookResult.DECISION_BLOCK);
            assertThat(r.isShowToModel()).isTrue();
        }

        @Test
        void fromDecisionAllowKeepsSuccessOutcome() {
            HookResult r = HookResult.fromDecision(HookResult.DECISION_ALLOW, null, null);
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getDecision()).isEqualTo(HookResult.DECISION_ALLOW);
        }

        @Test
        void fromDecisionCarriesModifiedInputAndContext() {
            Map<String, Object> mod = new HashMap<>();
            mod.put("k", "v");
            HookResult r = HookResult.fromDecision(HookResult.DECISION_APPROVE, mod, "ctx");
            assertThat(r.getOutcome()).isEqualTo(HookResult.SUCCESS);
            assertThat(r.getModifiedInput()).containsEntry("k", "v");
            assertThat(r.getAdditionalContext()).isEqualTo("ctx");
        }
    }

    @Nested
    @DisplayName("defensive copies")
    class DefensiveCopies {

        @Test
        void getModifiedInputReturnsUnmodifiableView() {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("k", "v");
            HookResult r = new HookResult();
            r.setModifiedInput(source);

            Map<String, Object> view = r.getModifiedInput();
            assertThatThrownBy(() -> view.put("x", "y"))
                    .isInstanceOf(UnsupportedOperationException.class);

            source.put("mutated-after-set", true);
            assertThat(r.getModifiedInput()).doesNotContainKey("mutated-after-set");
        }

        @Test
        void setModifiedInputAcceptsNull() {
            HookResult r = new HookResult();
            r.setModifiedInput(Map.of("a", 1));
            assertThat(r.getModifiedInput()).isNotNull();
            r.setModifiedInput(null);
            assertThat(r.getModifiedInput()).isNull();
        }
    }

    @Nested
    @DisplayName("tool-name override")
    class ToolNameOverride {

        @Test
        void getOverriddenToolNameReturnsNullWhenAbsent() {
            assertThat(new HookResult().getOverriddenToolName()).isNull();
        }

        @Test
        void getOverriddenToolNameReadsReservedKey() {
            Map<String, Object> mod = new LinkedHashMap<>();
            mod.put("args", 1);
            mod.put(HookResult.TOOL_NAME_OVERRIDE_KEY, "renamed_tool");
            HookResult r = new HookResult();
            r.setModifiedInput(mod);
            assertThat(r.getOverriddenToolName()).isEqualTo("renamed_tool");
        }
    }

    @Test
    void isBlockingMirrorsOutcome() {
        assertThat(HookResult.success().isBlocking()).isFalse();
        assertThat(HookResult.nonBlockingError("x").isBlocking()).isFalse();
        assertThat(HookResult.blocking("x").isBlocking()).isTrue();
    }
}
