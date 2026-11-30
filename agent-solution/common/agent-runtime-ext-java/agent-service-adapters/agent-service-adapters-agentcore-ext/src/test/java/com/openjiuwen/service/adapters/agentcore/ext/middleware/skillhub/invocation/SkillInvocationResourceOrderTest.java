/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.invocation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Sandbox, directory and Agent resources are acquired and released in a fixed order, and retained
 * child work keeps them until its last usage ends.
 *
 * @since 2026-10-23
 */
class SkillInvocationResourceOrderTest {
    @Test
    void retainedChildrenKeepSandboxAndDirectoryUntilLastAgentUsageEnds() {
        List<String> order = new ArrayList<>();
        SkillInvocationGuard guard = new SkillInvocationGuard(timeout -> {
            order.add("directory+");
            return () -> order.add("directory-");
        }, Duration.ofSeconds(1));
        var invocation = guard.begin(new Object(), null, () -> {
            order.add("sandbox+");
            return () -> order.add("sandbox-");
        });
        var child = invocation.retain();
        invocation.close();
        assertEquals(List.of("directory+", "sandbox+"), order);
        child.close();
        assertEquals(List.of("directory+", "sandbox+", "sandbox-", "directory-"), order);
    }

    @Test
    void compensationFailureReleasesLocalDirectoryAndNeverOccupiesAgent() {
        List<String> order = new ArrayList<>();
        SkillInvocationGuard guard = new SkillInvocationGuard(timeout -> {
            order.add("directory+");
            return () -> order.add("directory-");
        }, Duration.ofMillis(50));
        Object agent = new Object();
        assertThrows(IllegalStateException.class, () -> guard.begin(agent, null, () -> {
            throw new IllegalStateException("compensation failed");
        }));
        assertEquals(List.of("directory+", "directory-"), order);
        guard.begin(agent).close();
    }
}
