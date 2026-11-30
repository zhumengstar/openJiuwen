/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.execution.local;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * 验证 LocalDelegationIds 的行为及回归场景。
 *
 * @since 0.1.0
 */
class LocalDelegationIdsTest {
    @Test
    void roundTripsExactParentAndChildCalls() {
        String call = LocalDelegationIds.external("parent.call:1", "child.call:2");
        var decoded = LocalDelegationIds.incoming(call, Map.of("success", true));
        assertThat(decoded.getKey()).isEqualTo("parent.call:1");
        assertThat(decoded.getValue()).isEqualTo(Map.of(LocalDelegationIds.CHILD_CALL, "child.call:2",
                "answer", Map.of("success", true)));
        assertThat(LocalDelegationIds.incoming("ordinary-call", "answer")).isEqualTo(Map.entry("ordinary-call",
                "answer"));
    }

    @Test
    void rejectsMalformedOrEmptyCallIdentifiers() {
        for (String suffix : java.util.List.of("", ".", "bad", "bad.bad.bad", "!.!")) {
            assertThatThrownBy(() -> LocalDelegationIds.incoming(LocalDelegationIds.PREFIX + suffix, "answer"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> LocalDelegationIds.external("", "child")).isInstanceOf(IllegalArgumentException.class);
    }
}
