/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.session.KvCacheAffinityLifecycle.KVCacheLifecycleResult;

/**
 * Tests for the migrated constants + result record in
 * {@link KvCacheAffinityLifecycle}.
 */
class KvCacheAffinityLifecycleTest {

    @Nested
    @DisplayName("constants")
    class Constants {

        @Test
        void ascendAffinityProviderMatchesPython() {
            assertThat(KvCacheAffinityLifecycle.ASCEND_AFFINITY_PROVIDER)
                    .isEqualTo("AscendAffinity");
        }

        @Test
        void kvActionsSetContainsAllThree() {
            assertThat(KvCacheAffinityLifecycle.KV_ACTIONS)
                    .containsExactlyInAnyOrder("evict", "offload", "prefetch");
        }
    }

    @Nested
    @DisplayName("result factory + status predicates")
    class ResultFactory {

        @Test
        void okStatusIsOk() {
            assertThat(KvCacheAffinityLifecycle.result("ok").isOk()).isTrue();
            assertThat(KvCacheAffinityLifecycle.result("ok").isFailed()).isFalse();
            assertThat(KvCacheAffinityLifecycle.result("ok").isScheduled()).isFalse();
        }

        @Test
        void failedStatusIsFailed() {
            assertThat(KvCacheAffinityLifecycle.result("failed").isFailed()).isTrue();
            assertThat(KvCacheAffinityLifecycle.result("failed").isOk()).isFalse();
        }

        @Test
        void scheduledStatusIsScheduled() {
            assertThat(KvCacheAffinityLifecycle.result("scheduled").isScheduled()).isTrue();
            assertThat(KvCacheAffinityLifecycle.result("scheduled").isOk()).isFalse();
        }

        @Test
        void skippedStatusIsNeitherOkNorFailed() {
            KVCacheLifecycleResult r = KvCacheAffinityLifecycle.result("skipped");
            assertThat(r.isOk()).isFalse();
            assertThat(r.isFailed()).isFalse();
            assertThat(r.isScheduled()).isFalse();
        }

        @Test
        void resultCarriesRawStatus() {
            assertThat(KvCacheAffinityLifecycle.result("ok").status()).isEqualTo("ok");
        }

        @Test
        void recordEqualityAndHashCode() {
            KVCacheLifecycleResult a = KvCacheAffinityLifecycle.result("ok");
            KVCacheLifecycleResult b = KvCacheAffinityLifecycle.result("ok");
            assertThat(a).isEqualTo(b);
            assertThat(a.hashCode()).isEqualTo(b.hashCode());
        }
    }
}
