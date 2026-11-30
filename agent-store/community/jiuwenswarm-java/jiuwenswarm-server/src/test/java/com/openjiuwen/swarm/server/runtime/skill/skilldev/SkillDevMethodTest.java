/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.skill.skilldev.SkillDevMethod.Method;

/**
 * Tests for {@link SkillDevMethod}.
 */
class SkillDevMethodTest {

    @Test
    @DisplayName("7 methods registered in the dispatch table")
    void sevenMethodsRegistered() {
        assertThat(SkillDevMethod.METHOD_DISPATCH).hasSize(7);
    }

    @Test
    @DisplayName("resolveHandler returns the matching handler for each wire name")
    void resolveHandlerForEachMethod() {
        for (Method m : Method.values()) {
            assertThat(SkillDevMethod.resolveHandler(m.wireName()))
                    .as("handler for %s", m.wireName())
                    .isEqualTo(m.handlerName());
        }
    }

    @Test
    @DisplayName("resolveHandler returns null for unknown wire name")
    void resolveHandlerUnknown() {
        assertThat(SkillDevMethod.resolveHandler("skilldev.unknown")).isNull();
    }

    @Test
    @DisplayName("method records are equal by content")
    void methodRecordsEquality() {
        Method a = Method.SKILLDEV_START;
        Method b = Method.SKILLDEV_START;
        assertThat(a).isEqualTo(b);
        assertThat(a.hashCode()).isEqualTo(b.hashCode());
    }

    @Test
    @DisplayName("all 7 method wire names follow skilldev.* convention")
    void methodNamingConvention() {
        for (Method m : Method.values()) {
            assertThat(m.wireName()).startsWith("skilldev");
        }
    }
}
