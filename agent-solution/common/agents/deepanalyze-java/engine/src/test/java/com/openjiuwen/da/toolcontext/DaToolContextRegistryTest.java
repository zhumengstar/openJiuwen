/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * DaToolContextRegistry 单元测试：显式别名与子 Agent 会话的上下文解析。
 *
 * @since 0.1.4
 */
class DaToolContextRegistryTest {
    private final List<String> registeredIds = new ArrayList<>();

    @AfterEach
    void tearDown() {
        registeredIds.forEach(DaToolContextRegistry::unregister);
    }

    @Test
    void resolve_explicitChildAlias_winsOverParentFallback() {
        DaToolContext parent = register("alias-parent");
        DaToolContext explicit = context("explicit-owner");
        registerAlias("alias-parent_sub_worker", explicit);

        assertThat(resolve("alias-parent_sub_worker")).isSameAs(explicit);
        assertThat(resolve("alias-parent_sub_other")).isSameAs(parent);
    }

    @Test
    void resolve_stableAndSuffixedChildren_returnParentContext() {
        DaToolContext parent = register("stable-parent");

        assertThat(resolve("stable-parent_sub_researcher")).isSameAs(parent);
        assertThat(resolve("stable-parent_sub_researcher_01JABC")).isSameAs(parent);
    }

    @Test
    void resolve_parentIdContainingSubMarker_matchesFullParentId() {
        DaToolContext parent = register("root_sub_planner");

        assertThat(resolve("root_sub_planner_sub_researcher")).isSameAs(parent);
    }

    @Test
    void resolve_multipleParentPrefixes_usesLongestParentId() {
        register("root");
        DaToolContext nested = register("root_sub_planner");

        assertThat(resolve("root_sub_planner_sub_researcher_01JABC")).isSameAs(nested);
    }

    @Test
    void resolve_unknownOrIncompleteChildId_returnsEmpty() {
        register("unmatched-parent");

        assertThat(DaToolContextRegistry.resolve("other_sub_researcher")).isEmpty();
        assertThat(DaToolContextRegistry.resolve("unmatched-parent_sub_")).isEmpty();
        assertThat(DaToolContextRegistry.resolve("unmatched-parent_sub")).isEmpty();
    }

    @Test
    void resolve_childFallback_doesNotInsertAliasOrRemoveParent() {
        DaToolContext parent = register("cleanup-parent");
        int sizeBefore = DaToolContextRegistry.size();

        assertThat(resolve("cleanup-parent_sub_researcher")).isSameAs(parent);
        assertThat(DaToolContextRegistry.size()).isEqualTo(sizeBefore);

        DaToolContextRegistry.unregister("cleanup-parent_sub_researcher");
        assertThat(resolve("cleanup-parent")).isSameAs(parent);
    }

    private DaToolContext register(String sessionId) {
        DaToolContext context = context(sessionId);
        DaToolContextRegistry.register(context);
        registeredIds.add(sessionId);
        return context;
    }

    private void registerAlias(String alias, DaToolContext context) {
        DaToolContextRegistry.registerAlias(alias, context);
        registeredIds.add(alias);
    }

    private static DaToolContext resolve(String conversationId) {
        Optional<DaToolContext> resolved = DaToolContextRegistry.resolve(conversationId);
        assertThat(resolved).isPresent();
        return resolved.get();
    }

    private static DaToolContext context(String sessionId) {
        return new DaToolContext(sessionId, "tenant-a", List.of());
    }
}
