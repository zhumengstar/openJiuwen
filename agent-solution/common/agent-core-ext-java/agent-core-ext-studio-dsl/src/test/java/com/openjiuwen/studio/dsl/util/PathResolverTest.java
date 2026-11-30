/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * Studio boolExpression paths may index lists ({@code group1[0].processResult}).
 *
 * @since 0.1.3
 */
class PathResolverTest {
    private static final Map<String, Object> ROOT =
            Map.of(
                    "node_1758563334867",
                    Map.of(
                            "userFields",
                            Map.of(
                                    "group1",
                                    List.of(
                                            Map.of("processResult", "1"),
                                            Map.of("processResult", "2")))));

    @Test
    void resolvesNestedArrayIndex() {
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1[0].processResult"))
                .contains("1");
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1[1].processResult"))
                .contains("2");
    }

    @Test
    void resolvesNegativeIndexLikePython() {
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1[-1].processResult"))
                .contains("2");
    }

    @Test
    void outOfRangeOrNonListIndexIsEmpty() {
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1[9].processResult"))
                .isEmpty();
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields[-1]")).isEmpty();
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1[x]"))
                .isEmpty();
    }

    @Test
    void plainDottedPathStillWorks() {
        assertThat(PathResolver.get(ROOT, "node_1758563334867.userFields.group1"))
                .isPresent();
    }
}
