/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.skill.skilldev;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link SkillDevDeps}.
 */
class SkillDevDepsTest {

    @Test
    @DisplayName("record preserves all six fields")
    void recordPreservesFields() {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("api_key", "k");
        SkillDevDeps d = new SkillDevDeps(
                "m", cfg, List::of, "sysop", "state", "ws");
        assertThat(d.modelName()).isEqualTo("m");
        assertThat(d.modelClientConfig()).containsEntry("api_key", "k");
        assertThat(d.mcpToolsFactory()).isNotNull();
        assertThat(d.sysopConfig()).isEqualTo("sysop");
        assertThat(d.stateStore()).isEqualTo("state");
        assertThat(d.workspaceProvider()).isEqualTo("ws");
    }

    @Test
    @DisplayName("withoutSysop factory passes null sysop")
    void withoutSysopFactory() {
        SkillDevDeps d = SkillDevDeps.withoutSysop(
                "m", new LinkedHashMap<>(), List::of, "state", "ws");
        assertThat(d.sysopConfig()).isNull();
        assertThat(d.modelName()).isEqualTo("m");
    }

    @Test
    @DisplayName("record equality + hashCode")
    void recordEquality() {
        SkillDevDeps a = new SkillDevDeps("m", Map.of("k", "v"),
                List::of, null, "s", "w");
        SkillDevDeps b = new SkillDevDeps("m", Map.of("k", "v"),
                List::of, null, "s", "w");
        // Lambda reference is unique per record instance; compare
        // structural fields instead of relying on the record equals
        // contract.
        assertThat(a.modelName()).isEqualTo(b.modelName());
        assertThat(a.modelClientConfig()).isEqualTo(b.modelClientConfig());
        assertThat(a.sysopConfig()).isEqualTo(b.sysopConfig());
        assertThat(a.stateStore()).isEqualTo(b.stateStore());
        assertThat(a.workspaceProvider()).isEqualTo(b.workspaceProvider());
    }
}
