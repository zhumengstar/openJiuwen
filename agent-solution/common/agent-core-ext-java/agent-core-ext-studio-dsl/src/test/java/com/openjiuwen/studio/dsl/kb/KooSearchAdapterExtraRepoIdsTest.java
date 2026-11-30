/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.kb;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * L1#28 KooSearch extra_repo_ids oracle parity.
 *
 * @since 0.1.2
 */
class KooSearchAdapterExtraRepoIdsTest {
    @Test
    void l28_singleRepo_extraRepoIdsIsFullList() {
        assertThat(KooSearchAdapter.extraRepoIds(List.of("repo-a"))).containsExactly("repo-a");
    }

    @Test
    void l28_multiRepo_extraRepoIdsDropsFirst() {
        assertThat(KooSearchAdapter.extraRepoIds(List.of("a", "b", "c"))).containsExactly("b", "c");
    }
}
